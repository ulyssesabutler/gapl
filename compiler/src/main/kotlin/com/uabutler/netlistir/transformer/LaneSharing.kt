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
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.util.Logger
import com.uabutler.util.Spacing

/**
 * Stage 2d step 4: the lanes of a `map_channels` call share their loop's pipelined step. Run by [IslandRetimer] once
 * every island has its latency.
 *
 * A module's [Module.channelLanes] name the calls of one function F that are lanes of one array. When F's body holds
 * a pipelined accumulator - a loop's control over a step call, depth L > 0 - each lane would hold its own copy of the
 * step, idle L of every L + 1 cycles. Instead the lanes are inlined into the caller and one step is kept:
 *
 * - a [LaneScheduleFunction] gives the lanes fixed turns, one cycle each, every P = max(c, L + 1) cycles - L + 1 so a
 *   lane's item has left before its next turn, c so every lane has a turn;
 * - the step's inputs are multiplexed by the granted lane's number;
 * - each lane's control becomes a lane one, and the step never stalls. As an item leaves the step, its outputs are
 *   held in that lane's own registers for its consumers; the accumulator takes them directly, as it stores in that
 *   very cycle.
 *
 * Under `@ready_valid` ([IslandControlFunction.lane]) an item enters only on its lane's turn, and a lane whose result
 * is not taken skips its turns: no lane waits on another. The control's accumulator `last` (a scan's output `last`)
 * is held with the outputs.
 *
 * Under `@valid` ([ValidDelayFunction.lane]) an item cannot be held back, so it waits for its lane's turn - its inputs
 * to the step held meanwhile, all but the accumulator's state, read as it enters - and what it produces is offered a
 * fixed L + P cycles after it arrived, so the lane's outputs keep its inputs' spacing. That needs the lane's items at
 * least P apart: [validLanes] decides, before spacings are chosen, which `@valid` lane groups can have that.
 *
 * Everything else in F is copied per lane, as inlining does. A lane group whose F has no pipelined loop directly in
 * it is left as calls; F's module goes once nothing calls it.
 */
object LaneSharing {

    /** A `@valid` lane group to share: [caller]'s calls [names], their items to be at least [period] apart. */
    data class ValidLanes(val caller: Module.Invocation, val names: List<String>, val function: String, val period: Int)

    /**
     * The `@valid` lane groups whose loop steps can be shared, each needing its lanes' items [ValidLanes.period] apart:
     * those whose caller's spacing is a `@valid(k)` with k at least that, or a `@valid(*)` that may be chosen that
     * high - no `@valid(k)` above it, through `@valid(*)` callers, is smaller. Not beneath coercion C, whose stalls a
     * shared step does not take.
     */
    fun validLanes(protocolModules: List<Module>, underCoercionC: Set<Module.Invocation>): List<ValidLanes> {
        val byInvocation = protocolModules.associateBy { it.invocation }
        val valid = protocolModules.filter { it.spacing != null }
        val callers = valid.flatMap { caller ->
            caller.getBodyNodes().filterIsInstance<ModuleInvocationNode>().mapNotNull { call -> byInvocation[call.invocation]?.let { it.invocation to caller } }
        }.groupBy({ it.first }, { it.second })
        val caps = mutableMapOf<Module.Invocation, Int>()
        fun cap(module: Module): Int = caps[module.invocation] ?: run {
            caps[module.invocation] = Int.MAX_VALUE
            when (val spacing = module.spacing) {
                is Spacing.Fixed -> spacing.cycles
                else -> callers[module.invocation].orEmpty().filter { it.spacing != null }.minOfOrNull(::cap) ?: Int.MAX_VALUE
            }
        }.also { caps[module.invocation] = it }

        return valid.flatMap { caller ->
            caller.channelLanes.mapNotNull { names ->
                val calls = caller.getBodyNodes().filterIsInstance<ModuleInvocationNode>().filter { it.name() in names }
                val function = calls.firstOrNull()?.let { byInvocation[it.invocation] } ?: return@mapNotNull null
                if (function.invocation in underCoercionC) return@mapNotNull null
                val depth = validLoops(function).maxOfOrNull { (control, _) -> (control.predefinedFunction as ValidDelayFunction).depth }
                    ?: return@mapNotNull null
                val period = maxOf(names.size, depth + 1)
                val callerName = caller.invocation.gaplFunctionName
                val functionName = function.invocation.gaplFunctionName
                if (period > cap(caller)) {
                    Logger.info { "Lanes of $functionName in $callerName not shared: their items would have to be $period cycles apart, more than ${caller.spacing} allows" }
                    return@mapNotNull null
                }
                ValidLanes(caller.invocation, names, functionName, period)
            }
        }
    }

    fun share(modules: List<Module>, validLanes: List<ValidLanes> = emptyList()): List<Module> {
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
        val validGroups = validLanes.map { it.caller to it.names }.toSet()
        ordered.forEach { module ->
            module.channelLanes.forEach { lanes ->
                val validAllowed = (module.invocation to lanes) in validGroups
                shareLanes(module as MutableModule, lanes, byInvocation, validAllowed)?.let { inlined += it }
            }
        }
        if (inlined.isEmpty()) return modules
        val called = modules.flatMap { module -> module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().map { it.invocation } }.toSet()
        return modules.filter { it.invocation !in inlined || it.invocation in called }
    }

    /** [function]'s `@ready_valid` loops over a step call directly in it, pipelined: each control with its step. */
    private fun readyValidLoops(function: Module) = loops(function) { (it as? IslandControlFunction)?.let { c -> c.accumulator && c.depth > 0 && !c.lane } == true }

    /** [function]'s `@valid` loops over a step call directly in it, pipelined and not held. */
    private fun validLoops(function: Module) = loops(function) { (it as? ValidDelayFunction)?.let { d -> d.accumulator && d.depth > 0 && !d.held && !d.lane } == true }

    private fun loops(function: Module, isLoop: (PredefinedFunction) -> Boolean): List<Pair<PredefinedFunctionNode, ModuleInvocationNode>> {
        val calls = function.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
        return function.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().filter { isLoop(it.predefinedFunction) }.mapNotNull { node ->
            val island = when (val f = node.predefinedFunction) { is IslandControlFunction -> f.island; is ValidDelayFunction -> f.island; else -> null }
            calls[island]?.let { node to it }
        }
    }

    /** Shares [names]' loop steps in [module]; returns the function inlined, or null if they are left as calls. */
    private fun shareLanes(module: MutableModule, names: List<String>, byInvocation: Map<Module.Invocation, Module>, validAllowed: Boolean): Module.Invocation? {
        val callsByName = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
        val calls = names.map { callsByName[it] ?: return null }
        val function = byInvocation[calls.first().invocation] as? MutableModule ?: return null
        val functionName = function.invocation.gaplFunctionName
        if (calls.any { it.invocation != function.invocation }) return null

        val loops = readyValidLoops(function) + (if (validAllowed) validLoops(function) else emptyList())
        if (loops.isEmpty()) {
            if (!validAllowed && validLoops(function).isEmpty()) {
                Logger.info { "Lanes of $functionName in ${module.invocation.gaplFunctionName} not shared: no pipelined loop directly in it" }
            }
            return null
        }

        val copies = calls.map { inlineInvocation(module, function, it) }
        val base = names.first().removeSuffix("\$0")
        loops.forEach { (control, step) ->
            val period = shareStep(module, "$base\$${step.name()}", copies.map { it.getValue(control) as PredefinedFunctionNode }, copies.map { it.getValue(step) as ModuleInvocationNode })
            Logger.info { "Lanes of $functionName in ${module.invocation.gaplFunctionName} share ${step.invocation.gaplFunctionName}: ${names.size} lanes, a turn each every $period cycles" }
        }
        return function.invocation
    }

    /** One lane's control, made a lane one: when its item leaves the step, and (`@valid`) how to read its inputs. */
    private class Lane(val store: OutputWire, val waiting: OutputWire? = null, val arrive: OutputWire? = null)

    /** Shares one loop's step among [steps], the lanes' copies; returns the turns' period. */
    private fun shareStep(module: MutableModule, prefix: String, controls: List<PredefinedFunctionNode>, steps: List<ModuleInvocationNode>): Int {
        val lanes = steps.size
        val function = controls.first().predefinedFunction
        val depth = when (function) {
            is IslandControlFunction -> function.depth
            is ValidDelayFunction -> function.depth
            else -> error("not a loop's control: $function")
        }
        val period = maxOf(lanes, depth + 1)
        val schedule = LaneScheduleFunction(lanes, period)
        val scheduleNode = addNode(module, "$prefix\$schedule", schedule, controls.first())
        val grants = scheduleNode.outputWires().take(lanes)
        val select = scheduleNode.outputWireVectorGroups.single { it.identifier == "select" }.wires().map { it as OutputWire }

        val laneControls = controls.mapIndexed { k, node ->
            when (function) {
                // The control's accumulator `last` is the leaving item's: a scan's output `last` reads it, so that is
                // held for the output, as the step's outputs are.
                is IslandControlFunction -> {
                    val laneFunction = function.copy(lane = true)
                    val control = IslandRetimer.replaceFunction(module, node, laneFunction)
                    module.connect(control.inputWires()[laneFunction.grant], grants[k])
                    val store = control.outputWires()[laneFunction.store]
                    val leavingLast = control.outputWires()[laneFunction.accumulatorLastOut]
                    val targets = module.getConnectionsForOutputWire(leavingLast).map { it.sink }.filterNot(::intoAccumulator)
                    if (targets.isNotEmpty()) {
                        val held = hold(module, "$prefix\$last\$held$k", WireInterfaceStructure, store, listOf(leavingLast), node).single()
                        targets.forEach { module.disconnect(it); module.connect(it, held) }
                    }
                    Lane(store)
                }
                // The delay's own outputs now come when the item's result is offered; the accumulator stores earlier,
                // as the item leaves the step - its fire perhaps gated by the function's enable on the way.
                is ValidDelayFunction -> {
                    val laneFunction = function.copy(lane = true, period = period)
                    val arrive = module.getConnectionForInputWire(node.inputWires()[0]).source
                    val control = IslandRetimer.replaceFunction(module, node, laneFunction)
                    module.connect(control.inputWires()[laneFunction.grant], grants[k])
                    val outputs = control.outputWires()
                    listOf(0 to laneFunction.store, laneFunction.accumulatorLast to laneFunction.accumulatorLastStore).forEach { (offered, stored) ->
                        module.getConnectionsForOutputWire(outputs[offered]).map { it.sink }.filter { onlyIntoAccumulator(module, it) }.forEach { sink ->
                            module.disconnect(sink)
                            module.connect(sink, outputs[stored])
                        }
                    }
                    Lane(outputs[laneFunction.store], outputs[laneFunction.waiting], arrive)
                }
                else -> error("not a loop's control: $function")
            }
        }

        // Where every lane's step output went, before any is rewired.
        val shared = steps.first()
        val sinks = steps.map { step ->
            step.outputWireVectorGroups.map { group -> group.wires().map { wire -> module.getConnectionsForOutputWire(wire as OutputWire).map { it.sink } } }
        }
        sinks.flatten().flatten().flatten().forEach { module.disconnect(it) }

        // The shared step's inputs: the granted lane's. A @ready_valid step's enable stays lane 0's control's, which
        // is always 1. A @valid lane's item may have arrived before its turn: what it brings is held from its arrival,
        // and read from there while it waits; the accumulator's state is read as the item enters.
        val selectBits = select.size
        shared.inputWireVectorGroups.forEachIndexed { g, group ->
            if (group.identifier == HandshakePorts.ENABLE) return@forEachIndexed
            val laneSources = steps.mapIndexed { k, step ->
                val live = step.inputWireVectorGroups[g].wires().map { module.getConnectionForInputWire(it as InputWire).source }
                val lane = laneControls[k]
                if (lane.waiting == null || live.all(::fromAccumulator)) return@mapIndexed live
                check(live.none(::fromAccumulator)) { "a @valid lane's step input $group mixes the accumulator's state with its item" }
                val held = hold(module, "$prefix\$${group.identifier}\$arrived$k", group.gaplStructure, lane.arrive!!, live, step)
                select2(module, "$prefix\$${group.identifier}\$entering$k", group.gaplStructure, lane.waiting, live, held, step)
            }
            val mux = MuxFunction(group.gaplStructure, 1 shl selectBits, selectBits)
            val muxNode = addNode(module, "$prefix\$${group.identifier}\$lane", mux, shared)
            muxNode.inputWireVectorGroups.single { it.identifier == "selector" }.wires().zip(select).forEach { (wire, source) -> module.connect(wire as InputWire, source) }
            val inputs = muxNode.inputWireVectorGroups.single { it.identifier == "inputs" }.wireVectors
            check(inputs.size == group.wireVectors.size) { "a lane multiplexer's inputs must match the step's input $group" }
            val offsets = group.wireVectors.runningFold(0) { offset, vector -> offset + vector.wires.size }
            inputs.forEachIndexed { v, vector ->
                val width = group.wireVectors[v].wires.size
                vector.wires.forEachIndexed { i, wire ->
                    module.connect(wire as InputWire, laneSources.getOrElse(i / width) { laneSources[0] }[offsets[v] + i % width])
                }
            }
            group.wires().forEach { module.disconnect(it as InputWire) }
            group.wires().zip(muxNode.outputWires()).forEach { (sink, source) -> module.connect(sink as InputWire, source) }
        }

        // Each lane's outputs: held from its item's `store`, except into the accumulator, which stores that cycle.
        steps.forEachIndexed { k, step ->
            step.outputWireVectorGroups.forEachIndexed { g, group ->
                val sharedWires = shared.outputWireVectorGroups[g].wires().map { it as OutputWire }
                val held = hold(module, "$prefix\$${group.identifier}\$held$k", group.gaplStructure, laneControls[k].store, sharedWires, step)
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
        return period
    }

    private fun intoAccumulator(sink: InputWire) =
        (sink.parentWireVector.parentGroup.parentNode as? PredefinedFunctionNode)?.predefinedFunction is AccumulatorFunction

    /** Whether [sink] leads only into accumulators: is one's input, or an AND gate's whose output only does. */
    private fun onlyIntoAccumulator(module: Module, sink: InputWire): Boolean {
        if (intoAccumulator(sink)) return true
        val node = sink.parentWireVector.parentGroup.parentNode as? PredefinedFunctionNode ?: return false
        if (node.predefinedFunction != LogicalAndFunction) return false
        val targets = module.getConnectionsForOutputWire(node.outputWires().single()).map { it.sink }
        return targets.isNotEmpty() && targets.all { onlyIntoAccumulator(module, it) }
    }

    private fun fromAccumulator(source: OutputWire) =
        (source.parentWireVector.parentGroup.parentNode as? PredefinedFunctionNode)?.predefinedFunction is AccumulatorFunction

    /** A register holding [values] from each cycle [load] is high: `next = load ? values : current`. */
    private fun hold(module: MutableModule, name: String, structure: InterfaceStructure, load: OutputWire, values: List<OutputWire>, origin: Node): List<OutputWire> {
        val register = addNode(module, name, RegisterFunction(structure), origin)
        val current = register.outputWires()
        register.inputWires().zip(select2(module, "$name\$load", structure, load, current, values, origin)).forEach { (sink, source) -> module.connect(sink, source) }
        return current
    }

    /** `selector ? whenTrue : whenFalse` over [structure], both given as its wires in order. */
    private fun select2(module: MutableModule, name: String, structure: InterfaceStructure, selector: OutputWire, whenFalse: List<OutputWire>, whenTrue: List<OutputWire>, origin: Node): List<OutputWire> {
        val mux = addNode(module, name, MuxFunction(structure, 2, 1), origin)
        module.connect(mux.inputWireVectorGroups.single { it.identifier == "selector" }.wires().single() as InputWire, selector)
        // Per wire vector, the inputs hold case 0 then case 1, each that vector's width.
        val vectors = mux.outputWireVectorGroups.single().wireVectors
        val offsets = vectors.runningFold(0) { offset, vector -> offset + vector.wires.size }
        mux.inputWireVectorGroups.single { it.identifier == "inputs" }.wireVectors.forEachIndexed { v, vector ->
            val width = vectors[v].wires.size
            vector.wires.forEachIndexed { i, wire ->
                module.connect(wire as InputWire, if (i < width) whenFalse[offsets[v] + i] else whenTrue[offsets[v] + i - width])
            }
        }
        return mux.outputWires()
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
