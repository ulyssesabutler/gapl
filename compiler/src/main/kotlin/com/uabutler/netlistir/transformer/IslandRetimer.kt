package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.builder.util.WireInterfaceStructure
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.InputWireVectorGroup
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.OutputWireVectorGroup
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.transformer.util.ValidLatency
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LifecycleFlagQueueFunction
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.StageDelayFunction
import com.uabutler.netlistir.util.StageTrackerFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.util.PropagationDelay
import com.uabutler.util.Logger
import com.uabutler.util.Spacing
import java.math.BigInteger

/**
 * Stage 2d, steps 1 and 2 (type-system.md, "The 2d plan" and "Build order"): retiming for designs using a protocol,
 * run after [Flattener] has kept protocol'd modules' calls ([Flattener.keepProtocolBoundaries]).
 *
 * An island over a call has a register-free `@pure` callee. Retimed alone by [retimer] (the monolithic retimer,
 * whose virtual IO nodes give every input one lag and every output another), that module gains one latency L on
 * every input-to-output path, and the island's control takes depth L:
 *
 * - under `@valid`, its [ValidDelayFunction] delays `valid` and `last` by L;
 * - under `@ready_valid` (coercion B), its [IslandControlFunction] holds an L-stage `valid` pipeline and an
 *   `enable` that stalls the island as a whole;
 * - an accumulator's step under `@ready_valid` (step 2) is a loop closed by the accumulator's register, so its
 *   control takes one item per L + 1 cycles and stores the state as each leaves;
 * - coercion C (a `@valid` callee under `@ready_valid`, step 2) pipelines inside the callee, so its control's
 *   `enable` holds the callee - every `valid` delay line, pipelined island and `@valid` callee beneath it;
 * - an accumulator's step under `@valid` (step 3) is a loop too, taking L + 1 cycles per item, which the function's
 *   spacing must allow: `@valid(k)` needs every loop in it, and every `@valid(*)` callee's chosen k, to fit in k
 *   cycles (else [SpacingException]); `@valid(*)` takes the largest as its k ([Spacing.Chosen]). Coercion C spaces a
 *   callee's items by what it achieves, holding `ready` low in between.
 *
 * A pipelined callee that must stall gets an `island$$enable` port, on which each of its registers holds; so does a
 * `@valid` function beneath coercion C that holds a pipeline and has none yet. Every call to such a module drives
 * it: from the island's control, else from the caller's own `island$$enable`, else high.
 *
 * Only a module every one of whose calls is an island is retimed; a stage combinator's instantiations would collide
 * if their latencies differed, so they are left combinational, with a warning if they miss a target clock. Protocol'd modules themselves are never retimed. A
 * `@pure` root (a `@pure` function nothing protocol'd calls) is retimed as monolithic retiming always has.
 */
/** A `@valid` function's spacing cannot hold at the target clock; the message names each loop or callee and the ways out. */
class SpacingException(message: String) : Exception(message)

class IslandRetimer(private val retimer: Retimer) : Transformer {

    override fun transform(original: List<Module>): List<Module> {
        val modules = original.map { it.toMutableModule() }
        val byInvocation = modules.associateBy { it.invocation }
        val protocolModules = modules.filter(::isProtocolModule)
        val underCoercionC = underCoercionC(protocolModules, byInvocation)

        // Every call a protocol'd module makes, and those an island's control names.
        val calls = protocolModules.flatMap { module -> module.getBodyNodes().filterIsInstance<ModuleInvocationNode>() }
        val islandCalls = protocolModules.flatMap { module ->
            val names = controls(module).mapNotNull { it.island }.toSet()
            module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().filter { it.name() in names }
        }.toSet()
        val callsByCallee = calls.groupBy { it.invocation }
        val spacingCaps = spacingCaps(protocolModules)

        val latencies = mutableMapOf<Module.Invocation, Int>()
        val retimed = modules.map { module ->
            if (isProtocolModule(module)) return@map module
            val sites = callsByCallee[module.invocation].orEmpty()
            when {
                sites.isEmpty() -> retimer.retimeModule(module)
                sites.all { it in islandCalls } -> retimer.retimeModule(module).let {
                    val latency = latency(it)
                    // With no target clock, nothing is too slow: a @valid(k) loop's step that the minimum period would
                    // stretch past k cycles stays combinational, as it always was.
                    val cap = spacingCaps[module.invocation]
                    if (retimer.targetClockPeriod == null && cap != null && latency + 1 > cap) {
                        Logger.info { "Not retimed: ${module.invocation.gaplFunctionName} would need ${latency + 1} cycles per item, more than its loop's spacing $cap allows (give --retiming-clock-period)" }
                        latencies[module.invocation] = 0
                        return@let module
                    }
                    latencies[module.invocation] = latency
                    Logger.info { "Island ${module.invocation.gaplFunctionName}: latency $latency" }
                    it
                }
                else -> module.also {
                    Logger.info { "Not retimed: ${module.invocation.gaplFunctionName} is not only an island over a call (a @valid loop's step, a stage, a predicate, ...)" }
                    warnIfTooSlow(it)
                }
            }
        }
        val retimedByInvocation = retimed.associateBy { it.invocation }
        val pipelined = latencies.filterValues { it > 0 }.keys

        // Each island's control takes its callee's latency; a @valid loop is recorded for spacing.
        val loops = mutableMapOf<Module.Invocation, MutableList<Loop>>()
        protocolModules.forEach { module ->
            val callNodes = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { node ->
                val function = node.predefinedFunction
                val latency = function.island?.let { latencies[callNodes.getValue(it).invocation] } ?: return@forEach
                if (latency == 0) return@forEach
                when (function) {
                    is ValidDelayFunction -> {
                        replaceFunction(module, node, function.copy(depth = latency))
                        if (function.accumulator) {
                            val step = callNodes.getValue(function.island!!).invocation.gaplFunctionName
                            loops.getOrPut(module.invocation) { mutableListOf() } += Loop(step, latency)
                            Logger.info { "Loop over $step in ${module.invocation.gaplFunctionName}: one item per ${latency + 1} cycles" }
                        }
                    }
                    is IslandControlFunction -> {
                        replaceFunction(module, node, function.copy(depth = latency))
                        if (function.accumulator) {
                            Logger.info { "Loop over ${callNodes.getValue(function.island!!).invocation.gaplFunctionName} in ${module.invocation.gaplFunctionName}: one item per ${latency + 1} cycles" }
                        }
                    }
                    else -> {}
                }
            }
        }

        // @valid lanes that will share their loop's step (2d step 4) need their items a turn apart: a loop of that
        // interval in their caller, so a @valid(*) chooses at least that.
        val validLanes = LaneSharing.validLanes(protocolModules, underCoercionC)
        validLanes.forEach { lanes ->
            loops.getOrPut(lanes.caller) { mutableListOf() } += Loop("the lanes of ${lanes.function}, sharing their step", lanes.period - 1)
        }

        val spacings = resolveSpacings(protocolModules, loops)

        // Beneath coercion C, the @valid functions holding a pipeline - a delayed valid, a pipelined callee, or a
        // callee that does - must hold it while the island stalls.
        val held = mutableSetOf<Module.Invocation>()
        do {
            val before = held.size
            protocolModules.filter { it.invocation in underCoercionC && it.invocation !in held }.forEach { module ->
                val delays = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().any { (it.predefinedFunction as? ValidDelayFunction)?.depth?.let { d -> d > 0 } == true }
                val callees = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().map { it.invocation }
                if (delays || callees.any { it in pipelined || it in held }) held += module.invocation
            }
        } while (held.size != before)

        // Who needs an island$$enable: pipelined callees of a stalling control or of a held function, and held
        // functions. Added where missing; a stateful @valid function has one already.
        val needsEnable = mutableSetOf<Module.Invocation>()
        protocolModules.forEach { module ->
            val stalling = controls(module).filterIsInstance<IslandControlFunction>().mapNotNull { it.island }.toSet()
            module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().forEach { call ->
                if (call.invocation in pipelined && (call.name() in stalling || module.invocation in held)) needsEnable += call.invocation
            }
        }
        needsEnable += held
        val added = needsEnable.filter { invocation ->
            val module = retimedByInvocation.getValue(invocation)
            if (module.getInputNodes().any { it.name() == HandshakePorts.ENABLE }) return@filter false
            if (invocation in pipelined) addIslandEnable(module) else addEnableInputNode(module)
            true
        }.toSet()

        // Held functions' valid delay lines shift only on their island$$enable.
        held.forEach { invocation ->
            val module = retimedByInvocation.getValue(invocation) as MutableModule
            val enable = module.getInputNode(HandshakePorts.ENABLE).outputWires().single()
            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { node ->
                val function = node.predefinedFunction as? ValidDelayFunction ?: return@forEach
                if (function.depth == 0) return@forEach
                val replacement = replaceFunction(module, node, function.copy(held = true))
                module.connect(replacement.inputWires().last(), enable)
            }
        }

        // Wire every call to a module given an island$$enable, and point coercion C's at its control.
        protocolModules.forEach { module ->
            val ownEnable = module.getInputNodes().singleOrNull { it.name() == HandshakePorts.ENABLE }?.outputWires()?.single()
            val controlNodes = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>()
                .filter { (it.predefinedFunction as? IslandControlFunction)?.island != null }
            module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().forEach { call ->
                if (call.invocation !in needsEnable) return@forEach
                var control = controlNodes.singleOrNull { (it.predefinedFunction as IslandControlFunction).island == call.name() }
                val function = control?.predefinedFunction as IslandControlFunction?
                // Coercion C over a held callee: its control now advances the callee on enable, and spaces its items
                // by what the callee achieves, driving the callee's valids itself.
                if (control != null && function!!.pipelinedCallee && function.depth == 0) {
                    val spacing = spacings.achieved[call.invocation] ?: 1
                    control = replaceFunction(module, control, function.copy(depth = 1, spacing = spacing))
                    if (spacing > 1) spaceCallee(module, control, call)
                }
                val enableSink = if (call.invocation in added) addEnableInput(module, call)
                    else call.inputWireVectorGroups.single { it.identifier == HandshakePorts.ENABLE }.wires().single() as InputWire
                module.getConnectionForInputWireOrNull(enableSink)?.let { module.disconnect(enableSink) }
                val source = control?.let { it.outputWires()[(it.predefinedFunction as IslandControlFunction).enable] }
                    ?: ownEnable
                    ?: constantOne(module, "${call.name()}\$enable")
                module.connect(enableSink, source)
            }
        }
        // map_channels' lanes share their loops' pipelined steps (2d step 4).
        return sizeLatencyControl(LaneSharing.share(retimed, validLanes), held)
    }

    /**
     * Sizes what waits on a function's latency, once every depth is known (after lanes are shared), callees first so a
     * caller sees theirs: each `@valid` map_stages stage is delayed to its slowest sibling ([StageDelayFunction]), and
     * each map_lifecycles flag queue ([LifecycleFlagQueueFunction]) holds a flag for every inner lifecycle in flight
     * inside its function - under `@valid`, which cannot wait, all of them; under `@ready_valid`, enough not to slow
     * it. In a held function both move only on its `island$$enable`.
     */
    private fun sizeLatencyControl(modules: List<Module>, held: Set<Module.Invocation>): List<Module> {
        val current = modules.associateBy { it.invocation }.toMutableMap()
        val latency = ValidLatency { current[it] }
        fun isSized(node: Node) = node is PredefinedFunctionNode &&
            (node.predefinedFunction is LifecycleFlagQueueFunction || node.predefinedFunction is StageDelayFunction)

        val calleesFirst = mutableListOf<Module.Invocation>()
        fun post(invocation: Module.Invocation, seen: MutableSet<Module.Invocation>) {
            if (!seen.add(invocation)) return
            current[invocation]?.getBodyNodes()?.filterIsInstance<ModuleInvocationNode>()?.forEach { post(it.invocation, seen) }
            calleesFirst += invocation
        }
        val seen = mutableSetOf<Module.Invocation>()
        modules.forEach { post(it.invocation, seen) }

        calleesFirst.forEach { invocation ->
            val original = current.getValue(invocation)
            if (original.getBodyNodes().none(::isSized)) return@forEach
            val module = original as? MutableModule ?: original.toMutableModule().also { current[invocation] = it }
            val enable = if (invocation in held) module.getInputNodes().singleOrNull { it.name() == HandshakePorts.ENABLE }?.outputWires()?.single() else null
            fun source(node: PredefinedFunctionNode, group: Int) =
                module.getConnectionForInputWire(node.inputWireVectorGroups[group].wires().single() as InputWire).source
            fun replace(node: PredefinedFunctionNode, function: PredefinedFunction, isHeld: Boolean) {
                if (function == node.predefinedFunction) return
                val replacement = replaceFunction(module, node, function)
                if (isHeld) module.connect(replacement.inputWires().last(), enable!!)
            }
            fun sized(type: Class<*>) = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().filter { type.isInstance(it.predefinedFunction) }

            // Stages first: a lifted function may be a map_stages of this module's own.
            val delays = sized(StageDelayFunction::class.java)
            val stageLatency = delays.associateWith { node ->
                val valid = source(node, 0)
                val call = valid.parentWireVector.parentGroup.parentNode as? ModuleInvocationNode
                call?.let { latency.ofPort(it.invocation, valid.parentWireVector.parentGroup.identifier) } ?: 0
            }
            delays.groupBy { node -> trackerOf(module, node) ?: (node.predefinedFunction as StageDelayFunction).group }.values.forEach { stages ->
                val slowest = stages.maxOf { stageLatency.getValue(it) }
                stages.forEach { node ->
                    val function = node.predefinedFunction as StageDelayFunction
                    val depth = slowest - stageLatency.getValue(node)
                    if (depth > 0) Logger.info { "Stage ${function.stage} in ${invocation.gaplFunctionName}: delayed $depth to match its slowest sibling" }
                    replace(node, function.copy(depth = depth, held = enable != null && depth > 0), enable != null && depth > 0)
                }
            }

            sized(LifecycleFlagQueueFunction::class.java).forEach { node ->
                val function = node.predefinedFunction as LifecycleFlagQueueFunction
                val start = source(node, function.inValid)
                val through = latency.between(module, source(node, function.outValid)) { it === start } ?: 0
                val capacity = if (function.readyValid || through > 0) through + 1 else 0
                if (through > 0) Logger.info { "map_lifecycles in ${invocation.gaplFunctionName}: its function takes $through cycles, so its outer-last queue holds $capacity" }
                replace(node, function.copy(capacity = capacity, held = enable != null && capacity > 0), enable != null && capacity > 0)
            }
        }
        return modules.map { current.getValue(it.invocation) }
    }

    /** The output-side stage tracker a stage delay's `valid` is gated by - one per map_stages - or null. */
    private fun trackerOf(module: Module, delay: PredefinedFunctionNode): Node? =
        module.getConnectionsForOutputWire(delay.outputWires().first()).map { it.sink.parentWireVector.parentGroup.parentNode }
            .filterIsInstance<PredefinedFunctionNode>().filter { it.predefinedFunction is LogicalAndFunction }
            .flatMap { gate -> gate.inputWires().mapNotNull { module.getConnectionForInputWireOrNull(it)?.source?.parentWireVector?.parentGroup?.parentNode } }
            .firstOrNull { it is PredefinedFunctionNode && it.predefinedFunction is StageTrackerFunction }

    private data class Loop(val step: String, val latency: Int) {
        val interval get() = latency + 1
    }

    /**
     * What each `@valid` function achieves (cycles per item: its slowest loop, or `@valid` callee) and what it
     * requires of its callers (its slowest loop, or callee's spacing - declared, or chosen for `@valid(*)`). Checks
     * every `@valid(k)` against its requirement and gives every `@valid(*)` its own as [Spacing.Chosen].
     */
    private class Spacings(val achieved: Map<Module.Invocation, Int>)

    private fun resolveSpacings(protocolModules: List<MutableModule>, loops: Map<Module.Invocation, List<Loop>>): Spacings {
        val valid = protocolModules.filter { it.spacing != null }.associateBy { it.invocation }
        fun callees(module: Module) = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>()
            .map { it.invocation }.filter { it in valid }.distinct()
        fun loopInterval(invocation: Module.Invocation) = loops[invocation].orEmpty().maxOfOrNull { it.interval } ?: 1

        val achieved = mutableMapOf<Module.Invocation, Int>()
        fun achieved(invocation: Module.Invocation): Int = achieved[invocation] ?: run {
            (listOf(loopInterval(invocation)) + callees(valid.getValue(invocation)).map(::achieved)).max()
        }.also { achieved[invocation] = it }

        val contract = mutableMapOf<Module.Invocation, Int>()
        val problems = mutableListOf<String>()
        fun contract(invocation: Module.Invocation): Int = contract[invocation] ?: run {
            val module = valid.getValue(invocation)
            val name = invocation.gaplFunctionName
            val callees = callees(module).associateWith(::contract)
            when (val declared = module.spacing) {
                is Spacing.Fixed -> {
                    val k = declared.cycles
                    loops[invocation].orEmpty().filter { it.interval > k }.forEach { loop ->
                        problems += "the loop over ${loop.step} in $name takes ${loop.interval} cycles per item at clock " +
                            "period ${retimer.targetClockPeriodText}, but $name is ${spacingName(k)} - make $name @ready_valid, " +
                            "shorten ${loop.step}, lengthen the clock period, or declare @valid(${loop.interval}) (or @valid(*))"
                    }
                    callees.filter { (_, c) -> c > k }.forEach { (callee, c) ->
                        problems += "$name is ${spacingName(k)} but calls ${callee.gaplFunctionName}, which is @valid(*) and " +
                            "chose $c at clock period ${retimer.targetClockPeriodText} - declare @valid($c) or more on $name, or @valid(*)"
                    }
                    k
                }
                else -> (listOf(loopInterval(invocation)) + callees.values).max().also { k ->
                    module.spacing = Spacing.Chosen(k)
                    Logger.info { "$name is @valid(*): chose $k" }
                }
            }
        }.also { contract[invocation] = it }

        valid.keys.forEach { achieved(it); contract(it) }
        if (problems.isNotEmpty()) throw SpacingException(problems.distinct().joinToString("\n"))
        return Spacings(achieved)
    }

    /** For each `@valid(k)` loop's step, the smallest k among the loops it is the step of. */
    private fun spacingCaps(protocolModules: List<MutableModule>): Map<Module.Invocation, Int> = buildMap {
        protocolModules.forEach { module ->
            val k = (module.spacing as? Spacing.Fixed)?.cycles ?: return@forEach
            val calls = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().associateBy { it.name() }
            controls(module).filterIsInstance<ValidDelayFunction>().filter { it.accumulator }.forEach { loop ->
                val step = calls.getValue(loop.island!!).invocation
                put(step, minOf(k, get(step) ?: k))
            }
        }
    }

    private fun spacingName(k: Int) = if (k == 1) "@valid (one item per cycle)" else "@valid($k)"

    /** Warns when a module left unretimed cannot meet the target clock on its own. */
    private fun warnIfTooSlow(module: MutableModule) {
        val budget = retimer.logicBudget ?: return
        val delay = retimer.combinationalDelay(module)
        if (delay > budget) {
            Logger.warn {
                "${module.invocation.gaplFunctionName} is left combinational and needs a clock period of " +
                    "${PropagationDelay.nanoseconds(retimer.delay.periodFor(delay))} ns, more than " +
                    "${retimer.targetClockPeriodText}: only an island over a call is pipelined, not a combinator's function (trim_last's " +
                    "predicate, a stage)"
            }
        }
    }

    private fun controls(module: Module) = module.getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>()
        .map { it.predefinedFunction }
        .filter { it is ValidDelayFunction || it is IslandControlFunction }

    private val PredefinedFunction.island get() = when (this) {
        is ValidDelayFunction -> island
        is IslandControlFunction -> island
        else -> null
    }

    /**
     * The protocol'd modules a coercion-C island reaches: each `@valid` callee of a `@ready_valid` module, and every
     * protocol'd module beneath it.
     */
    private fun underCoercionC(protocolModules: List<MutableModule>, byInvocation: Map<Module.Invocation, MutableModule>): Set<Module.Invocation> {
        val readySuffix = HandshakePorts.ready("")
        fun hasReady(module: Module) = (module.getInputNodes() + module.getOutputNodes()).any { it.name().endsWith(readySuffix) }
        fun protocolCallees(module: Module) = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>()
            .mapNotNull { byInvocation[it.invocation] }.filter(::isProtocolModule)

        val found = mutableSetOf<Module.Invocation>()
        val queue = ArrayDeque(protocolModules.filter(::hasReady).flatMap(::protocolCallees).filter { !hasReady(it) })
        while (queue.isNotEmpty()) {
            val module = queue.removeFirst()
            if (found.add(module.invocation)) queue += protocolCallees(module)
        }
        return found
    }

    companion object {
        /**
         * The registers on every path from an input to an output of a retimed, once register-free module - the same
         * on every path, since its inputs share one lag and its outputs another. Checked: a mismatch means the module
         * was not register-free, or the retimer broke that guarantee. A path from a constant says nothing: registers
         * are never put on a literal's edges (`NetlistLeisersonCircuitConverter.isLiteralNode`), so an output driven
         * by constants alone has none.
         */
        fun latency(module: MutableModule): Int {
            // The registers on some path from an input to this wire, counted bit for bit; null if every path to it
            // starts at a constant.
            val counted = HashMap<OutputWire, Int?>()
            val registersBefore = DeepRecursiveFunction<OutputWire, Int?> { wire ->
                if (wire in counted) return@DeepRecursiveFunction counted[wire]
                val node = wire.parentWireVector.parentGroup.parentNode
                val inputs = node.inputWires()
                val result = when {
                    node is InputNode -> 0
                    inputs.isEmpty() -> null
                    node is PredefinedFunctionNode && node.predefinedFunction.isRegister ->
                        callRecursive(module.getConnectionForInputWire(inputs[node.outputWires().indexOf(wire)]).source)
                            ?.plus(1)
                    else -> {
                        var found: Int? = null
                        for (input in inputs) {
                            found = callRecursive(module.getConnectionForInputWire(input).source)
                            if (found != null) break
                        }
                        found
                    }
                }
                counted[wire] = result
                result
            }

            val latencies = module.getOutputNodes().flatMap { output ->
                output.inputWires().map { sink -> module.getConnectionForInputWire(sink).source }
            }.mapNotNull { source -> registersBefore(source) }.toSet()
            check(latencies.size <= 1) {
                "${module.invocation.gaplFunctionName}: paths of different latencies $latencies after island retiming - " +
                    "the island was not register-free, or retiming broke its IO lags; a compiler bug"
            }
            return latencies.singleOrNull() ?: 0
        }

        /**
         * Replaces [node]'s function by [function], whose ports extend its own (the same ones first, in order),
         * keeping its connections. Returns the new node.
         */
        fun replaceFunction(module: MutableModule, node: PredefinedFunctionNode, function: PredefinedFunction): PredefinedFunctionNode {
            val sources = node.inputWires().map { module.getConnectionForInputWire(it).source }
            val sinks = node.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            node.inputWires().forEach { module.disconnect(it) }
            sinks.flatten().forEach { module.disconnect(it) }
            module.removeNode(node)

            val replacement = PredefinedFunctionNode(
                identifier = node.name(),
                parentModule = module,
                inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = function,
            )
            replacement.origin = node.origin ?: node
            module.addBodyNode(replacement)
            replacement.inputWires().zip(sources).forEach { (wire, source) -> module.connect(wire, source) }
            replacement.outputWires().zip(sinks).forEach { (wire, targets) -> targets.forEach { module.connect(it, wire) } }
            return replacement
        }

        /** Gives a pipelined island module an `island$$enable` input that every one of its registers holds on. */
        private fun addIslandEnable(module: MutableModule) {
            val input = InputNode(
                identifier = HandshakePorts.ENABLE,
                parentModule = module,
                outputWireVectorGroupsBuilder = { n -> listOf(OutputWireVectorGroup(HandshakePorts.ENABLE, n, WireInterfaceStructure)) },
            )
            module.addInputNode(input)
            val enable = input.outputWires().single()

            module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().forEach { register ->
                val function = register.predefinedFunction as? RegisterFunction ?: return@forEach
                val next = register.inputWires()
                val sources = next.map { module.getConnectionForInputWire(it).source }
                next.forEach { module.disconnect(it) }
                // enable ? next : current, the whole register at once: inputs are the selector, then case 0, case 1.
                val mux = MuxFunction(function.storageStructure, 2, 1)
                val node = PredefinedFunctionNode(
                    identifier = "${register.name()}\$hold",
                    parentModule = module,
                    inputWireVectorGroupsBuilder = { n -> mux.inputs.map { it.toInputWireVectorGroup(n) } },
                    outputWireVectorGroupsBuilder = { n -> mux.outputs.map { it.toOutputWireVectorGroup(n) } },
                    predefinedFunction = mux,
                )
                node.origin = register.origin ?: register
                module.addBodyNode(node)
                val inputs = node.inputWires()
                module.connect(inputs[0], enable)
                register.outputWires().forEachIndexed { i, current -> module.connect(inputs[1 + i], current) }
                sources.forEachIndexed { i, source -> module.connect(inputs[1 + next.size + i], source) }
                next.zip(node.outputWires()).forEach { (sink, held) -> module.connect(sink, held) }
            }
        }

        /** Gives a held `@valid` function an `island$$enable` input; its delay lines are switched to it separately. */
        private fun addEnableInputNode(module: MutableModule) {
            module.addInputNode(InputNode(
                identifier = HandshakePorts.ENABLE,
                parentModule = module,
                outputWireVectorGroupsBuilder = { n -> listOf(OutputWireVectorGroup(HandshakePorts.ENABLE, n, WireInterfaceStructure)) },
            ))
        }

        /** Rebuilds [call] with one more input, its callee's new `island$$enable`; returns that input. */
        private fun addEnableInput(module: MutableModule, call: ModuleInvocationNode): InputWire {
            val sources = call.inputWires().map { module.getConnectionForInputWire(it).source }
            val sinks = call.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
            call.inputWires().forEach { module.disconnect(it) }
            sinks.flatten().forEach { module.disconnect(it) }
            module.removeNode(call)

            val replacement = ModuleInvocationNode(
                identifier = call.name(),
                parentModule = module,
                inputWireVectorGroupsBuilder = { n ->
                    call.inputWireVectorGroups.map { InputWireVectorGroup(it.identifier, n, it.gaplStructure) } +
                        InputWireVectorGroup(HandshakePorts.ENABLE, n, WireInterfaceStructure)
                },
                outputWireVectorGroupsBuilder = { n -> call.outputWireVectorGroups.map { OutputWireVectorGroup(it.identifier, n, it.gaplStructure) } },
                invocation = call.invocation,
            )
            replacement.origin = call.origin ?: call
            module.addBodyNode(replacement)
            replacement.inputWires().zip(sources).forEach { (wire, source) -> module.connect(wire, source) }
            replacement.outputWires().zip(sinks).forEach { (wire, targets) -> targets.forEach { module.connect(it, wire) } }
            return replacement.inputWires().last()
        }

        /**
         * Points a coercion-C callee's input valids at its spaced control's `callee_valid`s: each valid port is matched
         * to the control input driven by the same channel valid.
         */
        private fun spaceCallee(module: MutableModule, control: PredefinedFunctionNode, call: ModuleInvocationNode) {
            val function = control.predefinedFunction as IslandControlFunction
            val validSuffix = HandshakePorts.valid("")
            call.inputWireVectorGroups.filter { it.identifier.endsWith(validSuffix) }.forEach { group ->
                val sink = group.wires().single() as InputWire
                val source = module.getConnectionForInputWire(sink).source
                val input = (0 until function.inputCount).single { module.getConnectionForInputWire(control.inputWires()[function.inValid(it)]).source == source }
                module.disconnect(sink)
                module.connect(sink, control.outputWires()[function.calleeValid(input)])
            }
        }

        private fun constantOne(module: MutableModule, name: String): OutputWire {
            val one = LiteralFunction(1, BigInteger.ONE)
            val node = PredefinedFunctionNode(
                identifier = name,
                parentModule = module,
                inputWireVectorGroupsBuilder = { emptyList() },
                outputWireVectorGroupsBuilder = { n -> one.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = one,
            )
            module.addBodyNode(node)
            return node.outputWires().single()
        }
    }
}
