package com.uabutler.simengine.instance

import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.netlist.Wire
import com.uabutler.netlistir.util.IntegerRegisterFunction
import com.uabutler.netlistir.util.MemoryFunction
import com.uabutler.netlistir.util.SimulationAssertFunction
import com.uabutler.simengine.eval.PredefinedFunctionEvaluator
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simengine.plan.ModulePlan

/** A design broke a contract the simulator checks (a SimulationAssertFunction fired at a clock edge). */
class SimulationAssertionError(message: String) : AssertionError(message)

/**
 * Mutable runtime state for one instance of a [Module]: wire values plus the hierarchical tree of
 * submodule instances. A [Module] can be invoked from multiple call sites (or the same call site
 * across sibling module invocations) — each gets its own [ModuleInstance] and therefore independent
 * register state, even when they share the same [plan].
 *
 * Wire storage is OutputWire-only, with InputWire reads resolved lazily via [ModulePlan.inputWireSource]
 * — an InputWire always has exactly one driver by netlist construction, so it never needs its own
 * storage slot.
 */
class ModuleInstance(
    val module: Module,
    val plan: ModulePlan,
    val children: Map<String, ModuleInstance>,
) {
    private val wireValues = BooleanArray(plan.outputWireCount)

    // Simulation-time checks (HandshakeLowering's SimulationAssertFunction), evaluated at each clock edge.
    private val assertions = module.getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>()
        .filter { it.predefinedFunction is SimulationAssertFunction }

    // Each memory's words, by address; never reset, so they start at zero as the simulator's registers do.
    private val memories = plan.memoryNodes.map { node ->
        val function = node.predefinedFunction as MemoryFunction
        Array(function.depth) { BooleanArray(function.width) }
    }

    init {
        // IntegerRegisterFunction needs explicit default-value init; RegisterFunction's all-zero
        // reset is free (wireValues already defaults every slot to false).
        plan.registerNodes.forEach { node ->
            val fn = node.predefinedFunction
            if (fn is IntegerRegisterFunction) {
                node.outputWires().zip(unsignedBigIntegerToBits(fn.default, fn.size))
                    .forEach { (w, v) -> write(w, v) }
            }
        }
    }

    fun read(wire: Wire): Boolean = when (wire) {
        is OutputWire -> wireValues[plan.outputWireIndex.getValue(wire)]
        is InputWire -> wireValues[plan.inputWireSource.getValue(wire)]
    }

    fun write(wire: OutputWire, value: Boolean) {
        wireValues[plan.outputWireIndex.getValue(wire)] = value
    }

    /**
     * One combinational settle: evaluate every non-register node in order. A group of mutually dependent nodes
     * (see ModulePlan.evaluationGroups) is re-evaluated until a whole pass changes none of its outputs - at least
     * twice, so every member, child instances included, has finally been evaluated with settled inputs.
     */
    fun settle() {
        for (group in plan.evaluationGroups) {
            if (group.size == 1) {
                evaluate(group.single())
                continue
            }
            val outputs = group.flatMap { it.outputWires() }
            var passes = 0
            do {
                val before = outputs.map { read(it) }
                group.forEach(::evaluate)
                passes++
                val changed = outputs.map { read(it) } != before
                check(passes <= group.size + 2) {
                    "simulation did not settle in ${module.invocation.gaplFunctionName}: " +
                        "${group.map { it.name() }} oscillate - a combinational loop the analyzer missed"
                }
            } while (changed || passes < 2)
        }
    }

    private fun evaluate(node: com.uabutler.netlistir.netlist.Node) {
            when (node) {
                is PredefinedFunctionNode -> {
                    val outputs = PredefinedFunctionEvaluator.evaluate(node) { read(it) }
                    node.outputWires().zip(outputs).forEach { (w, v) -> write(w, v) }
                }

                is PassThroughNode ->
                    node.inputWires().zip(node.outputWires()).forEach { (i, o) -> write(o, read(i)) }

                is ModuleInvocationNode -> {
                    val child = children.getValue(node.name())

                    node.inputWireVectorGroups.forEach { group ->
                        val childInput = child.module.getInputNode(group.identifier)
                        group.wires().zip(childInput.outputWires())
                            .forEach { (parentIn, childOut) -> child.write(childOut, read(parentIn)) }
                    }

                    child.settle()

                    node.outputWireVectorGroups.forEach { group ->
                        val childOutput = child.module.getOutputNode(group.identifier)
                        group.wires().zip(childOutput.inputWires())
                            .forEach { (parentOut, childIn) -> write(parentOut, child.read(childIn)) }
                    }
                }

                else -> {}
            }
    }

    /**
     * Commit every register's latched `next` -> `current`. Snapshots every register's `next` value
     * before writing anything, so a register reading another register's `current` never observes a
     * value that was only just latched this same tick.
     */
    fun latchRegisters() {
        assertions.forEach { node ->
            if (read(node.inputWires().single())) throw SimulationAssertionError((node.predefinedFunction as SimulationAssertFunction).message)
        }
        val pending = plan.registerNodes.map { node -> node.inputWires().map { read(it) } }
        val pendingMemories = plan.memoryNodes.map { node -> node.inputWireVectorGroups.map { group -> group.wires().map { read(it) } } }
        children.values.forEach { it.latchRegisters() }
        plan.registerNodes.zip(pending).forEach { (node, values) ->
            node.outputWires().zip(values).forEach { (w, v) -> write(w, v) }
        }
        // Read first: a read sees the word as it was before this edge's write, as the emitted Verilog does.
        plan.memoryNodes.zip(pendingMemories).forEachIndexed { m, (node, ports) ->
            val (writeEnable, writeAddress, writeData, readEnable, readAddress) = ports
            val words = memories[m]
            fun address(bits: List<Boolean>) = bits.foldIndexed(0) { i, acc, bit -> if (bit) acc or (1 shl i) else acc }
            if (readEnable.single()) {
                val word = words.getOrNull(address(readAddress)) ?: throw SimulationAssertionError("${node.name()}: read past the end of a memory")
                node.outputWires().forEachIndexed { i, w -> write(w, word[i]) }
            }
            if (writeEnable.single()) {
                val word = words.getOrNull(address(writeAddress)) ?: throw SimulationAssertionError("${node.name()}: write past the end of a memory")
                writeData.forEachIndexed { i, v -> word[i] = v }
            }
        }
    }
}
