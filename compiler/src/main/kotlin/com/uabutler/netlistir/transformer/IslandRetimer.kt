package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.builder.util.WireInterfaceStructure
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.InputWireVectorGroup
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.OutputWireVectorGroup
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.Logger
import java.math.BigInteger

/**
 * Stage 2d, step 1 (type-system.md, "The 2d plan" and "Build order"): retiming for designs using a protocol, run
 * after [Flattener] has kept protocol'd modules' calls ([Flattener.keepProtocolBoundaries]).
 *
 * A feed-forward island's datapath is a call to a register-free `@pure` module. Retimed alone by [retimer] (the
 * monolithic retimer, whose virtual IO nodes give every input one lag and every output another), that module gains
 * one latency L on every input-to-output path, and the island's control takes depth L:
 *
 * - under `@valid`, its [ValidDelayFunction] delays `valid` and `last` by L;
 * - under `@ready_valid` (coercion B), its [IslandControlFunction] holds an L-stage `valid` pipeline and an
 *   `enable` that stalls the island as a whole: the callee gets an `island$$enable` port, wired from that
 *   `enable` (and tied high at `@valid` call sites), and each of its registers holds its value while it is low.
 *
 * Only a module every one of whose calls is such an island is retimed: an accumulator's step sits on a loop, and
 * a stage combinator's instantiations would collide if their latencies differed - both are left combinational
 * (step 2 and later). Nor is anything called inside a `@valid` callee of a `@ready_valid` island (coercion C):
 * that control assumes its callee answers in the same cycle, and stalls nothing inside it. Protocol'd modules
 * themselves are never retimed. A `@pure` root (a `@pure` function nothing protocol'd calls) is retimed as
 * monolithic retiming always has.
 */
class IslandRetimer(private val retimer: Retimer) : Transformer {

    override fun transform(original: List<Module>): List<Module> {
        val modules = original.map { it.toMutableModule() }
        val byInvocation = modules.associateBy { it.invocation }
        val protocolModules = modules.filter(::isProtocolModule)
        val underCoercionC = underCoercionC(protocolModules, byInvocation)

        // Every call a protocol'd module makes, and those an island's control names - outside coercion C.
        val calls = protocolModules.flatMap { module -> module.getBodyNodes().filterIsInstance<ModuleInvocationNode>() }
        val islandCalls = protocolModules.filter { it.invocation !in underCoercionC }.flatMap { module ->
            val names = controls(module).mapNotNull { it.island }.toSet()
            module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().filter { it.name() in names }
        }.toSet()
        val callsByCallee = calls.groupBy { it.invocation }

        val latencies = mutableMapOf<Module.Invocation, Int>()
        val retimed = modules.map { module ->
            if (isProtocolModule(module)) return@map module
            val sites = callsByCallee[module.invocation].orEmpty()
            when {
                sites.isEmpty() -> retimer.retimeModule(module)
                sites.all { it in islandCalls } -> retimer.retimeModule(module).also {
                    val latency = latency(it)
                    latencies[module.invocation] = latency
                    Logger.info { "Island ${module.invocation.gaplFunctionName}: latency $latency" }
                }
                else -> module.also {
                    Logger.info { "Not retimed: ${module.invocation.gaplFunctionName} is not only a feed-forward island (a loop's step, a stage, inside coercion C, ...)" }
                }
            }
        }
        val retimedByInvocation = retimed.associateBy { it.invocation }

        // A pipelined callee of a @ready_valid island stalls with it.
        val stalled = protocolModules.flatMap { module ->
            val callees = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associate { it.name() to it.invocation }
            controls(module).filterIsInstance<IslandControlFunction>().mapNotNull { it.island?.let(callees::getValue) }
        }.filter { (latencies[it] ?: 0) > 0 }.toSet()
        stalled.forEach { addIslandEnable(retimedByInvocation.getValue(it)) }

        // Each island's control takes its callee's latency.
        protocolModules.forEach { module ->
            val callNodes = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { node ->
                val function = node.predefinedFunction
                val island = function.island ?: return@forEach
                val call = callNodes.getValue(island)
                val latency = latencies[call.invocation] ?: return@forEach
                val control = when (function) {
                    is ValidDelayFunction -> if (latency == function.depth) node else replaceFunction(module, node, function.copy(depth = latency))
                    is IslandControlFunction -> if (latency == function.depth) node else replaceFunction(module, node, function.copy(depth = latency))
                    else -> error("unreachable")
                }
                if (call.invocation in stalled) {
                    val enableSink = addEnableInput(module, call)
                    val enable = (control.predefinedFunction as? IslandControlFunction)?.let { control.outputWires()[it.enable] }
                        ?: constantOne(module, "${call.name()}\$enable")    // a @valid island never stalls
                    module.connect(enableSink, enable)
                }
            }
        }
        return retimed
    }

    private fun controls(module: Module) = module.getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>()
        .map { it.predefinedFunction }
        .filter { it is ValidDelayFunction || it is IslandControlFunction }

    private val PredefinedFunction.island get() = when (this) {
        is ValidDelayFunction -> island
        is IslandControlFunction -> island
        else -> null
    }

    /**
     * The protocol'd modules a coercion-C island reaches: each `@valid` callee of a `@ready_valid` module, and every
     * protocol'd module beneath it.
     */
    private fun underCoercionC(protocolModules: List<MutableModule>, byInvocation: Map<Module.Invocation, MutableModule>): Set<Module.Invocation> {
        val readySuffix = HandshakePorts.ready("")
        fun hasReady(module: Module) = (module.getInputNodes() + module.getOutputNodes()).any { it.name().endsWith(readySuffix) }
        fun protocolCallees(module: Module) = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>()
            .mapNotNull { byInvocation[it.invocation] }.filter(::isProtocolModule)

        val found = mutableSetOf<Module.Invocation>()
        val queue = ArrayDeque(protocolModules.filter(::hasReady).flatMap(::protocolCallees).filter { !hasReady(it) })
        while (queue.isNotEmpty()) {
            val module = queue.removeFirst()
            if (found.add(module.invocation)) queue += protocolCallees(module)
        }
        return found
    }

    companion object {
        /**
         * The registers on every path from an input (or a constant) to an output of a retimed, once register-free
         * module - the same on every path, since its inputs share one lag and its outputs another. Checked: a
         * mismatch means the module was not register-free, or the retimer broke that guarantee.
         */
        fun latency(module: MutableModule): Int {
            val counted = HashMap<OutputWire, Int>()
            fun registersBefore(start: OutputWire): Int {
                // Walk back along each node's first input; registers are counted bit for bit.
                var wire = start
                var count = 0
                while (true) {
                    counted[wire]?.let { return count + it }
                    val node = wire.parentWireVector.parentGroup.parentNode
                    val inputs = node.inputWires()
                    if (node is InputNode || inputs.isEmpty()) return count
                    val next = if (node is PredefinedFunctionNode && node.predefinedFunction.isRegister) {
                        count++
                        inputs[node.outputWires().indexOf(wire)]
                    } else {
                        inputs.first()
                    }
                    wire = module.getConnectionForInputWire(next).source
                }
            }

            val latencies = module.getOutputNodes().flatMap { output ->
                output.inputWires().map { sink -> module.getConnectionForInputWire(sink).source }
            }.map { source -> registersBefore(source).also { counted[source] = it } }.toSet()
            check(latencies.size <= 1) {
                "${module.invocation.gaplFunctionName}: paths of different latencies $latencies after island retiming - " +
                    "the island was not register-free, or retiming broke its IO lags; a compiler bug"
            }
            return latencies.singleOrNull() ?: 0
        }

        /**
         * Replaces [node]'s function by [function], whose ports extend its own (the same ones first, in order),
         * keeping its connections. Returns the new node.
         */
        fun replaceFunction(module: MutableModule, node: PredefinedFunctionNode, function: PredefinedFunction): PredefinedFunctionNode {
            val sources = node.inputWires().map { module.getConnectionForInputWire(it).source }
            val sinks = node.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            node.inputWires().forEach { module.disconnect(it) }
            sinks.flatten().forEach { module.disconnect(it) }
            module.removeNode(node)

            val replacement = PredefinedFunctionNode(
                identifier = node.name(),
                parentModule = module,
                inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = function,
            )
            replacement.origin = node.origin ?: node
            module.addBodyNode(replacement)
            replacement.inputWires().zip(sources).forEach { (wire, source) -> module.connect(wire, source) }
            replacement.outputWires().zip(sinks).forEach { (wire, targets) -> targets.forEach { module.connect(it, wire) } }
            return replacement
        }

        /** Gives a pipelined island module an `island$$enable` input that every one of its registers holds on. */
        private fun addIslandEnable(module: MutableModule) {
            val input = InputNode(
                identifier = HandshakePorts.ENABLE,
                parentModule = module,
                outputWireVectorGroupsBuilder = { n -> listOf(OutputWireVectorGroup(HandshakePorts.ENABLE, n, WireInterfaceStructure)) },
            )
            module.addInputNode(input)
            val enable = input.outputWires().single()

            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { register ->
                val function = register.predefinedFunction as? RegisterFunction ?: return@forEach
                val next = register.inputWires()
                val sources = next.map { module.getConnectionForInputWire(it).source }
                next.forEach { module.disconnect(it) }
                // enable ? next : current, the whole register at once: inputs are the selector, then case 0, case 1.
                val mux = MuxFunction(function.storageStructure, 2, 1)
                val node = PredefinedFunctionNode(
                    identifier = "${register.name()}\$hold",
                    parentModule = module,
                    inputWireVectorGroupsBuilder = { n -> mux.inputs.map { it.toInputWireVectorGroup(n) } },
                    outputWireVectorGroupsBuilder = { n -> mux.outputs.map { it.toOutputWireVectorGroup(n) } },
                    predefinedFunction = mux,
                )
                node.origin = register.origin ?: register
                module.addBodyNode(node)
                val inputs = node.inputWires()
                module.connect(inputs[0], enable)
                register.outputWires().forEachIndexed { i, current -> module.connect(inputs[1 + i], current) }
                sources.forEachIndexed { i, source -> module.connect(inputs[1 + next.size + i], source) }
                next.zip(node.outputWires()).forEach { (sink, held) -> module.connect(sink, held) }
            }
        }

        /** Rebuilds [call] with one more input, its callee's new `island$$enable`; returns that input. */
        private fun addEnableInput(module: MutableModule, call: ModuleInvocationNode): InputWire {
            val sources = call.inputWires().map { module.getConnectionForInputWire(it).source }
            val sinks = call.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            call.inputWires().forEach { module.disconnect(it) }
            sinks.flatten().forEach { module.disconnect(it) }
            module.removeNode(call)

            val replacement = ModuleInvocationNode(
                identifier = call.name(),
                parentModule = module,
                inputWireVectorGroupsBuilder = { n ->
                    call.inputWireVectorGroups.map { InputWireVectorGroup(it.identifier, n, it.gaplStructure) } +
                        InputWireVectorGroup(HandshakePorts.ENABLE, n, WireInterfaceStructure)
                },
                outputWireVectorGroupsBuilder = { n -> call.outputWireVectorGroups.map { OutputWireVectorGroup(it.identifier, n, it.gaplStructure) } },
                invocation = call.invocation,
            )
            replacement.origin = call.origin ?: call
            module.addBodyNode(replacement)
            replacement.inputWires().zip(sources).forEach { (wire, source) -> module.connect(wire, source) }
            replacement.outputWires().zip(sinks).forEach { (wire, targets) -> targets.forEach { module.connect(it, wire) } }
            return replacement.inputWires().last()
        }

        private fun constantOne(module: MutableModule, name: String): OutputWire {
            val one = LiteralFunction(1, BigInteger.ONE)
            val node = PredefinedFunctionNode(
                identifier = name,
                parentModule = module,
                inputWireVectorGroupsBuilder = { emptyList() },
                outputWireVectorGroupsBuilder = { n -> one.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = one,
            )
            module.addBodyNode(node)
            return node.outputWires().single()
        }
    }
}
