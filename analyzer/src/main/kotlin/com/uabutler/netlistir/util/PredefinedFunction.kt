package com.uabutler.netlistir.util

import com.uabutler.netlistir.builder.util.IntegerParameterValue
import com.uabutler.netlistir.builder.util.InterfaceStructure
import com.uabutler.netlistir.builder.util.RecordInterfaceStructure
import com.uabutler.netlistir.builder.util.VectorInterfaceStructure
import com.uabutler.netlistir.builder.util.WireInterfaceStructure
import com.uabutler.netlistir.netlist.*
import com.uabutler.util.PredefinedFunctionNames
import java.math.BigInteger

sealed class PredefinedFunction(
    val inputs: List<IO>,
    val outputs: List<IO>,
) {

    /**
     * Which outputs each input reaches combinationally, by IO index - or null, meaning every input
     * reaches every output, which is true of every pure operator. The handshake primitives at the end of
     * this file override it: they carry `valid` forward and `ready` back through one node, and hold state,
     * so treating them as all-to-all would invent combinational loops between connected islands.
     */
    open val combinationalPaths: Map<Int, Set<Int>>? get() = null

    data class IO(
        val name: String,
        val structure: InterfaceStructure,
    ) {
        fun toInputWireVectorGroup(parent: Node) = InputWireVectorGroup(
            identifier = name,
            parentNode = parent,
            structure = structure,
        )

        fun toOutputWireVectorGroup(parent: Node) = OutputWireVectorGroup(
            identifier = name,
            parentNode = parent,
            structure = structure,
        )
    }

    companion object {
        fun wireVector(size: Int) = VectorInterfaceStructure(WireInterfaceStructure, size)
        fun wire() = WireInterfaceStructure
        fun vector(structure: InterfaceStructure, size: Int) = VectorInterfaceStructure(structure, size)
        fun conditionals(conditionalCount: Int, inputStructure: InterfaceStructure) = vector(conditional(inputStructure), conditionalCount)
        fun conditional(inputStructure: InterfaceStructure) = RecordInterfaceStructure(
            ports = mapOf(
                "condition" to WireInterfaceStructure,
                "value" to inputStructure,
            ),
        )

        fun search(invocation: Module.Invocation): PredefinedFunction? {
            val size = invocation.parameters.firstOrNull()?.let {
                if (it is IntegerParameterValue) it.value.intValueExact() else null
            }

            val value = invocation.parameters.getOrNull(1)?.let {
                if (it is IntegerParameterValue) it.value else null
            }

            val interfaceStructure = invocation.interfaces.firstOrNull()

            return when (PredefinedFunctionNames.from(invocation.gaplFunctionName)) {
                PredefinedFunctionNames.LESS_THAN_EQUALS -> LessThanEqualsFunction(size!!)
                PredefinedFunctionNames.GREATER_THAN_EQUALS -> GreaterThanEqualsFunction(size!!)
                PredefinedFunctionNames.LESS_THAN -> LessThanFunction(size!!)
                PredefinedFunctionNames.GREATER_THAN -> GreaterThanFunction(size!!)
                PredefinedFunctionNames.EQUALS -> EqualsFunction(size!!)
                PredefinedFunctionNames.NOT_EQUALS -> NotEqualsFunction(size!!)
                PredefinedFunctionNames.AND -> LogicalAndFunction
                PredefinedFunctionNames.OR -> LogicalOrFunction
                PredefinedFunctionNames.NOT -> LogicalNotFunction
                PredefinedFunctionNames.BITWISE_AND -> BitwiseAndFunction(size!!)
                PredefinedFunctionNames.BITWISE_OR -> BitwiseOrFunction(size!!)
                PredefinedFunctionNames.BITWISE_XOR -> BitwiseXorFunction(size!!)
                PredefinedFunctionNames.BITWISE_NOT -> BitwiseNotFunction(size!!)
                PredefinedFunctionNames.ADD -> AdditionFunction(size!!)
                PredefinedFunctionNames.SUBTRACT -> SubtractionFunction(size!!)
                PredefinedFunctionNames.MULTIPLY -> MultiplicationFunction(size!!)
                PredefinedFunctionNames.LEFT_SHIFT -> LeftShiftFunction(size!!)
                PredefinedFunctionNames.RIGHT_SHIFT -> RightShiftFunction(size!!)
                PredefinedFunctionNames.REGISTER -> RegisterFunction(interfaceStructure!!)
                PredefinedFunctionNames.INTEGER_REGISTER -> {
                    val size = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
                    val default = (invocation.parameters[1] as IntegerParameterValue).value

                    IntegerRegisterFunction(size, default)
                }
                PredefinedFunctionNames.LITERAL -> LiteralFunction(size!!, value!!)
                PredefinedFunctionNames.MUX -> {
                    val outputStructure = invocation.interfaces[0]
                    val inputCount = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
                    val selectorSize = (invocation.parameters[1] as IntegerParameterValue).value.intValueExact()

                    MuxFunction(outputStructure, inputCount, selectorSize)
                }
                PredefinedFunctionNames.DEMUX -> {
                    val inputStructure = invocation.interfaces[0]
                    val outputCount = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
                    val selectorSize = (invocation.parameters[1] as IntegerParameterValue).value.intValueExact()

                    DemuxFunction(inputStructure, outputCount, selectorSize)
                }
                PredefinedFunctionNames.PRIORITY -> {
                    val conditionalCount = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
                    val inputStructure = invocation.interfaces[0]

                    PriorityFunction(conditionalCount, inputStructure)
                }
                PredefinedFunctionNames.PROJECT, PredefinedFunctionNames.OVERLAY, PredefinedFunctionNames.ZEROS,
                PredefinedFunctionNames.FORK_EAGER, PredefinedFunctionNames.FORK_LAZY, PredefinedFunctionNames.MAP,
                PredefinedFunctionNames.SCAN, PredefinedFunctionNames.FOLD, PredefinedFunctionNames.FOLD_WITH_LAST,
                PredefinedFunctionNames.STANDING_SCAN,
                PredefinedFunctionNames.MAP_LIFECYCLES, PredefinedFunctionNames.MAP_CHANNELS, PredefinedFunctionNames.DISCARD, PredefinedFunctionNames.MAP_STAGES,
                PredefinedFunctionNames.SCAN_STAGES, PredefinedFunctionNames.SPLIT_STAGES, PredefinedFunctionNames.JOIN_STAGES,
                PredefinedFunctionNames.TO_STREAM, PredefinedFunctionNames.BUFFER, PredefinedFunctionNames.BUFFER_RAM,
                PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_LAZY, PredefinedFunctionNames.JOIN_FIELDS,
                PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY, PredefinedFunctionNames.JOIN_ELEMENTS,
                PredefinedFunctionNames.SPLIT_LIFECYCLES, PredefinedFunctionNames.JOIN_LIFECYCLES,
                PredefinedFunctionNames.TAKE_FRONT, PredefinedFunctionNames.DROP_FRONT, PredefinedFunctionNames.SPLICE,
                PredefinedFunctionNames.TRIM_LAST, PredefinedFunctionNames.REGROUP ->
                    throw IllegalStateException(
                        "${invocation.gaplFunctionName} is lowered to wiring by NodeBuilder and should never reach PredefinedFunction.search - this is a compiler bug"
                    )
                null -> null
            }
        }
    }

}

sealed class BinaryFunction(
    val lhs: InterfaceStructure,
    val rhs: InterfaceStructure,
    val result: InterfaceStructure,
): PredefinedFunction(
    inputs = listOf(IO("lhs", lhs), IO("rhs", rhs)),
    outputs = listOf(IO("result", result)),
)

sealed class UnaryFunction(
    val input: InterfaceStructure,
    val result: InterfaceStructure,
): PredefinedFunction(
    inputs = listOf(IO("input", input)),
    outputs = listOf(IO("result", result)),
)

sealed class BooleanComparison(
    open val size: Int,
): BinaryFunction(
    lhs = wireVector(size),
    rhs = wireVector(size),
    result = wire(),
)

data class EqualsFunction(
    override val size: Int,
): BooleanComparison(size)

data class NotEqualsFunction(
    override val size: Int,
): BooleanComparison(size)

data class LessThanEqualsFunction(
    override val size: Int,
): BooleanComparison(size)

data class GreaterThanEqualsFunction(
    override val size: Int,
): BooleanComparison(size)

data class LessThanFunction(
    override val size: Int,
): BooleanComparison(size)

data class GreaterThanFunction(
    override val size: Int,
): BooleanComparison(size)

sealed class BooleanBinaryFunction: BinaryFunction(
    lhs = wire(),
    rhs = wire(),
    result = wire(),
)

sealed class BooleanUnaryFunction: UnaryFunction(
    input = wire(),
    result = wire(),
)

data object LogicalAndFunction: BooleanBinaryFunction()

data object LogicalOrFunction: BooleanBinaryFunction()

data object LogicalNotFunction: BooleanUnaryFunction()

sealed class BinaryArithmeticFunction(
    open val size: Int,
): BinaryFunction(
    lhs = wireVector(size),
    rhs = wireVector(size),
    result = wireVector(size),
)

sealed class UnaryArithmeticFunction(
    open val size: Int,
): UnaryFunction(
    input = wireVector(size),
    result = wireVector(size),
)

data class BitwiseAndFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class BitwiseOrFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class BitwiseXorFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class BitwiseNotFunction(
    override val size: Int,
): UnaryArithmeticFunction(size)

data class AdditionFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class SubtractionFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class MultiplicationFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

/**
 * The sum of [operandCount] operands at width [size], modulo 2^size. Never written by users: the compiler's
 * multi-operand-add pass (timing-optimizations.md, pass 4) fuses a chain of `add(n)` into one, emitted as a
 * single Verilog expression so a 7-series part can map three operands onto one carry chain (a ternary adder).
 */
data class MultiAdditionFunction(
    val size: Int,
    val operandCount: Int,
): PredefinedFunction(
    inputs = List(operandCount) { IO("operand$it", wireVector(size)) },
    outputs = listOf(IO("result", wireVector(size))),
)

data class RightShiftFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class LeftShiftFunction(
    override val size: Int,
): BinaryArithmeticFunction(size)

data class RegisterFunction(
    val storageStructure: InterfaceStructure,
): PredefinedFunction(
    inputs = listOf(IO("next", storageStructure)),
    outputs = listOf(IO("current", storageStructure)),
)

data class IntegerRegisterFunction(
    val size: Int,
    val default: BigInteger,
): PredefinedFunction(
    inputs = listOf(IO("next", wireVector(size))),
    outputs = listOf(IO("current", wireVector(size))),
)

val PredefinedFunction.isRegister: Boolean
    get() = this is RegisterFunction || this is IntegerRegisterFunction

data class MuxFunction(
    val outputStructure: InterfaceStructure,
    val inputCount: Int,
    val selectorSize: Int,
): PredefinedFunction(
    inputs = listOf(IO("selector", wireVector(selectorSize)), IO("inputs", vector(outputStructure, inputCount))),
    outputs = listOf(IO("output", outputStructure)),
)

data class DemuxFunction(
    val inputStructure: InterfaceStructure,
    val outputCount: Int,
    val selectorSize: Int,
): PredefinedFunction(
    inputs = listOf(IO("selector", wireVector(selectorSize)), IO("input", inputStructure)),
    outputs = listOf(IO("outputs", vector(inputStructure, outputCount))),
)

data class PriorityFunction(
    val conditionalCount: Int,
    val inputStructure: InterfaceStructure,
): PredefinedFunction(
    inputs = listOf(IO("conditionals", conditionals(conditionalCount, inputStructure)), IO("default", inputStructure)),
    outputs = listOf(IO("output", inputStructure)),
)

data class LiteralFunction(
    val size: Int,
    val value: BigInteger,
): PredefinedFunction(
    inputs = listOf(),
    outputs = listOf(IO("value", wireVector(size))),
)

/*
 * Layer-3 handshake plumbing (type-system.md §5, "the plumbing is first-class compiler primitives,
 * lowered late"). These are never written by users: NodeBuilder inserts them at islands, they stay
 * first-class through the transformer pipeline (so retiming cannot mistake them for datapath), and
 * HandshakeLowering expands them into ordinary gates and registers just before Verilog emission and
 * when simengine loads a design - so neither of those ever sees one.
 */

/**
 * A @valid island's `valid`, and its `last` flags by depth: its input's, delayed by the island's latency.
 * Before retiming every island is combinational, so `depth` is 0 (wires); the compiler's island retiming
 * sets it (stage 2d). `island` names the call node whose callee is the island's datapath, for an island over a
 * call - the islands retiming may pipeline - and is null otherwise (a fork, a constant). An [accumulator]'s island
 * (a loop, 2d step 3) names its step and also delays the entering item's `last`, so the accumulator stores, and a
 * fold or scan's `final` is produced, as the item leaves the step. Port i of the input side pairs with port i of
 * the output side. A [held] delay - in a @valid function a coercion-C island stalls (2d step 2) - takes one more
 * input, `enable`, and shifts only while it is high.
 *
 * A [lane] delay (2d step 4, `@valid` lanes of `map_channels`) is a `@valid` loop's whose step is shared with other
 * lanes', taking turns every [period] cycles: a last input, `grant`, says this lane's turn has come. An item arrives
 * when it arrives - nothing can hold it back - so it waits for the lane's turn (at most one waits: the lane's items
 * are at least [period] apart), the compiler holding its inputs to the step meanwhile (`waiting` says to take the held
 * ones). It enters the step on the turn and leaves `depth` cycles later, raising `store`, with its `last` on
 * `accumulator_last_store`: when the accumulator stores. The ordinary outputs - `valid`, and the item's `last` for
 * what it produces - come a fixed `depth + period` cycles after it arrived, whatever it waited, so the lane's outputs
 * keep its inputs' spacing; the compiler holds the step's results from `store` until then.
 */
data class ValidDelayFunction(
    val depth: Int,
    val lastCount: Int = 0,
    val island: String? = null,
    val held: Boolean = false,
    val accumulator: Boolean = false,
    val lane: Boolean = false,
    val period: Int = 0,
): PredefinedFunction(
    inputs = listOf(IO("valid_in", wire())) + List(lastCount) { IO("last_in_$it", wire()) } +
        (if (accumulator) listOf(IO("accumulator_last_in", wire())) else emptyList()) +
        (if (held) listOf(IO("enable", wire())) else emptyList()) +
        (if (lane) listOf(IO("grant", wire())) else emptyList()),
    outputs = listOf(IO("valid_out", wire())) + List(lastCount) { IO("last_out_$it", wire()) } +
        (if (accumulator) listOf(IO("accumulator_last_out", wire())) else emptyList()) +
        (if (lane) listOf(IO("store", wire()), IO("accumulator_last_store", wire()), IO("waiting", wire())) else emptyList()),
) {
    init {
        require(!lane || (accumulator && depth > 0 && lastCount == 0 && !held && period > depth)) {
            "only an unheld @valid loop's pipelined step is shared among lanes, at least depth + 1 cycles apart"
        }
    }

    /** The signals delayed: `valid`, the `last` flags, then (accumulators) the item's `last`. */
    val lanes get() = 1 + lastCount + (if (accumulator) 1 else 0)
    val accumulatorLast get() = 1 + lastCount
    val grant get() = lanes
    val store get() = lanes
    val accumulatorLastStore get() = lanes + 1
    val waiting get() = lanes + 2

    // A delayed signal passes through registers, so only depth 0 has combinational paths, each port to its own.
    override val combinationalPaths get() = if (depth == 0) (0 until lanes).associateWith { setOf(it) } else emptyMap()
}

/**
 * A @ready_valid island's control (type-system.md §5, "2c design"), for an island over a @pure callee
 * (coercion B), over a @valid callee (coercion C, whose own output valids arrive as `produced`), over an
 * accumulator's step ([accumulator]: `produced` then says, as each item enters, which outputs it will produce),
 * and - as the identity island with one input - fork_eager. Inputs, in order: `in_valid` per input channel,
 * `out_ready` per output channel, then (C and accumulators) `produced` per output, then the island's `last` flags,
 * then (accumulators) the entering item's `last`. Outputs: `in_ready` per input, then `out_valid` per output, then
 * the `last` flags, then (accumulators) the `last` and the `store` strobe for the accumulator, then (depth > 0)
 * `enable`. Holds one done bit per output (none with a single output), recording which outputs already took the
 * current item; all inputs are consumed together once every produced output has.
 *
 * Stage 2d: a coercion-B or accumulator island names its call in [island], and once retiming has given the callee a
 * latency, [depth] is that latency. The control then holds a `valid` pipeline of that depth (carrying the `last`
 * flags and, for an accumulator, what each item produces and its `last`), and `enable` - high unless an output
 * produced at its head is still waiting - advances it and the callee's registers together: the island stalls as a
 * whole. A coercion-B island takes its inputs whenever they are all valid and it advances. An accumulator's step is
 * a loop, so it takes one item at a time, once the pipeline is empty: one item per depth + 1 cycles, its state
 * stored (`store`) as the item leaves. For coercion C the pipeline is the callee's own; depth > 0 only says the
 * callee is pipelined, so it advances on `enable` rather than on each item taken. At depth 0 every mode is exactly
 * the 2c behaviour, the accumulator's `last` a wire and `store` its fire.
 *
 * A pipelined coercion C whose callee takes one item per [spacing] cycles (a `@valid` loop beneath it, 2d step 3)
 * holds `in_ready` low for `spacing - 1` enabled cycles after each item, and drives the callee's own valids from its
 * `callee_valid` outputs (an input's valid, unless that gap is still running), so the callee never sees an item
 * early. `callee_valid` depends only on the input's valid and registers - not on `enable`, which depends on what the
 * callee produces - since a frozen callee ignores its valids anyway.
 *
 * A [lane] control (2d step 4, `map_channels`) is a pipelined accumulator's control whose step is shared with other
 * lanes': a last input, `grant`, says this lane's turn has come, and the item enters only then. The shared step never
 * stalls - one lane's slow output must not hold up the others' items behind it - so the pipeline advances every
 * cycle and `enable` is 1: as the item leaves (`store`), what it produces is captured outside the control (the
 * compiler holds the step's outputs per lane) and the control offers it from then on. `accumulator_last_out` stays
 * the leaving item's, for the accumulator; the compiler holds it for any other reader (a scan's output `last`). An
 * accumulator's island relays no flags of its own (`lastCount` is 0).
 * The lane takes its next item only once those are all taken (perhaps that cycle), so the capture never overwrites
 * one still waiting. Turns are at least depth + 1 cycles apart, so one item per lane is in flight with no busy bit.
 */
data class IslandControlFunction(
    val inputCount: Int,
    val outputCount: Int,
    val producedByCallee: Boolean,
    val depth: Int = 0,
    val lastCount: Int = 0,
    val island: String? = null,
    val accumulator: Boolean = false,
    val spacing: Int = 1,
    val lane: Boolean = false,
): PredefinedFunction(
    inputs = List(inputCount) { IO("in_valid_$it", wire()) } +
        List(outputCount) { IO("out_ready_$it", wire()) } +
        (if (producedByCallee) List(outputCount) { IO("produced_$it", wire()) } else emptyList()) +
        List(lastCount) { IO("last_in_$it", wire()) } +
        (if (accumulator) listOf(IO("accumulator_last_in", wire())) else emptyList()) +
        (if (lane) listOf(IO("grant", wire())) else emptyList()),
    outputs = List(inputCount) { IO("in_ready_$it", wire()) } + List(outputCount) { IO("out_valid_$it", wire()) } +
        List(lastCount) { IO("last_out_$it", wire()) } +
        (if (accumulator) listOf(IO("accumulator_last_out", wire()), IO("store", wire())) else emptyList()) +
        (if (depth > 0) listOf(IO("enable", wire())) else emptyList()) +
        (if (spacing > 1) List(inputCount) { IO("callee_valid_$it", wire()) } else emptyList()),
) {
    init {
        require(!accumulator || producedByCallee) { "an accumulator's control reads what each item produces" }
        require(spacing == 1 || (producedByCallee && !accumulator && depth > 0)) { "only a pipelined coercion C spaces its callee's items" }
        require(!lane || (accumulator && depth > 0 && lastCount == 0)) { "only a pipelined accumulator's step is shared among lanes" }
    }

    val pipelinedCallee get() = producedByCallee && !accumulator

    fun inValid(i: Int) = i
    fun outReady(o: Int) = inputCount + o
    fun produced(o: Int) = inputCount + outputCount + o
    fun lastIn(k: Int) = inputCount + outputCount + (if (producedByCallee) outputCount else 0) + k
    val accumulatorLastIn get() = lastIn(lastCount)
    val grant get() = accumulatorLastIn + 1
    fun inReady(i: Int) = i
    fun outValid(o: Int) = inputCount + o
    fun lastOut(k: Int) = inputCount + outputCount + k
    val accumulatorLastOut get() = lastOut(lastCount)
    val store get() = lastOut(lastCount) + 1
    val enable get() = lastOut(lastCount) + (if (accumulator) 2 else 0)
    fun calleeValid(i: Int) = enable + 1 + i

    // Never out_ready -> out_valid: an output's valid depends on ready only through its done bit. Pipelined, the
    // valids leave from registers (or, for C, from the callee), and only the ready path stays combinational.
    override val combinationalPaths: Map<Int, Set<Int>> get() {
        val allInReady = (0 until inputCount).map(::inReady).toSet()
        val allOutValid = (0 until outputCount).map(::outValid).toSet()
        val storeIfAny = if (accumulator) setOf(store) else emptySet()
        return buildMap {
            if (depth > 0) {
                when {
                    lane -> {
                        (0 until inputCount).forEach { put(inValid(it), allInReady) }
                        (0 until outputCount).forEach { put(outReady(it), allInReady) }
                        put(grant, allInReady)
                    }
                    accumulator -> {
                        (0 until inputCount).forEach { put(inValid(it), allInReady) }
                        (0 until outputCount).forEach { put(outReady(it), setOf(enable, store)) }
                    }
                    pipelinedCallee -> {
                        (0 until inputCount).forEach { put(inValid(it), allInReady + if (spacing > 1) setOf(calleeValid(it)) else emptySet()) }
                        (0 until outputCount).forEach { put(outReady(it), allInReady + enable) }
                        (0 until outputCount).forEach { put(produced(it), allInReady + outValid(it) + enable) }
                    }
                    else -> {
                        (0 until inputCount).forEach { put(inValid(it), allInReady) }
                        (0 until outputCount).forEach { put(outReady(it), allInReady + enable) }
                    }
                }
                return@buildMap
            }
            (0 until inputCount).forEach { put(inValid(it), allInReady + storeIfAny + if (producedByCallee) emptySet() else allOutValid) }
            (0 until outputCount).forEach { put(outReady(it), allInReady + storeIfAny) }
            if (producedByCallee) (0 until outputCount).forEach { put(produced(it), allInReady + outValid(it) + storeIfAny) }
            (0 until lastCount).forEach { put(lastIn(it), setOf(lastOut(it))) }
            if (accumulator) put(accumulatorLastIn, setOf(accumulatorLastOut))
        }
    }
}

/**
 * fork_lazy: offers the item to every branch only once all of them are ready. Inputs: `in_valid`, then
 * `out_ready` per branch. Outputs: `in_ready`, then `out_valid` per branch. No state - and its valids
 * depend on the other branches' readys, so a lazy fork whose branches rejoin is a real combinational loop.
 */
data class LazyForkFunction(
    val branchCount: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire())) + List(branchCount) { IO("out_ready_$it", wire()) },
    outputs = listOf(IO("in_ready", wire())) + List(branchCount) { IO("out_valid_$it", wire()) },
) {
    override val combinationalPaths: Map<Int, Set<Int>> get() = buildMap {
        put(0, (1..branchCount).toSet())
        (0 until branchCount).forEach { j -> put(1 + j, setOf(0) + (0 until branchCount).filter { it != j }.map { 1 + it }) }
    }
}


/**
 * Where a `seq` channel is, for one side of a stage combinator (type-system.md §1, 3d design: trackers are per
 * combinator, input and output side). `streamStages[k]` says whether stage k is a `stream` - ending on the `seq`'s
 * own depth's `last` - or a `single`, ending after its one beat. The `seq` sits at `depth` (how many `stream`s
 * enclose it) on a channel carrying `lastCount` flags. Inputs: `fire`, then the flags by depth. Outputs: `active_k`,
 * one-hot, per stage. On `fire` it moves to the next stage when the current one ends, and back to the first when
 * the `seq` ends: after its final stage, or early, on a flag the current stage cannot produce (a flag on a
 * `single`'s beat, or an enclosing lifecycle's). Its outputs are registered, so it has no combinational path.
 */
data class StageTrackerFunction(
    val streamStages: List<Boolean>,
    val depth: Int,
    val lastCount: Int,
): PredefinedFunction(
    inputs = listOf(IO("fire", wire())) + List(lastCount) { IO("last_$it", wire()) },
    outputs = List(streamStages.size) { IO("active_$it", wire()) },
) {
    override val combinationalPaths get() = emptyMap<Int, Set<Int>>()
}

/**
 * A one-entry buffer on a `@ready_valid` channel (type-system.md §1, 3d design: scan_stages' handoffs between
 * stages, which deadlock without one): a register slice holding one item of `width` bits. Inputs: `in_valid`,
 * `in_data`, `out_ready`. Outputs: `in_ready`, `out_valid`, `out_data`. It takes an item when empty, or when full
 * and the item it holds leaves in the same cycle, and offers the item it holds. The only combinational path is
 * `out_ready` to `in_ready`.
 */
/**
 * The turns of `lanes` lanes sharing one pipelined step (2d step 4, `map_channels`): a ring of `period` slots, one
 * per cycle, slot k granted to lane k (`grant_k`), the slots past the last lane idle; `select` is the granted lane's
 * number, for the step's input multiplexer. No inputs; registered outputs, so no combinational paths.
 */
data class LaneScheduleFunction(
    val lanes: Int,
    val period: Int,
): PredefinedFunction(
    inputs = emptyList(),
    outputs = List(lanes) { IO("grant_$it", wire()) } + listOf(IO("select", wireVector(selectBits(lanes)))),
) {
    init {
        require(lanes >= 2 && period >= lanes) { "a schedule has at least two lanes and a slot for each" }
    }

    override val combinationalPaths get() = emptyMap<Int, Set<Int>>()

    companion object {
        fun selectBits(lanes: Int) = maxOf(1, 32 - Integer.numberOfLeadingZeros(lanes - 1))
    }
}

data class ChannelBufferFunction(
    val width: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_data", wireVector(width)), IO("out_ready", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_data", wireVector(width))),
) {
    override val combinationalPaths get() = mapOf(2 to setOf(0))
}

/**
 * buffer_ram(D, n): an n-item FIFO in a RAM (a [MemoryFunction]) rather than registers. Lowered by HandshakeLowering
 * to binary pointers, a count and the memory, with the memory's read register as the head: an item is offered two
 * cycles after it is taken, whatever n. `in_ready` is low only while n items are held, from registers alone, so no
 * path runs from `out_ready` to `in_ready`; one item a cycle needs n >= 3.
 */
data class RamFifoFunction(
    val width: Int,
    val capacity: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_data", wireVector(width)), IO("out_ready", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_data", wireVector(width))),
) {
    init {
        require(width >= 1 && capacity >= 1) { "a RAM FIFO holds at least one item of at least one bit" }
    }

    override val combinationalPaths get() = emptyMap<Int, Set<Int>>()

    val addressBits get() = MemoryFunction.addressBits(capacity)
}

/**
 * A RAM of [depth] words of [width] bits, one write port and one read port: on a clock edge (with `enable`, as a
 * register) `write_data` is stored at `write_address` if `write_enable`, and the word at `read_address` - its value
 * before this edge's write - is loaded into the read register if `read_enable`. `read_data` is that register, so no
 * path runs through the memory, as through a register. Contents are not reset.
 *
 * Not a handshake primitive: it reaches Verilog as an array, which synthesis maps to block or LUT RAM, and the
 * simulator keeps it as state. Created only by HandshakeLowering, for [RamFifoFunction], for now.
 */
data class MemoryFunction(
    val width: Int,
    val depth: Int,
): PredefinedFunction(
    inputs = listOf(
        IO("write_enable", wire()), IO("write_address", wireVector(addressBits(depth))), IO("write_data", wireVector(width)),
        IO("read_enable", wire()), IO("read_address", wireVector(addressBits(depth))),
    ),
    outputs = listOf(IO("read_data", wireVector(width))),
) {
    override val combinationalPaths get() = emptyMap<Int, Set<Int>>()

    companion object {
        fun addressBits(depth: Int) = maxOf(1, 32 - Integer.numberOfLeadingZeros(depth - 1))
    }
}

/**
 * map_lifecycles' outer `last` (2d): a queue of one flag per inner lifecycle inside the lifted function. As an inner
 * lifecycle enters the function (its last beat fires - every beat, if the function takes single beats: `innerIn`
 * false) the outer flag on that beat is pushed; as one leaves (likewise, `innerOut`) the oldest is popped and given
 * to the output, as `outer_last` on that beat. Empty, a pop takes the flag being pushed that same cycle, so a function
 * of no latency needs no entries: at [capacity] 0 `outer_last` is `flag`, a wire, as before 2d.
 *
 * Inputs: `in_valid`, (`@ready_valid`) `in_ready` - what the function's input was offered and said - then
 * (`innerIn`) `in_end`, `flag`, `out_valid`, (`@ready_valid`) `out_ready`, (`innerOut`) `out_end`, ([held])
 * `enable`. Outputs: `outer_last`, then (`@ready_valid`) `room`, low while the queue is full: the builder gates the
 * function's input with it, so under `@ready_valid` any capacity is correct and the compiler's island retiming sizes
 * it for throughput. Under `@valid` nothing can wait, so island retiming must size it for every lifecycle in flight;
 * the simulator asserts it never overflows. A [held] queue (in a `@valid` function a coercion C freezes) moves only
 * while `enable` is high.
 */
data class LifecycleFlagQueueFunction(
    val capacity: Int,
    val readyValid: Boolean,
    val innerIn: Boolean,
    val innerOut: Boolean,
    val held: Boolean = false,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire())) + (if (readyValid) listOf(IO("in_ready", wire())) else emptyList()) +
        (if (innerIn) listOf(IO("in_end", wire())) else emptyList()) + listOf(IO("flag", wire()), IO("out_valid", wire())) +
        (if (readyValid) listOf(IO("out_ready", wire())) else emptyList()) +
        (if (innerOut) listOf(IO("out_end", wire())) else emptyList()) +
        (if (held) listOf(IO("enable", wire())) else emptyList()),
    outputs = listOf(IO("outer_last", wire())) + (if (readyValid) listOf(IO("room", wire())) else emptyList()),
) {
    init {
        require(capacity >= 0 && (!readyValid || capacity >= 1)) { "a @ready_valid flag queue holds at least one flag" }
    }

    val inValid get() = 0
    val inReady get() = 1
    val inEnd get() = if (readyValid) 2 else 1
    val flag get() = inEnd + (if (innerIn) 1 else 0)
    val outValid get() = flag + 1
    val outReady get() = outValid + 1
    val outEnd get() = outValid + (if (readyValid) 2 else 1)
    val enable get() = outEnd + (if (innerOut) 1 else 0)
    val outerLast get() = 0
    val room get() = 1

    // `flag` reaches `outer_last` through the empty queue (and `out_end` gates it); `room` is registered.
    override val combinationalPaths get() = mapOf(flag to setOf(outerLast)) +
        (if (capacity > 0 && innerOut) mapOf(outEnd to setOf(outerLast)) else emptyMap())
}

/**
 * One stage call's output in a `@valid` map_stages (2d): its `valid`, `last` flags and data, delayed by [depth]. The
 * combinator merges its stages' outputs in order, which holds only if every stage takes the same time, so the
 * compiler's island retiming delays each [stage] (its call node) to the slowest of its [group] (the stages of one
 * map_stages). Depth 0 is wires. Port i of the input side pairs with port i of the output side; a [held] delay (in
 * a `@valid` function a coercion C freezes) takes one more input, `enable`, and shifts only while it is high.
 */
data class StageDelayFunction(
    val width: Int,
    val lastCount: Int,
    val depth: Int,
    val stage: String,
    val group: String,
    val held: Boolean = false,
): PredefinedFunction(
    inputs = listOf(IO("valid_in", wire())) + List(lastCount) { IO("last_in_$it", wire()) } +
        listOf(IO("data_in", wireVector(width))) + (if (held) listOf(IO("enable", wire())) else emptyList()),
    outputs = listOf(IO("valid_out", wire())) + List(lastCount) { IO("last_out_$it", wire()) } +
        listOf(IO("data_out", wireVector(width))),
) {
    override val combinationalPaths get() = if (depth == 0) (0 until lastCount + 2).associateWith { setOf(it) } else emptyMap()
}

/**
 * take_front(V, n) on one channel (type-system.md §1, 3e design): the first `n` lanes of each lifecycle. `lanes[l]`
 * lists lane l's bits within a beat's `width` bits. Inputs: `in_valid`, `in_last`, `in_data`, `out_ready`, `enable`
 * (the freeze under coercion C; 1 otherwise). Outputs: `in_ready`, `out_valid`, `out_last`, `out_data`. The beats
 * holding the first `n` lanes pass, the last of them with `last` set and its lanes past `n` zeroed; the rest of the
 * lifecycle is taken and dropped. Under @valid `out_ready` is 1.
 */
data class TakeFrontFunction(
    val lanes: List<List<Int>>,
    val width: Int,
    val count: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_last", wire()), IO("in_data", wireVector(width)), IO("out_ready", wire()), IO("enable", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_last", wire()), IO("out_data", wireVector(width))),
) {
    override val combinationalPaths get() = mapOf(0 to setOf(1), 1 to setOf(2), 2 to setOf(3), 3 to setOf(0))
}

/**
 * drop_front(V, n) on one channel (type-system.md §1, 3e design): each lifecycle without its first `n` lanes, the
 * rest shifted down and the lanes past its end filled with zeros. `lanes[l]` lists lane l's bits within a beat's
 * `width` bits. Inputs: `in_valid`, `in_last`, `in_data`, `out_ready`. Outputs: `in_ready`, `out_valid`,
 * `out_last`, `out_data`. The output has the input's beat count less `n / lanes` (rounded down), whatever the data;
 * when `n` is not a whole number of beats, each output beat joins the held tail of one beat with the head of the
 * next, and the last input beat's tail leaves on a cycle of its own - so @ready_valid only.
 */
data class DropFrontFunction(
    val lanes: List<List<Int>>,
    val width: Int,
    val count: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_last", wire()), IO("in_data", wireVector(width)), IO("out_ready", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_last", wire()), IO("out_data", wireVector(width))),
) {
    override val combinationalPaths get() = mapOf(0 to setOf(1), 1 to setOf(0, 1, 2), 2 to setOf(3), 3 to setOf(0))
}

/**
 * splice(D, n) on one pair of channels (type-system.md §1, 3e design): the first `n` lanes of a lifecycle of `a`,
 * then all of a lifecycle of `b` shifted to start at lane n. `lanes[l]` lists lane l's bits within a beat's `width`
 * bits. Inputs: `a_valid`, `a_last`, `a_data`, `b_valid`, `b_last`, `b_data`, `out_ready`. Outputs: `a_ready`,
 * `b_ready`, `out_valid`, `out_last`, `out_data`. It passes a's whole beats inside n, keeps the s = n mod w lanes of
 * the next in a carry, and drops the rest of a's lifecycle; then each output beat joins the carry with the head of
 * a beat of b, and b's last tail leaves on a cycle of its own - so @ready_valid only. Output beats: ⌈(n + b's
 * lanes) / w⌉, whatever the data.
 */
data class SpliceFunction(
    val lanes: List<List<Int>>,
    val width: Int,
    val count: Int,
): PredefinedFunction(
    inputs = listOf(
        IO("a_valid", wire()), IO("a_last", wire()), IO("a_data", wireVector(width)),
        IO("b_valid", wire()), IO("b_last", wire()), IO("b_data", wireVector(width)), IO("out_ready", wire()),
    ),
    outputs = listOf(IO("a_ready", wire()), IO("b_ready", wire()), IO("out_valid", wire()), IO("out_last", wire()), IO("out_data", wireVector(width))),
) {
    override val combinationalPaths get() = mapOf(0 to setOf(2), 2 to setOf(4), 3 to setOf(2), 4 to setOf(1, 2, 3), 5 to setOf(4), 6 to setOf(0, 1))
}

/**
 * trim_last(D, empty) on one channel (type-system.md §1, 3e design): each lifecycle without its last beat when that
 * beat is `empty` (the user's predicate, evaluated outside), `last` moved to the beat before. Inputs: `in_valid`,
 * `in_last`, `in_empty`, `in_data`, `out_ready`. Outputs: `in_ready`, `out_valid`, `out_last`, `out_data`. It holds
 * one beat back until the next shows whether the held one is the last kept; a kept last beat then leaves on a
 * cycle of its own - so @ready_valid only. A lifecycle's only beat is never trimmed.
 */
data class TrimLastFunction(
    val width: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_last", wire()), IO("in_empty", wire()), IO("in_data", wireVector(width)), IO("out_ready", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_last", wire()), IO("out_data", wireVector(width))),
) {
    override val combinationalPaths get() = mapOf(0 to setOf(1), 1 to setOf(0, 1, 2), 2 to setOf(2), 3 to setOf(3), 4 to setOf(0))
}

/**
 * regroup(V_in, V_out) on one channel (type-system.md §1, 3e design): beats of `inLanes.size` lanes into beats of
 * `outLanes.size`, a whole-number ratio either way, each list giving a lane's bits within its beat. Inputs:
 * `in_valid`, `in_last`, `in_data`, `out_ready`, `enable` (the freeze under coercion C; 1 otherwise). Outputs:
 * `in_ready`, `out_valid`, `out_last`, `out_data`. Gathering (k narrow beats to one wide) holds k - 1 beats and
 * emits on the k-th or on `last`, the slots after `last` zero - never more than one beat per beat, so @valid too.
 * Scattering (one wide beat to k narrow) holds the input with `ready` low while its k slices leave in turn - so
 * @ready_valid only. Output beats are structural: ⌈beats × in / out⌉ gathering, beats × k scattering.
 */
data class RegroupFunction(
    val inLanes: List<List<Int>>,
    val outLanes: List<List<Int>>,
    val inWidth: Int,
    val outWidth: Int,
): PredefinedFunction(
    inputs = listOf(IO("in_valid", wire()), IO("in_last", wire()), IO("in_data", wireVector(inWidth)), IO("out_ready", wire()), IO("enable", wire())),
    outputs = listOf(IO("in_ready", wire()), IO("out_valid", wire()), IO("out_last", wire()), IO("out_data", wireVector(outWidth))),
) {
    val gathers get() = outLanes.size > inLanes.size
    override val combinationalPaths get() = mapOf(0 to setOf(1), 1 to setOf(0, 1, 2), 2 to setOf(3), 3 to setOf(0))
}

/**
 * A simulation-time check (type-system.md §1, 3d design: runts are asserted contract violations): the simulator
 * stops with `message` if `violated` is high at a clock edge. Only HandshakeLowering creates one, and only for the
 * simulator, so the compiler never sees it.
 */
data class SimulationAssertFunction(
    val message: String,
): PredefinedFunction(
    inputs = listOf(IO("violated", wire())),
    outputs = emptyList(),
)

/**
 * A layer-2 combinator's state (type-system.md §1, 3c design): `scan`, `fold` and `standing_scan` are islands
 * over their step function with one of these attached. Inputs, in order: `init` and `next` (the state, as
 * `width` flat bits), `fire`, `last`. Outputs: `current = in_lifecycle ? state : init`, and `in_lifecycle`
 * itself, which tells the island when the seed (`init`, a channel since 3d.1) is due. On `fire` it stores `next`
 * and sets `in_lifecycle` to `!last`, so the next lifecycle reads `init` again. Reset is on the read side, so
 * every register it lowers to resets to zero.
 */
data class AccumulatorFunction(
    val width: Int,
): PredefinedFunction(
    inputs = listOf(IO("init", wireVector(width)), IO("next", wireVector(width)), IO("fire", wire()), IO("last", wire())),
    outputs = listOf(IO("current", wireVector(width)), IO("in_lifecycle", wire())),
) {
    // Only init -> current: the state and the flag are registered. All-to-all would invent the loop
    // current -> step -> next -> accumulator -> current.
    override val combinationalPaths get() = mapOf(0 to setOf(0))
}
