package com.uabutler.netlistir.transformer.util.retiming

import com.uabutler.RetimingInfeasibleException
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.VirtualBodyNode
import com.uabutler.netlistir.util.graph.HierarchicalNetlistLeisersonCircuitConverter
import com.uabutler.netlistir.util.graph.NetlistLeisersonCircuitConverter.NonRegisterConnection
import com.uabutler.netlistir.transformer.util.retiming.solver.HierarchicalMinimalRegisterSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.MinimalRegisterSolver
import com.uabutler.netlistir.transformer.util.retiming.solver.TimingProperties
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import com.uabutler.util.graph.LeisersonCircuitGraph

class HierarchicalRetimer(
    val modules: Collection<MutableModule>,
) {

    data class GraphStats(
        val inputDelay: Int?,
        val outputDelay: Int?,
        val combinationalDelay: Int?,
        val registerDelay: Int,
        val clockPeriod: Int,
        // Registers this module owns directly. Deliberately not a whole-subtree total: a module
        // invoked from several call sites is emitted once, so summing its children into it would
        // double-count. Per-module numbers add up to the design total only once each module's own
        // instantiation count is taken into account.
        val registerCount: Int,
    )

    // Populated from HierarchicalMinimalRegisterSolver.timingPropertiesFromLastSolve, purely for
    // the logging below - reaching back into solve-derived stats from outside the solver still
    // feels architecturally awkward. See brainstorming/todo.md > ## Retiming.
    private val unretimedGraphStats: MutableMap<Module.Invocation, GraphStats> = mutableMapOf()
    private val retimedGraphStats: MutableMap<Module.Invocation, GraphStats> = mutableMapOf()

    private fun printGraph(graph: LeisersonCircuitGraph<MutableModule, Node, Collection<NonRegisterConnection>>) = buildString {
        println("PRINTING GRAPH:")
        println("  Nodes:")
        graph.nodes.forEach { node ->
            println("    ${node.weight}: ${node.value.name()} [${node.value.nodeType()}]")
        }
        println("  Edges:")
        graph.edges.forEach { edge ->
            println("    ${edge.weight}: ${edge.source.value.name()} -> ${edge.sink.value.name()}")
        }
    }

    private fun printAllGraphStats(retimeOrder: List<Module.Invocation>) {
        retimeOrder.forEach { invocation ->
            Logger.start("${invocation.gaplFunctionName} retiming analysis", Logger.Level.INFO)

            val unretimedStats = unretimedGraphStats[invocation]
            val retimedStats = retimedGraphStats[invocation]

            if (retimedStats == null) {
                Logger.error { "No stats for ${invocation.gaplFunctionName}" }
            } else {
                if (unretimedStats != null) {
                    Logger.start("Unretimed", Logger.Level.INFO)
                    Logger.info { "Clock Period:   ${unretimedStats.clockPeriod}" }
                    Logger.info { "Register Count: ${unretimedStats.registerCount}" }
                    Logger.info { "Register Delay: ${unretimedStats.registerDelay}" }
                    Logger.finish()
                }

                Logger.start("Retimed", Logger.Level.INFO)
                Logger.info { "Clock Period:   ${retimedStats.clockPeriod}" }
                Logger.info { "Register Count: ${retimedStats.registerCount}" }
                Logger.info { "Register Delay: ${retimedStats.registerDelay}" }
                Logger.finish()

                if (unretimedStats == null) {
                    Logger.info { "No unretimed stats available for comparison" }
                } else {
                    Logger.info { "Clock Period Decrease:   ${unretimedStats.clockPeriod - retimedStats.clockPeriod}" }
                    Logger.info { "Register Count Increase: ${retimedStats.registerCount - unretimedStats.registerCount}" }
                    Logger.info { "Register Delay Increase: ${retimedStats.registerDelay - unretimedStats.registerDelay}" }
                }
            }

            Logger.finish()
        }
    }

    fun retimeAll(propagationDelay: PropagationDelay, targetClockPeriod: Int?): List<MutableModule> {
        val hierarchicalGraphs = HierarchicalNetlistLeisersonCircuitConverter.fromModules(modules, propagationDelay)

        var expansionCounter = 0
        val solver = HierarchicalMinimalRegisterSolver(
            graphs = hierarchicalGraphs,
            expansionNodeFactory = {
                VirtualBodyNode(
                    identifier = "expansion-${expansionCounter++}",
                    parentModule = modules.first(),
                ) as Node
            },
            expansionEdgeValueFactory = { emptyList<NonRegisterConnection>() },
            edgeSourceBits = MinimalRegisterSolver.Companion::netlistEdgeSourceBits,
        )

        val clockPeriod = targetClockPeriod ?: findMinimumClockPeriod(solver, solver.problem)
        val retimedProblem = solver.solveOrNull(clockPeriod)
            ?: throw RetimingInfeasibleException("No feasible hierarchical retiming found with ${PropagationDelay.nanoseconds(clockPeriod)} ns of logic per stage")

        hierarchicalGraphs.forEach { original ->
            val invocation = original.value.invocation
            val (unretimed, retimed) = solver.timingPropertiesFromLastSolve(original) ?: return@forEach
            unretimed?.let { unretimedGraphStats[invocation] = it.toGraphStats() }
            retimedGraphStats[invocation] = retimed.toGraphStats()
        }

        val retimeOrder = hierarchicalGraphs.map { it.value.invocation }

        return HierarchicalNetlistLeisersonCircuitConverter.toModules(retimedProblem.roots).toList().also {
            printAllGraphStats(retimeOrder)
        }
    }

    private fun TimingProperties.toGraphStats() = GraphStats(
        inputDelay = inputDelay,
        outputDelay = outputDelay,
        combinationalDelay = combinationalDelay,
        registerDelay = registerDelay,
        clockPeriod = clockPeriod,
        registerCount = registerCount,
    )

}