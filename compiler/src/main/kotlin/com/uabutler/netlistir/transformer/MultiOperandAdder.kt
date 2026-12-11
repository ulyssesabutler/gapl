package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.MultiAdditionFunction
import com.uabutler.util.PropagationDelay

/**
 * Multi-operand addition (timing-optimizations.md, pass 4): fuses `(a + b) + c` into one three-operand add
 * ([MultiAdditionFunction]), emitted as the single expression `a + b + c`, which a 7-series part maps onto one
 * carry chain with a LUT compressing the third operand (a ternary adder).
 *
 * Timing-driven: an inner add is fused into its parent only where the delay model says the fused add's
 * result arrives strictly earlier. So whether it ever fires depends on the model pricing `multiAddition`; one
 * that does not prices it as the two adds it replaces, and nothing is fused. Run after reassociation (pass 3),
 * which decides the grouping; this decides which groups become one adder.
 */
class MultiOperandAdder(private val delay: PropagationDelay, private val maxOperands: Int = 3) : Transformer {

    override fun transform(original: List<Module>): List<Module> = original.map { fuse(it.toMutableModule()) }

    private fun fuse(module: MutableModule): MutableModule {
        var created = 0
        fun source(wire: com.uabutler.netlistir.netlist.InputWire) = module.getConnectionForInputWireOrNull(wire)?.source

        // An add whose whole output is exactly this operand of [parent], bit for bit, and goes nowhere else.
        fun innerAdd(parent: PredefinedFunctionNode, operand: Int): PredefinedFunctionNode? {
            val wires = parent.inputWireVectorGroups[operand].wires()
            val sources = wires.map { source(it) ?: return null }
            val child = sources.first().parentWireVector.parentGroup.parentNode as? PredefinedFunctionNode ?: return null
            if (child.predefinedFunction != parent.predefinedFunction) return null
            val outputs = child.outputWires()
            if (outputs.size != sources.size || outputs.indices.any { outputs[it] !== sources[it] }) return null
            if (module.getConnectionsForNodeOutput(child).size != wires.size) return null
            return child
        }

        fun operandsOf(node: PredefinedFunctionNode) = node.inputWireVectorGroups.map { group -> group.wires().map { source(it)!! } }

        var analysis = TimingAnalysis(module, delay)
        fun arrival(operand: List<OutputWire>) = operand.maxOf { wire ->
            val group = wire.parentWireVector.parentGroup
            analysis.arrival(TimingAnalysis.Pin(group.parentNode, group.parentNode.outputWireVectorGroups.indexOfFirst { it === group }))
        }

        // Upstream first, so a fused add's own operands are already in their final form.
        val adds = module.getBodyNodes()
            .filterIsInstance<PredefinedFunctionNode>()
            .filter { it.predefinedFunction is AdditionFunction }
            .sortedBy { analysis.arrival(TimingAnalysis.Pin(it, 0)) }
        val gone = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<PredefinedFunctionNode, Boolean>())

        for (parent in adds) {
            if (parent in gone || maxOperands < 3) continue
            val size = (parent.predefinedFunction as AdditionFunction).size
            val twoInput = delay.forNode(parent)

            // The candidate fusion that finishes earliest, if it beats the two adds as they are.
            val best = (0..1).mapNotNull { side ->
                val child = innerAdd(parent, side) ?: return@mapNotNull null
                if (child in gone) return@mapNotNull null
                val operands = operandsOf(child) + listOf(operandsOf(parent)[1 - side])
                val fused = probe(module, size, operands.size)
                val now = maxOf(arrival(operandsOf(parent)[side]), arrival(operandsOf(parent)[1 - side])) + twoInput
                val then = operands.maxOf { arrival(it) } + delay.forNode(fused)
                Triple(child, operands, then).takeIf { then < now }
            }.minByOrNull { it.third } ?: continue

            val (child, operands, _) = best
            val function = MultiAdditionFunction(size, operands.size)
            val sinks = parent.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            sinks.flatten().forEach { module.disconnect(it) }
            listOf(parent, child).forEach { node -> node.inputWires().forEach { if (source(it) != null) module.disconnect(it) } }
            listOf(parent, child).forEach { module.removeNode(it); gone += it }

            val node = PredefinedFunctionNode(
                identifier = "MULTIADD$${created++}$${parent.name()}",
                parentModule = module,
                inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = function,
            )
            node.origin = parent.origin ?: parent
            module.addBodyNode(node)
            node.inputWireVectorGroups.zip(operands).forEach { (group, operand) ->
                group.wires().zip(operand).forEach { (wire, src) -> module.connect(wire, src) }
            }
            node.outputWires().zip(sinks).forEach { (output, outputSinks) -> outputSinks.forEach { module.connect(it, output) } }
            analysis = TimingAnalysis(module, delay)
        }
        return module
    }

    // A detached node, only for asking the delay model what a fused add would cost.
    private fun probe(module: MutableModule, size: Int, operands: Int): PredefinedFunctionNode {
        val function = MultiAdditionFunction(size, operands)
        return PredefinedFunctionNode(
            identifier = "PROBE",
            parentModule = module,
            inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
            outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
            predefinedFunction = function,
        )
    }
}
