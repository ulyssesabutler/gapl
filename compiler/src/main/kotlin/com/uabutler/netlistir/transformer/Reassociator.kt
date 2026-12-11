package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.BitwiseAndFunction
import com.uabutler.netlistir.util.BitwiseOrFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.LogicalOrFunction
import com.uabutler.netlistir.util.MultiplicationFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.util.PropagationDelay
import com.uabutler.util.graph.UnweightedGraph
import java.util.IdentityHashMap
import java.util.PriorityQueue

/**
 * Reassociation by arrival time (timing-optimizations.md, pass 3).
 *
 * A *tree* is a maximal group of nodes computing one associative, commutative operator at one width - `add(n)`
 * and `multiply(n)` (both modular at their width, so any grouping gives the same bits), the bitwise
 * and/or/xor, and the logical and/or - where every inner node's whole output feeds one operand of its parent,
 * bit for bit, and nothing else. Rotations, slices, truncations and a second use all end a tree, so its
 * value is exactly the operator applied to its leaves, in any order.
 *
 * Each tree is rebuilt by repeatedly combining the two earliest-arriving operands (Huffman's rule, which
 * minimises the latest arrival). Inside a loop, an operand from the loop itself is ranked after every operand
 * from outside it, so the work that does not depend on the loop is done first and drops off the cycle: MD5's
 * `((a + f) + k) + m` becomes `a + (f + (k + m))`-like groupings with only the loop's own values on the cycle.
 * A tree is only rebuilt if that ranks strictly better than its current shape.
 *
 * Arrival times come from [TimingAnalysis] over the un-lowered netlist, handshake primitives honoured.
 */
class Reassociator(private val delay: PropagationDelay) : Transformer {

    override fun transform(original: List<Module>): List<Module> = original.map { ModuleReassociator(it.toMutableModule(), delay).run() }

    companion object {
        fun isAssociative(function: PredefinedFunction) = when (function) {
            is AdditionFunction, is MultiplicationFunction, is BitwiseAndFunction, is BitwiseOrFunction, is BitwiseXorFunction,
            LogicalAndFunction, LogicalOrFunction -> true
            else -> false
        }

        // Ranks a loop's own operands after everything else, keeping their order among themselves.
        private const val ON_LOOP = 1L shl 40
    }

    private class ModuleReassociator(val module: MutableModule, val delay: PropagationDelay) {
        private var created = 0

        // Which strongly connected part of the module each node is in (a loop, if it has more than one node).
        private val component = IdentityHashMap<Node, Int>()
        private val componentSize = HashMap<Int, Int>()

        init {
            val wrappers = IdentityHashMap<Node, UnweightedGraph.Node<Node>>()
            module.getNodes().forEach { wrappers[it] = UnweightedGraph.Node(it) }
            val edges = module.getConnections()
                .map { wrappers[it.source.parentWireVector.parentGroup.parentNode]!! to wrappers[it.sink.parentWireVector.parentGroup.parentNode]!! }
                .distinct()
                .map { (a, b) -> UnweightedGraph.Edge(a, b, Unit) }
            UnweightedGraph(wrappers.values, edges).stronglyConnectedComponentsTarjan().forEachIndexed { i, members ->
                members.forEach { component[it.value] = i }
                componentSize[i] = members.size
            }
        }

        private fun onLoopWith(source: Node, root: Node): Boolean {
            val c = component[root] ?: return false
            return (componentSize[c] ?: 0) > 1 && component[source] == c
        }

        private fun source(wire: InputWire): OutputWire? = module.getConnectionForInputWireOrNull(wire)?.source

        private fun nodeOf(wire: OutputWire) = wire.parentWireVector.parentGroup.parentNode

        /** The node whose whole output is exactly this operand, bit for bit, if it is a single-use inner node. */
        private fun innerChild(operand: List<InputWire>, function: PredefinedFunction): PredefinedFunctionNode? {
            val sources = operand.map { source(it) ?: return null }
            val child = nodeOf(sources.first()) as? PredefinedFunctionNode ?: return null
            if (child.predefinedFunction != function) return null
            val outputs = child.outputWires()
            if (outputs.size != sources.size || outputs.indices.any { outputs[it] !== sources[it] }) return null
            // Its only sinks are this operand.
            val sinks = module.getConnectionsForNodeOutput(child)
            if (sinks.size != operand.size) return null
            return child
        }

        private class Tree(val root: PredefinedFunctionNode, val inner: List<PredefinedFunctionNode>, val leaves: List<List<OutputWire>>)

        private fun treeAt(root: PredefinedFunctionNode): Tree? {
            val function = root.predefinedFunction
            val inner = mutableListOf<PredefinedFunctionNode>()
            val leaves = mutableListOf<List<OutputWire>>()
            var complete = true
            fun walk(node: PredefinedFunctionNode) {
                node.inputWireVectorGroups.forEach { group ->
                    val operand = group.wires()
                    val child = innerChild(operand, function)
                    if (child != null) { inner += child; walk(child) }
                    else {
                        val sources = operand.map { source(it) }
                        if (sources.any { it == null }) complete = false else leaves += sources.map { it!! }
                    }
                }
            }
            walk(root)
            return if (complete && leaves.size >= 3) Tree(root, inner, leaves) else null
        }

        private fun isRoot(node: Node): Boolean {
            if (node !is PredefinedFunctionNode || !isAssociative(node.predefinedFunction)) return false
            // Not an inner node of a bigger tree.
            val sinks = module.getConnectionsForNodeOutput(node)
            val parents = sinks.map { it.sink.parentWireVector.parentGroup.parentNode }.distinct()
            if (parents.size != 1) return true
            val parent = parents.single() as? PredefinedFunctionNode ?: return true
            if (parent.predefinedFunction != node.predefinedFunction) return true
            return parent.inputWireVectorGroups.none { innerChild(it.wires(), node.predefinedFunction) === node }
        }

        /** A leaf's rank: when it arrives, after everything from outside the loop if it comes from the loop. */
        private fun rank(analysis: TimingAnalysis, leaf: List<OutputWire>, root: Node): Long {
            val pins = leaf.map { wire ->
                val group = wire.parentWireVector.parentGroup
                val node = group.parentNode
                TimingAnalysis.Pin(node, node.outputWireVectorGroups.indexOfFirst { it === group })
            }.distinct()
            val arrival = pins.maxOf { analysis.arrival(it) }.toLong()
            return arrival + if (pins.any { onLoopWith(it.node, root) }) ON_LOOP else 0L
        }

        /** The rank of the tree's current shape, by the same measure. */
        private fun currentRank(node: PredefinedFunctionNode, tree: Tree, leafRank: Map<List<OutputWire>, Long>, step: Long): Long =
            step + node.inputWireVectorGroups.maxOf { group ->
                val child = tree.inner.firstOrNull { child -> innerChild(group.wires(), node.predefinedFunction) === child }
                if (child != null) currentRank(child, tree, leafRank, step)
                else leafRank[group.wires().map { source(it)!! }]!!
            }

        fun run(): MutableModule {
            // Roots in arrival order, so a tree's leaves are already in their final shape when it is rebuilt.
            var analysis = TimingAnalysis(module, delay)
            val roots = module.getBodyNodes().filter { isRoot(it) }.map { it as PredefinedFunctionNode }
                .sortedBy { analysis.arrival(TimingAnalysis.Pin(it, 0)) }

            for (root in roots) {
                val tree = treeAt(root) ?: continue
                val step = delay.forNode(root).toLong()
                val leafRank = LinkedHashMap<List<OutputWire>, Long>()
                tree.leaves.forEach { leafRank[it] = rank(analysis, it, root) }

                // Huffman: combine the two lowest-ranked operands until one is left.
                data class Operand(val rank: Long, val order: Int, val wires: List<OutputWire>?, val pair: Pair<Operand, Operand>?)
                val queue = PriorityQueue<Operand>(compareBy<Operand> { it.rank }.thenBy { it.order })
                var order = 0
                tree.leaves.forEach { queue += Operand(leafRank[it]!!, order++, it, null) }
                while (queue.size > 1) {
                    val a = queue.poll(); val b = queue.poll()
                    queue += Operand(maxOf(a.rank, b.rank) + step, order++, null, a to b)
                }
                val best = queue.poll()
                if (best.rank >= currentRank(tree.root, tree, leafRank, step)) continue

                rebuild(tree, best.let { top ->
                    fun shape(o: Operand): Shape = o.wires?.let { Shape.Leaf(it) } ?: Shape.Pair(shape(o.pair!!.first), shape(o.pair.second))
                    shape(top) as Shape.Pair
                })
                analysis = TimingAnalysis(module, delay)
            }
            return module
        }

        private sealed class Shape {
            class Leaf(val wires: List<OutputWire>) : Shape()
            class Pair(val left: Shape, val right: Shape) : Shape()
        }

        private fun rebuild(tree: Tree, shape: Shape.Pair) {
            val function = tree.root.predefinedFunction
            val origin = tree.root.origin ?: tree.root

            // Detach the old tree, remembering where the root's output went.
            val sinks = tree.root.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            sinks.flatten().forEach { module.disconnect(it) }
            (listOf(tree.root) + tree.inner).forEach { node -> node.inputWires().forEach { if (source(it) != null) module.disconnect(it) } }
            (listOf(tree.root) + tree.inner).forEach { module.removeNode(it) }

            fun build(s: Shape): List<OutputWire> = when (s) {
                is Shape.Leaf -> s.wires
                is Shape.Pair -> {
                    val left = build(s.left); val right = build(s.right)
                    val node = PredefinedFunctionNode(
                        identifier = "REASSOCIATED$${created++}$${tree.root.name()}",
                        parentModule = module,
                        inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                        outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                        predefinedFunction = function,
                    )
                    node.origin = origin
                    module.addBodyNode(node)
                    component[node] = component[tree.root] ?: -1
                    node.inputWireVectorGroups[0].wires().zip(left).forEach { (w, src) -> module.connect(w, src) }
                    node.inputWireVectorGroups[1].wires().zip(right).forEach { (w, src) -> module.connect(w, src) }
                    node.outputWires()
                }
            }
            val outputs = build(shape)
            outputs.zip(sinks).forEach { (output, outputSinks) -> outputSinks.forEach { module.connect(it, output) } }
        }
    }
}
