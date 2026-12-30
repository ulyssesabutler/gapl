package com.uabutler.netlistir.analysis

import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputNode
import com.uabutler.netlistir.netlist.OutputWireVectorGroup
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.PropagationDelay
import com.uabutler.util.graph.UnweightedGraph
import java.util.IdentityHashMap

/**
 * Static timing over one module's netlist, at node-output-group granularity, from a [PropagationDelay]
 * (timing-optimizations.md, pass 1).
 *
 * A path starts at a register's output, an input port, a literal, a submodule call's output (calls are
 * opaque: analyse a flattened design to see through them) or a stateful output of a handshake primitive,
 * and ends at a register's input, an output port, a call's input or a handshake primitive's input.
 * Handshake primitives honour [com.uabutler.netlistir.util.PredefinedFunction.combinationalPaths]; on a
 * lowered netlist there are none left, only gates and registers.
 *
 * Besides arrival times it finds every loop's **iteration bound** - the largest, over the loop's cycles,
 * of combinational delay divided by the registers on the cycle - which no retiming can go below.
 */
class TimingAnalysis(private val module: Module, private val delay: PropagationDelay) {

    /** One output group of one node - the unit arrival times are tracked at. Identity-keyed via [Node]. */
    data class Pin(val node: Node, val group: Int)

    data class PathStep(val pin: Pin, val delay: Int, val arrival: Int)

    data class Loop(
        /** The cycle's combinational delay divided by its registers. */
        val bound: Double,
        val delay: Int,
        val registers: List<Node>,
        /** Every combinational step around the critical cycle, register to register. */
        val path: List<PathStep>,
    )

    private val groupIndex = IdentityHashMap<OutputWireVectorGroup, Int>()
    private val arrival = IdentityHashMap<Node, IntArray>()
    private val predecessor = IdentityHashMap<Node, Array<Pin?>>()

    fun nodeDelay(node: Node): Int = when (node) {
        is PredefinedFunctionNode -> when {
            node.predefinedFunction.isRegister || node.predefinedFunction is LiteralFunction -> 0
            else -> delay.forNode(node)
        }
        else -> 0
    }

    /** Whether a path ends at this node's inputs rather than passing through it. */
    fun isEndpoint(node: Node): Boolean = when (node) {
        is OutputNode, is ModuleInvocationNode -> true
        is PredefinedFunctionNode -> node.predefinedFunction.isRegister || node.predefinedFunction.combinationalPaths != null
        else -> false
    }

    /** The input groups of [node] that reach its output group [group] combinationally. */
    fun inputsReaching(node: Node, group: Int): List<Int> = when (node) {
        is InputNode, is OutputNode, is ModuleInvocationNode -> emptyList()
        is PassThroughNode -> node.inputWireVectorGroups.indices.toList()
        is PredefinedFunctionNode -> {
            val function = node.predefinedFunction
            val paths = function.combinationalPaths
            when {
                function.isRegister -> emptyList()
                paths == null -> node.inputWireVectorGroups.indices.toList()
                else -> paths.filterValues { group in it }.keys.sorted()
            }
        }
        else -> emptyList()
    }

    fun sourcePin(wire: InputWire): Pin? {
        val source = module.getConnectionForInputWireOrNull(wire)?.source ?: return null
        val group = source.parentWireVector.parentGroup as OutputWireVectorGroup
        val node = group.parentNode
        val index = groupIndex.getOrPut(group) { node.outputWireVectorGroups.indexOfFirst { it === group } }
        return Pin(node, index)
    }

    /** The distinct pins driving one input group. */
    fun sourcesOf(node: Node, inputGroup: Int): List<Pin> =
        node.inputWireVectorGroups[inputGroup].wires().mapNotNull { sourcePin(it) }.distinct()

    /** When [pin]'s value settles, after the clock edge. */
    fun arrival(pin: Pin): Int {
        arrival[pin.node]?.get(pin.group)?.let { if (it >= 0) return it }

        // Iterative depth-first evaluation, one child at a time: a flattened netlist can be thousands of
        // nodes deep. -1 is unvisited, -2 in progress (on the stack); meeting an in-progress pin is a loop.
        class Frame(val pin: Pin, val reaching: Boolean, val sources: List<Pin>) { var next = 0 }
        fun open(pin: Pin): Frame {
            val values = arrival.getOrPut(pin.node) { IntArray(pin.node.outputWireVectorGroups.size) { -1 } }
            values[pin.group] = -2
            val reaching = inputsReaching(pin.node, pin.group)
            return Frame(pin, reaching.isNotEmpty(), reaching.flatMap { sourcesOf(pin.node, it) }.distinct())
        }
        fun state(pin: Pin) = arrival[pin.node]?.get(pin.group) ?: -1

        val stack = ArrayDeque<Frame>()
        stack.addLast(open(pin))
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.next < frame.sources.size) {
                val source = frame.sources[frame.next++]
                when (state(source)) {
                    -1 -> stack.addLast(open(source))
                    -2 -> throw IllegalStateException("combinational loop through ${source.node.name()} in ${module.identifier()}")
                }
                continue
            }
            // Nothing reaches a register's, an input's, a literal's or a stateful handshake output: it starts a path.
            val latest = frame.sources.maxByOrNull { state(it) }
            arrival[frame.pin.node]!![frame.pin.group] =
                if (!frame.reaching) 0 else nodeDelay(frame.pin.node) + (latest?.let { state(it) } ?: 0)
            if (latest != null) {
                predecessor.getOrPut(frame.pin.node) { arrayOfNulls(frame.pin.node.outputWireVectorGroups.size) }[frame.pin.group] = latest
            }
            stack.removeLast()
        }
        return state(pin)
    }

    /** When input group [inputGroup] of [node] has settled. */
    fun inputArrival(node: Node, inputGroup: Int): Int =
        sourcesOf(node, inputGroup).maxOfOrNull { arrival(it) } ?: 0

    /** The steps of the latest path into [pin], from its start. */
    fun pathTo(pin: Pin): List<PathStep> {
        arrival(pin)
        val steps = mutableListOf<PathStep>()
        var current: Pin? = pin
        while (current != null) {
            steps += PathStep(current, nodeDelay(current.node), arrival(current))
            current = predecessor[current.node]?.get(current.group)
        }
        return steps.reversed()
    }

    data class CriticalPath(val arrival: Int, val endpoint: Node, val endpointGroup: Int, val steps: List<PathStep>)

    /** The latest-arriving endpoint input, and the path into it. */
    fun criticalPath(): CriticalPath? = module.getNodes()
        .filter { isEndpoint(it) }
        .flatMap { node -> node.inputWireVectorGroups.indices.map { node to it } }
        .mapNotNull { (node, group) ->
            val latest = sourcesOf(node, group).maxByOrNull { arrival(it) } ?: return@mapNotNull null
            CriticalPath(arrival(latest), node, group, pathTo(latest))
        }
        .maxByOrNull { it.arrival }

    /**
     * Every strongly connected part of the module holding registers, with its critical cycle. Calls and
     * handshake primitives are treated as reaching every output from every input here - a loop through one
     * is still a loop, even where this cannot time it.
     */
    fun loops(): List<Loop> {
        val wrappers = IdentityHashMap<Node, UnweightedGraph.Node<Node>>()
        module.getNodes().forEach { wrappers[it] = UnweightedGraph.Node(it) }
        val edges = module.getConnections().map { wrappers[it.source.parentWireVector.parentGroup.parentNode]!! to wrappers[it.sink.parentWireVector.parentGroup.parentNode]!! }
            .distinct()
            .map { (source, sink) -> UnweightedGraph.Edge(source, sink, Unit) }
        val components = UnweightedGraph(wrappers.values, edges).stronglyConnectedComponentsTarjan()

        return components
            .map { component -> component.map { it.value } }
            .filter { it.size > 1 }
            .mapNotNull { loopIn(it) }
            .sortedByDescending { it.bound }
    }

    private fun isRegisterNode(node: Node) = node is PredefinedFunctionNode && node.predefinedFunction.isRegister

    private fun loopIn(component: List<Node>): Loop? {
        val members = java.util.Collections.newSetFromMap(IdentityHashMap<Node, Boolean>()).apply { addAll(component) }
        val registers = component.filter { isRegisterNode(it) }
        if (registers.isEmpty() || registers.size > MAX_LOOP_REGISTERS) return null
        val index = IdentityHashMap<Node, Int>().apply { registers.forEachIndexed { i, r -> put(r, i) } }

        // The latest source of register sink's inputs that a path from the register reach was computed for gets to.
        fun latestInto(sink: Node, reach: IdentityHashMap<Node, Pair<Int, Node?>>) = sink.inputWireVectorGroups.indices
            .flatMap { sourcesOf(sink, it) }
            .filter { it.node in members && reach.containsKey(it.node) }
            .maxByOrNull { reach[it.node]!!.first }

        // weight[a][b]: the longest combinational path from register a's output to register b's input,
        // through the component only (any path between two of its nodes stays inside it). -1: none. The paths
        // themselves are found again below for the reported cycle's edges only: kept for every pair, a component
        // with thousands of registers (a pipeline sharing a handshake loop) ran out of memory.
        val weight = Array(registers.size) { IntArray(registers.size) { -1 } }
        registers.forEachIndexed { a, register ->
            val reach = longestFrom(register, members)
            registers.forEachIndexed { b, sink ->
                latestInto(sink, reach)?.let { weight[a][b] = reach[it.node]!!.first }
            }
        }

        val cycle = maximumMeanCycle(weight) ?: return null
        val total = cycle.zipWithNext().sumOf { (a, b) -> weight[a][b] }
        val registersOnCycle = cycle.dropLast(1).map { registers[it] }
        val path = cycle.zipWithNext().flatMap { (a, b) ->
            val reach = longestFrom(registers[a], members)
            listOf(PathStep(Pin(registers[a], 0), 0, 0)) + stepsTo(latestInto(registers[b], reach)!!.node, reach)
        }
        return Loop(total.toDouble() / registersOnCycle.size, total, registersOnCycle, path)
    }

    /** Longest combinational delay from [register]'s output to every node it reaches inside [members]. */
    private fun longestFrom(register: Node, members: Set<Node>): IdentityHashMap<Node, Pair<Int, Node?>> {
        // Topological order of the combinational part reached from the register, then a relaxation pass.
        val reached = IdentityHashMap<Node, Pair<Int, Node?>>()
        val order = mutableListOf<Node>()
        val visited = IdentityHashMap<Node, Boolean>()
        val stack = ArrayDeque<Pair<Node, Iterator<Node>>>()
        fun successors(node: Node) = module.getConnectionsForNodeOutput(node)
            .map { it.sink.parentWireVector.parentGroup.parentNode }
            .filter { it in members && !isRegisterNode(it) }
            .distinct()
        visited[register] = true
        stack.addLast(register to successors(register).iterator())
        while (stack.isNotEmpty()) {
            val (node, children) = stack.last()
            if (children.hasNext()) {
                val child = children.next()
                if (visited.put(child, true) == null) stack.addLast(child to successors(child).iterator())
            } else {
                order += node
                stack.removeLast()
            }
        }
        order.reverse()
        reached[register] = 0 to null
        for (node in order) {
            val (base, _) = reached[node] ?: continue
            for (child in successors(node)) {
                val candidate = base + nodeDelay(child)
                if ((reached[child]?.first ?: -1) < candidate) reached[child] = candidate to node
            }
        }
        return reached
    }

    private fun stepsTo(node: Node, reach: IdentityHashMap<Node, Pair<Int, Node?>>): List<PathStep> {
        val steps = mutableListOf<PathStep>()
        var current: Node? = node
        // A loop between whole nodes that no single bit follows (one bit of a wide node feeding another of its bits)
        // is not combinational, but longestFrom works on whole nodes, so its predecessors can then go round: stop
        // at a node seen before rather than follow them forever.
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())
        while (current != null && !isRegisterNode(current) && seen.add(current)) {
            steps += PathStep(Pin(current, 0), nodeDelay(current), reach[current]!!.first)
            current = reach[current]!!.second
        }
        return steps.reversed()
    }

    companion object {
        const val MAX_LOOP_REGISTERS = 2000

        /**
         * Karp's maximum mean cycle over a complete digraph given as a weight matrix (-1 for no edge), each
         * edge counting one register. Returns the critical cycle as register indices, first repeated last.
         */
        fun maximumMeanCycle(weight: Array<IntArray>): List<Int>? {
            val n = weight.size
            val unreached = Long.MIN_VALUE / 4
            // best[k][v]: the heaviest walk of exactly k edges ending at v, from any start.
            val best = Array(n + 1) { LongArray(n) { unreached } }
            val from = Array(n + 1) { IntArray(n) { -1 } }
            for (v in 0 until n) best[0][v] = 0
            for (k in 1..n) for (u in 0 until n) {
                if (best[k - 1][u] == unreached) continue
                for (v in 0 until n) {
                    val w = weight[u][v]
                    if (w < 0) continue
                    val candidate = best[k - 1][u] + w
                    if (candidate > best[k][v]) { best[k][v] = candidate; from[k][v] = u }
                }
            }

            var bestValue = Double.NEGATIVE_INFINITY
            var bestVertex = -1
            for (v in 0 until n) {
                if (best[n][v] == unreached) continue
                var worst = Double.POSITIVE_INFINITY
                for (k in 0 until n) {
                    if (best[k][v] == unreached) continue
                    worst = minOf(worst, (best[n][v] - best[k][v]).toDouble() / (n - k))
                }
                if (worst > bestValue) { bestValue = worst; bestVertex = v }
            }
            if (bestVertex < 0) return null

            // The n-edge walk into bestVertex contains a critical cycle: split it into cycles, keep the heaviest.
            val walk = ArrayList<Int>()
            var v = bestVertex
            for (k in n downTo 1) { walk += v; v = from[k][v] }
            walk += v
            walk.reverse()

            var cycle: List<Int>? = null
            var cycleMean = Double.NEGATIVE_INFINITY
            val seenAt = HashMap<Int, Int>()
            val stack = ArrayList<Int>()
            for (vertex in walk) {
                val earlier = seenAt[vertex]
                if (earlier != null) {
                    val found = stack.subList(earlier, stack.size).toList() + vertex
                    val mean = found.zipWithNext().sumOf { (a, b) -> weight[a][b].toLong() }.toDouble() / (found.size - 1)
                    if (mean > cycleMean) { cycleMean = mean; cycle = found }
                    stack.subList(earlier + 1, stack.size).forEach { seenAt.remove(it) }
                    while (stack.size > earlier + 1) stack.removeAt(stack.size - 1)
                } else {
                    seenAt[vertex] = stack.size
                    stack += vertex
                }
            }
            return cycle
        }
    }
}
