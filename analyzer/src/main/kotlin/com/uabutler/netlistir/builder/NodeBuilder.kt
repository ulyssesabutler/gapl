package com.uabutler.netlistir.builder

import com.uabutler.ast.node.FunctionInstantiationGenericParameterValueNode
import com.uabutler.ast.node.InstantiationNode
import com.uabutler.ast.node.ProtocolAnnotationNode
import com.uabutler.ast.node.functions.FunctionDefinitionNode
import com.uabutler.ast.node.functions.circuits.*
import com.uabutler.ast.node.staticexpressions.DatatypeComparisonStaticExpressionNode
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.DiagnosticsCollector
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.netlistir.builder.util.*
import com.uabutler.netlistir.netlist.*
import com.uabutler.netlistir.util.AccumulatorFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.LogicalAndFunction
import com.uabutler.netlistir.util.LogicalNotFunction
import com.uabutler.netlistir.util.LogicalOrFunction
import com.uabutler.netlistir.util.PredefinedFunction
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LazyForkFunction
import com.uabutler.netlistir.util.BitwiseAndFunction
import com.uabutler.netlistir.util.BitwiseOrFunction
import com.uabutler.netlistir.util.StageTrackerFunction
import com.uabutler.netlistir.util.ChannelBufferFunction
import com.uabutler.netlistir.util.RamFifoFunction
import com.uabutler.netlistir.util.LifecycleFlagQueueFunction
import com.uabutler.netlistir.util.StageDelayFunction
import com.uabutler.netlistir.util.DropFrontFunction
import com.uabutler.netlistir.util.SpliceFunction
import com.uabutler.netlistir.util.RegroupFunction
import com.uabutler.netlistir.util.TrimLastFunction
import com.uabutler.netlistir.util.TakeFrontFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.util.AnonymousIdentifierGenerator
import com.uabutler.util.ChannelArrays
import com.uabutler.util.PredefinedFunctionNames
import com.uabutler.util.Protocol
import com.uabutler.util.Spacing
import java.math.BigInteger

class NodeBuilder(
    val programContext: ProgramContext,
    val moduleInstantiationTracker: ModuleInstantiationTracker,
    val module: MutableModule,
    val functionDefinitionAstNode: FunctionDefinitionNode,
    val interfaceValuesContext: Map<String, InterfaceStructure>,
    val parameterValuesContext: Map<String, ParameterValue<*>>,
    val diagnosticsCollector: DiagnosticsCollector,
) {
    val inputAstNodes = functionDefinitionAstNode.inputFunctionIO
    val outputAstNodes = functionDefinitionAstNode.outputFunctionIO
    val bodyAstNodes = functionDefinitionAstNode.statements

    val netlistNodes = mutableMapOf<String, Node>()

    // Declaration span of each node, recorded at creation time - used to give undriven-wire
    // diagnostics a precise location without storing anything on the Node/Module IR types
    // themselves (which would go stale once transformers start relocating nodes across modules).
    // Not private: ModuleBuilder pulls this out after buildNodesIntoModule() finishes and merges
    // it into a program-wide map, since the combinational-loop check runs across every built
    // module, after this NodeBuilder instance is otherwise done.
    val nodeSpans = mutableMapOf<Node, SourceSpan>()

    private fun createInputNode(
        identifier: String,
        outputWireVectorGroupsBuilder: (Node) -> List<OutputWireVectorGroup>,
    ) = InputNode(
        identifier = identifier,
        parentModule = module,
        outputWireVectorGroupsBuilder = outputWireVectorGroupsBuilder,
    ).also { netlistNodes[it.name()] = it }.also { module.addInputNode(it) }

    private fun createOutputNode(
        identifier: String,
        inputWireVectorGroupsBuilder: (Node) -> List<InputWireVectorGroup>,
    ) = OutputNode(
        identifier = identifier,
        parentModule = module,
        inputWireVectorGroupsBuilder = inputWireVectorGroupsBuilder,
    ).also { netlistNodes[it.name()] = it }.also { module.addOutputNode(it) }

    private fun createModuleInvocationNode(
        identifier: String,
        inputWireVectorGroupsBuilder: (Node) -> List<InputWireVectorGroup>,
        outputWireVectorGroupsBuilder: (Node) -> List<OutputWireVectorGroup>,
        invocation: Module.Invocation,
    ) = ModuleInvocationNode(
        identifier = identifier,
        parentModule = module,
        inputWireVectorGroupsBuilder = inputWireVectorGroupsBuilder,
        outputWireVectorGroupsBuilder = outputWireVectorGroupsBuilder,
        invocation = invocation,
    ).also { netlistNodes[it.name()] = it }.also { module.addBodyNode(it) }

    private fun createPredefinedFunctionNode(
        identifier: String,
        inputWireVectorGroupsBuilder: (Node) -> List<InputWireVectorGroup>,
        outputWireVectorGroupsBuilder: (Node) -> List<OutputWireVectorGroup>,
        predefinedFunction: PredefinedFunction,
    ) = PredefinedFunctionNode(
        identifier = identifier,
        parentModule = module,
        inputWireVectorGroupsBuilder = inputWireVectorGroupsBuilder,
        outputWireVectorGroupsBuilder = outputWireVectorGroupsBuilder,
        predefinedFunction = predefinedFunction,
    ).also { netlistNodes[it.name()] = it }.also { module.addBodyNode(it) }

    private fun createPassThroughNode(
        identifier: String,
        // TODO: We need some way to represent the interface that will be the same on both sides
        //   For now, the user is just going to pinky promise they're the same
        inputWireVectorGroupsBuilder: (Node) -> List<InputWireVectorGroup>,
        outputWireVectorGroupsBuilder: (Node) -> List<OutputWireVectorGroup>,
    ) = PassThroughNode(
        identifier = identifier,
        parentModule = module,
        inputWireVectorGroupsBuilder = inputWireVectorGroupsBuilder,
        outputWireVectorGroupsBuilder = outputWireVectorGroupsBuilder,
    ).also { netlistNodes[it.name()] = it }.also { module.addBodyNode(it) }

    private fun buildInputWireVectorGroups(
        structure: InterfaceStructure,
        parent: Node,
    ) = InputWireVectorGroup(
        identifier = "only",
        parentNode = parent,
        structure = structure,
    )

    private fun buildOutputWireVectorGroups(
        structure: InterfaceStructure,
        parent: Node,
    ) = OutputWireVectorGroup(
        identifier = "only",
        parentNode = parent,
        structure = structure,
    )

    private val functionName = functionDefinitionAstNode.identifier.value
    private val protocol = functionDefinitionAstNode.protocol

    /**
     * Every island this function creates - a call coercing a @pure callee into this function's
     * protocol - with its call site. Islands must be register-free, which can only be checked once the
     * callee (and everything it calls) is built, so ModuleBuilder checks these after the build loop.
     */
    val islands = mutableListOf<Pair<Module.Invocation, SourceSpan>>()

    /*
     * Layer-2 datatypes (type-system.md §4). Each channel group with a known datatype is recorded here: ports,
     * a callee's ports, `declare d: <datatype>` nodes. A group with none (a declared interface, a primitive's
     * port, a lowered call) is a single beat of its structure.
     */
    private val groupDatatypes = java.util.IdentityHashMap<WireVectorGroup<*>, Datatype>()

    private class PortDatatype(val name: String, val datatype: Datatype, val isInput: Boolean, val span: SourceSpan)
    private val portDatatypes = mutableListOf<PortDatatype>()

    // The ports with each channel array expanded into its elements (ProgramContext.portElements); a port of one
    // channel is one element, named as written.
    private val inputPorts by lazy { programContext.portElements(functionName, inputAstNodes, parameterValuesContext) }
    private val outputPorts by lazy { programContext.portElements(functionName, outputAstNodes, parameterValuesContext) }

    // Every channel array in the body - ports and `declare`s - by name: its elements' node names, in order.
    private val channelArrays = mutableMapOf<String, List<String>>()

    fun buildNodesIntoModule() {
        diagnosticsBeforeBuild = diagnosticsCollector.diagnostics().size
        validateInputCount()
        buildInputNodes()
        buildOutputNodes()
        validatePortDatatypes()
        buildHandshakePorts()
        buildBodyNodes()
        wireChannels()
        validateWiresConnected()
    }

    /*
     * Layer-3 handshake plumbing for a protocol'd body (type-system.md §5). A *channel* is an output group
     * of an input port or a call: it drives one `valid` and, under @ready_valid, listens to one `ready`. A
     * *sink* is a call's input or an output port: it takes a `valid` and, under @ready_valid, drives a
     * `ready`. During the build each call records which of its groups are sinks and sources (see
     * recordChannels); once the body is built, wireChannels inserts each island's control, traces every
     * sink back to the channel(s) feeding it through declared nodes, and wires the handshake:
     *
     * - a sink fed by more than one channel is a join written as plain wiring, which only an island may do;
     * - under @ready_valid a channel must reach exactly one sink: more is an implicit fork (forks must be
     *   explicit), none leaves its `ready` undriven. Under @valid there is no `ready`, so a channel may
     *   reach any number of sinks, including none.
     */

    private var diagnosticsBeforeBuild = 0

    // HandshakePorts.ENABLE, for a @valid function holding state: gates every accumulator's fire here, and is
    // passed to every stateful @valid callee.
    private var enable: OutputWire? = null

    // `lasts` holds a channel's `last` flags by depth (one per stream level; empty if none), wired along
    // exactly valid's path. A sink's `lasts[d]` are the wires driven by its source's depth-d flag.
    // `alwaysValid` marks a @valid island with no inputs - a constant.
    private class ChannelSource(
        val description: String,
        val span: SourceSpan,
        val valid: OutputWire,
        val ready: InputWire?,
        val lasts: List<OutputWire> = emptyList(),
        val alwaysValid: Boolean = false,
    )
    // `seedOf` names the combinator whose seed this is: under @valid it may only be fed by a constant, since
    // anything else would be a join (type-system.md §1, "Seeds are channels again").
    private class ChannelSink(
        val groups: List<InputWireVectorGroup>,
        val valids: List<InputWire>,
        val ready: OutputWire?,
        val description: String,
        val lasts: List<List<InputWire>> = emptyList(),
        val seedOf: String? = null,
    )

    /** Every channel's handshake, by the output group carrying its data. */
    private val channelSources = mutableMapOf<OutputWireVectorGroup, ChannelSource>()
    private val channelSinks = mutableListOf<ChannelSink>()

    // An island's data groups and call site. `calleeValids` is set for a @valid callee inside @ready_valid
    // (coercion C): the callee's own valid ports, by data group name. `lastCount` is set for an island over a
    // stream channel (`map`, or a fork of one): its one input's `last` flags pass to every output.
    // `accumulator` is set for scan / fold / standing_scan - see AccumulatorHooks.
    private class ChannelIsland(
        val inputs: List<InputWireVectorGroup>,
        val outputs: List<OutputWireVectorGroup>,
        val span: SourceSpan,
        val calleeValids: Map<String, WireVectorGroup<*>>? = null,
        val lastCount: Int = 0,
        val accumulator: AccumulatorHooks? = null,
    )

    /*
     * How an accumulating combinator's island meets its channels. Its one input is the beat channel; the seed,
     * `seed`, is a second channel consumed only at a lifecycle's first beat (`inLifecycle` low). `fire` is driven
     * with the island's fire (its input's valid under @valid; valid && ready under @ready_valid). `lastSink`
     * receives the input channel's `last` (null for standing_scan, whose input has none) and `lastSources` are the
     * flags its first output presents (scan's output keeps the input's `last`). `producedWhen` holds, per output,
     * null for one that emits on every fire, or the input's `last` for one that emits only at a lifecycle's end
     * (fold's result, scan's `final`); `validSink` / `validSource` carry the input's valid to qualify them.
     * `accumulatorLast` is the accumulator's `last` input, wired from `stepLast` (the entering beat's `last`, or 0)
     * - directly under @valid, through the control under @ready_valid, which delays it once the step is pipelined.
     */
    private class AccumulatorHooks(
        val seed: InputWireVectorGroup,
        val seedOf: String,
        val inLifecycle: OutputWire,
        val fire: InputWire,
        val lastSink: InputWire?,
        val lastSources: List<OutputWire>,
        val stepLast: OutputWire,
        val accumulatorLast: InputWire,
        val producedWhen: List<OutputWire?>,
        val validSink: InputWire,
        val validSource: OutputWire,
    )
    private val channelIslands = mutableListOf<ChannelIsland>()

    // fork_lazy calls: the input group and the branch groups.
    /*
     * A map_lifecycles call, applied once the body's channels exist (wireChannels): F's input sink and output
     * sources were built with F's own `last` flags, so each gets the outer flags prepended - the input's depth 0
     * goes into `outerFlags`' relay, and out of a LifecycleFlagQueueFunction as depth 0 of the output, on the beat
     * ending the inner lifecycle that entered with it (type-system.md §1, 3c design; 2d gave F latency).
     */
    private class Lift(val input: InputWireVectorGroup, val outputs: List<OutputWireVectorGroup>, val outerFlags: List<Pair<InputWire, OutputWire>>, val span: SourceSpan)
    private val lifts = mutableListOf<Lift>()

    private class LazyFork(val input: InputWireVectorGroup, val branches: List<OutputWireVectorGroup>, val span: SourceSpan, val lastCount: Int)
    private val lazyForks = mutableListOf<LazyFork>()

    // The single wire of a one-bit control port, by IO index.
    private fun inputBit(node: Node, index: Int): InputWire = node.inputWireVectorGroups[index].wires().single()
    private fun outputBit(node: Node, index: Int): OutputWire = node.outputWireVectorGroups[index].wires().single()

    // The function's own handshake ports (HandshakePorts), created in the same order as its signature.
    private fun buildHandshakePorts() {
        if (protocol == Protocol.PURE) return
        val readyValid = protocol == Protocol.READY_VALID

        fun inputPort(name: String, span: SourceSpan) =
            createInputNode(name) { node -> listOf(buildOutputWireVectorGroups(WireInterfaceStructure, node)) }.also { nodeSpans[it] = span }
        fun outputPort(name: String, span: SourceSpan) =
            createOutputNode(name) { node -> listOf(buildInputWireVectorGroups(WireInterfaceStructure, node)) }.also { nodeSpans[it] = span }

        val inputValids = inputPorts.associate { it.name to inputPort(HandshakePorts.valid(it.name), it.ast.span) }
        val outputValids = outputPorts.associate { it.name to outputPort(HandshakePorts.valid(it.name), it.ast.span) }
        val lastCounts = portDatatypes.associate { it.name to it.datatype.lastCount }
        val inputLasts = inputPorts.associate { port ->
            port.name to (0 until lastCounts.getValue(port.name)).map { inputPort(HandshakePorts.last(port.name, it), port.ast.span) }
        }
        val outputLasts = outputPorts.associate { port ->
            port.name to (0 until lastCounts.getValue(port.name)).map { outputPort(HandshakePorts.last(port.name, it), port.ast.span) }
        }
        if (programContext.needsEnable(functionName)) {
            enable = inputPort(HandshakePorts.ENABLE, functionDefinitionAstNode.span).outputWires().single()
        }
        val outputReadys = if (readyValid) outputPorts.associate { it.name to inputPort(HandshakePorts.ready(it.name), it.ast.span) } else emptyMap()
        val inputReadys = if (readyValid) inputPorts.associate { it.name to outputPort(HandshakePorts.ready(it.name), it.ast.span) } else emptyMap()

        inputPorts.forEach { port ->
            val name = port.name
            channelSources[module.getInputNode(name).outputWireVectorGroups.single()] = ChannelSource(
                description = port.display,
                span = port.ast.span,
                valid = inputValids.getValue(name).outputWires().single(),
                ready = inputReadys[name]?.inputWires()?.single(),
                lasts = inputLasts.getValue(name).map { it.outputWires().single() },
            )
        }
        outputPorts.forEach { port ->
            val name = port.name
            channelSinks += ChannelSink(
                groups = module.getOutputNode(name).inputWireVectorGroups,
                valids = listOf(outputValids.getValue(name).inputWires().single()),
                ready = outputReadys[name]?.outputWires()?.single(),
                description = "output '${port.display}'",
                lasts = outputLasts.getValue(name).map { listOf(it.inputWires().single()) },
            )
        }
    }

    private fun wireChannels() {
        if (protocol == Protocol.PURE) return

        channelIslands.forEach { island ->
            when (protocol) {
                Protocol.VALID -> wireValidIsland(island)
                else -> wireReadyValidIsland(island)
            }
        }
        lazyForks.forEach { fork ->
            val control = createHandshakeNode(LazyForkFunction(fork.branches.size), fork.span)
            val relays = lastRelays(fork.lastCount, fork.span)
            channelSinks += ChannelSink(listOf(fork.input), listOf(inputBit(control, 0)), outputBit(control, 0), "the input of fork_lazy", relays.map { listOf(it.first) })
            fork.branches.forEachIndexed { k, branch ->
                channelSources[branch] = ChannelSource(describe(branch), fork.span, outputBit(control, 1 + k), inputBit(control, 1 + k), relays.map { it.second })
            }
        }

        // In call order, so an inner lift's flag lands inside an outer one's.
        lifts.forEach(::applyLift)

        val consumers = mutableMapOf<ChannelSource, MutableList<ChannelSink>>()
        val joined = mutableSetOf<ChannelSource>() // already reported as part of a join: not also "unconsumed"
        channelSinks.forEach { sink ->
            val sources = sink.groups
                .flatMap { it.wires() }
                .mapNotNull { sourceChannelOf(it) }
                .mapNotNull { channelSources[it] }
                .distinctBy { it.valid } // one island's outputs share a valid under @valid: not a join

            when {
                sources.size > 1 -> {
                    diagnosticsCollector.reportError(
                        BuilderDiagnosticKind.ImplicitJoin(functionName, sink.description, sources.size),
                        nodeSpans[sink.groups.first().parentNode] ?: functionDefinitionAstNode.span,
                    )
                    joined += sources
                }
                sources.size == 1 -> {
                    if (sink.seedOf != null && protocol == Protocol.VALID && !sources.single().alwaysValid) {
                        diagnosticsCollector.reportError(
                            BuilderDiagnosticKind.JoinInValidFunction(functionName, sink.seedOf, 2),
                            nodeSpans[sink.groups.first().parentNode] ?: functionDefinitionAstNode.span,
                        )
                    }
                    sink.valids.forEach { module.connect(it as InputWire, sources.single().valid) }
                    // Datatype checks give both sides the same flags; a mismatch was already reported.
                    sources.single().lasts.forEachIndexed { depth, last ->
                        sink.lasts.getOrNull(depth)?.forEach { module.connect(it, last) }
                    }
                    consumers.getOrPut(sources.single()) { mutableListOf() } += sink
                }
                // No source: the data itself is undriven, which validateWiresConnected reports.
            }
        }

        if (protocol != Protocol.READY_VALID) return
        // A call already reported as illegal records no sinks, so its input channels would look unconsumed.
        val hasEarlierErrors = diagnosticsCollector.diagnostics().size > diagnosticsBeforeBuild
        channelSources.values.distinct().filter { it !in joined }.forEach { source ->
            val sinks = consumers[source].orEmpty()
            when (sinks.size) {
                0 -> if (!hasEarlierErrors) diagnosticsCollector.reportError(BuilderDiagnosticKind.UnconsumedChannel(functionName, source.description), source.span)
                1 -> module.connect(source.ready!!, sinks.single().ready!!)
                else -> diagnosticsCollector.reportError(
                    BuilderDiagnosticKind.ImplicitFork(functionName, source.description, sinks.size), source.span,
                )
            }
        }
    }

    // A @valid island's valid, and its `last` flags, pass through a ValidDelayFunction - depth 0 until retiming
    // sets it. An island with no inputs (a constant) is always valid. A feed-forward island over a call names
    // that call, so the compiler's island retiming can find the module whose latency the delay must match.
    private fun wireValidIsland(island: ChannelIsland) {
        // More than one input is a join, already reported by validateNoJoin - nothing to wire.
        if (island.inputs.size > 1) return

        val hooks = island.accumulator
        // An island over a call names it, so island retiming can delay valid to match (2d): a coercion's first
        // port is its call's; an accumulator's outputs are its step's.
        val call = (island.inputs.map { it.parentNode } + island.outputs.map { it.parentNode }).let { nodes ->
            if (hooks != null) nodes.filterIsInstance<ModuleInvocationNode>().firstOrNull() else nodes.firstOrNull() as? ModuleInvocationNode
        }
        val delayFunction = ValidDelayFunction(depth = 0, lastCount = island.lastCount, island = call?.name(), accumulator = hooks != null)
        val delay = createHandshakeNode(delayFunction, island.span)
        val valid = delay.outputWires()[0]
        val relays = List(island.lastCount) { delay.inputWires()[1 + it] to delay.outputWires()[1 + it] }
        // The item's `last` as it leaves the step: what the accumulator stores with, and what says a fold's result
        // (or a scan's `final`) is produced. Every `producedWhen` is the step's `last`.
        val leavingLast = hooks?.let {
            module.connect(delay.inputWires()[delayFunction.accumulatorLast] as InputWire, it.stepLast)
            delay.outputWires()[delayFunction.accumulatorLast]
        }
        // No stalls, so every valid beat fires - unless this function is frozen (an island in @ready_valid).
        hooks?.let { module.connect(it.fire, enable?.let { frozen -> andGate(valid, frozen, island.span) } ?: valid) }
        hooks?.let { module.connect(it.accumulatorLast, leavingLast!!) }
        island.outputs.forEachIndexed { o, output ->
            val producedWhen = hooks?.producedWhen?.get(o)?.let { leavingLast!! }
            channelSources[output] = ChannelSource(
                description = describe(output),
                span = island.span,
                valid = producedWhen?.let { andGate(valid, it, island.span) } ?: valid,
                ready = null,
                lasts = relays.map { it.second }.ifEmpty { if (o == 0 && hooks?.lastSources.orEmpty().isNotEmpty()) listOf(leavingLast!!) else emptyList() },
                alwaysValid = island.inputs.isEmpty(),
            )
        }

        if (island.inputs.isEmpty()) {
            val one = createHandshakeNode(LiteralFunction(1, BigInteger.ONE), island.span)
            module.connect(delay.inputWires()[0], one.outputWires().single())
        } else {
            channelSinks += ChannelSink(
                island.inputs, listOfNotNull(delay.inputWires()[0], hooks?.validSink), ready = null, description = "an island's input",
                lasts = relays.map { listOf(it.first) }.ifEmpty { listOfNotNull(hooks?.lastSink).map { listOf(it) } },
            )
        }
        // The seed: a constant, so always valid - nothing to wait for (wireChannels rejects anything else).
        hooks?.let { channelSinks += ChannelSink(listOf(it.seed), emptyList(), ready = null, description = "the seed of ${it.seedOf}", seedOf = it.seedOf) }
    }

    // A @ready_valid island's control (IslandControlFunction): a join over its inputs, an eager fork over its
    // outputs. For a @valid callee (coercion C) the callee's own valids also see the input's valid, and the
    // control learns which outputs it produced from the callee's output valids; a stream port's `last` goes
    // into the callee and comes out of it the same way.
    //
    // An accumulator's seed is the control's second input, needed only at a lifecycle's first beat: it counts as
    // valid while the lifecycle is under way, and is taken (ready) only by the fire that starts one.
    private fun wireReadyValidIsland(island: ChannelIsland) {

        val hooks = island.accumulator
        val inputCount = island.inputs.size + (if (hooks != null) 1 else 0)
        // An island over a call names it (coercion B, C or an accumulator's step), so island retiming can pipeline
        // the control to match (2d). A coercion's first port is its call's; an accumulator's outputs are its step's.
        val call = (island.inputs.map { it.parentNode } + island.outputs.map { it.parentNode }).let { nodes ->
            if (hooks != null) nodes.filterIsInstance<ModuleInvocationNode>().firstOrNull() else nodes.firstOrNull() as? ModuleInvocationNode
        }
        val function = IslandControlFunction(
            inputCount, island.outputs.size, producedByCallee = island.calleeValids != null || hooks != null,
            lastCount = island.lastCount,
            island = call?.name(),
            accumulator = hooks != null,
        )
        val control = createHandshakeNode(function, island.span)
        // The `last` flags ride through the control, which delays them alongside valid once pipelined.
        val relays = List(island.lastCount) { inputBit(control, function.lastIn(it)) to outputBit(control, function.lastOut(it)) }
        // The accumulator stores as an item leaves (at depth 0, its fire), with that item's `last`.
        hooks?.let {
            module.connect(it.fire, outputBit(control, function.store))
            module.connect(inputBit(control, function.accumulatorLastIn), it.stepLast)
            module.connect(it.accumulatorLast, outputBit(control, function.accumulatorLastOut))
        }
        // Coercion C freezes the callee: its state advances only on beats this island accepts.
        island.calleeValids?.get(HandshakePorts.ENABLE)?.let { module.connect(it.wires().single() as InputWire, outputBit(control, function.inReady(0))) }

        island.inputs.forEachIndexed { i, input ->
            val calleeValid = island.calleeValids?.get(HandshakePorts.valid(input.identifier))?.wires()?.single()
            channelSinks += ChannelSink(
                groups = listOf(input),
                valids = listOfNotNull(inputBit(control, function.inValid(i)), calleeValid as InputWire?, hooks?.validSink),
                ready = outputBit(control, function.inReady(i)),
                description = "an island's input",
                lasts = relays.map { listOf(it.first) }
                    .ifEmpty { calleeLasts(island.calleeValids, input.identifier).map { listOf(it as InputWire) } }
                    .ifEmpty { listOfNotNull(hooks?.lastSink).map { listOf(it) } },
            )
        }

        // The seed: valid enough once the lifecycle has started; taken by the fire that starts one.
        val seedPresent = hooks?.let {
            val seedIndex = island.inputs.size
            val (seedValidSink, seedValid) = bitRelay(island.span)
            val notStarted = createHandshakeNode(LogicalNotFunction, island.span).also { gate -> module.connect(gate.inputWires().single(), it.inLifecycle) }
            val seedReady = andGate(outputBit(control, function.inReady(seedIndex)), notStarted.outputWires().single(), island.span)
            val present = createHandshakeNode(LogicalOrFunction, island.span).also { gate ->
                module.connect(gate.inputWires()[0], seedValid)
                module.connect(gate.inputWires()[1], it.inLifecycle)
            }.outputWires().single()
            module.connect(inputBit(control, function.inValid(seedIndex)), present)
            channelSinks += ChannelSink(listOf(it.seed), listOf(seedValidSink), seedReady, "the seed of ${it.seedOf}", seedOf = it.seedOf)
            present
        }

        island.outputs.forEachIndexed { o, output ->
            island.calleeValids?.let { valids ->
                module.connect(inputBit(control, function.produced(o)), valids.getValue(HandshakePorts.valid(output.identifier)).wires().single() as OutputWire)
            }
            // An accumulator's output is produced when the beat and the seed are both there - and, for one that
            // emits at a lifecycle's end, only on the last beat.
            hooks?.let {
                val present = andGate(it.validSource, seedPresent!!, island.span)
                module.connect(inputBit(control, function.produced(o)), it.producedWhen[o]?.let { last -> andGate(present, last, island.span) } ?: present)
            }
            channelSources[output] = ChannelSource(
                description = describe(output),
                span = island.span,
                valid = outputBit(control, function.outValid(o)),
                ready = inputBit(control, function.outReady(o)),
                lasts = relays.map { it.second }
                    .ifEmpty { calleeLasts(island.calleeValids, output.identifier).map { it as OutputWire } }
                    .ifEmpty { if (o == 0 && hooks?.lastSources.orEmpty().isNotEmpty()) listOf(outputBit(control, function.accumulatorLastOut)) else emptyList() },
            )
        }
    }

    /*
     * One map_lifecycles call's flags (see Lift). Over infinite(...) there is no outer flag, and F's sink and source
     * keep their own. Over stream(...) the outer flag on the beat ending each inner lifecycle F takes waits in a
     * LifecycleFlagQueueFunction until the inner lifecycle F produces from it ends, however long F takes. Under
     * @ready_valid F's input waits while the queue is full; under @valid the compiler's island retiming sizes it.
     */
    private fun applyLift(lift: Lift) {
        val sinkIndex = channelSinks.indexOfFirst { lift.input in it.groups }
        val output = lift.outputs.single()
        val source = channelSources[output]
        if (lift.outerFlags.isEmpty() || sinkIndex < 0 || source == null) return   // no outer flag, or an earlier error
        val sink = channelSinks[sinkIndex]
        val (flagSink, flag) = lift.outerFlags.single()
        val readyValid = protocol == Protocol.READY_VALID
        val span = lift.span

        val (validSink, valid) = bitRelay(span)
        val innerIn = if (sink.lasts.isNotEmpty()) bitRelay(span) else null
        val innerOut = source.lasts.firstOrNull()
        val (outReadySink, outReady) = if (readyValid) bitRelay(span) else null to null
        val function = LifecycleFlagQueueFunction(
            capacity = if (readyValid) 1 else 0, readyValid = readyValid, innerIn = innerIn != null, innerOut = innerOut != null,
        )
        val queue = createHandshakeNode(function, span)
        fun input(index: Int) = queue.inputWires()[index] as InputWire
        val room = if (readyValid) queue.outputWires()[function.room] as OutputWire else null

        // The input: F sees it only while the queue has room.
        val gatedReady = room?.let { andGate(sink.ready!!, it, span) }
        val gatedValid = room?.let { andGate(valid, it, span) } ?: valid
        sink.valids.forEach { module.connect(it, gatedValid) }
        module.connect(input(function.inValid), valid)
        gatedReady?.let { module.connect(input(function.inReady), it) }
        innerIn?.let { module.connect(input(function.inEnd), it.second) }
        module.connect(input(function.flag), flag)
        // The output, and under @ready_valid what its consumer says, through a relay.
        module.connect(input(function.outValid), source.valid)
        outReady?.let {
            module.connect(input(function.outReady), it)
            module.connect(source.ready!!, it)
        }
        innerOut?.let { module.connect(input(function.outEnd), it) }

        val lasts = sink.lasts.mapIndexed { depth, sinks -> if (depth == 0 && innerIn != null) sinks + innerIn.first else sinks }
        channelSinks[sinkIndex] = ChannelSink(sink.groups, listOf(validSink), gatedReady ?: sink.ready, sink.description, listOf(listOf(flagSink)) + lasts, sink.seedOf)
        channelSources[output] = ChannelSource(
            source.description, source.span, source.valid, outReadySink ?: source.ready,
            listOf(queue.outputWires()[function.outerLast] as OutputWire) + source.lasts, source.alwaysValid,
        )
    }

    /*
     * A stream island's `last` flags: per depth, a one-bit pass-through from its input's flag to every output's.
     * Wires for now, since islands are combinational until retiming; 2d must delay them alongside valid.
     */
    private fun lastRelays(count: Int, span: SourceSpan): List<Pair<InputWire, OutputWire>> = List(count) {
        val relay = conversionPassThrough(WireInterfaceStructure, span)
        relay.inputWires().single() to relay.outputWires().single()
    }

    // One AND gate, for control built around islands.
    private fun andGate(a: OutputWire, b: OutputWire, span: SourceSpan): OutputWire {
        val gate = createHandshakeNode(LogicalAndFunction, span)
        module.connect(gate.inputWires()[0], a)
        module.connect(gate.inputWires()[1], b)
        return gate.outputWires().single()
    }

    // A one-bit pass-through: a named point a wire can be routed through before its driver exists.
    private fun bitRelay(span: SourceSpan): Pair<InputWire, OutputWire> {
        val relay = conversionPassThrough(WireInterfaceStructure, span)
        return relay.inputWires().single() to relay.outputWires().single()
    }

    private fun connectWires(sinks: List<Wire>, sources: List<Wire>) {
        check(sinks.size == sources.size) { "wire count mismatch: ${sinks.size} vs ${sources.size} - this is a compiler bug" }
        sinks.zip(sources).forEach { (sink, source) -> module.connect(sink as InputWire, source as OutputWire) }
    }

    // A callee's `last` ports for one data port, by depth: as many as its signature gave it.
    private fun calleeLasts(handshake: Map<String, WireVectorGroup<*>>?, port: String): List<Wire> =
        generateSequence(0) { it + 1 }
            .map { depth -> handshake?.get(HandshakePorts.last(port, depth))?.wires()?.single() }
            .takeWhile { it != null }
            .filterNotNull()
            .toList()

    private fun describeGroup(group: WireVectorGroup<*>) = when (val node = group.parentNode) {
        is IONode, is PassThroughNode -> ChannelArrays.shown(node.name())
        else -> "${node.name()}.${ChannelArrays.shown(group.identifier)}"
    }

    private fun describe(group: OutputWireVectorGroup) = "${ChannelArrays.shown(group.parentNode.name())}.${ChannelArrays.shown(group.identifier)}"

    // The channel (output group) driving this wire, looking back through declared nodes, which are just
    // names for wires; null if the wire is undriven.
    private fun sourceChannelOf(wire: InputWire): OutputWireVectorGroup? {
        var current = wire
        while (true) {
            val source = module.getConnectionForInputWireOrNull(current)?.source ?: return null
            val node = source.parentWireVector.parentGroup.parentNode
            if (node !is PassThroughNode || node in loweredCallOutputs) {
                return source.parentWireVector.parentGroup as OutputWireVectorGroup
            }
            val index = node.outputWires().indexOf(source)
            current = node.inputWires()[index]
        }
    }

    private fun createHandshakeNode(function: PredefinedFunction, span: SourceSpan) = createPredefinedFunctionNode(
        identifier = AnonymousIdentifierGenerator.genIdentifier(),
        inputWireVectorGroupsBuilder = { node -> function.inputs.map { it.toInputWireVectorGroup(node) } },
        outputWireVectorGroupsBuilder = { node -> function.outputs.map { it.toOutputWireVectorGroup(node) } },
        predefinedFunction = function,
    ).also { nodeSpans[it] = span }

    // A @valid function fires on its one input; firing on several would be a join. An array is one input: its
    // elements are separate channels, never joined.
    private fun validateInputCount() {
        if (protocol == Protocol.VALID && inputAstNodes.size > 1) {
            diagnosticsCollector.reportError(
                BuilderDiagnosticKind.ValidFunctionHasMultipleInputs(functionName, inputAstNodes.size),
                functionDefinitionAstNode.span,
            )
        }
    }


    // A module's own input ports are driven by the caller, so only OutputNodes and body nodes
    // (whose input wires all need a source from within this module) can be undriven.
    private fun validateWiresConnected() {
        // Handshake ports are wired by the compiler, never by the user, so an undriven one is only ever a
        // consequence of an error already reported (an illegal call, undriven data). Report them only if
        // nothing else has been - then it would be a compiler bug, better surfaced than left to crash later.
        fun isHandshakePort(node: Node, group: InputWireVectorGroup) =
            HandshakePorts.isHandshakePort(group.identifier) ||
                (node is OutputNode && HandshakePorts.isHandshakePort(node.name())) ||
                (node is PredefinedFunctionNode && node.predefinedFunction.let {
                    it is ValidDelayFunction || it is IslandControlFunction || it is LazyForkFunction || it is AccumulatorFunction
                })
        fun isUndriven(group: InputWireVectorGroup) = group.wires().any { module.getConnectionForInputWireOrNull(it) == null }
        val skipHandshakePorts = diagnosticsCollector.diagnostics().isNotEmpty() || module.getNodes().any { node ->
            node.inputWireVectorGroups.any { !isHandshakePort(node, it) && isUndriven(it) }
        }

        val stage = stageDescription()
        module.getNodes().forEach { node ->
            val undrivenGroup = node.inputWireVectorGroups.firstOrNull { group ->
                !(skipHandshakePorts && isHandshakePort(node, group)) &&
                    group.wires().any { module.getConnectionForInputWireOrNull(it) == null }
            } ?: return@forEach

            val span = nodeSpans[node]!!
            val functionName = functionDefinitionAstNode.identifier.value

            when (node) {
                is OutputNode -> diagnosticsCollector.reportError(
                    BuilderDiagnosticKind.UndrivenOutputPort(ChannelArrays.shown(node.name()), functionName, stage),
                    span,
                )
                is BodyNode -> diagnosticsCollector.reportError(
                    BuilderDiagnosticKind.UndrivenNodeInput(
                        nodeName = ChannelArrays.shown(node.name()),
                        nodeType = node.nodeType(),
                        inputName = undrivenGroup.identifier.takeIf { it != "only" },
                        functionName = functionName,
                        stage = stage,
                    ),
                    span,
                )
                else -> {} // InputNode never has input wires - driven by the caller.
            }
        }
    }

    // For a stage-generic function, which stage each `stage of`-bounded parameter is in this instantiation:
    // "I = packet's 'body', O = summary's 'total'". Null for any other function.
    private fun stageDescription(): String? = functionDefinitionAstNode.genericParameters.mapNotNull { definition ->
        val bound = (definition.type as? com.uabutler.ast.node.DatatypeGenericParameterTypeNode)?.stageOf ?: return@mapNotNull null
        val value = (parameterValuesContext[definition.identifier.value] as? DatatypeParameterValue)?.value ?: return@mapNotNull null
        val names = programContext.stageNamesOf(bound.value, value, bound.span)
        if (names.isEmpty()) return@mapNotNull null
        "${definition.identifier.value} = ${bound.value}'s ${names.joinToString(" or ") { "'$it'" }}"
    }.ifEmpty { null }?.joinToString(", ")

    // MutableModule.connect() throws if the input wire already has a connection - checking first
    // lets us report a diagnostic and keep processing (first connection wins, like the rest of the
    // diagnostics pipeline) instead of crashing the whole compile on the second driver.
    private fun reportMultiplyDrivenInput(inputWire: InputWire, span: SourceSpan) {
        val group = inputWire.parentWireVector.parentGroup
        val node = group.parentNode
        val functionName = functionDefinitionAstNode.identifier.value

        when (node) {
            is OutputNode -> diagnosticsCollector.reportError(
                BuilderDiagnosticKind.MultiplyDrivenOutputPort(ChannelArrays.shown(node.name()), functionName),
                span,
            )
            is BodyNode -> diagnosticsCollector.reportError(
                BuilderDiagnosticKind.MultiplyDrivenNodeInput(
                    nodeName = ChannelArrays.shown(node.name()),
                    nodeType = node.nodeType(),
                    inputName = group.identifier.takeIf { it != "only" },
                    functionName = functionName,
                ),
                span,
            )
            else -> {} // InputNode never has input wires - driven by the caller.
        }
    }

    // A @pure function's ports are all single; and at most one input may be bounded and of variable length,
    // since its end is where an invocation ends.
    private fun validatePortDatatypes() {
        if (protocol == Protocol.PURE) {
            portDatatypes.filter { !it.datatype.isSingle }.forEach {
                diagnosticsCollector.reportError(
                    BuilderDiagnosticKind.MultiBeatPortInPureFunction(functionName, ChannelArrays.shown(it.name), it.datatype.describe()), it.span,
                )
            }
        }
    }

    private fun registerPortArrays(ports: List<ProgramContext.PortElement>) =
        ports.filter { it.element != null }.groupBy { it.element!!.array }.forEach { (array, elements) -> channelArrays[array] = elements.map { it.name } }

    private fun buildInputNodes() {
        registerPortArrays(inputPorts)
        inputPorts.map { port ->
            val astNode = port.ast
            val datatype = programContext.buildDatatypeWithContext(astNode.datatype, interfaceValuesContext, parameterValuesContext)
            val interfaceStructure = programContext.channelStructure(datatype, port.name, astNode.span)
            portDatatypes += PortDatatype(port.name, datatype, isInput = true, astNode.span)

            val node = createInputNode(
                identifier = port.name,
                outputWireVectorGroupsBuilder = { node ->
                    listOf(
                        buildOutputWireVectorGroups(
                            parent = node,
                            structure = interfaceStructure,
                        )
                    )
                }
            )
            nodeSpans[node] = astNode.span
            groupDatatypes[node.outputWireVectorGroups.single()] = datatype
        }
    }

    private fun buildOutputNodes() {
        registerPortArrays(outputPorts)
        outputPorts.map { port ->
            val astNode = port.ast
            val datatype = programContext.buildDatatypeWithContext(astNode.datatype, interfaceValuesContext, parameterValuesContext)
            val interfaceStructure = programContext.channelStructure(datatype, port.name, astNode.span)
            portDatatypes += PortDatatype(port.name, datatype, isInput = false, astNode.span)

            val node = createOutputNode(
                identifier = port.name,
                inputWireVectorGroupsBuilder = { node ->
                    listOf(
                        buildInputWireVectorGroups(
                            parent = node,
                            structure = interfaceStructure,
                        )
                    )
                }
            )
            nodeSpans[node] = astNode.span
            groupDatatypes[node.inputWireVectorGroups.single()] = datatype
        }
    }

    private fun buildBodyNodes() {
        // Step 1: Let's simplify this a bit by evaluating all the conditionals
        val circuitExpressions = bodyAstNodes.flatMap { getCircuitExpressionsFromCircuitStatement(it) }

        // Step 2: Process the expressions to create nodes and connect them
        circuitExpressions
            .map { it as CircuitConnectionExpressionNode } // TODO: This is currently the only supported type
            .map { processCircuitConnectionExpressionNode(it) }
    }

    private fun getCircuitExpressionsFromCircuitStatement(
        circuitStatementNode: CircuitStatementNode,
    ): List<CircuitExpressionNode> {
        return when (circuitStatementNode) {
            is NonConditionalCircuitStatementNode -> listOf(circuitStatementNode.statement)
            is ConditionalCircuitStatementNode -> {
                // Elaboration, not a mux: only the branch taken is built (type-system.md §6, "Stage-generic functions").
                val taken = when (val predicate = circuitStatementNode.predicate) {
                    is DatatypeComparisonStaticExpressionNode -> {
                        val lhs = programContext.buildDatatypeWithContext(predicate.lhs, interfaceValuesContext, parameterValuesContext)
                        val rhs = programContext.buildDatatypeWithContext(predicate.rhs, interfaceValuesContext, parameterValuesContext)
                        (lhs == rhs) == predicate.equal
                    }
                    else -> StaticExpressionEvaluator.evaluateStaticExpressionWithContext(predicate, parameterValuesContext) != BigInteger.ZERO
                }

                if (taken) {
                    circuitStatementNode.ifBody.flatMap { getCircuitExpressionsFromCircuitStatement(it) }
                } else {
                    circuitStatementNode.elseBody.flatMap { getCircuitExpressionsFromCircuitStatement(it) }
                }
            }
        }
    }

    /*
     * A circuit expression's groups, flattened, and how they divide into group positions: `inputShape` /
     * `outputShape` hold one entry per position - null for one channel, n for a whole channel array of n, which
     * fills n entries of the flat list. Null shapes mean every entry is a position of its own. A connection's two
     * sides must have equal shapes, so a group of channels never fills an array port (type-system.md §1, "channel
     * arrays").
     */
    data class IOGroups(
        val inputs: List<WireVectorGroup.Projection<InputWireVector>>,
        val outputs: List<WireVectorGroup.Projection<OutputWireVector>>,
        val inputShape: List<Int?>? = null,
        val outputShape: List<Int?>? = null,
    ) {
        val inputPositions get() = inputShape ?: List(inputs.size) { null }
        val outputPositions get() = outputShape ?: List(outputs.size) { null }

        companion object {
            fun fromWireVectorGroups(
                inputs: List<InputWireVectorGroup>,
                outputs: List<OutputWireVectorGroup>,
            ) = IOGroups(
                inputs = inputs.map { it.projection() },
                outputs = outputs.map { it.projection() }
            )
        }

    }

    /* Each circuit connection expression will be a list of circuit groups separated by the connection operator.
     * For example, we might have groups "a,b,c", "d,e", and "f". Then, a connection expression "a,b,c => d,e => f"
     *
     */
    private fun processCircuitConnectionExpressionNode(
        connectionExpression: CircuitConnectionExpressionNode,
    ): IOGroups {
        // Each group sees the positions of the one before it - map_channels takes its count from them.
        val enclosingUpstream = upstreamShape
        val groups = mutableListOf<IOGroups>()
        connectionExpression.connectedExpression.forEach {
            upstreamShape = groups.lastOrNull()?.outputPositions
            groups += processCircuitGroupExpressionNode(it)
        }
        upstreamShape = enclosingUpstream

        groups.zipWithNext().forEach { (previous, current) ->
            checkArrayShapes(previous.outputPositions, current.inputPositions, connectionExpression)
            createOutputWireVectorGroupConnections(
                previousOutputs = previous.outputs,
                currentInputs = current.inputs,
                connectionExpression = connectionExpression,
            )
        }

        // A grouped (parenthesized) circuit expression is used as a single node elsewhere, so it
        // needs to expose its own boundary I/O: the first group's inputs and the last group's outputs.
        return IOGroups(
            inputs = groups.first().inputs,
            outputs = groups.last().outputs,
            inputShape = groups.first().inputShape,
            outputShape = groups.last().outputShape,
        )
    }

    private fun processCircuitGroupExpressionNode(
        groupExpression: CircuitGroupExpressionNode,
    ): IOGroups {
        val ioGroups = groupExpression.expressions
            .map { processCircuitNodeExpressionNode(it) }

        return IOGroups(
            inputs = ioGroups.flatMap { it.inputs },
            outputs = ioGroups.flatMap { it.outputs },
            inputShape = if (ioGroups.all { it.inputShape == null }) null else ioGroups.flatMap { it.inputPositions },
            outputShape = if (ioGroups.all { it.outputShape == null }) null else ioGroups.flatMap { it.outputPositions },
        )
    }

    // Only where either side has an array; channels alone keep the old per-wire checks and their messages.
    private fun checkArrayShapes(source: List<Int?>, target: List<Int?>, connectionExpression: CircuitConnectionExpressionNode) {
        if (source.all { it == null } && target.all { it == null } || source == target) return
        fun describe(shape: List<Int?>): String {
            val parts = shape.map { if (it == null) "a channel" else "an array of $it" }
            return when (parts.size) {
                0 -> "nothing"
                1 -> parts.single()
                else -> "a group of " + parts.dropLast(1).joinToString(", ") + " and " + parts.last()
            }
        }
        throw BuilderDiagnosticException(
            BuilderDiagnosticKind.ArrayShapeMismatch(functionName, describe(source), describe(target)), connectionExpression.span,
        )
    }

    private fun createOutputWireVectorGroupConnections(
        previousOutputs: List<WireVectorGroup.Projection<OutputWireVector>>,
        currentInputs: List<WireVectorGroup.Projection<InputWireVector>>,
        connectionExpression: CircuitConnectionExpressionNode,
    ) {
        // TODO: This is a very lazy, overly simplistic validation.
        //   There are definition interface structures that will match here that shouldn't actually match.
        //   For example, wire[5][10] and wire[50].

        fun checkForMismatch(s1: Int, s2: Int) {
            if (s1 != s2) {
                // TODO: Also, this error handling is shit. Ideally, we would show the user which connection is mismatched.
                // previousOutputs/currentInputs can each be empty - not just a different size - when
                // one side is a function's own port referenced backwards (e.g. its output port used
                // as a source, or its input port used as a target): OutputNode/InputNode always
                // report zero wire vector groups on that side by construction (see Node.kt). Fall
                // back to a placeholder name instead of crashing on .first() of an empty list.
                val gaplModuleName = functionDefinitionAstNode.identifier.value
                val previousOutputNodeName = previousOutputs.firstOrNull()?.sourceGroup?.parentNode?.name() ?: "(nothing)"
                val currentInputNodeName = currentInputs.firstOrNull()?.sourceGroup?.parentNode?.name() ?: "(nothing)"

                throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.WireCountMismatch(gaplModuleName, previousOutputNodeName, s1, currentInputNodeName, s2),
                    connectionExpression.span,
                )
            }
        }

        checkForMismatch(previousOutputs.size, currentInputs.size)

        // Layer 2: where either side is multi-beat, the datatypes must be equal (type-system.md §4). Two single
        // beats are layer-1 interfaces, still checked only by wire count.
        previousOutputs.zip(currentInputs).forEach { (previous, current) ->
            val source = groupDatatypes[previous.sourceGroup]
            val target = groupDatatypes[current.sourceGroup]
            val multiBeat = (source != null && !source.isSingle) || (target != null && !target.isSingle)
            if (multiBeat && source != target) {
                throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.DatatypeMismatch(
                        functionName = functionName,
                        sourceName = describeGroup(previous.sourceGroup),
                        sourceDatatype = source?.describe() ?: "a single beat",
                        targetName = describeGroup(current.sourceGroup),
                        targetDatatype = target?.describe() ?: "a single beat",
                    ),
                    connectionExpression.span,
                )
            }
        }

        val wirePairs = previousOutputs.zip(currentInputs).flatMap { (previous, current) ->
            checkForMismatch(previous.wireVectors.size, current.wireVectors.size)
            previous.wireVectors.zip(current.wireVectors)
        }.flatMap { (previous, current) ->
            checkForMismatch(previous.wires.size, current.wires.size)
            previous.wires.zip(current.wires)
        }

        // A single connection statement can drive many wires at once (a whole multi-bit group),
        // so collapse conflicts down to one diagnostic per target group here, not one per wire -
        // otherwise a single "i => o;" repeated against a wide o would report once per bit.
        val alreadyReportedGroups = mutableSetOf<WireVectorGroup<*>>()

        wirePairs.forEach { (previousOutput, currentInput) ->
            val inputWire = currentInput as InputWire
            val outputWire = previousOutput as OutputWire

            if (module.getConnectionForInputWireOrNull(inputWire) != null) {
                val group = inputWire.parentWireVector.parentGroup
                if (alreadyReportedGroups.add(group)) {
                    reportMultiplyDrivenInput(inputWire, connectionExpression.span)
                }
            } else {
                module.connect(inputWire, outputWire)
            }
        }
    }

    private fun processCircuitNodeExpressionNode(
        nodeExpression: CircuitNodeExpressionNode,
    ): IOGroups {
        return when (nodeExpression) {

            is DeclaredInterfaceCircuitExpressionNode -> {
                if (nodeExpression.size != null) {
                    return declareArray(nodeExpression.identifier.value, nodeExpression.size, nodeExpression.span) { name ->
                        processCircuitNodeExpressionNode(nodeExpression.copy(identifier = nodeExpression.identifier.copy(value = name), size = null))
                    }
                }
                val structure = programContext.buildInterfaceWithContext(
                    node = nodeExpression.type,
                    interfaceValuesContext = interfaceValuesContext,
                    parameterValuesContext = parameterValuesContext,
                )

                val node = createPassThroughNode(
                    identifier = nodeExpression.identifier.value,
                    inputWireVectorGroupsBuilder = { node ->
                        listOf(
                            buildInputWireVectorGroups(
                                structure = structure,
                                parent = node,
                            )
                        )
                    },
                    outputWireVectorGroupsBuilder = { node ->
                        listOf(
                            buildOutputWireVectorGroups(
                                structure = structure,
                                parent = node,
                            )
                        )
                    },
                )
                nodeSpans[node] = nodeExpression.span

                IOGroups.fromWireVectorGroups(
                    inputs = node.inputWireVectorGroups,
                    outputs = node.outputWireVectorGroups,
                )
            }

            is DeclaredDatatypeCircuitExpressionNode -> {
                if (nodeExpression.size != null) {
                    return declareArray(nodeExpression.identifier.value, nodeExpression.size, nodeExpression.span) { name ->
                        processCircuitNodeExpressionNode(nodeExpression.copy(identifier = nodeExpression.identifier.copy(value = name), size = null))
                    }
                }
                val name = nodeExpression.identifier.value
                val datatype = programContext.buildDatatypeWithContext(nodeExpression.datatype, interfaceValuesContext, parameterValuesContext)
                val structure = programContext.channelStructure(datatype, name, nodeExpression.span)

                val node = createPassThroughNode(
                    identifier = name,
                    inputWireVectorGroupsBuilder = { node -> listOf(buildInputWireVectorGroups(structure, node)) },
                    outputWireVectorGroupsBuilder = { node -> listOf(buildOutputWireVectorGroups(structure, node)) },
                )
                nodeSpans[node] = nodeExpression.span
                groupDatatypes[node.inputWireVectorGroups.single()] = datatype
                groupDatatypes[node.outputWireVectorGroups.single()] = datatype

                IOGroups.fromWireVectorGroups(
                    inputs = node.inputWireVectorGroups,
                    outputs = node.outputWireVectorGroups,
                )
            }

            // The resolver turns every one into a DeclaredDatatypeCircuitExpressionNode or reports it.
            is AnonymousDatatypeCircuitExpressionNode -> throw IllegalStateException(
                "Reached NodeBuilder with an unnamed datatype node - this is a compiler bug"
            )

            is AnonymousInterfaceCircuitExpressionNode -> {
                val structure = programContext.buildInterfaceWithContext(
                    node = nodeExpression.type,
                    interfaceValuesContext = interfaceValuesContext,
                    parameterValuesContext = parameterValuesContext,
                )

                val node = createPassThroughNode(
                    identifier = AnonymousIdentifierGenerator.genIdentifier(),
                    inputWireVectorGroupsBuilder = { node ->
                        listOf(
                            buildInputWireVectorGroups(
                                structure = structure,
                                parent = node,
                            )
                        )
                    },
                    outputWireVectorGroupsBuilder = { node ->
                        listOf(
                            buildOutputWireVectorGroups(
                                structure = structure,
                                parent = node,
                            )
                        )
                    },
                )
                nodeSpans[node] = nodeExpression.span

                IOGroups.fromWireVectorGroups(
                    inputs = node.inputWireVectorGroups,
                    outputs = node.outputWireVectorGroups,
                )
            }

            is DeclaredFunctionCircuitExpressionNode -> {
                val instantiationData = programContext.buildModuleInvocationDataWithContext(
                    node = nodeExpression.instantiation,
                    interfaceValuesContext = interfaceValuesContext,
                    parameterValuesContext = parameterValuesContext,
                )

                invokeFunction(nodeExpression.identifier.value, instantiationData, nodeExpression.span, nodeExpression.instantiation.coercion,
                    argumentCoercion(nodeExpression.instantiation))
            }

            is DeclaredGenericFunctionCircuitExpressionNode -> {
                val parameterValue = parameterValuesContext[nodeExpression.functionIdentifier.value]!!

                val instantiationData = if (parameterValue is FunctionInstantiationParameterValue) {
                    parameterValue.value
                } else {
                    throw BuilderDiagnosticException(
                        BuilderDiagnosticKind.ExpectedModuleInstantiation(nodeExpression.functionIdentifier.value),
                        nodeExpression.span,
                    )
                }

                invokeFunction(nodeExpression.identifier.value, instantiationData, nodeExpression.span, nodeExpression.coercion)
            }

            is AnonymousFunctionCircuitExpressionNode -> {
                val instantiationData = programContext.buildModuleInvocationDataWithContext(
                    node = nodeExpression.instantiation,
                    interfaceValuesContext = interfaceValuesContext,
                    parameterValuesContext = parameterValuesContext,
                )

                invokeFunction(AnonymousIdentifierGenerator.genIdentifier(), instantiationData, nodeExpression.span, nodeExpression.instantiation.coercion,
                    argumentCoercion(nodeExpression.instantiation))
            }

            is AnonymousGenericFunctionCircuitExpressionNode -> {
                val parameterValue = parameterValuesContext[nodeExpression.functionIdentifier.value]!!

                val instantiationData = if (parameterValue is FunctionInstantiationParameterValue) {
                    parameterValue.value
                } else {
                    throw BuilderDiagnosticException(
                        BuilderDiagnosticKind.ExpectedModuleInstantiation(nodeExpression.functionIdentifier.value),
                        nodeExpression.span,
                    )
                }

                invokeFunction(AnonymousIdentifierGenerator.genIdentifier(), instantiationData, nodeExpression.span, nodeExpression.coercion)
            }

            is ReferenceCircuitExpressionNode -> {
                val name = nodeExpression.identifier.value
                channelArrays[name]?.let { return referenceArray(nodeExpression, name, it) }
                val (inputWireVectorGroups, outputWireVectorGroups) = netlistNodes[name]
                    ?.let { it.inputWireVectorGroups to it.outputWireVectorGroups }
                    ?: loweredCalls[name]?.let { it.inputs to it.outputs }
                    ?: throw BuilderDiagnosticException(
                        BuilderDiagnosticKind.UnableToFindCircuitNode(name),
                        nodeExpression.span,
                    )

                val projectionInformation = getProjectionValues(nodeExpression.singleAccesses, nodeExpression.multipleAccess)
                val inputWireVectorGroup = inputWireVectorGroups.firstOrNull()
                val outputWireVectorGroup = outputWireVectorGroups.firstOrNull()

                // A multi-beat channel connects whole: its beats arrive over time, so there is no one value to index.
                if (nodeExpression.singleAccesses.isNotEmpty() || nodeExpression.multipleAccess != null) {
                    val datatype = (inputWireVectorGroup ?: outputWireVectorGroup)?.let { groupDatatypes[it] }
                    if (datatype != null && !datatype.isSingle) {
                        throw BuilderDiagnosticException(
                            BuilderDiagnosticKind.AccessorOnMultiBeatChannel(ChannelArrays.shown(name), datatype.describe()), nodeExpression.span,
                        )
                    }
                }

                IOGroups(
                    inputs = inputWireVectorGroup?.let { listOf(getInputWireVectorGroupProjection(it, projectionInformation)) } ?: emptyList(),
                    outputs = outputWireVectorGroup?.let { listOf(getOutputWireVectorGroupProjection(it, projectionInformation)) } ?: emptyList(),
                )
            }

            // TODO
            is ProtocolAccessorCircuitExpressionNode -> TODO()

            is RecordInterfaceConstructorExpressionNode -> TODO()

            is CircuitExpressionNodeCircuitExpression -> {
                processCircuitConnectionExpressionNode(nodeExpression.expression as CircuitConnectionExpressionNode)
            }

            is ErrorCircuitNodeExpressionNode -> throw IllegalStateException(
                "Reached NodeBuilder with an error node (${nodeExpression.message}) that should have been caught by semantic analysis - this is a compiler bug"
            )
        }
    }

    /*
     * `declare x[c]: T`: c nodes, `x$0` …, each declared as `declare x$k: T` would be (ChannelArrays); the
     * declaration as an expression is the whole array, one group position.
     */
    private fun declareArray(name: String, size: StaticExpressionNode, span: SourceSpan, declareOne: (String) -> IOGroups): IOGroups {
        val count = programContext.arraySize(functionName, name, size, parameterValuesContext)
        val elements = List(count) { ChannelArrays.element(name, it) }
        channelArrays[name] = elements
        return wholeArray(elements.map { declareOne(it) })
    }

    private fun wholeArray(elements: List<IOGroups>) = IOGroups(
        inputs = elements.flatMap { it.inputs },
        outputs = elements.flatMap { it.outputs },
        inputShape = if (elements.all { it.inputs.isEmpty() }) emptyList() else listOf(elements.size),
        outputShape = if (elements.all { it.outputs.isEmpty() }) emptyList() else listOf(elements.size),
    )

    /*
     * A reference to a channel array (type-system.md §1, "channel arrays"): `x` is the whole array, `x[a:b]` a
     * sub-array (both one group position), and `x[k]` one channel, which any further accessors index as they would
     * any channel (`x[1][3]`, beat element 3 of channel 1). Indices are static.
     */
    private fun referenceArray(reference: ReferenceCircuitExpressionNode, name: String, elements: List<String>): IOGroups {
        fun index(expression: StaticExpressionNode): Int {
            val value = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(expression, parameterValuesContext)
            if (value < BigInteger.ZERO || value >= BigInteger.valueOf(elements.size.toLong())) {
                throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.ArrayIndexOutOfRange(functionName, name, value.toString(), elements.size), reference.span,
                )
            }
            return value.toInt()
        }
        fun element(elementName: String, singleAccesses: List<SingleAccessOperationNode>, multipleAccess: MultipleAccessOperationNode?) =
            processCircuitNodeExpressionNode(reference.copy(
                identifier = reference.identifier.copy(value = elementName), singleAccesses = singleAccesses, multipleAccess = multipleAccess,
            ))

        return when (val first = reference.singleAccesses.firstOrNull()) {
            is SingleArrayAccessOperationNode ->
                element(elements[index(first.index)], reference.singleAccesses.drop(1), reference.multipleAccess)
            is MemberAccessOperationNode ->
                throw BuilderDiagnosticException(BuilderDiagnosticKind.ArrayNeedsIndex(functionName, name), reference.span)
            null -> {
                val selected = reference.multipleAccess?.let { elements.subList(index(it.startIndex), index(it.endIndex) + 1) } ?: elements
                wholeArray(selected.map { element(it, emptyList(), null) })
            }
        }
    }

    data class CurrentProjection(
        val identifier: List<String> = emptyList(),
        val indices: List<Int> = emptyList(),
        val range: IntRange? = null,
    )

    private fun getProjectionValues(
        singleAccessNodes: List<SingleAccessOperationNode>,
        multipleAccessNode: MultipleAccessOperationNode?,
    ): CurrentProjection {
        val initialProjection = if (multipleAccessNode != null) {
            val start = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(
                staticExpression = multipleAccessNode.startIndex,
                context = parameterValuesContext,
            ).intValueExact()
            val end = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(
                staticExpression = multipleAccessNode.endIndex,
                context = parameterValuesContext,
            ).intValueExact()

            CurrentProjection(range = start..end)
        } else {
            CurrentProjection()
        }

        return singleAccessNodes.fold(initialProjection) { current, accessNode ->
            when (accessNode) {
                is MemberAccessOperationNode -> {
                    CurrentProjection(
                        identifier = current.identifier + accessNode.memberIdentifier.value,
                        indices = current.indices,
                        range = current.range,
                    )
                }
                is SingleArrayAccessOperationNode -> {
                    val index = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(
                        staticExpression = accessNode.index,
                        context = parameterValuesContext,
                    ).intValueExact()

                    CurrentProjection(
                        identifier = current.identifier,
                        indices = current.indices + index,
                        range = current.range,
                    )
                }
            }
        }
    }

    private fun getInputWireVectorGroupProjection(
        wireVectorGroup: InputWireVectorGroup,
        projection: CurrentProjection,
    ): WireVectorGroup.Projection<InputWireVector> {
        return wireVectorGroup.projection(
            members = projection.identifier,
            indices = projection.indices,
            range = projection.range
        )
    }

    private fun getOutputWireVectorGroupProjection(
        wireVectorGroup: OutputWireVectorGroup,
        projection: CurrentProjection,
    ): WireVectorGroup.Projection<OutputWireVector> {
        return wireVectorGroup.projection(
            members = projection.identifier,
            indices = projection.indices,
            range = projection.range
        )
    }

    /**
     * The boundary of a call lowered to wiring (view conversions, explicit forks): no single netlist node
     * has these groups, since project/overlay change structure and a PassThroughNode must keep it. Kept by
     * name so a declared call (`declare p: project(t, v)`) can still be referenced like any other node.
     */
    private data class LoweredCall(
        val inputs: List<InputWireVectorGroup>,
        val outputs: List<OutputWireVectorGroup>,
    )

    private val loweredCalls = mutableMapOf<String, LoweredCall>()

    // The pass-through nodes at a lowered call's boundary. Unlike a declared node, which is just a name for
    // wires, these stand in for a call - so the implicit-fork check treats them as a consumer and a channel.
    private val loweredCallInputs = mutableSetOf<Node>()
    private val loweredCallOutputs = mutableSetOf<Node>()

    // The coercion mark on a call's function argument, if any - only map_lifecycles accepts one (ProgramContext
    // rejects it anywhere else), and map_lifecycles has exactly one function argument.
    private fun argumentCoercion(instantiation: InstantiationNode): ProtocolAnnotationNode? =
        instantiation.genericParameters.filterIsInstance<FunctionInstantiationGenericParameterValueNode>()
            .firstNotNullOfOrNull { it.instantiation.coercion }

    private fun invokeFunction(
        invocationName: String,
        invocation: Module.Invocation,
        callSiteSpan: SourceSpan,
        coercion: ProtocolAnnotationNode?,
        argumentCoercion: ProtocolAnnotationNode? = null,
    ): IOGroups {
        when (PredefinedFunctionNames.from(invocation.gaplFunctionName)) {
            PredefinedFunctionNames.MAP -> return lowerMap(invocationName, invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.SCAN, PredefinedFunctionNames.FOLD, PredefinedFunctionNames.FOLD_WITH_LAST,
            PredefinedFunctionNames.STANDING_SCAN ->
                return lowerAccumulating(invocationName, invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.MAP_LIFECYCLES ->
                return lowerMapLifecycles(invocationName, invocation, callSiteSpan, coercion, argumentCoercion)
            PredefinedFunctionNames.MAP_CHANNELS ->
                return lowerMapChannels(invocationName, invocation, callSiteSpan, coercion, argumentCoercion)
            PredefinedFunctionNames.DISCARD -> return lowerDiscard(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.MAP_STAGES -> return lowerStages(invocation, callSiteSpan, coercion, state = null)
            PredefinedFunctionNames.SCAN_STAGES -> return lowerStages(invocation, callSiteSpan, coercion, state = invocation.interfaces.single())
            PredefinedFunctionNames.SPLIT_STAGES -> return lowerSplitStages(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.JOIN_STAGES -> return lowerJoinStages(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.TO_STREAM -> return lowerToStream(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.BUFFER, PredefinedFunctionNames.BUFFER_RAM -> return lowerBuffer(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.JOIN_FIELDS, PredefinedFunctionNames.JOIN_ELEMENTS -> return lowerJoinParts(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.SPLIT_LIFECYCLES -> return lowerSplitLifecycles(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.JOIN_LIFECYCLES -> return lowerJoinLifecycles(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.TAKE_FRONT, PredefinedFunctionNames.DROP_FRONT -> return lowerFront(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.SPLICE -> return lowerSplice(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.TRIM_LAST -> return lowerTrimLast(invocation, callSiteSpan, coercion)
            PredefinedFunctionNames.REGROUP -> return lowerRegroup(invocation, callSiteSpan, coercion)
            else -> {}
        }
        val isIsland = validateCallProtocol(invocation, callSiteSpan, coercion)

        val lowered = when (PredefinedFunctionNames.from(invocation.gaplFunctionName)) {
            PredefinedFunctionNames.PROJECT -> lowerProject(invocation, callSiteSpan)
            PredefinedFunctionNames.OVERLAY -> lowerOverlay(invocation, callSiteSpan)
            PredefinedFunctionNames.ZEROS -> lowerZeros(invocation, callSiteSpan)
            PredefinedFunctionNames.FORK_EAGER, PredefinedFunctionNames.FORK_LAZY,
            PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_LAZY,
            PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY -> lowerFork(invocation, callSiteSpan)
            else -> {
                val node = createNodeFromFunctionInvocation(invocationName, invocation, callSiteSpan)
                // A protocol'd callee's handshake ports are wired by wireValidChannels, never by the user.
                val (inputs, inputHandshake) = node.inputWireVectorGroups.partition { !HandshakePorts.isHandshakePort(it.identifier) }
                val (outputs, outputHandshake) = node.outputWireVectorGroups.partition { !HandshakePorts.isHandshakePort(it.identifier) }

                // A callee with channel arrays: its ports' positions, so a group never fills one.
                val signature = (node as? ModuleInvocationNode)?.let { moduleInstantiationTracker.visitModule(invocation, callSiteSpan) }
                fun data(ports: List<InterfaceDescription>) = ports.filter { !HandshakePorts.isHandshakePort(it.name) }
                val arrays = signature != null && (signature.input.any { it.element != null } || signature.output.any { it.element != null })
                val inputShape = if (arrays) InterfaceDescription.shapeOf(data(signature!!.input)) else null
                // A @valid callee's input array is one position: its elements are never joined. An island's callee
                // (@pure) takes all its inputs at once, so for it every element counts.
                validateNoJoin(invocation, if (inputShape != null && !isIsland) inputShape.size else inputs.size, callSiteSpan)
                recordChannels(invocation, isIsland, inputs, outputs, callSiteSpan, (inputHandshake + outputHandshake).associateBy { it.identifier })
                val groups = IOGroups.fromWireVectorGroups(inputs = inputs, outputs = outputs)
                if (!arrays) return groups
                return groups.copy(inputShape = inputShape!!, outputShape = InterfaceDescription.shapeOf(data(signature!!.output)))
            }
        }

        validateNoJoin(invocation, lowered.inputs.size, callSiteSpan)
        recordChannels(invocation, isIsland, lowered.inputs, lowered.outputs, callSiteSpan, handshake = emptyMap())
        loweredCalls[invocationName] = lowered
        loweredCallInputs += lowered.inputs.map { it.parentNode }
        loweredCallOutputs += lowered.outputs.map { it.parentNode }
        val groups = IOGroups.fromWireVectorGroups(inputs = lowered.inputs, outputs = lowered.outputs)
        // fork and split_elements give an array, o[n]; split_fields a group, one position per field.
        val name = PredefinedFunctionNames.from(invocation.gaplFunctionName)
        val givesArray = name == PredefinedFunctionNames.FORK_EAGER || name == PredefinedFunctionNames.FORK_LAZY ||
            SplitJoinParts.byFields(name) == false
        return if (givesArray) groups.copy(outputShape = listOf(lowered.outputs.size)) else groups
    }

    /*
     * Records a call's part in a protocol'd body's channels: an island's groups are wired through its
     * control; a callee with this function's own protocol pairs each data group with its handshake ports
     * (`handshake`, by name); fork_eager is the identity island and fork_lazy has its own control.
     */
    private fun recordChannels(
        invocation: Module.Invocation,
        isIsland: Boolean,
        inputs: List<InputWireVectorGroup>,
        outputs: List<OutputWireVectorGroup>,
        callSiteSpan: SourceSpan,
        handshake: Map<String, WireVectorGroup<*>>,
    ) {
        if (protocol == Protocol.PURE) return
        val calleeName = invocation.gaplFunctionName
        val calleeProtocol = programContext.protocolOf(calleeName)

        when {
            isIsland -> channelIslands += ChannelIsland(inputs, outputs, callSiteSpan, calleeValids = handshake.takeIf { calleeProtocol == Protocol.VALID })
            calleeProtocol != protocol -> {} // an illegal call, already reported
            PredefinedFunctionNames.from(calleeName) in EAGER_FORKS ->
                channelIslands += ChannelIsland(inputs, outputs, callSiteSpan, lastCount = forkDatatype(invocation)?.lastCount ?: 0)
            PredefinedFunctionNames.from(calleeName) in LAZY_FORKS ->
                lazyForks += LazyFork(inputs.single(), outputs, callSiteSpan, lastCount = forkDatatype(invocation)?.lastCount ?: 0)
            else -> {
                handshake[HandshakePorts.ENABLE]?.let { calleeEnable ->
                    val own = enable ?: throw IllegalStateException(
                        "'$functionName' calls stateful '$calleeName' but has no enable - ProgramContext.needsEnable disagrees, a compiler bug"
                    )
                    module.connect(calleeEnable.wires().single() as InputWire, own)
                }
                inputs.forEach { group ->
                    channelSinks += ChannelSink(
                        groups = listOf(group),
                        valids = listOf(handshake.getValue(HandshakePorts.valid(group.identifier)).wires().single() as InputWire),
                        ready = handshake[HandshakePorts.ready(group.identifier)]?.wires()?.single() as OutputWire?,
                        description = "an input of '$calleeName'",
                        lasts = calleeLasts(handshake, group.identifier).map { listOf(it as InputWire) },
                    )
                }
                outputs.forEach { group ->
                    channelSources[group] = ChannelSource(
                        description = describe(group),
                        span = callSiteSpan,
                        valid = handshake.getValue(HandshakePorts.valid(group.identifier)).wires().single() as OutputWire,
                        ready = handshake[HandshakePorts.ready(group.identifier)]?.wires()?.single() as InputWire?,
                        lasts = calleeLasts(handshake, group.identifier).map { it as OutputWire },
                    )
                }
            }
        }
    }

    /*
     * The coercion matrix (type-system.md §5): a callee's protocol must be at or below the caller's. A
     * callee strictly below is an island, which must be marked with the caller's own protocol; a callee at
     * the same protocol is not an island, so marking it is an error.
     */
    private fun validateCallProtocol(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): Boolean {
        val calleeName = invocation.gaplFunctionName
        val calleeProtocol = programContext.protocolOf(calleeName)

        when {
            calleeProtocol > protocol -> diagnosticsCollector.reportError(
                BuilderDiagnosticKind.IllegalProtocolCall(functionName, protocol, calleeName, calleeProtocol), callSiteSpan,
            )
            calleeProtocol == protocol -> {
                if (coercion != null) diagnosticsCollector.reportError(
                    BuilderDiagnosticKind.UnnecessaryCoercion(functionName, calleeName, protocol), coercion.span,
                )
                validateCallSpacing(calleeName, callSiteSpan)
            }
            coercion == null -> diagnosticsCollector.reportError(
                BuilderDiagnosticKind.MissingCoercion(functionName, protocol, calleeName, calleeProtocol), callSiteSpan,
            )
            coercion.protocol != protocol -> diagnosticsCollector.reportError(
                BuilderDiagnosticKind.CoercionProtocolMismatch(functionName, protocol, coercion.protocol), coercion.span,
            )
            // A @pure island must be register-free; checked once its callee is built (see `islands`).
            calleeProtocol == Protocol.PURE -> {
                islands += invocation to callSiteSpan
                return true
            }
            // A @valid island inside @ready_valid (coercion C).
            else -> return true
        }
        return false
    }

    /*
     * A @valid callee's items come no closer together than its caller's (no combinator allowed under @valid emits
     * more items than it takes), so a @valid(k') caller can call a @valid(k) callee when k' >= k. Checked here when
     * both are written; when either is `*` the compiler checks it once retiming has chosen (type-system.md,
     * "how a chosen spacing propagates").
     */
    private fun validateCallSpacing(calleeName: String, callSiteSpan: SourceSpan) {
        val callee = programContext.spacingOf(calleeName) as? Spacing.Fixed ?: return
        val caller = functionDefinitionAstNode.spacing as? Spacing.Fixed ?: return
        if (caller.cycles < callee.cycles) diagnosticsCollector.reportError(
            BuilderDiagnosticKind.SpacingTooClose(functionName, caller.cycles, calleeName, callee.cycles), callSiteSpan,
        )
    }

    // Inside a @valid body no call may take more than one input channel - that would be a join.
    private fun validateNoJoin(invocation: Module.Invocation, inputCount: Int, callSiteSpan: SourceSpan) {
        if (protocol == Protocol.VALID && inputCount > 1) {
            diagnosticsCollector.reportError(
                BuilderDiagnosticKind.JoinInValidFunction(functionName, invocation.gaplFunctionName, inputCount),
                callSiteSpan,
            )
        }
    }

    /*
     * fork_*(D, n), n copies as an array, and the splits that copy as a fork does - split_fields_*(D) and
     * split_elements_*(D), each branch taking one part's bits (SplitJoinParts) rather than all of them. The handshake
     * is the fork's: eager an identity island, lazy its own control (recordChannels).
     */
    private fun lowerFork(invocation: Module.Invocation, callSiteSpan: SourceSpan): LoweredCall {
        val structure = invocation.interfaces[0]
        val branchCount = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
        val source = conversionPassThrough(structure, callSiteSpan)
        val sourceWires = source.outputWireVectorGroups.single().wires()
        val datatype = forkDatatype(invocation)
        val parts = SplitJoinParts.byFields(PredefinedFunctionNames.from(invocation.gaplFunctionName))?.let { SplitJoinParts.of(datatype!!, it)!! }

        val branches = List(branchCount) { k -> conversionPassThrough(parts?.get(k)?.structure ?: structure, callSiteSpan) }
        branches.forEachIndexed { k, branch ->
            val taken = parts?.get(k)?.bits?.map { sourceWires[it] } ?: sourceWires
            branch.inputWireVectorGroups.single().wires().zip(taken).forEach { (branchWire, sourceWire) ->
                module.connect(branchWire, sourceWire)
            }
        }

        datatype?.let {
            groupDatatypes[source.inputWireVectorGroups.single()] = it
            branches.forEachIndexed { k, branch ->
                groupDatatypes[branch.outputWireVectorGroups.single()] = parts?.get(k)?.let { part -> SplitJoinParts.datatype(it, part) } ?: it
            }
        }

        return LoweredCall(source.inputWireVectorGroups, branches.flatMap { it.outputWireVectorGroups })
    }

    // fork(D, n)'s datatype, after its count (see ProgramContext); null for fork(T, n).
    private fun forkDatatype(invocation: Module.Invocation) = (invocation.parameters.getOrNull(1) as? DatatypeParameterValue)?.value

    /*
     * map(D, U, op): an island over `op` that keeps the lifecycle and carries `last` (type-system.md, "3b design").
     * Its protocol is the caller's, so it takes no coercion mark; `op` is @pure (checked with every function
     * argument) and must be register-free, like any island.
     */
    private fun lowerMap(invocationName: String, invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing = throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("map", reason), callSiteSpan)

        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - map needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("map takes its caller's protocol, so it is never marked with one")

        val input = (invocation.parameters[0] as DatatypeParameterValue).value
        val output = (invocation.parameters[1] as DatatypeParameterValue).value
        val op = (invocation.parameters[2] as FunctionInstantiationParameterValue).value

        val node = createNodeFromFunctionInvocation(invocationName, op, callSiteSpan)
        val inputs = node.inputWireVectorGroups
        val outputs = node.outputWireVectorGroups
        if (inputs.size != 1 || outputs.size != 1) {
            invalid("'${op.gaplFunctionName}' must take one input and produce one output")
        }
        if (inputs.single().gaplStructure != input.base) {
            invalid("'${op.gaplFunctionName}' takes a different interface than the beats of ${input.describe()}")
        }
        if (outputs.single().gaplStructure != output.base) {
            invalid("'${op.gaplFunctionName}' produces a different interface than ${output.describe()}")
        }

        groupDatatypes[inputs.single()] = input
        groupDatatypes[outputs.single()] = output
        islands += op to callSiteSpan
        channelIslands += ChannelIsland(inputs, outputs, callSiteSpan, lastCount = input.lastCount)
        return IOGroups.fromWireVectorGroups(inputs = inputs, outputs = outputs)
    }

    /*
     * map_lifecycles(D, F): F applied to each inner lifecycle of D. F is invoked as any call would be - a user
     * function, a combinator, an island - and builds all the hardware; the lift only relabels its ports'
     * datatypes and routes D's outer `last` around it (a wire: nothing in a protocol'd body has latency before
     * 2d). Its coercion, if F's protocol is below the caller's, is the mark on the argument.
     */
    private fun lowerMapLifecycles(
        invocationName: String,
        invocation: Module.Invocation,
        callSiteSpan: SourceSpan,
        coercion: ProtocolAnnotationNode?,
        argumentCoercion: ProtocolAnnotationNode?,
    ): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("map_lifecycles", reason), callSiteSpan)

        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - map_lifecycles needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("map_lifecycles takes its caller's protocol; a coercion goes on its function argument")

        val outer = (invocation.parameters[0] as DatatypeParameterValue).value
        val lifted = (invocation.parameters[1] as FunctionInstantiationParameterValue).value
        val inner = when (outer) {
            is Datatype.Stream -> outer.inner
            is Datatype.Infinite -> outer.inner
            else -> throw IllegalStateException("map_lifecycles over ${outer.describe()} - ProgramContext rules this out")
        }
        fun wrap(datatype: Datatype) = if (outer is Datatype.Stream) Datatype.Stream(datatype) else Datatype.Infinite(datatype)

        val groups = invokeFunction(invocationName, lifted, callSiteSpan, argumentCoercion)
        val inputs = groups.inputs.map { it.sourceGroup as InputWireVectorGroup }
        val outputs = groups.outputs.map { it.sourceGroup as OutputWireVectorGroup }
        if (inputs.size != 1) {
            invalid("'${lifted.gaplFunctionName}' must take exactly one input channel, but takes ${inputs.size}")
        }
        // One output too (type-system.md, "variable port counts live only in a family of splits and joins"): every
        // port count that varies stays in that family. A scan lifted keeps `o` and discards `final` inside a wrapper.
        if (outputs.size != 1) {
            invalid("'${lifted.gaplFunctionName}' must produce exactly one output channel, but produces ${outputs.size}")
        }

        fun datatypeOf(group: WireVectorGroup<*>) = groupDatatypes[group] ?: Datatype.Beat(group.gaplStructure, null, "a single beat")
        val takes = datatypeOf(inputs.single())
        if (takes != inner) {
            invalid("'${lifted.gaplFunctionName}' takes ${takes.describe()}, but the lifecycles inside ${outer.describe()} are ${inner.describe()}")
        }

        groupDatatypes[inputs.single()] = outer
        outputs.forEach { groupDatatypes[it] = wrap(datatypeOf(it)) }
        lifts += Lift(inputs.single(), outputs, outerFlags = if (outer is Datatype.Stream) listOf(bitRelay(callSiteSpan)) else emptyList(), callSiteSpan)
        return groups
    }

    // The group positions feeding the group being built, or null for a connection's first group.
    private var upstreamShape: List<Int?>? = null

    /*
     * map_channels(F) (type-system.md §1, "channel arrays"; step 4): F over each channel of the array wired into
     * it, which sets its count c. Built as c calls of F, `name$0` …, each invoked as any call would be - so each
     * lane is a copy of F, as the combinator means; sharing F's loop among the lanes is the compiler's later
     * choice. F takes one channel; each of its outputs becomes an array of c. Its coercion, if F's protocol is
     * below the caller's, is the mark on the argument.
     */
    private fun lowerMapChannels(
        invocationName: String,
        invocation: Module.Invocation,
        callSiteSpan: SourceSpan,
        coercion: ProtocolAnnotationNode?,
        argumentCoercion: ProtocolAnnotationNode?,
    ): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("map_channels", reason), callSiteSpan)

        if (coercion != null) invalid("map_channels takes its caller's protocol; a coercion goes on its function argument")
        val count = upstreamShape?.singleOrNull()
            ?: invalid("it takes its channel count from the array wired into it - write `x => map_channels(F)`, with x one channel array")

        val function = (invocation.parameters[0] as FunctionInstantiationParameterValue).value
        val lanes = List(count) { invokeFunction(ChannelArrays.element(invocationName, it), function, callSiteSpan, argumentCoercion) }
        val first = lanes.first()
        if (first.inputs.size != 1) {
            invalid("'${function.gaplFunctionName}' must take exactly one input channel, but takes ${first.inputs.size}")
        }
        if (first.inputPositions.any { it != null } || first.outputPositions.any { it != null }) {
            invalid("'${function.gaplFunctionName}' has channel array ports; map_channels applies a function of single channels")
        }
        channelArrays[invocationName] = lanes.indices.map { ChannelArrays.element(invocationName, it) }
        module.channelLanes += listOf(channelArrays.getValue(invocationName))

        return IOGroups(
            inputs = lanes.map { it.inputs.single() },
            outputs = first.outputs.indices.flatMap { output -> lanes.map { it.outputs[output] } },
            inputShape = listOf(count),
            outputShape = List(first.outputs.size) { count },
        )
    }

    /*
     * scan(T, S, U, step), fold(T, A, step), standing_scan(T, S, U, step): an island over the step with an
     * AccumulatorFunction attached (type-system.md §1, 3c and 3d designs). The step is an ordinary call; the
     * island's input is a pass-through of the beat interface, since a scan's step sees `last(T)` - the beat plus
     * the channel's `last` - which no channel carries as data. The second input is the seed, a channel of S taken
     * at each lifecycle's first beat. Outputs: scan's per-beat output and its `final` state; fold's result;
     * standing_scan's per-beat output.
     */
    private fun lowerAccumulating(invocationName: String, invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        val name = invocation.gaplFunctionName
        val kind = PredefinedFunctionNames.from(name)!!
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(name, reason), callSiteSpan)

        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - $name needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("$name takes its caller's protocol, so it is never marked with one")

        val input = (invocation.parameters[0] as DatatypeParameterValue).value
        val output = (invocation.parameters[1] as DatatypeParameterValue).value
        val step = (invocation.parameters[2] as FunctionInstantiationParameterValue).value
        val state = invocation.interfaces.single()
        val beat = input.base!!
        val isFold = kind == PredefinedFunctionNames.FOLD || kind == PredefinedFunctionNames.FOLD_WITH_LAST
        val isScan = kind == PredefinedFunctionNames.SCAN
        val stepSeesLast = isScan || kind == PredefinedFunctionNames.FOLD_WITH_LAST

        // The step: scan `last(T), S => U, S`; standing_scan `T, S => U, S`; fold `T, A => A`;
        // fold_with_last `last(T), A => A`.
        val stepNode = createNodeFromFunctionInvocation(invocationName, step, callSiteSpan)
        val stepIn = stepNode.inputWireVectorGroups
        val stepOut = stepNode.outputWireVectorGroups
        val beatPort = if (stepSeesLast) RecordInterfaceStructure(mapOf("value" to beat, "last" to WireInterfaceStructure)) else beat
        val expectedOut = if (isFold) listOf(state) else listOf(output.base!!, state)
        val stepShape = when (kind) {
            PredefinedFunctionNames.SCAN -> "last(T), S => U, S"
            PredefinedFunctionNames.FOLD -> "T, A => A"
            PredefinedFunctionNames.FOLD_WITH_LAST -> "last(T), A => A"
            else -> "T, S => U, S"
        }
        if (stepIn.map { it.gaplStructure } != listOf(beatPort, state) || stepOut.map { it.gaplStructure } != expectedOut) {
            invalid("'${step.gaplFunctionName}' must have the shape $stepShape for the interfaces given")
        }

        // The accumulator: the seed and next in, current to the step's state input.
        val seed = conversionPassThrough(state, callSiteSpan)
        val width = stepIn[1].wires().size
        val accumulator = createHandshakeNode(AccumulatorFunction(width), callSiteSpan)
        val (accInit, accNext, accFire, accLast) = accumulator.inputWireVectorGroups
        val (accCurrent, accInLifecycle) = accumulator.outputWireVectorGroups
        connectWires(accInit.wires(), seed.outputWires())
        connectWires(accNext.wires(), stepOut.last().wires())
        connectWires(stepIn[1].wires(), accCurrent.wires())

        // The beat: a pass-through of T is the island's input; scan's and fold_with_last's step also gets the
        // channel's `last`.
        val beatIn = conversionPassThrough(beat, callSiteSpan)
        val (lastSink, lastSource) = if (kind == PredefinedFunctionNames.STANDING_SCAN) null to null else bitRelay(callSiteSpan)
        if (stepSeesLast) {
            connectWires(stepIn[0].projection(listOf("value"), emptyList(), null).wireVectors.flatMap { it.wires }, beatIn.outputWires())
            connectWires(stepIn[0].projection(listOf("last"), emptyList(), null).wireVectors.flatMap { it.wires }, listOf(lastSource!!))
        } else {
            connectWires(stepIn[0].wires(), beatIn.outputWires())
        }
        val stepLast = lastSource ?: createHandshakeNode(LiteralFunction(1, BigInteger.ZERO), callSiteSpan).outputWires().single()
        val (accumulatorLastSink, accumulatorLastSource) = bitRelay(callSiteSpan)
        module.connect(accLast.wires().single() as InputWire, accumulatorLastSource)

        val (fireSink, fireSource) = bitRelay(callSiteSpan)
        module.connect(accFire.wires().single() as InputWire, fireSource)
        val (validSink, validSource) = bitRelay(callSiteSpan)

        val inputGroup = beatIn.inputWireVectorGroups.single()
        val seedGroup = seed.inputWireVectorGroups.single()
        // scan: the per-beat output, then `final` - the next state, emitted on the last beat. fold: its result.
        val outputGroups = if (isScan) stepOut else listOf(stepOut.first())
        groupDatatypes[inputGroup] = input
        groupDatatypes[outputGroups.first()] = output
        islands += step to callSiteSpan                               // the step must be register-free
        channelIslands += ChannelIsland(
            inputs = listOf(inputGroup),
            outputs = outputGroups,
            span = callSiteSpan,
            accumulator = AccumulatorHooks(
                seed = seedGroup,
                seedOf = name,
                inLifecycle = accInLifecycle.wires().single() as OutputWire,
                fire = fireSink,
                lastSink = lastSink,
                lastSources = if (isScan) listOf(lastSource!!) else emptyList(),
                stepLast = stepLast,
                accumulatorLast = accumulatorLastSink,
                producedWhen = when (kind) {
                    PredefinedFunctionNames.SCAN -> listOf(null, lastSource)
                    PredefinedFunctionNames.FOLD, PredefinedFunctionNames.FOLD_WITH_LAST -> listOf(lastSource)
                    else -> listOf(null)
                },
                validSink = validSink,
                validSource = validSource,
            ),
        )
        return IOGroups.fromWireVectorGroups(inputs = listOf(inputGroup, seedGroup), outputs = outputGroups)
    }

    /*
     * map_stages(D, E, { I, O -> f(I, O) }): one call of f per pair of corresponding stages (type-system.md §1, 3d
     * design), each an ordinary call with f's own handshake ports. Two stage trackers decide which call is live:
     * the input side's routes each beat to the active stage's call - its valid, and under @ready_valid that call's
     * ready back - projecting the base's wires onto the stage's beat; the output side's takes the active stage's
     * output, laid back onto E's base, with its flags. Flags shallower than the seq belong to enclosing lifecycles
     * and are routed around, a wire as in map_lifecycles (nothing here has latency before 2d).
     *
     * scan_stages(D, E, S, { I, O -> f(I, O) }) is the same with `state` set: each call also takes `s: S` and
     * produces `s_end: S`. The combinator's seed (its second input) goes to stage 0's `s`, each stage's `s_end` to
     * the next stage's `s` through a one-entry buffer - directly, the stage's last beat could not be consumed
     * until the next stage started, which waits for that beat - and the last stage's `s_end` is its `final`.
     */
    private fun lowerStages(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?, state: InterfaceStructure?): IOGroups {
        val name = invocation.gaplFunctionName
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(name, reason), callSiteSpan)

        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - $name needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("$name takes its caller's protocol, so it is never marked with one")
        if (state != null && protocol != Protocol.READY_VALID) {
            invalid("'$functionName' is $protocol - scan_stages hands state between stages as channels, which only @ready_valid can join")
        }
        val ports = if (state != null) 2 else 1

        val input = (invocation.parameters[0] as DatatypeParameterValue).value
        val output = (invocation.parameters[1] as DatatypeParameterValue).value
        val calls = invocation.parameters.drop(2).map { (it as FunctionInstantiationParameterValue).value }
        val (inputSeq, wrapping) = StageLayout.unwrap(input)!!
        val (outputSeq, _) = StageLayout.unwrap(output)!!
        val inputKinds = StageLayout.streamStages(inputSeq).getOrElse { invalid(it.message!!) }
        val outputKinds = StageLayout.streamStages(outputSeq).getOrElse { invalid(it.message!!) }
        val depth = StageLayout.depth(wrapping)
        val readyValid = protocol == Protocol.READY_VALID

        // The boundary: one sink and one source, which wireChannels wires into the body's channels.
        val inBase = conversionPassThrough(inputSeq.base, callSiteSpan)
        val outBase = conversionPassThrough(outputSeq.base, callSiteSpan)
        val inputGroup = inBase.inputWireVectorGroups.single()
        val outputGroup = outBase.outputWireVectorGroups.single()
        groupDatatypes[inputGroup] = input
        groupDatatypes[outputGroup] = output
        loweredCallOutputs += outBase                           // a channel, not a name for wires
        val (inValidSink, inValid) = bitRelay(callSiteSpan)
        val inLasts = lastRelays(input.lastCount, callSiteSpan)
        val (outReadySink, outReady) = if (readyValid) bitRelay(callSiteSpan) else null to null

        val inTracker = createHandshakeNode(StageTrackerFunction(inputKinds, depth, input.lastCount), callSiteSpan)
        val outTracker = createHandshakeNode(StageTrackerFunction(outputKinds, depth, output.lastCount), callSiteSpan)
        val inActive = calls.indices.map { outputBit(inTracker, it) }
        val outActive = calls.indices.map { outputBit(outTracker, it) }

        val inReadies = mutableListOf<OutputWire>()
        val outValids = mutableListOf<OutputWire>()
        val outData = mutableListOf<List<OutputWire>>()      // each stage's output, laid onto E's base
        val outFlags = mutableListOf<List<OutputWire>>()     // each stage's own flags, from the seq's depth down
        val stateCalls = mutableListOf<StateCall>()          // scan_stages: each stage's `s` and `s_end`

        calls.forEachIndexed { k, call ->
            val (stageName, stageIn) = inputSeq.stages[k]
            val stageOut = outputSeq.stages[k].second
            val calleeProtocol = programContext.protocolOf(call.gaplFunctionName)
            if (calleeProtocol != protocol) {
                invalid("'${call.gaplFunctionName}' is $calleeProtocol, but $name's function must have its caller's protocol, $protocol")
            }
            val node = createNodeFromFunctionInvocation(AnonymousIdentifierGenerator.genIdentifier(), call, callSiteSpan)
            val dataIn = node.inputWireVectorGroups.filter { !HandshakePorts.isHandshakePort(it.identifier) }
            val dataOut = node.outputWireVectorGroups.filter { !HandshakePorts.isHandshakePort(it.identifier) }
            val handshake = (node.inputWireVectorGroups + node.outputWireVectorGroups)
                .filter { HandshakePorts.isHandshakePort(it.identifier) }.associateBy { it.identifier }
            if (dataIn.size != ports || dataOut.size != ports) {
                invalid(if (state == null) "'${call.gaplFunctionName}' must take one input and produce one output"
                        else "'${call.gaplFunctionName}' must take the stage and the state, and produce the stage and the state")
            }
            if (state != null && (dataIn[1].gaplStructure != state || dataOut[1].gaplStructure != state)) {
                invalid("'${call.gaplFunctionName}' must take and produce the state as its second input and output")
            }
            fun datatypeOf(group: WireVectorGroup<*>) = groupDatatypes[group] ?: Datatype.Beat(group.gaplStructure, null, "a single beat")
            if (datatypeOf(dataIn.first()) != stageIn) {
                invalid("for stage '$stageName', '${call.gaplFunctionName}' takes ${datatypeOf(dataIn.first()).describe()}, but the stage is ${stageIn.describe()}")
            }
            if (datatypeOf(dataOut.first()) != stageOut) {
                invalid("for stage '$stageName', '${call.gaplFunctionName}' produces ${datatypeOf(dataOut.first()).describe()}, but E's stage is ${stageOut.describe()}")
            }
            fun port(name: String) = handshake.getValue(name).wires().single()
            val inName = dataIn.first().identifier
            val outName = dataOut.first().identifier
            if (state != null) stateCalls += StateCall(dataIn[1], dataOut[1], ::port)

            connectWires(dataIn.first().wires(), stageBits(inBase.outputWires(), stageIn, inputSeq.base) ?: invalid("stage '$stageName' is not a view of ${inputSeq.name}'s base"))
            module.connect(port(HandshakePorts.valid(inName)) as InputWire, andGate(inValid, inActive[k], callSiteSpan))
            calleeLasts(handshake, inName).forEachIndexed { j, last -> module.connect(last as InputWire, inLasts[depth + j].second) }
            if (readyValid) inReadies += andGate(port(HandshakePorts.ready(inName)) as OutputWire, inActive[k], callSiteSpan)
            handshake[HandshakePorts.ENABLE]?.let { calleeEnable ->
                val own = enable ?: throw IllegalStateException("'$functionName' uses map_stages but has no enable - ProgramContext.needsEnable disagrees, a compiler bug")
                module.connect(calleeEnable.wires().single() as InputWire, own)
            }

            var stageValid = port(HandshakePorts.valid(outName)) as OutputWire
            var stageFlags = calleeLasts(handshake, outName).map { it as OutputWire }
            var stageData = dataOut.first().wires().map { it as OutputWire }
            // Under @valid nothing waits, so the merge needs every stage to take the same time: island retiming
            // delays each to the slowest (StageDelayFunction). Under @ready_valid the output tracker makes them wait.
            if (!readyValid && calls.size > 1) {
                val delay = createHandshakeNode(StageDelayFunction(stageData.size, stageFlags.size, 0, node.name(), inTracker.name()), callSiteSpan)
                val (validIn, flagsIn, dataIn) = Triple(delay.inputWireVectorGroups.first(), delay.inputWireVectorGroups.drop(1).dropLast(1), delay.inputWireVectorGroups.last())
                module.connect(validIn.wires().single() as InputWire, stageValid)
                flagsIn.zip(stageFlags).forEach { (sink, flag) -> module.connect(sink.wires().single() as InputWire, flag) }
                connectWires(dataIn.wires(), stageData)
                val outs = delay.outputWireVectorGroups
                stageValid = outs.first().wires().single() as OutputWire
                stageFlags = outs.drop(1).dropLast(1).map { it.wires().single() as OutputWire }
                stageData = outs.last().wires().map { it as OutputWire }
            }
            outValids += andGate(stageValid, outActive[k], callSiteSpan)
            if (readyValid) module.connect(port(HandshakePorts.ready(outName)) as InputWire, andGate(outReady!!, outActive[k], callSiteSpan))
            outData += onBase(stageData, stageOut, outputSeq.base, callSiteSpan)
                ?: invalid("E's stage '${outputSeq.stages[k].first}' is not a view of ${outputSeq.name}'s base")
            outFlags += stageFlags
        }

        // The output: the active stage's beat, valid and flags; flags above the seq come straight from the input.
        val width = outData.first().size
        val selected = outData.indices.map { k -> bitwise(BitwiseAndFunction(width), outData[k], List(width) { outActive[k] }, callSiteSpan) }
        connectWires(outBase.inputWires(), selected.reduce { a, b -> bitwise(BitwiseOrFunction(width), a, b, callSiteSpan) })
        val outValid = orGate(outValids, callSiteSpan)
        val outLasts = (0 until output.lastCount).map { d ->
            if (d < depth) inLasts[d].second
            else orGate(outFlags.indices.mapNotNull { k -> outFlags[k].getOrNull(d - depth)?.let { andGate(it, outActive[k], callSiteSpan) } }, callSiteSpan)
        }
        val inReady = if (readyValid) orGate(inReadies, callSiteSpan) else null

        // Each tracker advances on its own side's handshake - frozen with the rest of the function under coercion C.
        fun fire(valid: OutputWire, ready: OutputWire?) =
            (ready ?: enable)?.let { andGate(valid, it, callSiteSpan) } ?: valid
        module.connect(inputBit(inTracker, 0), fire(inValid, inReady))
        inLasts.forEachIndexed { d, (_, last) -> module.connect(inputBit(inTracker, 1 + d), last) }
        module.connect(inputBit(outTracker, 0), fire(outValid, outReady))
        outLasts.forEachIndexed { d, last -> module.connect(inputBit(outTracker, 1 + d), last) }

        channelSinks += ChannelSink(listOf(inputGroup), listOf(inValidSink), inReady, "the input of $name", inLasts.map { listOf(it.first) })
        channelSources[outputGroup] = ChannelSource(describe(outputGroup), callSiteSpan, outValid, outReadySink, outLasts)
        if (state == null) return IOGroups.fromWireVectorGroups(inputs = listOf(inputGroup), outputs = listOf(outputGroup))

        // scan_stages: the seed into stage 0, a buffered handoff between each pair of stages, stage K-1's out as final.
        val seed = conversionPassThrough(state, callSiteSpan)
        val (seedValidSink, seedValid) = bitRelay(callSiteSpan)
        val first = stateCalls.first()
        connectWires(first.s.wires(), seed.outputWires())
        module.connect(first.port(HandshakePorts.valid(first.s.identifier)) as InputWire, seedValid)
        channelSinks += ChannelSink(seed.inputWireVectorGroups, listOf(seedValidSink), first.port(HandshakePorts.ready(first.s.identifier)) as OutputWire, "the seed of $name")

        stateCalls.zipWithNext { from, to ->
            val buffer = createHandshakeNode(ChannelBufferFunction(from.sEnd.wires().size), callSiteSpan)
            val (inValidPort, inDataPort, outReadyPort) = buffer.inputWireVectorGroups
            val (inReadyPort, outValidPort, outDataPort) = buffer.outputWireVectorGroups
            module.connect(inValidPort.wires().single() as InputWire, from.port(HandshakePorts.valid(from.sEnd.identifier)) as OutputWire)
            connectWires(inDataPort.wires(), from.sEnd.wires())
            module.connect(from.port(HandshakePorts.ready(from.sEnd.identifier)) as InputWire, inReadyPort.wires().single() as OutputWire)
            connectWires(to.s.wires(), outDataPort.wires())
            module.connect(to.port(HandshakePorts.valid(to.s.identifier)) as InputWire, outValidPort.wires().single() as OutputWire)
            module.connect(outReadyPort.wires().single() as InputWire, to.port(HandshakePorts.ready(to.s.identifier)) as OutputWire)
        }

        val last = stateCalls.last()
        val finalPass = conversionPassThrough(state, callSiteSpan)
        loweredCallOutputs += finalPass
        connectWires(finalPass.inputWires(), last.sEnd.wires())
        val (finalReadySink, finalReady) = bitRelay(callSiteSpan)
        module.connect(last.port(HandshakePorts.ready(last.sEnd.identifier)) as InputWire, finalReady)
        val finalGroup = finalPass.outputWireVectorGroups.single()
        channelSources[finalGroup] = ChannelSource(describe(finalGroup), callSiteSpan, last.port(HandshakePorts.valid(last.sEnd.identifier)) as OutputWire, finalReadySink)
        return IOGroups.fromWireVectorGroups(inputs = listOf(inputGroup) + seed.inputWireVectorGroups, outputs = listOf(outputGroup, finalGroup))
    }

    // One stage's call, for scan_stages: its state input and output, and its handshake ports by name.
    private class StateCall(val s: InputWireVectorGroup, val sEnd: OutputWireVectorGroup, val port: (String) -> Wire)

    // A stage tracker's fire: its side's handshake, or under @valid its valid - frozen under coercion C.
    private fun trackerFire(valid: OutputWire, ready: OutputWire?, span: SourceSpan) =
        (ready ?: enable)?.let { andGate(valid, it, span) } ?: valid

    /*
     * split_stages(D): a seq into one channel per stage (type-system.md §1, 3e design) - map_stages' input side with no
     * calls. A tracker routes each beat to its stage's channel, projected onto the stage's beat; under @ready_valid
     * the input takes the active channel's ready. D is a seq or infinite(seq), so the seq's own flags are at depth
     * 0, and a stage's flags are the channel's from there down. Each output keeps step with the input: split_stages(packet)
     * gives one lifecycle of each stage per packet, split_stages(infinite(packet)) one never-ending lifecycle of each stage
     * (`infinite(hdr0)`, not `hdr0`, which would claim one hdr0 for the whole run). See type-system.md, "split and
     * concat keep step".
     */
    private fun lowerSplitStages(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("split_stages", reason), callSiteSpan)
        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - split_stages needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("split_stages takes its caller's protocol, so it is never marked with one")

        val input = (invocation.parameters[0] as DatatypeParameterValue).value
        val (seq, wrapping) = StageLayout.unwrap(input)!!
        val kinds = StageLayout.streamStages(seq).getOrElse { invalid(it.message!!) }
        val readyValid = protocol == Protocol.READY_VALID

        val inBase = conversionPassThrough(seq.base, callSiteSpan)
        val inputGroup = inBase.inputWireVectorGroups.single()
        groupDatatypes[inputGroup] = input
        val (inValidSink, inValid) = bitRelay(callSiteSpan)
        val inLasts = lastRelays(input.lastCount, callSiteSpan)
        val tracker = createHandshakeNode(StageTrackerFunction(kinds, 0, input.lastCount), callSiteSpan)

        val readies = mutableListOf<OutputWire>()
        val outputs = seq.stages.mapIndexed { k, (stageName, stage) ->
            val out = conversionPassThrough(stageBeat(stage)!!.structure, callSiteSpan)
            loweredCallOutputs += out
            connectWires(out.inputWires(), stageBits(inBase.outputWires(), stage, seq.base) ?: invalid("stage '$stageName' is not a view of ${seq.name}'s base"))
            val group = out.outputWireVectorGroups.single()
            groupDatatypes[group] = StageLayout.rewrap(stage, wrapping)
            val (readySink, ready) = if (readyValid) bitRelay(callSiteSpan) else null to null
            ready?.let { readies += andGate(it, outputBit(tracker, k), callSiteSpan) }
            channelSources[group] = ChannelSource(
                describe(group), callSiteSpan, andGate(inValid, outputBit(tracker, k), callSiteSpan), readySink,
                inLasts.take(stage.lastCount).map { it.second },
            )
            group
        }

        val inReady = if (readyValid) orGate(readies, callSiteSpan) else null
        module.connect(inputBit(tracker, 0), trackerFire(inValid, inReady, callSiteSpan))
        inLasts.forEachIndexed { d, (_, last) -> module.connect(inputBit(tracker, 1 + d), last) }
        channelSinks += ChannelSink(listOf(inputGroup), listOf(inValidSink), inReady, "the input of split_stages", inLasts.map { listOf(it.first) })
        return IOGroups.fromWireVectorGroups(inputs = listOf(inputGroup), outputs = outputs)
    }

    /*
     * join_stages(D): one channel per stage into a seq (type-system.md §1, 3e design) - map_stages' output side with no
     * calls. A tracker takes each stage's lifecycle from its channel in turn, laid onto the seq's base; the other
     * channels wait, which is a join, so @ready_valid only. Each input keeps step with the output, as for split:
     * join_stages(infinite(packet)) takes `infinite(hdr0)` and so on.
     */
    private fun lowerJoinStages(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("join_stages", reason), callSiteSpan)
        if (coercion != null) invalid("join_stages takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) {
            invalid("'$functionName' is $protocol - join_stages waits on each stage's channel in turn, a join, which needs @ready_valid")
        }

        val output = (invocation.parameters[0] as DatatypeParameterValue).value
        val (seq, wrapping) = StageLayout.unwrap(output)!!
        val kinds = StageLayout.streamStages(seq).getOrElse { invalid(it.message!!) }

        val outBase = conversionPassThrough(seq.base, callSiteSpan)
        val outputGroup = outBase.outputWireVectorGroups.single()
        groupDatatypes[outputGroup] = output
        loweredCallOutputs += outBase
        val (outReadySink, outReady) = bitRelay(callSiteSpan)
        val tracker = createHandshakeNode(StageTrackerFunction(kinds, 0, output.lastCount), callSiteSpan)
        val active = seq.stages.indices.map { outputBit(tracker, it) }

        val valids = mutableListOf<OutputWire>()
        val data = mutableListOf<List<OutputWire>>()
        val flags = mutableListOf<List<OutputWire>>()
        val inputs = seq.stages.mapIndexed { k, (stageName, stage) ->
            val stageIn = conversionPassThrough(stageBeat(stage)!!.structure, callSiteSpan)
            val group = stageIn.inputWireVectorGroups.single()
            groupDatatypes[group] = StageLayout.rewrap(stage, wrapping)
            val (validSink, valid) = bitRelay(callSiteSpan)
            val lasts = lastRelays(stage.lastCount, callSiteSpan)
            channelSinks += ChannelSink(
                listOf(group), listOf(validSink), andGate(outReady, active[k], callSiteSpan), "stage '$stageName' of join_stages",
                lasts.map { listOf(it.first) },
            )
            valids += andGate(valid, active[k], callSiteSpan)
            data += onBase(stageIn.outputWires(), stage, seq.base, callSiteSpan) ?: invalid("stage '$stageName' is not a view of ${seq.name}'s base")
            flags += lasts.map { it.second }
            group
        }

        val width = data.first().size
        val selected = data.indices.map { k -> bitwise(BitwiseAndFunction(width), data[k], List(width) { active[k] }, callSiteSpan) }
        connectWires(outBase.inputWires(), selected.reduce { a, b -> bitwise(BitwiseOrFunction(width), a, b, callSiteSpan) })
        val outValid = orGate(valids, callSiteSpan)
        val outLasts = (0 until output.lastCount).map { d ->
            orGate(flags.indices.mapNotNull { k -> flags[k].getOrNull(d)?.let { andGate(it, active[k], callSiteSpan) } }, callSiteSpan)
        }
        module.connect(inputBit(tracker, 0), trackerFire(outValid, outReady, callSiteSpan))
        outLasts.forEachIndexed { d, last -> module.connect(inputBit(tracker, 1 + d), last) }
        channelSources[outputGroup] = ChannelSource(describe(outputGroup), callSiteSpan, outValid, outReadySink, outLasts)
        return IOGroups.fromWireVectorGroups(inputs = inputs, outputs = listOf(outputGroup))
    }

    // to_stream(T): a single beat as a one-beat stream - the same channel, with `last` always set.
    private fun lowerToStream(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("to_stream", reason), callSiteSpan)
        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - to_stream needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("to_stream takes its caller's protocol, so it is never marked with one")

        val beat = (invocation.parameters[0] as DatatypeParameterValue).value
        val node = conversionPassThrough(beat.base!!, callSiteSpan)
        loweredCallOutputs += node
        val input = node.inputWireVectorGroups.single()
        val output = node.outputWireVectorGroups.single()
        groupDatatypes[input] = beat
        groupDatatypes[output] = Datatype.Stream(beat)
        val (validSink, valid) = bitRelay(callSiteSpan)
        val (readySink, ready) = if (protocol == Protocol.READY_VALID) bitRelay(callSiteSpan) else null to null
        val one = createHandshakeNode(LiteralFunction(1, BigInteger.ONE), callSiteSpan).outputWires().single()
        channelSinks += ChannelSink(listOf(input), listOf(validSink), ready, "the input of to_stream")
        channelSources[output] = ChannelSource(describe(output), callSiteSpan, valid, readySink, listOf(one))
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = listOf(output))
    }

    // buffer(D, n): n one-entry buffers in a chain, carrying each item's data and flags. buffer_ram(D, n): one
    // RamFifoFunction holding them all.
    private fun lowerBuffer(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        val name = invocation.gaplFunctionName
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(name, reason), callSiteSpan)
        if (coercion != null) invalid("$name takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - a buffer holds items, so it needs @ready_valid's backpressure")

        val datatype = (invocation.parameters[0] as DatatypeParameterValue).value
        val count = (invocation.parameters[1] as IntegerParameterValue).value.intValueExact()
        val structure = invocation.interfaces.single()
        val inPass = conversionPassThrough(structure, callSiteSpan)
        val outPass = conversionPassThrough(structure, callSiteSpan)
        loweredCallOutputs += outPass
        val input = inPass.inputWireVectorGroups.single()
        val output = outPass.outputWireVectorGroups.single()
        groupDatatypes[input] = datatype
        groupDatatypes[output] = datatype

        val (validSink, valid) = bitRelay(callSiteSpan)
        val lasts = lastRelays(datatype.lastCount, callSiteSpan)
        val (readySink, ready) = bitRelay(callSiteSpan)
        val width = inPass.outputWires().size + lasts.size
        val buffers = if (PredefinedFunctionNames.from(name) == PredefinedFunctionNames.BUFFER_RAM) {
            listOf(createHandshakeNode(RamFifoFunction(width, count), callSiteSpan))
        } else {
            List(count) { createHandshakeNode(ChannelBufferFunction(width), callSiteSpan) }
        }
        var item = valid to (inPass.outputWires() + lasts.map { it.second })
        buffers.forEachIndexed { b, buffer ->
            val (inValidPort, inDataPort, outReadyPort) = buffer.inputWireVectorGroups
            val (_, outValidPort, outDataPort) = buffer.outputWireVectorGroups
            module.connect(inValidPort.wires().single() as InputWire, item.first)
            connectWires(inDataPort.wires(), item.second)
            val downstreamReady = buffers.getOrNull(b + 1)?.let { outputBit(it, 0) } ?: ready
            module.connect(outReadyPort.wires().single() as InputWire, downstreamReady)
            item = (outValidPort.wires().single() as OutputWire) to outDataPort.wires().map { it as OutputWire }
        }
        val (outValid, outItem) = item
        connectWires(outPass.inputWires(), outItem.take(inPass.outputWires().size))

        channelSinks += ChannelSink(listOf(input), listOf(validSink), outputBit(buffers.first(), 0), "the input of $name", lasts.map { listOf(it.first) })
        channelSources[output] = ChannelSource(describe(output), callSiteSpan, outValid, readySink, outItem.drop(inPass.outputWires().size))
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = listOf(output))
    }

    /*
     * split_lifecycles(D, c) (type-system.md, "`dispatch` and `collect`"): D's lifecycles handed to c lanes of D in turn,
     * each whole to one lane - a tracker over c stages, moving on as a lifecycle's end is taken (LaneLifecycles). Every
     * lane sees the input's data and flags; only the current lane's valid is set, and the input takes its ready, so a
     * lane not ready holds the rest. @ready_valid only, as decided: join_lifecycles needs it, and the pair go together.
     */
    private fun lowerSplitLifecycles(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("split_lifecycles", reason), callSiteSpan)
        if (coercion != null) invalid("split_lifecycles takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - split_lifecycles holds a lifecycle until its lane takes it, which needs @ready_valid")

        val datatype = (invocation.parameters[0] as DatatypeParameterValue).value
        val lanes = (invocation.parameters[1] as IntegerParameterValue).value.intValueExact()
        val streams = LaneLifecycles.streams(datatype)!!

        val inBase = conversionPassThrough(datatype.base!!, callSiteSpan)
        val inputGroup = inBase.inputWireVectorGroups.single()
        groupDatatypes[inputGroup] = datatype
        val (inValidSink, inValid) = bitRelay(callSiteSpan)
        val inLasts = lastRelays(datatype.lastCount, callSiteSpan)
        val tracker = createHandshakeNode(StageTrackerFunction(List(lanes) { streams }, 0, datatype.lastCount), callSiteSpan)

        val readies = mutableListOf<OutputWire>()
        val outputs = (0 until lanes).map { k ->
            val out = conversionPassThrough(datatype.base!!, callSiteSpan)
            loweredCallOutputs += out
            connectWires(out.inputWires(), inBase.outputWires())
            val group = out.outputWireVectorGroups.single()
            groupDatatypes[group] = datatype
            val (readySink, ready) = bitRelay(callSiteSpan)
            readies += andGate(ready, outputBit(tracker, k), callSiteSpan)
            channelSources[group] = ChannelSource(
                describe(group), callSiteSpan, andGate(inValid, outputBit(tracker, k), callSiteSpan), readySink, inLasts.map { it.second },
            )
            group
        }

        val inReady = orGate(readies, callSiteSpan)
        module.connect(inputBit(tracker, 0), trackerFire(inValid, inReady, callSiteSpan))
        inLasts.forEachIndexed { d, (_, last) -> module.connect(inputBit(tracker, 1 + d), last) }
        channelSinks += ChannelSink(listOf(inputGroup), listOf(inValidSink), inReady, "the input of split_lifecycles", inLasts.map { listOf(it.first) })
        return IOGroups.fromWireVectorGroups(inputs = listOf(inputGroup), outputs = outputs).copy(outputShape = listOf(lanes))
    }

    /*
     * join_lifecycles(D) (type-system.md, "`dispatch` and `collect`"): an array of c lanes of D taken back in turn, a
     * whole lifecycle from each - the same tracker over c stages, on the output side; every other lane waits with its
     * ready low, so @ready_valid only. In the order split_lifecycles handed them out, provided each lane gives exactly
     * one lifecycle per lifecycle it took (assumed, not checked: todo.md). c comes from the array wired into it.
     */
    private fun lowerJoinLifecycles(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("join_lifecycles", reason), callSiteSpan)
        if (coercion != null) invalid("join_lifecycles takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - join_lifecycles waits on each lane in turn, a join, which needs @ready_valid")
        val lanes = upstreamShape?.singleOrNull()
            ?: invalid("it takes its lane count from the array wired into it - write `x => join_lifecycles(D)`, with x one channel array")

        val datatype = (invocation.parameters[0] as DatatypeParameterValue).value
        val streams = LaneLifecycles.streams(datatype)!!
        val outBase = conversionPassThrough(datatype.base!!, callSiteSpan)
        val outputGroup = outBase.outputWireVectorGroups.single()
        groupDatatypes[outputGroup] = datatype
        loweredCallOutputs += outBase
        val (outReadySink, outReady) = bitRelay(callSiteSpan)
        val tracker = createHandshakeNode(StageTrackerFunction(List(lanes) { streams }, 0, datatype.lastCount), callSiteSpan)
        val active = (0 until lanes).map { outputBit(tracker, it) }

        val valids = mutableListOf<OutputWire>()
        val data = mutableListOf<List<OutputWire>>()
        val flags = mutableListOf<List<OutputWire>>()
        val inputs = (0 until lanes).map { k ->
            val laneIn = conversionPassThrough(datatype.base!!, callSiteSpan)
            val group = laneIn.inputWireVectorGroups.single()
            groupDatatypes[group] = datatype
            val (validSink, valid) = bitRelay(callSiteSpan)
            val lasts = lastRelays(datatype.lastCount, callSiteSpan)
            channelSinks += ChannelSink(
                listOf(group), listOf(validSink), andGate(outReady, active[k], callSiteSpan), "lane $k of join_lifecycles",
                lasts.map { listOf(it.first) },
            )
            valids += andGate(valid, active[k], callSiteSpan)
            data += laneIn.outputWires().map { it as OutputWire }
            flags += lasts.map { it.second }
            group
        }

        val width = data.first().size
        val selected = data.indices.map { k -> bitwise(BitwiseAndFunction(width), data[k], List(width) { active[k] }, callSiteSpan) }
        connectWires(outBase.inputWires(), selected.reduce { a, b -> bitwise(BitwiseOrFunction(width), a, b, callSiteSpan) })
        val outValid = orGate(valids, callSiteSpan)
        val outLasts = (0 until datatype.lastCount).map { d ->
            orGate(flags.indices.map { k -> andGate(flags[k][d], active[k], callSiteSpan) }, callSiteSpan)
        }
        module.connect(inputBit(tracker, 0), trackerFire(outValid, outReady, callSiteSpan))
        outLasts.forEachIndexed { d, last -> module.connect(inputBit(tracker, 1 + d), last) }
        channelSources[outputGroup] = ChannelSource(describe(outputGroup), callSiteSpan, outValid, outReadySink, outLasts)
        return IOGroups.fromWireVectorGroups(inputs = inputs, outputs = listOf(outputGroup)).copy(inputShape = listOf(lanes))
    }

    /*
     * join_fields(D) / join_elements(D) (type-system.md, "variable port counts live only in a family of splits and
     * joins"): one channel per part - a record's fields, or a vector's elements as an array i[n] - joined item by item
     * into D, each part's bits laid where SplitJoinParts puts them. The parts' lifecycles must match beat for beat (a
     * rate contract, unchecked); the output carries the first part's flags. A join, so @ready_valid only.
     */
    private fun lowerJoinParts(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        val name = invocation.gaplFunctionName
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(name, reason), callSiteSpan)
        if (coercion != null) invalid("$name takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - $name joins channels, which needs @ready_valid")

        val datatype = (invocation.parameters[1] as DatatypeParameterValue).value
        val fields = SplitJoinParts.byFields(PredefinedFunctionNames.from(name))!!
        val parts = SplitJoinParts.of(datatype, fields)!!
        val passes = parts.map { conversionPassThrough(it.structure, callSiteSpan) }
        val joined = conversionPassThrough(datatype.base!!, callSiteSpan)
        loweredCallOutputs += joined
        val joinedWires = joined.inputWires()
        val inputs = parts.zip(passes).map { (part, pass) ->
            connectWires(part.bits.map { joinedWires[it] }, pass.outputWires())
            pass.inputWireVectorGroups.single().also { groupDatatypes[it] = SplitJoinParts.datatype(datatype, part) }
        }
        val outputGroup = joined.outputWireVectorGroups.single()
        groupDatatypes[outputGroup] = datatype

        val function = IslandControlFunction(parts.size, 1, producedByCallee = false)
        val control = createHandshakeNode(function, callSiteSpan)
        val flags = inputs.map { lastRelays(datatype.lastCount, callSiteSpan) }
        inputs.forEachIndexed { k, group ->
            channelSinks += ChannelSink(
                listOf(group), listOf(inputBit(control, function.inValid(k))), outputBit(control, function.inReady(k)),
                "${if (fields) "field '${parts[k].name}'" else "element ${parts[k].name}"} of $name", flags[k].map { listOf(it.first) },
            )
        }
        channelSources[outputGroup] = ChannelSource(
            describe(outputGroup), callSiteSpan, outputBit(control, function.outValid(0)), inputBit(control, function.outReady(0)),
            flags[0].map { it.second },
        )
        val groups = IOGroups.fromWireVectorGroups(inputs = inputs, outputs = listOf(outputGroup))
        return if (fields) groups else groups.copy(inputShape = listOf(inputs.size))
    }

    /*
     * take_front(V, n) / drop_front(V, n) (type-system.md §1, 3e design): one handshake primitive over the channel,
     * told where each lane's bits are, so any element type works. take_front works under both protocols (it never
     * emits more than it takes); drop_front can emit two beats for its last, so @ready_valid only.
     */
    private fun lowerFront(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        val name = invocation.gaplFunctionName
        val drops = PredefinedFunctionNames.from(name) == PredefinedFunctionNames.DROP_FRONT
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(name, reason), callSiteSpan)
        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - $name needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("$name takes its caller's protocol, so it is never marked with one")
        if (drops && protocol != Protocol.READY_VALID) {
            invalid("'$functionName' is $protocol - drop_front can emit two beats for its last, which needs @ready_valid")
        }
        val readyValid = protocol == Protocol.READY_VALID

        val vector = invocation.interfaces.single() as VectorInterfaceStructure
        val count = (invocation.parameters[0] as IntegerParameterValue).value.intValueExact()
        val datatype = (invocation.parameters[1] as DatatypeParameterValue).value
        val lanes = (0 until vector.size).map { ViewLayout.selectedBits(vector, emptyList(), listOf(it), null) }

        val inPass = conversionPassThrough(vector, callSiteSpan)
        val outPass = conversionPassThrough(vector, callSiteSpan)
        loweredCallOutputs += outPass
        val input = inPass.inputWireVectorGroups.single()
        val output = outPass.outputWireVectorGroups.single()
        groupDatatypes[input] = datatype
        groupDatatypes[output] = datatype
        val width = inPass.outputWires().size

        val node = createHandshakeNode(
            if (drops) DropFrontFunction(lanes, width, count) else TakeFrontFunction(lanes, width, count), callSiteSpan,
        )
        val (validSink, valid) = bitRelay(callSiteSpan)
        val (lastSink, last) = bitRelay(callSiteSpan)
        val (readySink, ready) = if (readyValid) bitRelay(callSiteSpan) else null to null
        val one by lazy { createHandshakeNode(LiteralFunction(1, BigInteger.ONE), callSiteSpan).outputWires().single() }
        val ports = node.inputWireVectorGroups
        module.connect(ports[0].wires().single() as InputWire, valid)
        module.connect(ports[1].wires().single() as InputWire, last)
        connectWires(ports[2].wires(), inPass.outputWires())
        module.connect(ports[3].wires().single() as InputWire, ready ?: one)
        if (!drops) module.connect(ports[4].wires().single() as InputWire, enable ?: one)
        val (inReady, outValid, outLast, outData) = node.outputWireVectorGroups
        connectWires(outPass.inputWires(), outData.wires())

        channelSinks += ChannelSink(
            listOf(input), listOf(validSink), if (readyValid) inReady.wires().single() as OutputWire else null,
            "the input of $name", listOf(listOf(lastSink)),
        )
        channelSources[output] = ChannelSource(
            describe(output), callSiteSpan, outValid.wires().single() as OutputWire, readySink,
            listOf(outLast.wires().single() as OutputWire),
        )
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = listOf(output))
    }

    /*
     * splice(D, n) (type-system.md §1, 3e design): the first n lanes of a lifecycle of the first input, then all of a
     * lifecycle of the second - one handshake primitive over both channels. It joins two channels and can add a
     * beat, so @ready_valid only. D is the channels' whole datatype, its flags those of its one stream level.
     */
    private fun lowerSplice(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("splice", reason), callSiteSpan)
        if (coercion != null) invalid("splice takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - splice joins two channels and can add a beat, which needs @ready_valid")

        val datatype = (invocation.parameters[0] as DatatypeParameterValue).value
        val count = (invocation.parameters[1] as IntegerParameterValue).value.intValueExact()
        val vector = invocation.interfaces.single() as VectorInterfaceStructure
        val lanes = (0 until vector.size).map { ViewLayout.selectedBits(vector, emptyList(), listOf(it), null) }

        val passes = List(3) { conversionPassThrough(vector, callSiteSpan) }
        loweredCallOutputs += passes[2]
        val inputs = passes.take(2).map { it.inputWireVectorGroups.single() }
        val output = passes[2].outputWireVectorGroups.single()
        inputs.forEach { groupDatatypes[it] = datatype }
        groupDatatypes[output] = datatype
        val width = passes[0].outputWires().size

        val node = createHandshakeNode(SpliceFunction(lanes, width, count), callSiteSpan)
        val ports = node.inputWireVectorGroups
        val valids = List(2) { bitRelay(callSiteSpan) }
        val lasts = List(2) { bitRelay(callSiteSpan) }
        val (outReadySink, outReady) = bitRelay(callSiteSpan)
        listOf(0, 3).forEachIndexed { k, at ->
            module.connect(ports[at].wires().single() as InputWire, valids[k].second)
            module.connect(ports[at + 1].wires().single() as InputWire, lasts[k].second)
            connectWires(ports[at + 2].wires(), passes[k].outputWires())
        }
        module.connect(ports[6].wires().single() as InputWire, outReady)
        val (aReady, bReady, outValid, outLast, outData) = node.outputWireVectorGroups
        connectWires(passes[2].inputWires(), outData.wires())

        listOf(aReady, bReady).forEachIndexed { k, ready ->
            channelSinks += ChannelSink(
                listOf(inputs[k]), listOf(valids[k].first), ready.wires().single() as OutputWire, "input ${k + 1} of splice",
                listOf(listOf(lasts[k].first)),
            )
        }
        channelSources[output] = ChannelSource(
            describe(output), callSiteSpan, outValid.wires().single() as OutputWire, outReadySink, listOf(outLast.wires().single() as OutputWire),
        )
        return IOGroups.fromWireVectorGroups(inputs = inputs, outputs = listOf(output))
    }

    /*
     * trim_last(stream(T), empty) (type-system.md §1, 3e design): the user's @pure predicate is called on every beat,
     * and a handshake primitive drops a lifecycle's last beat when it holds. It holds a beat back and can emit two
     * for one, so @ready_valid only.
     */
    private fun lowerTrimLast(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("trim_last", reason), callSiteSpan)
        if (coercion != null) invalid("trim_last takes its caller's protocol, so it is never marked with one")
        if (protocol != Protocol.READY_VALID) invalid("'$functionName' is $protocol - trim_last can emit two beats for one, which needs @ready_valid")

        val datatype = (invocation.parameters[0] as DatatypeParameterValue).value
        val empty = (invocation.parameters[1] as FunctionInstantiationParameterValue).value
        val structure = invocation.interfaces.single()

        val inPass = conversionPassThrough(structure, callSiteSpan)
        val outPass = conversionPassThrough(structure, callSiteSpan)
        loweredCallOutputs += outPass
        val input = inPass.inputWireVectorGroups.single()
        val output = outPass.outputWireVectorGroups.single()
        groupDatatypes[input] = datatype
        groupDatatypes[output] = datatype

        val test = createNodeFromFunctionInvocation(AnonymousIdentifierGenerator.genIdentifier(), empty, callSiteSpan)
        if (test.inputWireVectorGroups.map { it.gaplStructure } != listOf(structure) ||
            test.outputWireVectorGroups.map { it.gaplStructure } != listOf(WireInterfaceStructure)) {
            invalid("'${empty.gaplFunctionName}' must take one beat and produce one boolean")
        }
        islands += empty to callSiteSpan                                   // the predicate must be register-free
        connectWires(test.inputWireVectorGroups.single().wires(), inPass.outputWires())

        val width = inPass.outputWires().size
        val node = createHandshakeNode(TrimLastFunction(width), callSiteSpan)
        val ports = node.inputWireVectorGroups
        val (validSink, valid) = bitRelay(callSiteSpan)
        val (lastSink, last) = bitRelay(callSiteSpan)
        val (readySink, ready) = bitRelay(callSiteSpan)
        module.connect(ports[0].wires().single() as InputWire, valid)
        module.connect(ports[1].wires().single() as InputWire, last)
        module.connect(ports[2].wires().single() as InputWire, test.outputWires().single())
        connectWires(ports[3].wires(), inPass.outputWires())
        module.connect(ports[4].wires().single() as InputWire, ready)
        val (inReady, outValid, outLast, outData) = node.outputWireVectorGroups
        connectWires(outPass.inputWires(), outData.wires())

        channelSinks += ChannelSink(listOf(input), listOf(validSink), inReady.wires().single() as OutputWire, "the input of trim_last", listOf(listOf(lastSink)))
        channelSources[output] = ChannelSource(
            describe(output), callSiteSpan, outValid.wires().single() as OutputWire, readySink, listOf(outLast.wires().single() as OutputWire),
        )
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = listOf(output))
    }

    /*
     * regroup(V_in, V_out) (type-system.md §1, 3e design): one handshake primitive, told where each lane's bits are on
     * both sides. Gathering never emits more than it takes, so it works under @valid too; scattering is @ready_valid.
     */
    private fun lowerRegroup(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("regroup", reason), callSiteSpan)
        if (protocol == Protocol.PURE) invalid("'$functionName' is @pure - regroup needs a @valid or @ready_valid caller")
        if (coercion != null) invalid("regroup takes its caller's protocol, so it is never marked with one")
        val (from, to) = invocation.interfaces.map { it as VectorInterfaceStructure }
        if (to.size < from.size && protocol != Protocol.READY_VALID) {
            invalid("'$functionName' is $protocol - scattering emits several beats for one, which needs @ready_valid")
        }
        val readyValid = protocol == Protocol.READY_VALID
        fun lanes(vector: VectorInterfaceStructure) = (0 until vector.size).map { ViewLayout.selectedBits(vector, emptyList(), listOf(it), null) }

        val inPass = conversionPassThrough(from, callSiteSpan)
        val outPass = conversionPassThrough(to, callSiteSpan)
        loweredCallOutputs += outPass
        val input = inPass.inputWireVectorGroups.single()
        val output = outPass.outputWireVectorGroups.single()
        groupDatatypes[input] = (invocation.parameters[0] as DatatypeParameterValue).value
        groupDatatypes[output] = (invocation.parameters[1] as DatatypeParameterValue).value

        val node = createHandshakeNode(RegroupFunction(lanes(from), lanes(to), inPass.outputWires().size, outPass.inputWires().size), callSiteSpan)
        val ports = node.inputWireVectorGroups
        val (validSink, valid) = bitRelay(callSiteSpan)
        val (lastSink, last) = bitRelay(callSiteSpan)
        val (readySink, ready) = if (readyValid) bitRelay(callSiteSpan) else null to null
        val one by lazy { createHandshakeNode(LiteralFunction(1, BigInteger.ONE), callSiteSpan).outputWires().single() }
        module.connect(ports[0].wires().single() as InputWire, valid)
        module.connect(ports[1].wires().single() as InputWire, last)
        connectWires(ports[2].wires(), inPass.outputWires())
        module.connect(ports[3].wires().single() as InputWire, ready ?: one)
        module.connect(ports[4].wires().single() as InputWire, enable ?: one)
        val (inReady, outValid, outLast, outData) = node.outputWireVectorGroups
        connectWires(outPass.inputWires(), outData.wires())

        channelSinks += ChannelSink(
            listOf(input), listOf(validSink), if (readyValid) inReady.wires().single() as OutputWire else null,
            "the input of regroup", listOf(listOf(lastSink)),
        )
        channelSources[output] = ChannelSource(
            describe(output), callSiteSpan, outValid.wires().single() as OutputWire, readySink, listOf(outLast.wires().single() as OutputWire),
        )
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = listOf(output))
    }

    // The innermost beat of a stage: the beat itself, or a stream's (possibly nested) beats.
    private fun stageBeat(stage: Datatype): Datatype.Beat? = when (stage) {
        is Datatype.Beat -> stage
        is Datatype.Stream -> stageBeat(stage.inner)
        else -> null
    }

    // A stage's beat, from its seq's base wires: the base itself, or a view of it through its bit mapping.
    private fun stageBits(base: List<OutputWire>, stage: Datatype, baseStructure: InterfaceStructure): List<OutputWire>? {
        val beat = stageBeat(stage) ?: return null
        if (beat.structure == baseStructure) return base
        return beat.baseBits?.map { base[it] }
    }

    // A stage's beat laid onto its seq's base wires: the inverse of stageBits, with bits the view leaves out zero.
    private fun onBase(beatWires: List<OutputWire>, stage: Datatype, baseStructure: InterfaceStructure, span: SourceSpan): List<OutputWire>? {
        val beat = stageBeat(stage) ?: return null
        if (beat.structure == baseStructure) return beatWires
        val baseBits = beat.baseBits ?: return null
        val viewBitForBaseBit = baseBits.withIndex().associate { (viewBit, baseBit) -> baseBit to viewBit }
        val zero by lazy { createHandshakeNode(LiteralFunction(1, BigInteger.ZERO), span).outputWires().single() }
        return List(InterfaceFlattener.fromInterfaceStructure(baseStructure).sumOf { it.width }) { b ->
            viewBitForBaseBit[b]?.let { beatWires[it] } ?: zero
        }
    }

    // One two-input gate over whole vectors.
    private fun bitwise(function: PredefinedFunction, a: List<OutputWire>, b: List<OutputWire>, span: SourceSpan): List<OutputWire> {
        val gate = createHandshakeNode(function, span)
        connectWires(gate.inputWireVectorGroups[0].wires(), a)
        connectWires(gate.inputWireVectorGroups[1].wires(), b)
        return gate.outputWires()
    }

    private fun orGate(terms: List<OutputWire>, span: SourceSpan): OutputWire =
        terms.reduceOrNull { a, b ->
            createHandshakeNode(LogicalOrFunction, span).also { gate ->
                module.connect(gate.inputWires()[0], a)
                module.connect(gate.inputWires()[1], b)
            }.outputWires().single()
        } ?: createHandshakeNode(LiteralFunction(1, BigInteger.ZERO), span).outputWires().single()

    /*
     * discard(D): a sink that accepts everything - the input is a pass-through whose outputs go nowhere, and under
     * @ready_valid its `ready` is 1 (type-system.md §1, 3d design). Its protocol is the caller's, so it takes no
     * coercion mark, and in a @pure body it is just an unused value.
     */
    private fun lowerDiscard(invocation: Module.Invocation, callSiteSpan: SourceSpan, coercion: ProtocolAnnotationNode?): IOGroups {
        if (coercion != null) {
            throw BuilderDiagnosticException(
                BuilderDiagnosticKind.InvalidCombinatorCall("discard", "discard takes its caller's protocol, so it is never marked with one"),
                callSiteSpan,
            )
        }
        val datatype = (invocation.parameters.single() as DatatypeParameterValue).value
        val sink = conversionPassThrough(invocation.interfaces.single(), callSiteSpan)
        val input = sink.inputWireVectorGroups.single()
        groupDatatypes[input] = datatype
        if (protocol != Protocol.PURE) {
            val ready = if (protocol == Protocol.READY_VALID) createHandshakeNode(LiteralFunction(1, BigInteger.ONE), callSiteSpan).outputWires().single() else null
            channelSinks += ChannelSink(listOf(input), emptyList(), ready, "discard")
        }
        return IOGroups.fromWireVectorGroups(inputs = listOf(input), outputs = emptyList())
    }

    // An anonymous PassThroughNode of one structure - the building block lowered calls are made of.
    private fun conversionPassThrough(structure: InterfaceStructure, callSiteSpan: SourceSpan) = createPassThroughNode(
        identifier = AnonymousIdentifierGenerator.genIdentifier(),
        inputWireVectorGroupsBuilder = { node -> listOf(buildInputWireVectorGroups(structure, node)) },
        outputWireVectorGroupsBuilder = { node -> listOf(buildOutputWireVectorGroups(structure, node)) },
    ).also { nodeSpans[it] = callSiteSpan }

    // project(t, v): view bit i is driven by base bit baseBits[i]. See ViewLayout for the numbering.
    private fun lowerProject(invocation: Module.Invocation, callSiteSpan: SourceSpan): LoweredCall {
        val baseBits = ViewLayout.decode(invocation.parameters)
        val base = conversionPassThrough(invocation.interfaces[0], callSiteSpan)
        val view = conversionPassThrough(invocation.interfaces[1], callSiteSpan)

        val baseWires = base.outputWireVectorGroups.single().wires()
        view.inputWireVectorGroups.single().wires().forEachIndexed { index, viewWire ->
            module.connect(viewWire, baseWires[baseBits[index]])
        }

        return LoweredCall(base.inputWireVectorGroups, view.outputWireVectorGroups)
    }

    // overlay(t, v): each base bit the view names comes from the view, every other bit from the base.
    private fun lowerOverlay(invocation: Module.Invocation, callSiteSpan: SourceSpan): LoweredCall {
        val viewBitForBaseBit = ViewLayout.decode(invocation.parameters)
            .withIndex()
            .associate { (viewBit, baseBit) -> baseBit to viewBit }
        val base = conversionPassThrough(invocation.interfaces[0], callSiteSpan)
        val view = conversionPassThrough(invocation.interfaces[1], callSiteSpan)
        val result = conversionPassThrough(invocation.interfaces[0], callSiteSpan)

        val baseWires = base.outputWireVectorGroups.single().wires()
        val viewWires = view.outputWireVectorGroups.single().wires()
        result.inputWireVectorGroups.single().wires().forEachIndexed { index, resultWire ->
            val viewBit = viewBitForBaseBit[index]
            module.connect(resultWire, if (viewBit != null) viewWires[viewBit] else baseWires[index])
        }

        return LoweredCall(base.inputWireVectorGroups + view.inputWireVectorGroups, result.outputWireVectorGroups)
    }

    // zeros(T): a T driven entirely by one all-zero literal.
    private fun lowerZeros(invocation: Module.Invocation, callSiteSpan: SourceSpan): LoweredCall {
        val result = conversionPassThrough(invocation.interfaces[0], callSiteSpan)
        val resultWires = result.inputWireVectorGroups.single().wires()

        val literalFunction = LiteralFunction(resultWires.size, BigInteger.ZERO)
        val literal = createPredefinedFunctionNode(
            identifier = AnonymousIdentifierGenerator.genIdentifier(),
            inputWireVectorGroupsBuilder = { node -> literalFunction.inputs.map { it.toInputWireVectorGroup(node) } },
            outputWireVectorGroupsBuilder = { node -> literalFunction.outputs.map { it.toOutputWireVectorGroup(node) } },
            predefinedFunction = literalFunction,
        ).also { nodeSpans[it] = callSiteSpan }

        literal.outputWireVectorGroups.single().wires().zip(resultWires).forEach { (literalWire, resultWire) ->
            module.connect(resultWire, literalWire)
        }

        return LoweredCall(emptyList(), result.outputWireVectorGroups)
    }

    private fun createNodeFromFunctionInvocation(
        invocationName: String,
        invocation: Module.Invocation,
        callSiteSpan: SourceSpan,
    ): BodyNode {
        // Step 1: Search predefined functions. If there is no predefined function with this name, search defined functions
        val matchingPredefinedFunction = PredefinedFunction.search(invocation)

        // Step 2: Create the node
        return (if (matchingPredefinedFunction != null) {
            createPredefinedFunctionNode(
                identifier = invocationName,
                inputWireVectorGroupsBuilder = { node ->
                    matchingPredefinedFunction.inputs.map { it.toInputWireVectorGroup(node) }
                },
                outputWireVectorGroupsBuilder = { node ->
                    matchingPredefinedFunction.outputs.map { it.toOutputWireVectorGroup(node) }
                },
                predefinedFunction = matchingPredefinedFunction,
            )
        } else {
            // Find the matching defined function. This will also add it to the queue of modules to be built, if it hasn't been built yet.
            val instantiation = moduleInstantiationTracker.visitModule(invocation, callSiteSpan)

            createModuleInvocationNode(
                identifier = invocationName,
                inputWireVectorGroupsBuilder = { node ->
                    instantiation.input.map { input ->
                        InputWireVectorGroup(
                            identifier = input.name,
                            parentNode = node,
                            structure = input.interfaceStructure,
                        )
                    }
                },
                outputWireVectorGroupsBuilder = { node ->
                    instantiation.output.map { output ->
                        OutputWireVectorGroup(
                            identifier = output.name,
                            parentNode = node,
                            structure = output.interfaceStructure,
                        )
                    }
                },
                invocation = invocation,
            ).also { node ->
                val datatypes = (instantiation.input + instantiation.output).associate { it.name to it.datatype }
                (node.inputWireVectorGroups + node.outputWireVectorGroups).forEach { group ->
                    datatypes[group.identifier]?.let { groupDatatypes[group] = it }
                }
            }
        }).also { nodeSpans[it] = callSiteSpan }
    }

}

// The forks and the splits that copy as forks do (type-system.md, "variable port counts live only in a family of splits
// and joins"): an eager one is the identity island, a lazy one has its own control.
private val EAGER_FORKS = setOf(
    PredefinedFunctionNames.FORK_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER,
)
private val LAZY_FORKS = setOf(
    PredefinedFunctionNames.FORK_LAZY, PredefinedFunctionNames.SPLIT_FIELDS_LAZY, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY,
)
