package com.uabutler.netlistir.transformer.util

import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.netlist.Wire
import com.uabutler.netlistir.util.AccumulatorFunction
import com.uabutler.netlistir.util.ChannelBufferFunction
import com.uabutler.netlistir.util.RamFifoFunction
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LaneScheduleFunction
import com.uabutler.netlistir.util.LifecycleFlagQueueFunction
import com.uabutler.netlistir.util.StageDelayFunction
import com.uabutler.netlistir.util.StageTrackerFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister

/**
 * How many cycles a `valid` takes to cross handshake control once island retiming has set its depths (2d): the
 * longest path, following `valid` (and the `last` flags beside it) forward through delay lines, island controls,
 * buffers and calls into other protocol'd modules. Exact under `@valid`, where nothing waits; under `@ready_valid` it
 * is the latency of an unstalled item. A path that never reaches the start (a constant, a tracker's state) counts
 * as no path.
 */
class ValidLatency(private val moduleOf: (Module.Invocation) -> Module?) {
    private val ports = HashMap<Pair<Module.Invocation, String>, Int?>()
    private val validSuffix = HandshakePorts.valid("")

    /** From [invocation]'s input valid ports to its output port [port] (a `$$valid` one); null if none reaches it. */
    fun ofPort(invocation: Module.Invocation, port: String): Int? {
        val key = invocation to port
        if (key in ports) return ports[key]
        ports[key] = null    // a call cycle back to here is no path
        val module = moduleOf(invocation) ?: return null
        val sink = module.getOutputNode(port).inputWires().single() as InputWire
        val source = module.getConnectionForInputWireOrNull(sink)?.source
        return source?.let { between(module, it) { wire -> isInputValid(wire) } }.also { ports[key] = it }
    }

    /** From any wire [isStart] accepts back to [from], in [module]; null if none reaches it. */
    fun between(module: Module, from: OutputWire, isStart: (OutputWire) -> Boolean): Int? {
        val memo = HashMap<OutputWire, Int?>()
        val visiting = HashSet<OutputWire>()

        fun source(input: Wire) = module.getConnectionForInputWireOrNull(input as InputWire)?.source
        fun back(wire: OutputWire): Int? {
            if (isStart(wire)) return 0
            if (wire in memo) return memo[wire]
            if (!visiting.add(wire)) return null
            fun over(inputs: List<Wire>, plus: Int) = inputs.mapNotNull { input -> source(input)?.let(::back) }.maxOrNull()?.plus(plus)
            val node = wire.parentWireVector.parentGroup.parentNode
            val group = node.outputWireVectorGroups.indexOf(wire.parentWireVector.parentGroup)
            fun groups(range: Iterable<Int>) = range.flatMap { node.inputWireVectorGroups[it].wires() }

            val result: Int? = when (node) {
                is InputNode -> null
                is PassThroughNode -> source(node.inputWires()[node.outputWires().indexOf(wire)])?.let(::back)
                is ModuleInvocationNode -> {
                    val port = node.outputWireVectorGroups[group].identifier
                    if (!port.endsWith(validSuffix)) null
                    else ofPort(node.invocation, port)?.let { inside ->
                        val valids = node.inputWireVectorGroups.filter { it.identifier.endsWith(validSuffix) }.flatMap { it.wires() }
                        (over(valids, 0) ?: 0) + inside
                    }
                }
                is PredefinedFunctionNode -> when (val function = node.predefinedFunction) {
                    is ValidDelayFunction ->
                        if (group < function.lanes) over(node.inputWireVectorGroups[group].wires(), function.depth + (if (function.lane) function.period else 0))
                        else null
                    is StageDelayFunction -> over(node.inputWireVectorGroups[group].wires(), function.depth)
                    is IslandControlFunction -> {
                        val inValids = groups((0 until function.inputCount).map(function::inValid))
                        val calleeValids = if (function.spacing > 1) (0 until function.inputCount).map(function::calleeValid) else emptyList()
                        val carried = (0 until function.outputCount).map(function::outValid) + (0 until function.lastCount).map(function::lastOut)
                        when (group) {
                            in calleeValids -> over(inValids, 0)
                            !in carried -> null
                            // Coercion C: the callee's own pipeline, which its output valids (`produced`) come through.
                            else -> if (function.pipelinedCallee) over(groups((0 until function.outputCount).map(function::produced)), 0)
                                else over(inValids, function.depth)
                        }
                    }
                    is ChannelBufferFunction -> if (group == 1) over(node.inputWireVectorGroups[0].wires(), 1) else null
                    is RamFifoFunction -> if (group == 1) over(node.inputWireVectorGroups[0].wires(), 2) else null
                    is LifecycleFlagQueueFunction, is StageTrackerFunction, is AccumulatorFunction, is LaneScheduleFunction -> null
                    else ->
                        if (function.isRegister) source(node.inputWires()[node.outputWires().indexOf(wire)])?.let(::back)?.plus(1)
                        else over(node.inputWires(), 0)
                }
                else -> null
            }
            visiting.remove(wire)
            memo[wire] = result
            return result
        }
        return back(from)
    }

    private fun isInputValid(wire: OutputWire): Boolean {
        val node = wire.parentWireVector.parentGroup.parentNode
        return node is InputNode && node.name().endsWith(validSuffix)
    }
}
