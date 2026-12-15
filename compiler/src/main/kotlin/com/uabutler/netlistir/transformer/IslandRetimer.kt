package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.Logger

/**
 * Stage 2d, step 1 (type-system.md, "The 2d plan" and "Build order"): retiming for designs using `@valid`, run
 * after [Flattener] has kept protocol'd modules' calls ([Flattener.keepProtocolBoundaries]).
 *
 * A feed-forward island's datapath is a call to a register-free `@pure` module. Retimed alone by [retimer] (the
 * monolithic retimer, whose virtual IO nodes give every input one lag and every output another), that module gains
 * one latency L on every input-to-output path. Its callers' [ValidDelayFunction]s naming the call then take depth
 * L, so `valid` and `last` arrive with the data they qualify.
 *
 * Only a module every one of whose calls is such an island is retimed: an accumulator's step sits on a loop, and
 * a stage combinator's instantiations would collide if their latencies differed - both are left combinational
 * (steps 2 and later). Protocol'd modules themselves are never retimed. A `@pure` root (a `@pure` function nothing
 * protocol'd calls) is retimed as monolithic retiming always has.
 */
class IslandRetimer(private val retimer: Retimer) : Transformer {

    override fun transform(original: List<Module>): List<Module> {
        val modules = original.map { it.toMutableModule() }
        val protocolModules = modules.filter(::isProtocolModule)

        // Every call a protocol'd module makes, and the calls named by a feed-forward island's delay.
        val calls = protocolModules.flatMap { module -> module.getBodyNodes().filterIsInstance<ModuleInvocationNode>() }
        val islandCalls = protocolModules.flatMap { module ->
            val names = delays(module).mapNotNull { it.function.island }.toSet()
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
                    Logger.info { "Not retimed: ${module.invocation.gaplFunctionName} is not only a feed-forward island (a loop's step, a stage, ...)" }
                }
            }
        }

        // Each feed-forward island's delay takes its module's latency.
        protocolModules.forEach { module ->
            val callees = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associate { it.name() to it.invocation }
            delays(module).forEach { delay ->
                val island = delay.function.island ?: return@forEach
                val latency = latencies[callees.getValue(island)] ?: return@forEach
                if (latency != delay.function.depth) replaceFunction(module, delay.node, delay.function.copy(depth = latency))
            }
        }
        return retimed
    }

    private class Delay(val node: PredefinedFunctionNode, val function: ValidDelayFunction)

    private fun delays(module: Module) = module.getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>()
        .mapNotNull { node -> (node.predefinedFunction as? ValidDelayFunction)?.let { Delay(node, it) } }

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

        /** Replaces [node]'s function by [function], whose ports match it one for one, keeping its connections. */
        fun replaceFunction(module: MutableModule, node: PredefinedFunctionNode, function: ValidDelayFunction) {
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
        }
    }
}
