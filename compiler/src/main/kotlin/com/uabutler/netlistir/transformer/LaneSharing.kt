package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.builder.util.InterfaceStructure
import com.uabutler.netlistir.builder.util.WireInterfaceStructure
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AccumulatorFunction
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LaneScheduleFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.util.Logger

/**
 * Stage 2d step 4: the lanes of a `map_channels` call share their loop's pipelined step. Run by [IslandRetimer] once
 * every island has its latency.
 *
 * A module's [Module.channelLanes] name the calls of one function F that are lanes of one array. When F's body holds
 * a pipelined accumulator - an [IslandControlFunction] over a step call, depth L > 0 - each lane would hold its own
 * copy of the step, idle L of every L + 1 cycles. Instead the lanes are inlined into the caller and one step is kept:
 *
 * - a [LaneScheduleFunction] gives the lanes fixed turns, one cycle each, every P = max(c, L + 1) cycles - L + 1 so a
 *   lane's item has left before its next turn, c so every lane has a turn;
 * - the step's inputs are multiplexed by the granted lane's number;
 * - each lane's control becomes a [IslandControlFunction.lane] one: its item enters only on its turn, the step never
 *   stalls, and as the item leaves the step's outputs - and the control's accumulator `last`, a scan's output `last` -
 *   are held in that lane's own registers for its consumers. The accumulator takes them directly, as it stores in
 *   that very cycle.
 *
 * No lane waits on another: one whose result is not taken skips its turns, and the step keeps serving the rest.
 * Everything else in F is copied per lane, as inlining does. A lane group whose F has no pipelined loop is left as
 * calls; F's module goes once nothing calls it.
 */
object LaneSharing {

    fun share(modules: List<Module>): List<Module> {
        val byInvocation = modules.associateBy { it.invocation }
        // Callees first, so a function with lanes of its own is shared before it is inlined anywhere.
        val ordered = linkedSetOf<Module>()
        fun visit(module: Module) {
            if (module in ordered) return
            module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().forEach { call -> byInvocation[call.invocation]?.let(::visit) }
            ordered += module
        }
        modules.forEach(::visit)

        // Functions whose lanes were inlined: dropped once nothing calls them.
        val inlined = mutableSetOf<Module.Invocation>()
        ordered.forEach { module ->
            module.channelLanes.forEach { lanes -> shareLanes(module as MutableModule, lanes, byInvocation)?.let { inlined += it } }
        }
        if (inlined.isEmpty()) return modules
        val called = modules.flatMap { module -> module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().map { it.invocation } }.toSet()
        return modules.filter { it.invocation !in inlined || it.invocation in called }
    }

    /** Shares [names]' loop steps in [module]; returns the function inlined, or null if they are left as calls. */
    private fun shareLanes(module: MutableModule, names: List<String>, byInvocation: Map<Module.Invocation, Module>): Module.Invocation? {
        val callsByName = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
        val calls = names.map { callsByName[it] ?: return null }
        val function = byInvocation[calls.first().invocation] as? MutableModule ?: return null
        val functionName = function.invocation.gaplFunctionName
        if (calls.any { it.invocation != function.invocation }) return null

        val functionCalls = function.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
        val loops = function.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().mapNotNull { node ->
            val control = node.predefinedFunction as? IslandControlFunction ?: return@mapNotNull null
            if (!control.accumulator || control.depth == 0 || control.lane) return@mapNotNull null
            functionCalls[control.island]?.let { node to it }
        }
        if (loops.isEmpty()) {
            Logger.info { "Lanes of $functionName in ${module.invocation.gaplFunctionName} not shared: no pipelined loop directly in it" }
            return null
        }

        val copies = calls.map { inlineInvocation(module, function, it) }
        val base = names.first().removeSuffix("\$0")
        loops.forEach { (control, step) ->
            shareStep(module, "$base\$${step.name()}", copies.map { it.getValue(control) as PredefinedFunctionNode }, copies.map { it.getValue(step) as ModuleInvocationNode })
            val depth = (control.predefinedFunction as IslandControlFunction).depth
            val period = maxOf(names.size, depth + 1)
            Logger.info { "Lanes of $functionName in ${module.invocation.gaplFunctionName} share ${step.invocation.gaplFunctionName}: ${names.size} lanes, a turn each every $period cycles" }
        }
        return function.invocation
    }

    private fun shareStep(module: MutableModule, prefix: String, controls: List<PredefinedFunctionNode>, steps: List<ModuleInvocationNode>) {
        val lanes = steps.size
        val control = controls.first().predefinedFunction as IslandControlFunction
        val schedule = LaneScheduleFunction(lanes, maxOf(lanes, control.depth + 1))
        val scheduleNode = addNode(module, "$prefix\$schedule", schedule, controls.first())
        val grants = scheduleNode.outputWires().take(lanes)
        val select = scheduleNode.outputWireVectorGroups.single { it.identifier == "select" }.wires().map { it as OutputWire }

        // Each lane's control takes its turns; its `store` says when the step's outputs are that lane's. Its
        // accumulator `last` is the leaving item's too: a scan's output `last` reads it, so that is held as well.
        val laneFunction = control.copy(lane = true)
        val stores = controls.mapIndexed { k, node ->
            val laneControl = IslandRetimer.replaceFunction(module, node, laneFunction)
            module.connect(laneControl.inputWires()[laneFunction.grant], grants[k])
            val store = laneControl.outputWires()[laneFunction.store]
            val leavingLast = laneControl.outputWires()[laneFunction.accumulatorLastOut]
            val targets = module.getConnectionsForOutputWire(leavingLast).map { it.sink }.filterNot(::intoAccumulator)
            if (targets.isNotEmpty()) {
                val held = hold(module, "$prefix\$last\$held$k", WireInterfaceStructure, store, listOf(leavingLast), node).single()
                targets.forEach { module.disconnect(it); module.connect(it, held) }
            }
            store
        }

        // Where every lane's step output went, before any is rewired.
        val shared = steps.first()
        val sinks = steps.map { step ->
            step.outputWireVectorGroups.map { group -> group.wires().map { wire -> module.getConnectionsForOutputWire(wire as OutputWire).map { it.sink } } }
        }
        sinks.flatten().flatten().flatten().forEach { module.disconnect(it) }

        // The shared step's inputs: the granted lane's. Its enable stays lane 0's control's, which is always 1.
        val selectBits = select.size
        shared.inputWireVectorGroups.forEachIndexed { g, group ->
            if (group.identifier == HandshakePorts.ENABLE) return@forEachIndexed
            val laneSources = steps.map { step ->
                step.inputWireVectorGroups[g].wireVectors.map { vector -> vector.wires.map { module.getConnectionForInputWire(it as InputWire).source } }
            }
            val mux = MuxFunction(group.gaplStructure, 1 shl selectBits, selectBits)
            val muxNode = addNode(module, "$prefix\$${group.identifier}\$lane", mux, shared)
            muxNode.inputWireVectorGroups.single { it.identifier == "selector" }.wires().zip(select).forEach { (wire, source) -> module.connect(wire as InputWire, source) }
            val inputs = muxNode.inputWireVectorGroups.single { it.identifier == "inputs" }.wireVectors
            check(inputs.size == group.wireVectors.size) { "a lane multiplexer's inputs must match the step's input $group" }
            inputs.forEachIndexed { v, vector ->
                val width = group.wireVectors[v].wires.size
                vector.wires.forEachIndexed { i, wire -> module.connect(wire as InputWire, laneSources.getOrElse(i / width) { laneSources[0] }[v][i % width]) }
            }
            group.wires().forEach { module.disconnect(it as InputWire) }
            group.wires().zip(muxNode.outputWires()).forEach { (sink, source) -> module.connect(sink as InputWire, source) }
        }

        // Each lane's outputs: held from its item's `store`, except into the accumulator, which stores that cycle.
        steps.forEachIndexed { k, step ->
            step.outputWireVectorGroups.forEachIndexed { g, group ->
                val sharedWires = shared.outputWireVectorGroups[g].wires().map { it as OutputWire }
                val held = hold(module, "$prefix\$${group.identifier}\$held$k", group.gaplStructure, stores[k], sharedWires, step)
                sinks[k][g].forEachIndexed { i, targets ->
                    targets.forEach { sink ->
                        module.connect(sink, if (intoAccumulator(sink)) sharedWires[i] else held[i])
                    }
                }
            }
        }

        // The other lanes' steps go.
        steps.drop(1).forEach { step ->
            step.inputWires().forEach { module.disconnect(it) }
            module.removeNode(step)
        }
    }

    private fun intoAccumulator(sink: InputWire) =
        (sink.parentWireVector.parentGroup.parentNode as? PredefinedFunctionNode)?.predefinedFunction is AccumulatorFunction

    /** A register holding [values] from each cycle [load] is high: `next = load ? values : current`. */
    private fun hold(module: MutableModule, name: String, structure: InterfaceStructure, load: OutputWire, values: List<OutputWire>, origin: Node): List<OutputWire> {
        val register = addNode(module, name, RegisterFunction(structure), origin)
        val mux = addNode(module, "$name\$load", MuxFunction(structure, 2, 1), origin)
        module.connect(mux.inputWireVectorGroups.single { it.identifier == "selector" }.wires().single() as InputWire, load)
        val current = register.outputWireVectorGroups.single().wireVectors
        val next = values.iterator()
        mux.inputWireVectorGroups.single { it.identifier == "inputs" }.wireVectors.forEachIndexed { v, vector ->
            val width = current[v].wires.size
            vector.wires.forEachIndexed { i, wire ->
                module.connect(wire as InputWire, if (i < width) current[v].wires[i] as OutputWire else next.next())
            }
        }
        register.inputWires().zip(mux.outputWires()).forEach { (sink, source) -> module.connect(sink, source) }
        return register.outputWires()
    }

    private fun addNode(module: MutableModule, name: String, function: PredefinedFunction, origin: Node): PredefinedFunctionNode {
        val node = PredefinedFunctionNode(
            identifier = name,
            parentModule = module,
            inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
            outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
            predefinedFunction = function,
        )
        node.origin = origin.origin ?: origin
        module.addBodyNode(node)
        return node
    }
}
