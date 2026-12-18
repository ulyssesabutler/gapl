package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.BitwiseAndFunction
import com.uabutler.netlistir.util.BitwiseNotFunction
import com.uabutler.netlistir.util.BitwiseOrFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.netlistir.util.LeftShiftFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.LogicalNotFunction
import com.uabutler.netlistir.util.LogicalOrFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.RightShiftFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import com.uabutler.util.graph.UnweightedGraph
import java.math.BigInteger
import java.util.IdentityHashMap
import java.util.PriorityQueue

/**
 * Collapsing linear (XOR) logic (todo.md, "Collapse linear (XOR) logic before retiming").
 *
 * Works per bit over GF(2): every output bit of a *linear* node is the XOR of a set of *source* bits, plus perhaps a
 * constant 1. Linear are `bitwise_xor`, `bitwise_not` / logical not, an and / or whose every bit has a constant
 * operand (or the same one twice), a shift by a constant, and a mux whose selector is constant or one bit wide with
 * inputs that differ, bit by bit, by a constant: `s ? (x ^ K) : x` is `x ^ (s & K)`, so `x[j] ^ s` where K has a 1 and
 * `x[j]` where it does not. Every other node's output, a port, a register, a call and a handshake primitive's is a
 * source; a literal is a constant.
 *
 * A *region* is a connected set of linear nodes; its *roots* are the bits that leave it (to a register, an add, a
 * port, ...). Each root is rebuilt as a tree of one-bit XORs over its sources, Huffman-style by arrival as
 * [Reassociator] does (a loop's own sources ranked after everything else), then a NOT if its constant is 1, and the
 * region is replaced - only if that is earlier, by arrival or around a loop, and later by neither, and takes no more
 * one-bit operations than the region's bit operations (a shift's are wiring), so it never grows a design. CRC32's 288 XORs and 256 muxes become
 * about 130 sources per bit, 8 levels deep.
 */
class XorCollapser(private val delay: PropagationDelay) : Transformer {

    override fun transform(original: List<Module>): List<Module> = original.map { ModuleCollapser(it.toMutableModule(), delay).run() }

    companion object {
        // Ranks a loop's own sources after everything else, keeping their order among themselves.
        private const val ON_LOOP = 1L shl 40

        private fun mayBeLinear(function: PredefinedFunction) = when (function) {
            is BitwiseXorFunction, is BitwiseNotFunction, is BitwiseAndFunction, is BitwiseOrFunction,
            LogicalAndFunction, LogicalOrFunction, LogicalNotFunction, is LeftShiftFunction, is RightShiftFunction, is MuxFunction -> true
            else -> false
        }
    }

    /** A bit as the XOR of the sources in [terms] (sorted source indices), and 1 if [one]. */
    private class Form(val terms: IntArray, val one: Boolean) {
        val isConstant get() = terms.isEmpty()

        fun flip() = Form(terms, !one)

        operator fun plus(other: Form): Form {
            val result = IntArray(terms.size + other.terms.size)
            var i = 0; var j = 0; var n = 0
            while (i < terms.size || j < other.terms.size) {
                when {
                    j == other.terms.size || (i < terms.size && terms[i] < other.terms[j]) -> result[n++] = terms[i++]
                    i == terms.size || other.terms[j] < terms[i] -> result[n++] = other.terms[j++]
                    else -> { i++; j++ } // x ^ x = 0
                }
            }
            return Form(result.copyOf(n), one != other.one)
        }

        fun sameAs(other: Form) = one == other.one && terms.contentEquals(other.terms)

        companion object {
            val ZERO = Form(IntArray(0), false)
            val ONE = Form(IntArray(0), true)
            fun constant(value: Boolean) = if (value) ONE else ZERO
        }
    }

    private class ModuleCollapser(val module: MutableModule, val delay: PropagationDelay) {
        private var created = 0

        // Source bits, numbered in the order first met.
        private val sourceIndex = IdentityHashMap<OutputWire, Int>()
        private val sources = mutableListOf<OutputWire>()

        // Every output bit of every linear node.
        private val forms = IdentityHashMap<OutputWire, Form>()
        private val linear = IdentityHashMap<Node, Boolean>()

        // One literal node per (size, value), the module's own included, as PartialConstantPropagator keeps them.
        private val literals = HashMap<LiteralFunction, PredefinedFunctionNode>().apply {
            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { node ->
                (node.predefinedFunction as? LiteralFunction)?.let { putIfAbsent(it, node) }
            }
        }

        // Which strongly connected part of the module each node is in (a loop, if it has more than one node).
        private val component = IdentityHashMap<Node, Int>()
        private val componentSize = HashMap<Int, Int>()

        init {
            val wrappers = IdentityHashMap<Node, UnweightedGraph.Node<Node>>()
            module.getNodes().forEach { wrappers[it] = UnweightedGraph.Node(it) }
            val edges = module.getConnections()
                .map { wrappers[nodeOf(it.source)]!! to wrappers[it.sink.parentWireVector.parentGroup.parentNode]!! }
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

        private fun nodeOf(wire: OutputWire) = wire.parentWireVector.parentGroup.parentNode

        private fun source(wire: InputWire): OutputWire? = module.getConnectionForInputWireOrNull(wire)?.source

        private fun constant(source: OutputWire): Boolean? {
            val node = nodeOf(source) as? PredefinedFunctionNode ?: return null
            val literal = node.predefinedFunction as? LiteralFunction ?: return null
            return literal.value.testBit(source.index)
        }

        private fun formOf(wire: InputWire): Form? {
            val source = source(wire) ?: return null
            forms[source]?.let { return it }
            constant(source)?.let { return Form.constant(it) }
            val index = sourceIndex.getOrPut(source) { sources += source; sources.size - 1 }
            return Form(intArrayOf(index), false)
        }

        private fun group(node: Node, index: Int) = node.inputWireVectorGroups[index].wires()

        private fun value(wires: List<InputWire>): BigInteger? {
            var result = BigInteger.ZERO
            wires.forEachIndexed { i, wire ->
                val form = formOf(wire) ?: return null
                if (!form.isConstant) return null
                if (form.one) result = result.setBit(i)
            }
            return result
        }

        /** [node]'s output bits as forms, or null if any is not linear. */
        private fun linearForms(node: PredefinedFunctionNode): List<Form>? {
            val function = node.predefinedFunction
            fun pairs(): List<Pair<Form, Form>>? =
                group(node, 0).zip(group(node, 1)).map { (a, b) -> (formOf(a) ?: return null) to (formOf(b) ?: return null) }
            return when (function) {
                is BitwiseXorFunction -> pairs()?.map { (a, b) -> a + b }
                is BitwiseNotFunction, LogicalNotFunction -> group(node, 0).map { (formOf(it) ?: return null).flip() }
                is BitwiseAndFunction, LogicalAndFunction -> pairs()?.map { (a, b) ->
                    when {
                        a.isConstant -> if (a.one) b else Form.ZERO
                        b.isConstant -> if (b.one) a else Form.ZERO
                        a.sameAs(b) -> a
                        else -> return null
                    }
                }
                is BitwiseOrFunction, LogicalOrFunction -> pairs()?.map { (a, b) ->
                    when {
                        a.isConstant -> if (a.one) Form.ONE else b
                        b.isConstant -> if (b.one) Form.ONE else a
                        a.sameAs(b) -> a
                        else -> return null
                    }
                }
                is LeftShiftFunction, is RightShiftFunction -> {
                    val size = node.outputWires().size
                    val amount = value(group(node, 1)) ?: return null
                    val input = group(node, 0)
                    val shift = if (amount >= BigInteger.valueOf(size.toLong())) size else amount.toInt()
                    List(size) { i ->
                        val from = if (function is LeftShiftFunction) i - shift else i + shift
                        if (from in input.indices) formOf(input[from]) ?: return null else Form.ZERO
                    }
                }
                is MuxFunction -> {
                    val inputs = node.inputWireVectorGroups[1].wireVectors
                    val selected = value(group(node, 0))
                    if (selected != null) {
                        // Past the last input the emitted case statement holds its value: leave that alone.
                        val index = selected.toInt().takeIf { selected < BigInteger.valueOf(function.inputCount.toLong()) } ?: return null
                        node.outputWireVectors().zip(inputs).flatMap { (output, input) ->
                            val width = output.wires.size
                            input.wires.subList(index * width, (index + 1) * width).map { formOf(it) ?: return null }
                        }
                    } else {
                        if (function.selectorSize != 1 || function.inputCount != 2) return null
                        val s = formOf(group(node, 0).single()) ?: return null
                        node.outputWireVectors().zip(inputs).flatMap { (output, input) ->
                            val width = output.wires.size
                            List(width) { j ->
                                val a = formOf(input.wires[j]) ?: return null
                                val b = formOf(input.wires[width + j]) ?: return null
                                // s ? b : a is a ^ (s & (a ^ b)): linear when a ^ b is a constant.
                                val difference = a + b
                                when {
                                    !difference.isConstant -> return null
                                    difference.one -> a + s
                                    else -> a
                                }
                            }
                        }
                    }
                }
                else -> null
            }
        }

        /** The candidate nodes in an order where each comes after every candidate feeding it. */
        private fun candidateOrder(): List<PredefinedFunctionNode> {
            val candidates = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().filter { mayBeLinear(it.predefinedFunction) }
            val isCandidate = IdentityHashMap<Node, Boolean>().apply { candidates.forEach { put(it, true) } }
            // Node has identity equality, so distinct() is by identity.
            val waiting = IdentityHashMap<Node, Int>()
            candidates.forEach { node ->
                waiting[node] = node.inputWires().mapNotNull { source(it)?.let(::nodeOf) }.filter { isCandidate[it] == true }.distinct().size
            }
            val ready = ArrayDeque(candidates.filter { waiting[it] == 0 })
            val order = mutableListOf<PredefinedFunctionNode>()
            while (ready.isNotEmpty()) {
                val node = ready.removeFirst()
                order += node
                module.getConnectionsForNodeOutput(node).map { it.sink.parentWireVector.parentGroup.parentNode }.distinct()
                    .filter { isCandidate[it] == true }
                    .forEach { sink ->
                        val left = waiting[sink]!! - 1
                        waiting[sink] = left
                        if (left == 0) ready.addLast(sink as PredefinedFunctionNode)
                    }
            }
            return order
        }

        private class Region(val nodes: List<PredefinedFunctionNode>, val roots: List<OutputWire>)

        private fun regions(order: List<PredefinedFunctionNode>): List<Region> {
            val linearNodes = order.filter { linear[it] == true }
            val parent = IdentityHashMap<Node, Node>()
            fun find(node: Node): Node {
                var root = node
                while (parent[root] !== root) root = parent[root]!!
                var walk = node
                while (parent[walk] !== root) { val next = parent[walk]!!; parent[walk] = root; walk = next }
                return root
            }
            linearNodes.forEach { parent[it] = it }
            linearNodes.forEach { node ->
                node.inputWires().forEach { wire ->
                    val feeder = source(wire)?.let(::nodeOf) ?: return@forEach
                    if (linear[feeder] == true) parent[find(feeder)] = find(node)
                }
            }
            // Node has identity equality; a LinkedHashMap keeps the regions in a deterministic order.
            val members = LinkedHashMap<Node, MutableList<PredefinedFunctionNode>>()
            linearNodes.forEach { node -> members.getOrPut(find(node)) { mutableListOf() } += node }
            return members.values.map { nodes ->
                val roots = nodes.flatMap { node ->
                    node.outputWires().filter { wire ->
                        module.getConnectionsForOutputWire(wire).any { linear[it.sink.parentWireVector.parentGroup.parentNode] != true }
                    }
                }
                Region(nodes, roots)
            }.filter { it.roots.isNotEmpty() }
        }

        private fun probe(function: PredefinedFunction) = PredefinedFunctionNode(
            identifier = "probe",
            parentModule = module,
            inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
            outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
            predefinedFunction = function,
        )

        private val xorDelay = delay.forNode(probe(BitwiseXorFunction(1))).toLong()
        private val notDelay = delay.forNode(probe(BitwiseNotFunction(1))).toLong()

        private fun pin(wire: OutputWire): TimingAnalysis.Pin {
            val group = wire.parentWireVector.parentGroup
            val node = group.parentNode
            return TimingAnalysis.Pin(node, node.outputWireVectorGroups.indexOfFirst { it === group })
        }

        /** One Huffman step: [left] and [right] combined, or a source when both are null. */
        private class Operand(val rank: Long, val arrival: Long, val order: Int, val source: OutputWire?, val left: Operand?, val right: Operand?)

        /** The tree for [form] at [root], combining the two lowest-ranked operands until one is left. */
        private fun tree(form: Form, root: Node, analysis: TimingAnalysis): Operand? {
            if (form.terms.isEmpty()) return null
            val queue = PriorityQueue<Operand>(compareBy<Operand> { it.rank }.thenBy { it.order })
            var order = 0
            form.terms.forEach { index ->
                val source = sources[index]
                val arrival = analysis.arrival(pin(source)).toLong()
                queue += Operand(arrival + if (onLoopWith(nodeOf(source), root)) ON_LOOP else 0L, arrival, order++, source, null, null)
            }
            while (queue.size > 1) {
                val a = queue.poll(); val b = queue.poll()
                queue += Operand(maxOf(a.rank, b.rank) + xorDelay, maxOf(a.arrival, b.arrival) + xorDelay, order++, null, a, b)
            }
            return queue.poll()
        }

        /**
         * The region's latest root by the trees' own measure - arrival, a loop's own sources ranked after everything
         * else - through its current shape. A source on a loop with a region node is on that loop with every root
         * the node reaches on it, so each node's own loop stands in for its roots'.
         */
        private fun currentRank(region: Region, analysis: TimingAnalysis): Long {
            val rank = IdentityHashMap<Node, Long>()
            region.nodes.forEach { node ->
                val latest = node.inputWires().maxOfOrNull { wire ->
                    val source = source(wire)!!
                    val feeder = nodeOf(source)
                    rank[feeder] ?: (analysis.arrival(pin(source)).toLong() + if (onLoopWith(feeder, node)) ON_LOOP else 0L)
                } ?: 0L
                rank[node] = latest + delay.forNode(node)
            }
            return region.roots.maxOf { rank[nodeOf(it)]!! }
        }

        private fun newNode(function: PredefinedFunction, root: Node): PredefinedFunctionNode = PredefinedFunctionNode(
            identifier = "XOR_COLLAPSED$${created++}$${root.name()}",
            parentModule = module,
            inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
            outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
            predefinedFunction = function,
        ).also {
            it.origin = root.origin ?: root
            module.addBodyNode(it)
        }

        private fun literalBit(value: Boolean): OutputWire {
            val function = LiteralFunction(1, if (value) BigInteger.ONE else BigInteger.ZERO)
            return literals.getOrPut(function) {
                PredefinedFunctionNode(
                    identifier = "XOR_COLLAPSED$${created++}$$1$$${function.value}",
                    parentModule = module,
                    inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                    outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                    predefinedFunction = function,
                ).also { module.addBodyNode(it) }
            }.outputWires().single()
        }

        private fun build(operand: Operand, root: Node): OutputWire {
            operand.source?.let { return it }
            val left = build(operand.left!!, root); val right = build(operand.right!!, root)
            val node = newNode(BitwiseXorFunction(1), root)
            module.connect(node.inputWireVectorGroups[0].wires().single(), left)
            module.connect(node.inputWireVectorGroups[1].wires().single(), right)
            return node.outputWires().single()
        }

        private fun bitOperations(node: PredefinedFunctionNode) = when (node.predefinedFunction) {
            is LeftShiftFunction, is RightShiftFunction -> 0
            else -> node.outputWires().size
        }

        private fun isPure(node: Node) = node is PredefinedFunctionNode &&
            !node.predefinedFunction.isRegister &&
            node.predefinedFunction.combinationalPaths == null &&
            node.outputWires().isNotEmpty()

        private fun remove(nodes: List<Node>) {
            val feeders = mutableListOf<Node>()
            nodes.forEach { node ->
                node.inputWires().forEach { wire ->
                    val feeder = source(wire)?.let(::nodeOf)
                    if (feeder != null) { feeders += feeder; module.disconnect(wire) }
                }
            }
            nodes.forEach { forget(it); module.removeNode(it) }
            // Whatever pure logic fed only the region goes too.
            val pending = ArrayDeque(feeders)
            val removed = IdentityHashMap<Node, Boolean>().apply { nodes.forEach { put(it, true) } }
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (removed[node] == true || !isPure(node) || module.getConnectionsForNodeOutput(node).isNotEmpty()) continue
                node.inputWires().forEach { wire ->
                    val feeder = source(wire)?.let(::nodeOf)
                    if (feeder != null) { pending.addLast(feeder); module.disconnect(wire) }
                }
                forget(node)
                module.removeNode(node)
                removed[node] = true
            }
        }

        private fun forget(node: Node) {
            ((node as? PredefinedFunctionNode)?.predefinedFunction as? LiteralFunction)?.let { if (literals[it] === node) literals.remove(it) }
        }

        fun run(): MutableModule {
            val order = candidateOrder()
            order.forEach { node ->
                val nodeForms = linearForms(node) ?: return@forEach
                linear[node] = true
                node.outputWires().zip(nodeForms).forEach { (wire, form) -> forms[wire] = form }
            }

            var analysis = TimingAnalysis(module, delay)
            val regions = regions(order).sortedBy { region -> region.roots.maxOf { analysis.arrival(pin(it)) } }
            for (region in regions) {
                val before = region.roots.maxOf { analysis.arrival(pin(it)) }.toLong()
                val rankBefore = currentRank(region, analysis)
                val trees = region.roots.map { root -> forms[root]!!.let { form -> form to tree(form, nodeOf(root), analysis) } }
                fun finish(form: Form, tree: Operand?, value: Long) = value + if (form.one && tree != null) notDelay else 0L
                val after = trees.maxOf { (form, tree) -> finish(form, tree, tree?.arrival ?: 0L) }
                val rankAfter = trees.maxOf { (form, tree) -> finish(form, tree, tree?.rank ?: 0L) }
                val operations = trees.sumOf { (form, _) -> maxOf(form.terms.size - 1, 0) + if (form.one && form.terms.isNotEmpty()) 1 else 0 }
                val budget = region.nodes.sumOf { bitOperations(it) }
                // Earlier by arrival, or around a loop, and later by neither; never bigger.
                val better = after <= before && rankAfter <= rankBefore && (after < before || rankAfter < rankBefore)
                val summary = "a region of ${region.nodes.size} nodes (arrival $before -> $after, $budget -> $operations bit operations)"
                if (!better || operations > budget) {
                    Logger.debug { "XorCollapser: kept $summary" }
                    continue
                }
                Logger.info { "XorCollapser: collapsed $summary" }

                region.roots.zip(trees).forEach { (root, formAndTree) ->
                    val (form, tree) = formAndTree
                    val rootNode = nodeOf(root)
                    val value = when {
                        tree == null -> literalBit(form.one)
                        form.one -> newNode(BitwiseNotFunction(1), rootNode).also { not ->
                            module.connect(not.inputWireVectorGroups[0].wires().single(), build(tree, rootNode))
                        }.outputWires().single()
                        else -> build(tree, rootNode)
                    }
                    module.getConnectionsForOutputWire(root)
                        .filter { linear[it.sink.parentWireVector.parentGroup.parentNode] != true }
                        .map { it.sink }
                        .forEach { sink -> module.disconnect(sink); module.connect(sink, value) }
                }
                remove(region.nodes)
                analysis = TimingAnalysis(module, delay)
            }
            return module
        }
    }
}
