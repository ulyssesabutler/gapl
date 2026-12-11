package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.BitwiseAndFunction
import com.uabutler.netlistir.util.BitwiseNotFunction
import com.uabutler.netlistir.util.BitwiseOrFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.netlistir.util.BooleanComparison
import com.uabutler.netlistir.util.EqualsFunction
import com.uabutler.netlistir.util.GreaterThanEqualsFunction
import com.uabutler.netlistir.util.GreaterThanFunction
import com.uabutler.netlistir.util.LeftShiftFunction
import com.uabutler.netlistir.util.LessThanEqualsFunction
import com.uabutler.netlistir.util.LessThanFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.LogicalNotFunction
import com.uabutler.netlistir.util.LogicalOrFunction
import com.uabutler.netlistir.util.MultiplicationFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.NotEqualsFunction
import com.uabutler.netlistir.util.PriorityFunction
import com.uabutler.netlistir.util.RightShiftFunction
import com.uabutler.netlistir.util.SubtractionFunction
import com.uabutler.netlistir.util.isRegister
import java.math.BigInteger

/**
 * Partial constant propagation (timing-optimizations.md, pass 2): removes an operator whenever *every* output
 * bit is a constant or a copy of one input bit, given which of its input bits are constant - `x & 0`,
 * `x | 0`, `x ^ 0`, `x + 0`, `x * 1`, a shift by a constant, a mux with a constant selector, and any operator
 * whose inputs are all constant. Its sinks are rewired to the constants and copied bits, so the operator, and
 * whatever fed only it, disappears. An operator that only partly simplifies is left alone: the synthesis tool
 * does that, and the point here is that GAPL's own analysis and later passes see what will be built.
 *
 * Never touches registers (one with a constant input still holds its reset value first), handshake
 * primitives or calls. Unlike the disabled [ConstantSimplifier], which folds registers.
 */
object PartialConstantPropagator : Transformer {

    override fun transform(original: List<Module>): List<Module> = original.map { propagate(it.toMutableModule()) }

    /** What one output bit is, once constants are known: a constant, or a copy of some other bit. */
    private sealed class Bit {
        data class Constant(val value: Boolean) : Bit()
        class Copy(val source: OutputWire) : Bit()
    }

    private class Propagation(val module: MutableModule) {
        private var literalCount = 0
        // One literal node per (size, value), the module's own included: a literal is reused, never duplicated.
        private val literals = HashMap<LiteralFunction, PredefinedFunctionNode>().apply {
            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { node ->
                (node.predefinedFunction as? LiteralFunction)?.let { putIfAbsent(it, node) }
            }
        }
        private val removed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Node, Boolean>())

        fun source(wire: InputWire): OutputWire? = module.getConnectionForInputWireOrNull(wire)?.source

        fun constant(source: OutputWire?): Boolean? {
            val node = source?.parentWireVector?.parentGroup?.parentNode as? PredefinedFunctionNode ?: return null
            val literal = node.predefinedFunction as? LiteralFunction ?: return null
            return literal.value.testBit(source.index)
        }

        fun constant(wire: InputWire): Boolean? = constant(source(wire))

        /** A copy of [wire]'s source - a constant if that source is one. */
        fun copy(wire: InputWire): Bit? {
            val source = source(wire) ?: return null
            return constant(source)?.let { Bit.Constant(it) } ?: Bit.Copy(source)
        }

        fun value(wires: List<InputWire>): BigInteger? {
            var result = BigInteger.ZERO
            wires.forEachIndexed { i, wire ->
                when (constant(wire)) {
                    null -> return null
                    true -> result = result.setBit(i)
                    false -> {}
                }
            }
            return result
        }

        fun bits(value: BigInteger, size: Int) = List(size) { Bit.Constant(value.testBit(it)) }

        fun group(node: Node, index: Int) = node.inputWireVectorGroups[index].wires()

        /** The output bits of [node] in terms of its inputs, or null if any is neither constant nor a copy. */
        fun simplify(node: PredefinedFunctionNode): List<Bit>? {
            val function = node.predefinedFunction
            val size = node.outputWires().size
            fun lhs() = group(node, 0)
            fun rhs() = group(node, 1)
            fun sameSource(a: InputWire, b: InputWire) = source(a).let { it != null && it === source(b) }

            return when (function) {
                is BitwiseAndFunction, LogicalAndFunction -> lhs().zip(rhs()).map { (a, b) ->
                    val x = constant(a); val y = constant(b)
                    when {
                        x == false || y == false -> Bit.Constant(false)
                        x == true -> copy(b) ?: return null
                        y == true -> copy(a) ?: return null
                        sameSource(a, b) -> copy(a) ?: return null
                        else -> return null
                    }
                }
                is BitwiseOrFunction, LogicalOrFunction -> lhs().zip(rhs()).map { (a, b) ->
                    val x = constant(a); val y = constant(b)
                    when {
                        x == true || y == true -> Bit.Constant(true)
                        x == false -> copy(b) ?: return null
                        y == false -> copy(a) ?: return null
                        sameSource(a, b) -> copy(a) ?: return null
                        else -> return null
                    }
                }
                is BitwiseXorFunction -> lhs().zip(rhs()).map { (a, b) ->
                    val x = constant(a); val y = constant(b)
                    when {
                        x != null && y != null -> Bit.Constant(x != y)
                        x == false -> copy(b) ?: return null
                        y == false -> copy(a) ?: return null
                        sameSource(a, b) -> Bit.Constant(false)
                        else -> return null
                    }
                }
                is BitwiseNotFunction, LogicalNotFunction -> group(node, 0).map { a -> Bit.Constant(!(constant(a) ?: return null)) }
                is AdditionFunction -> {
                    val x = value(lhs()); val y = value(rhs())
                    when {
                        x != null && y != null -> bits(x + y, size)
                        y == BigInteger.ZERO -> lhs().map { copy(it) ?: return null }
                        x == BigInteger.ZERO -> rhs().map { copy(it) ?: return null }
                        else -> null
                    }
                }
                is SubtractionFunction -> {
                    val x = value(lhs()); val y = value(rhs())
                    when {
                        x != null && y != null -> bits(x - y, size)
                        y == BigInteger.ZERO -> lhs().map { copy(it) ?: return null }
                        else -> null
                    }
                }
                is MultiplicationFunction -> {
                    val x = value(lhs()); val y = value(rhs())
                    when {
                        x != null && y != null -> bits(x * y, size)
                        x == BigInteger.ZERO || y == BigInteger.ZERO -> bits(BigInteger.ZERO, size)
                        y == BigInteger.ONE -> lhs().map { copy(it) ?: return null }
                        x == BigInteger.ONE -> rhs().map { copy(it) ?: return null }
                        else -> null
                    }
                }
                is LeftShiftFunction, is RightShiftFunction -> {
                    val amount = value(rhs()) ?: return null
                    val input = lhs()
                    val shift = if (amount >= BigInteger.valueOf(size.toLong())) size else amount.toInt()
                    List(size) { i ->
                        val from = if (function is LeftShiftFunction) i - shift else i + shift
                        if (from in input.indices) copy(input[from]) ?: return null else Bit.Constant(false)
                    }
                }
                is BooleanComparison -> {
                    if (function is EqualsFunction || function is NotEqualsFunction) {
                        if (lhs().zip(rhs()).all { (a, b) -> sameSource(a, b) }) return listOf(Bit.Constant(function is EqualsFunction))
                    }
                    val x = value(lhs()) ?: return null
                    val y = value(rhs()) ?: return null
                    listOf(Bit.Constant(when (function) {
                        is EqualsFunction -> x == y
                        is NotEqualsFunction -> x != y
                        is LessThanFunction -> x < y
                        is LessThanEqualsFunction -> x <= y
                        is GreaterThanFunction -> x > y
                        is GreaterThanEqualsFunction -> x >= y
                    }))
                }
                is MuxFunction -> {
                    val selected = value(group(node, 0))?.toInt() ?: return null
                    // Past the last input the emitted case statement holds its value: leave that alone.
                    if (selected >= function.inputCount) return null
                    val inputs = node.inputWireVectorGroups[1].wireVectors
                    node.outputWireVectors().zip(inputs).flatMap { (output, input) ->
                        val width = output.wires.size
                        input.wires.subList(selected * width, (selected + 1) * width).map { copy(it) ?: return null }
                    }
                }
                is PriorityFunction -> {
                    val conditionals = node.inputWireVectorGroups[0].wireVectors
                    val conditions = conditionals.first { it.identifier.first() == "condition" }.wires
                    val chosen = conditions.indexOfFirst { (constant(it) ?: return null) }
                    if (chosen < 0) {
                        node.inputWireVectorGroups[1].wires().map { copy(it) ?: return null }
                    } else {
                        val values = conditionals.filter { it.identifier.first() == "value" }
                        node.outputWireVectors().zip(values).flatMap { (output, value) ->
                            val width = output.wires.size
                            value.wires.subList(chosen * width, (chosen + 1) * width).map { copy(it) ?: return null }
                        }
                    }
                }
                else -> null
            }
        }

        private fun literal(value: BigInteger, size: Int): PredefinedFunctionNode {
            val function = LiteralFunction(size, value)
            return literals.getOrPut(function) { PredefinedFunctionNode(
                identifier = "PROPAGATED$${literalCount++}$$size$$value",
                parentModule = module,
                inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = function,
            ).also { module.addBodyNode(it) } }
        }

        private fun constantBit(value: Boolean) = literal(if (value) BigInteger.ONE else BigInteger.ZERO, 1).outputWires().single()

        /** Rewires [node]'s sinks per [bits] and removes it, and whatever pure logic fed only it. */
        fun replace(node: PredefinedFunctionNode, bits: List<Bit>) {
            var offset = 0
            node.outputWireVectors().forEach { vector ->
                val vectorBits = bits.subList(offset, offset + vector.wires.size)
                offset += vector.wires.size
                // A wholly constant vector gets one literal of its width, so it is emitted as one assignment.
                val whole by lazy {
                    vectorBits.takeIf { it.all { bit -> bit is Bit.Constant } }?.let { constantBits ->
                        var value = BigInteger.ZERO
                        constantBits.forEachIndexed { i, bit -> if ((bit as Bit.Constant).value) value = value.setBit(i) }
                        literal(value, constantBits.size).outputWires()
                    }
                }
                vector.wires.forEachIndexed { i, wire ->
                    val sinks = module.getConnectionsForOutputWire(wire)
                    if (sinks.isEmpty()) return@forEachIndexed
                    val replacement = whole?.get(i) ?: when (val bit = vectorBits[i]) {
                        is Bit.Constant -> constantBit(bit.value)
                        is Bit.Copy -> bit.source
                    }
                    sinks.forEach { connection ->
                        module.disconnect(connection.sink)
                        module.connect(connection.sink, replacement)
                    }
                }
            }
            remove(node)
        }

        private fun isPure(node: Node) = node is PredefinedFunctionNode &&
            !node.predefinedFunction.isRegister &&
            node.predefinedFunction.combinationalPaths == null &&
            node.outputWires().isNotEmpty()

        private fun remove(start: Node) {
            val pending = ArrayDeque(listOf(start))
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (module.getConnectionsForNodeOutput(node).isNotEmpty()) continue
                val feeders = node.inputWires().mapNotNull { source(it)?.parentWireVector?.parentGroup?.parentNode }
                node.inputWires().forEach { if (source(it) != null) module.disconnect(it) }
                module.removeNode(node)
                removed += node
                // A shared literal can lose every sink too; the next use makes a fresh one.
                ((node as? PredefinedFunctionNode)?.predefinedFunction as? LiteralFunction)?.let { if (literals[it] === node) literals.remove(it) }
                feeders.distinct().filter { isPure(it) && module.getConnectionsForNodeOutput(it).isEmpty() }
                    .forEach { if (it !in pending) pending.addLast(it) }
            }
        }

        fun run(): MutableModule {
            do {
                var changed = false
                for (node in module.getBodyNodes()) {
                    if (node !is PredefinedFunctionNode || node.predefinedFunction is LiteralFunction) continue
                    if (node in removed) continue
                    val bits = simplify(node) ?: continue
                    replace(node, bits)
                    changed = true
                }
            } while (changed)
            return module
        }
    }

    private fun propagate(module: MutableModule): MutableModule = Propagation(module).run()
}
