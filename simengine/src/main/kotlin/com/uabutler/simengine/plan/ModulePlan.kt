package com.uabutler.simengine.plan

import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode

/**
 * Static analysis over a single [Module]: which order to evaluate its non-register body nodes in
 * for one combinational settle pass, and a dense indexing scheme for wire storage. Computed once
 * per distinct [Module] object and cached (see [PlanCache]), since the same module can be invoked
 * from multiple call sites.
 */
class ModulePlan(
    val module: Module,
    /** Dense index, one per [OutputWire] bit in the module — the real value storage in `instance`. */
    val outputWireIndex: Map<OutputWire, Int>,
    val outputWireCount: Int,
    /** Every [InputWire] in the module maps to the [outputWireIndex] slot of the wire driving it. */
    val inputWireSource: Map<InputWire, Int>,
    /**
     * Non-register body nodes in evaluation order, grouped. A group of one is evaluated once. A larger group is
     * a set of nodes that depend on each other at node granularity without a bit-level combinational loop -
     * e.g. a coercion-C island's control and its callee, whose freeze input depends on the control while the
     * control depends on the callee's output valid (type-system.md §1, 3c.3). Such a group is iterated to a
     * fixpoint; the analyzer's combinational-loop check guarantees one exists.
     */
    val evaluationGroups: List<List<Node>>,
    val registerNodes: List<PredefinedFunctionNode>,
    /** [com.uabutler.netlistir.util.MemoryFunction] nodes: state, latched beside the registers. */
    val memoryNodes: List<PredefinedFunctionNode> = emptyList(),
) {
    /** Every non-register body node, in evaluation order. */
    val evaluationOrder: List<Node> get() = evaluationGroups.flatten()
}
