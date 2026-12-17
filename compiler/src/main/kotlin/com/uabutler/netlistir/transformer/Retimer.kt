package com.uabutler.netlistir.transformer

import com.uabutler.InvalidCompilerOptionsException
import com.uabutler.RetimingInfeasibleException
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.netlist.VirtualIONode
import com.uabutler.netlistir.transformer.util.retiming.HierarchicalRetimer
import com.uabutler.netlistir.transformer.util.retiming.PerPortHierarchicalRetimer
import com.uabutler.util.PropagationDelay
import com.uabutler.netlistir.util.graph.NetlistLeisersonCircuitConverter
import com.uabutler.netlistir.util.graph.NetlistLeisersonCircuitConverter.NonRegisterConnection
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.util.Logger
import com.uabutler.util.graph.LeisersonCircuitGraph
import com.uabutler.util.graph.WeightedGraph
import com.uabutler.netlistir.transformer.util.retiming.solver.DagSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.FastSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.MinimalRegisterSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.MonolithicSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.SccSolver
import com.uabutler.netlistir.transformer.util.retiming.MonolithicRetimingProblem
import com.uabutler.netlistir.transformer.util.retiming.findMinimumClockPeriod
import com.uabutler.verilogir.builder.creator.util.Identifier

class Retimer(
    val mode: Mode,
    val delay: PropagationDelay,
    val targetClockPeriod: Int?,
    val retimingSolverId: RetimingSolverId,
    val minClockPeriodSolverId: RetimingSolverId,
    val maintainTiming: Boolean,
): Transformer {

    /**
     * The combinational delay a register-to-register path may have at [targetClockPeriod], after the delay model's
     * register overhead and margin: what the solvers retime to.
     */
    val logicBudget: Int? = targetClockPeriod?.let { period ->
        delay.logicBudget(period).also {
            if (it <= 0) throw RetimingInfeasibleException(
                "Clock period ${PropagationDelay.nanoseconds(period)} ns leaves no time for logic after the delay " +
                    "model's register overhead (${PropagationDelay.nanoseconds(delay.registerOverhead)} ns)"
            )
        }
    }

    /** [targetClockPeriod] for messages: "5 ns". */
    val targetClockPeriodText: String? get() = targetClockPeriod?.let { "${PropagationDelay.nanoseconds(it)} ns" }

    enum class Mode(val mode: String) {
        MONOLITH("monolith"),
        HIERARCHICAL("hierarchical"),
    }

    companion object {
        fun retimeModuleFilter(module: MutableModule): Boolean {
            return module.getNodes().any {
                it is PredefinedFunctionNode && it.predefinedFunction is RegisterFunction
            }
        }

        private fun <G, N, E> buildMonolithicSolver(
            id: RetimingSolverId,
            problem: MonolithicRetimingProblem<G, N, E>,
            edgeSourceBits: (WeightedGraph.Edge<N, E>) -> Collection<Any>,
        ): MonolithicSolver<G, N, E> = when (id) {
            RetimingSolverId.FAST -> FastSolver(problem)
            RetimingSolverId.MINIMAL_REGISTER -> MinimalRegisterSolver(problem, edgeSourceBits = edgeSourceBits)
            RetimingSolverId.SCC -> SccSolver(problem)
            RetimingSolverId.DAG -> DagSolver(problem)
            RetimingSolverId.HIERARCHICAL_MINIMAL_REGISTER,
            RetimingSolverId.PER_PORT_HIERARCHICAL_MINIMAL_REGISTER ->
                error("$id is a hierarchical solver, not a monolithic one")
        }
    }

    private fun recordModuleStats(
        name: String,
        module: MutableModule,
    ) {
        Logger.trace {
            val registerWires = module.getBodyNodes().sumOf { it.inputWires().size }
            "$name body wire count: $registerWires"
        }

        Logger.trace {
            val registerWires =  module.getBodyNodes()
                .filterIsInstance<PredefinedFunctionNode>()
                .filter { it.predefinedFunction is RegisterFunction }
                .sumOf { it.inputWires().size }
            "$name register wire count: $registerWires"
        }
    }

    private fun recordGraphStats(
        name: String,
        graph: LeisersonCircuitGraph<MutableModule, Node, Collection<NonRegisterConnection>>,
    ) {
        Logger.trace { "$name leiserson graph register count: ${graph.edges.sumOf { it.weight }}" }
        Logger.trace { "$name leiserson graph clock period: ${graph.computeClockPeriod()}" }
        Logger.run("$name leiserson graph edge weights") {
            graph.edges.groupBy { it.weight }.forEach { (weight, edges) ->
                Logger.trace { "${edges.size} edges with weight $weight" }
            }
        }

        Logger.ifTrace {
            Logger.start("$name graph path analysis", Logger.Level.TRACE)
            val inputNodes = graph.nodes.filter { it.value is InputNode }.toList()
            val outputNodes = graph.nodes.filter { it.value is OutputNode }.toSet()

            Logger.start("Shortest combinational delays", Logger.Level.TRACE)
            inputNodes.forEach { inputNode ->
                val fastestConnectionsToOutputs = graph.findFastestConnectionsFromNode(inputNode)
                    .filter { it.sink in outputNodes }

                fastestConnectionsToOutputs.forEach { connection ->
                    Logger.trace { "${connection.source.value.name()} -> ${connection.sink.value.name()}: ${connection.registerCount}" }
                }
            }
            Logger.finish()

            Logger.start("All combinational delays", Logger.Level.TRACE)
            inputNodes.forEach { inputNode ->
                val fastestConnectionsToOutputs = graph.registerDelaysFrom(inputNode)
                    .filter { it.key in outputNodes }

                fastestConnectionsToOutputs.forEach { connection ->
                    Logger.trace { "${inputNode.value.name()} -> ${connection.key.value.name()}: ${connection.value}" }
                }
            }
            Logger.finish()

            Logger.start("Register size count", Logger.Level.TRACE)
            val registerSizeCount = mutableMapOf<Int, Int>()

            graph.edges.forEach { edge ->
                val registerSize = edge.value.count()

                val registerCount = registerSizeCount.getOrDefault(registerSize, 0) + edge.weight
                registerSizeCount[registerSize] = registerCount
            }

            registerSizeCount.forEach { (size, count) ->
                Logger.trace { "$size: $count" }
            }
            Logger.finish()

            Logger.finish()
        }
    }

    private fun recordCircuitStats(
        name: String,
        modules: List<Module>
    ) {
        Logger.ifInfo {
            Flattener(Flattener.Mode.ALL).transform(modules).forEach { module ->
                val circuitName = module.invocation.gaplFunctionName
                val circuit = NetlistLeisersonCircuitConverter.fromModule(module.toMutableModule(), delay, maintainTiming)
                val clockPeriod = circuit.computeClockPeriod()
                val registerCount = circuit.edges.sumOf { it.weight }

                Logger.start("$name $circuitName circuit analysis", Logger.Level.INFO)
                Logger.info { "Clock Period:   $clockPeriod" }
                Logger.info { "Register Count: $registerCount" }
                Logger.finish()
            }
        }
    }

    /** Retimes one module on its own (monolithic mode): its inputs share one lag and its outputs another. */
    /**
     * A solver may leave registers on a virtual IO edge - between the super input and an input (or a constant), or
     * between an output and the super output - when a module's outputs sit at different depths: the shallow output's
     * registers belong after it. [NetlistLeisersonCircuitConverter.toModule] can only build registers between real
     * nodes, so each such node's lag is shifted to move them onto its real edges instead: an input's (or constant's)
     * outgoing edges, an output's incoming ones. That moves registers across a node with no inputs, or an IO node of
     * no delay, so no path gets longer and the clock period still holds; and every input then shares the super
     * input's lag and every output the super output's, which is what gives a module one latency on every path.
     * Where no virtual edge carries a register this changes nothing.
     */
    private fun registersOffVirtualEdges(
        graph: LeisersonCircuitGraph<MutableModule, Node, Collection<NonRegisterConnection>>,
    ): LeisersonCircuitGraph<MutableModule, Node, Collection<NonRegisterConnection>> {
        fun WeightedGraph.Node<Node>.virtual() = value is VirtualIONode
        val onBoundary = graph.edges.filter { it.weight != 0 && (it.source.virtual() != it.sink.virtual()) }
        if (onBoundary.isEmpty()) return graph
        val pushedForward = onBoundary.filter { it.source.virtual() }.associate { it.sink to it.weight }
        val pushedBack = onBoundary.filter { it.sink.virtual() }.associate { it.source to it.weight }
        val edges = graph.edges.map { edge ->
            when {
                edge.source.virtual() != edge.sink.virtual() -> edge.copy(weight = 0)
                edge.source.virtual() -> edge
                else -> edge.copy(weight = edge.weight + (pushedForward[edge.source] ?: 0) + (pushedBack[edge.sink] ?: 0))
            }
        }
        return LeisersonCircuitGraph(graph.value, graph.nodes, edges)
    }

    /** The longest combinational path through [module] as it stands, by this retimer's delay model. */
    fun combinationalDelay(module: MutableModule): Int =
        NetlistLeisersonCircuitConverter.fromModule(module, delay, maintainTiming).computeClockPeriod()

    fun retimeModule(module: MutableModule): MutableModule {
        Logger.start("Retiming module ${Identifier.module(module.invocation)}")
        recordModuleStats("Unretimed", module)
        val graph = NetlistLeisersonCircuitConverter.fromModule(module, delay, maintainTiming)
        recordGraphStats("Unretimed", graph)

        val problem = MonolithicRetimingProblem(graph)
        val edgeSourceBits = MinimalRegisterSolver.Companion::netlistEdgeSourceBits
        val searchSolver = buildMonolithicSolver(minClockPeriodSolverId, problem, edgeSourceBits)
        val finalSolver = buildMonolithicSolver(retimingSolverId, problem, edgeSourceBits)
        val clockPeriod = logicBudget ?: findMinimumClockPeriod(searchSolver, problem)

        Logger.trace { "Retiming will use clock period of $clockPeriod" }
        Logger.trace { "Retiming will use ${finalSolver::class.simpleName} solver" }

        val retimed = finalSolver.solveOrNull(clockPeriod)?.graph ?: throw RetimingInfeasibleException(
            "No feasible retiming found for clock period $targetClockPeriodText using solver ${retimingSolverId.id}"
        )
        recordGraphStats("Retimed", retimed)
        return NetlistLeisersonCircuitConverter.toModule(registersOffVirtualEdges(retimed)).also {
            recordModuleStats("Retimed", it)
            Logger.finish()
        }
    }

    private fun transformPiecewise(original: List<MutableModule>): List<MutableModule> {
        Logger.start("Retimer Transformer")
        val retimedModules = original.map { retimeModule(it) }
        Logger.finish()
        return retimedModules
    }

    private fun transformAll(original: List<MutableModule>): List<MutableModule> {
        if (maintainTiming) throw Exception("Maintain timing is not supported yet")
        return try {
            when (retimingSolverId) {
                RetimingSolverId.PER_PORT_HIERARCHICAL_MINIMAL_REGISTER ->
                    PerPortHierarchicalRetimer(original).retimeAll(delay, logicBudget)
                else -> HierarchicalRetimer(original).retimeAll(delay, logicBudget)
            }
        } catch (e: RetimingInfeasibleException) {
            if (targetClockPeriod == null) throw e
            throw RetimingInfeasibleException("${e.message} (clock period $targetClockPeriodText, less the delay model's " +
                "register overhead, divided by its margin)")
        }
    }

    override fun transform(original: List<Module>): List<Module> {
        val original = original.map { it.toMutableModule() }

        // Validate options
        if (mode == Mode.HIERARCHICAL && maintainTiming) {
            throw InvalidCompilerOptionsException("--retiming-maintains-timing is not supported for hierarchical retime (--flatten none/recursive)")
        }

        return when (mode) {
            Mode.MONOLITH -> {
                Logger.info { "Retiming in monolithic mode with target $targetClockPeriod, using solver ${retimingSolverId.id}, and ${if (maintainTiming) "maintaining" else "not maintaining"} timing" }
                recordCircuitStats("Unretimed", original)
                transformPiecewise(original).also {
                    recordCircuitStats("Retimed", it)
                }
            }
            Mode.HIERARCHICAL -> {
                Logger.info { "Retiming in hierarchical mode with target $targetClockPeriod" }
                recordCircuitStats("Unretimed", original)
                transformAll(original).also {
                    recordCircuitStats("Retimed", it)
                }
            }
        }
    }

}