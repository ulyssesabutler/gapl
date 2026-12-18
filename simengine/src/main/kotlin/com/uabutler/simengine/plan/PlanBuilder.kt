package com.uabutler.simengine.plan

import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.MemoryFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.graph.UnweightedGraph

object PlanBuilder {

    fun build(module: Module): ModulePlan {
        module.validateModule() // fail fast on unconnected wires with a clear message

        val registerNodes = module.getBodyNodes()
            .filterIsInstance<PredefinedFunctionNode>()
            .filter { it.predefinedFunction.isRegister }
        // A memory's read data is latched state too.
        val memoryNodes = module.getBodyNodes()
            .filterIsInstance<PredefinedFunctionNode>()
            .filter { it.predefinedFunction is MemoryFunction }
        val registerNodeSet = (registerNodes + memoryNodes).toSet() // reference equality (Node has no equals override)

        // Registers are excluded from the ordering graph entirely: a register's output reflects
        // last tick's latched state and never gates this tick's combinational settle order, and its
        // input ("next") is only ever consumed by ModuleInstance.latchRegisters(), not settle().
        val orderedNodes = module.getBodyNodes().filterNot { it in registerNodeSet }
        val graphNodes: Map<Node, UnweightedGraph.Node<Node>> = orderedNodes.associateWith { UnweightedGraph.Node(it) }

        val edges = orderedNodes.flatMap { node ->
            node.inputWires().mapNotNull { inputWire ->
                val sourceNode = module.getConnectionForInputWire(inputWire).source
                    .parentWireVector.parentGroup.parentNode
                // No edge if the source isn't itself in the ordering graph (an InputNode's value is
                // available from tick 0, and a register's "current" output is always already-latched)
                val sourceGraphNode = graphNodes[sourceNode] ?: return@mapNotNull null
                UnweightedGraph.Edge(source = sourceGraphNode, sink = graphNodes.getValue(node), value = Unit)
            }
        }

        // Usually a DAG, and one pass suffices. A module whose nodes depend on each other only at node
        // granularity (a child instance is one node here, though its ports need not all be combinationally
        // connected) gets its strongly connected groups, in order, each to be iterated to a fixpoint.
        val graph = UnweightedGraph(graphNodes.values, edges)
        val sourceOrder: Map<Node, Int> = orderedNodes.withIndex().associate { (index, node) -> node to index }
        val evaluationGroups = runCatching { graph.topologicalSort().map { listOf(it.value) } }.getOrElse {
            graph.condenseToDag().topologicalSort().map { scc ->
                val members = scc.value.members.map { it.value }.sortedBy { sourceOrder.getValue(it) }
                // Only a child instance can make a cycle that isn't real; among gates and wires it is one.
                if (members.size > 1 && members.none { it is ModuleInvocationNode }) {
                    throw IllegalArgumentException("Graph contains cycles: a combinational loop through ${members.map { it.name() }}")
                }
                members
            }
        }

        // Every OutputWire in the module (including register outputs, excluded above only from the
        // ordering graph) gets a dense storage slot; every InputWire resolves lazily to its driver's slot.
        val allOutputWires: List<OutputWire> = module.getNodes().flatMap { it.outputWires() }
        val outputWireIndex = allOutputWires.withIndex().associate { (i, w) -> w to i }

        val inputWireSource: Map<InputWire, Int> = module.getNodes()
            .flatMap { it.inputWires() }
            .associateWith { inputWire -> outputWireIndex.getValue(module.getConnectionForInputWire(inputWire).source) }

        return ModulePlan(
            module = module,
            outputWireIndex = outputWireIndex,
            outputWireCount = allOutputWires.size,
            inputWireSource = inputWireSource,
            evaluationGroups = evaluationGroups,
            registerNodes = registerNodes,
            memoryNodes = memoryNodes,
        )
    }
}
