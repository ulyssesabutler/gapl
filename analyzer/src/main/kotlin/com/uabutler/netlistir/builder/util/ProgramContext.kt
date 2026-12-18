package com.uabutler.netlistir.builder.util

import com.uabutler.ast.node.FunctionInstantiationGenericParameterValueNode
import com.uabutler.ast.node.LambdaGenericParameterValueNode
import com.uabutler.ast.node.InstantiationNode
import com.uabutler.ast.node.ProgramNode
import com.uabutler.ast.node.datatypes.*
import com.uabutler.ast.node.functions.circuits.AnonymousFunctionCircuitExpressionNode
import com.uabutler.ast.node.functions.circuits.CircuitConnectionExpressionNode
import com.uabutler.ast.node.functions.circuits.CircuitExpressionNode
import com.uabutler.ast.node.functions.circuits.CircuitExpressionNodeCircuitExpression
import com.uabutler.ast.node.functions.circuits.CircuitStatementNode
import com.uabutler.ast.node.functions.circuits.ConditionalCircuitStatementNode
import com.uabutler.ast.node.functions.circuits.DeclaredFunctionCircuitExpressionNode
import com.uabutler.ast.node.functions.circuits.MemberAccessOperationNode
import com.uabutler.ast.node.functions.circuits.NonConditionalCircuitStatementNode
import com.uabutler.ast.node.functions.circuits.RecordInterfaceConstructorExpressionNode
import com.uabutler.ast.node.functions.circuits.SingleArrayAccessOperationNode
import com.uabutler.ast.node.interfaces.*
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.ast.node.functions.FunctionIONode
import com.uabutler.util.ChannelArrays
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.netlistir.netlist.Module
import com.uabutler.util.PredefinedFunctionNames
import com.uabutler.util.Protocol
import com.uabutler.util.Spacing
import java.math.BigInteger

class ProgramContext(program: ProgramNode) {

    private val interfaceDefinitions = program.interfaces
        .map { AbstractInterfaceDefinition.fromNode(it) }
        .associateBy { it.signature.identifier }

    private val functionProtocols = program.functions.associate { it.identifier.value to it.protocol }
    private val functionSpacings = program.functions.associate { it.identifier.value to it.spacing }

    /** A `@valid` function's declared spacing (`Spacing.NONE` for plain `@valid`), null for any other protocol. */
    fun spacingOf(functionName: String): Spacing? = functionSpacings[functionName]

    /** A function's layer-3 protocol. Primitives are @pure, except the explicit forks and the splits that copy as forks do, which only make sense in @ready_valid. */
    fun protocolOf(functionName: String): Protocol = functionProtocols[functionName]
        ?: when (PredefinedFunctionNames.from(functionName)) {
            PredefinedFunctionNames.FORK_EAGER, PredefinedFunctionNames.FORK_LAZY,
            PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_LAZY,
            PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY -> Protocol.READY_VALID
            else -> Protocol.PURE
        }

    /* TODO: We should eventually use this for validation
    private val interfaceSignatures = program.interfaces
        .map { InterfaceSignature.fromNode(it) }
        .associateBy { it.identifier }
    private val moduleSignatures = program.functions
        .map { ModuleSignature.fromNode(it) }
        .associateBy { it.identifier }
     */

    private data class DefinitionInContext(
        val definition: InterfaceDefinitionNode,
        val interfaceValues: Map<String, InterfaceStructure>,
        val parameterValues: Map<String, ParameterValue<*>>,
    )

    private fun definitionInContext(
        node: InterfaceExpressionNode,
        definedInterfaceIdentifier: String,
        genericInterfaceValues: List<InterfaceStructure>,
        genericParameterValues: List<ParameterValue<*>>,
    ): DefinitionInContext {
        val interfaceDefinition = try {
            interfaceDefinitions[definedInterfaceIdentifier]!!.node
        } catch (_: NullPointerException) {
            throw BuilderDiagnosticException(BuilderDiagnosticKind.CannotFindInterface(definedInterfaceIdentifier), node.span)
        }

        // Match the provided values with the local identifier
        val interfaceValues =
            GenericValueMatcher.getInterfaceValues(interfaceDefinition.genericInterfaces, genericInterfaceValues)
        val parameterValues =
            GenericValueMatcher.getParameterValues(interfaceDefinition.genericParameters, genericParameterValues)

        return DefinitionInContext(interfaceDefinition, interfaceValues, parameterValues)
    }

    private fun definitionInContext(
        node: DefinedInterfaceExpressionNode,
        interfaceValuesContext: Map<String, InterfaceStructure>,
        parameterValuesContext: Map<String, ParameterValue<*>>,
    ) = definitionInContext(
        node = node,
        definedInterfaceIdentifier = node.interfaceIdentifier.value,
        genericInterfaceValues = node.genericInterfaces.map {
            buildInterfaceWithContext(
                node = it.value,
                interfaceValuesContext = interfaceValuesContext,
                parameterValuesContext = parameterValuesContext,
            )
        },
        genericParameterValues = node.genericParameters.map { ParameterValue.fromNode(it, this, interfaceValuesContext, parameterValuesContext) },
    )

    private fun buildDefinedInterface(
        node: InterfaceExpressionNode,
        definedInterfaceIdentifier: String,

        genericInterfaceValues: List<InterfaceStructure>,
        genericParameterValues: List<ParameterValue<*>>,
    ): InterfaceStructure {
        val (interfaceDefinition, interfaceValues, parameterValues) =
            definitionInContext(node, definedInterfaceIdentifier, genericInterfaceValues, genericParameterValues)

        return when (interfaceDefinition) {
            is AliasInterfaceDefinitionNode -> buildInterfaceWithContext(
                node = interfaceDefinition.aliasedInterface,
                interfaceValuesContext = interfaceValues,
                parameterValuesContext = parameterValues,
            )
            is RecordInterfaceDefinitionNode -> {
                // TODO: Inherits
                val ports = interfaceDefinition.ports.map {
                    it.identifier.value to it.type
                }
                    .associate { it }
                    .mapValues {
                        buildInterfaceWithContext(
                            node = it.value,
                            interfaceValuesContext = interfaceValues,
                            parameterValuesContext = parameterValues,
                        )
                    }

                RecordInterfaceStructure(ports)
            }
            is ViewInterfaceDefinitionNode -> buildViewLayout(interfaceDefinition, interfaceValues, parameterValues).structure
        }
        // TODO: Validation, types and number
    }

    private fun buildViewLayout(
        view: ViewInterfaceDefinitionNode,
        interfaceValues: Map<String, InterfaceStructure>,
        parameterValues: Map<String, ParameterValue<*>>,
    ): ViewLayout {
        val viewName = view.identifier.value
        val base = buildInterfaceWithContext(view.base, interfaceValues, parameterValues)

        val fields = linkedMapOf<String, InterfaceStructure>()
        val baseBits = mutableListOf<Int>()
        val claimedBy = mutableMapOf<Int, String>()

        view.fields.forEach { field ->
            val fieldName = field.identifier.value
            fun invalid(reason: String): Nothing =
                throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidViewFieldPath(viewName, fieldName, reason), field.span)
            fun evaluate(expression: StaticExpressionNode) =
                StaticExpressionEvaluator.evaluateStaticExpressionWithContext(expression, parameterValues).intValueExact()

            if (fieldName in fields) invalid("the view already has a field named '$fieldName'")

            // Walk the path in source order to find the field's type, collecting the same
            // (members, indices, range) decomposition a circuit reference's projection uses.
            var current = base
            val members = mutableListOf<String>()
            val indices = mutableListOf<Int>()

            field.singleAccesses.forEach { access ->
                when (access) {
                    is MemberAccessOperationNode -> {
                        val member = access.memberIdentifier.value
                        val record = current as? RecordInterfaceStructure
                            ?: invalid("'.$member' is applied to something that is not a record")
                        current = record.ports[member] ?: invalid("there is no member '$member'")
                        members += member
                    }
                    is SingleArrayAccessOperationNode -> {
                        val vector = current as? VectorInterfaceStructure
                            ?: invalid("an index is applied to something that is not a vector")
                        val index = evaluate(access.index)
                        if (index !in 0 until vector.size) invalid("index $index is out of range for a vector of size ${vector.size}")
                        current = vector.vectoredInterface
                        indices += index
                    }
                }
            }

            val range = field.multipleAccess?.let { slice ->
                val vector = current as? VectorInterfaceStructure
                    ?: invalid("a slice is applied to something that is not a vector")
                val start = evaluate(slice.startIndex)
                val end = evaluate(slice.endIndex)
                if (start < 0 || end >= vector.size || start > end) {
                    invalid("slice [$start:$end] is out of range for a vector of size ${vector.size}")
                }
                current = VectorInterfaceStructure(vector.vectoredInterface, end - start + 1)
                start..end
            }

            val bits = ViewLayout.selectedBits(base, members, indices, range)
            bits.forEach { bit ->
                claimedBy.put(bit, fieldName)?.let { earlier ->
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.OverlappingViewFields(viewName, earlier, fieldName), field.span)
                }
            }

            fields[fieldName] = current
            baseBits += bits
        }

        return ViewLayout(base, RecordInterfaceStructure(fields), baseBits)
    }

    /** The layout of the view an interface expression names, following aliases, or null if it isn't one. */
    private fun viewLayoutOf(
        node: InterfaceExpressionNode,
        interfaceValuesContext: Map<String, InterfaceStructure>,
        parameterValuesContext: Map<String, ParameterValue<*>>,
    ): ViewLayout? {
        if (node !is DefinedInterfaceExpressionNode) return null
        val (definition, interfaceValues, parameterValues) = definitionInContext(node, interfaceValuesContext, parameterValuesContext)
        return when (definition) {
            is ViewInterfaceDefinitionNode -> buildViewLayout(definition, interfaceValues, parameterValues)
            is AliasInterfaceDefinitionNode -> viewLayoutOf(definition.aliasedInterface, interfaceValues, parameterValues)
            is RecordInterfaceDefinitionNode -> null
        }
    }

    fun buildInterfaceWithContext(
        node: InterfaceExpressionNode,

        interfaceValuesContext: Map<String, InterfaceStructure>,
        parameterValuesContext: Map<String, ParameterValue<*>>,
    ): InterfaceStructure {
        return when (node) {
            is WireInterfaceExpressionNode -> WireInterfaceStructure
            is VectorInterfaceExpressionNode -> VectorInterfaceStructure(
                vectoredInterface = buildInterfaceWithContext(
                    node = node.vectoredInterface,
                    interfaceValuesContext = interfaceValuesContext,
                    parameterValuesContext = parameterValuesContext,
                ),
                size = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(
                    staticExpression = node.boundsSpecifier.boundSpecifier,
                    context = parameterValuesContext,
                ).intValueExact(),
            )
            is IdentifierInterfaceExpressionNode -> {
                try {
                    interfaceValuesContext[node.interfaceIdentifier.value]!!
                } catch (_: NullPointerException) {
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.CannotFindInterfaceValue(node.interfaceIdentifier.value), node.span)
                }
            }
            is DefinedInterfaceExpressionNode -> buildDefinedInterface(
                node = node,
                definedInterfaceIdentifier = node.interfaceIdentifier.value,
                genericInterfaceValues = node.genericInterfaces.map {
                    buildInterfaceWithContext(
                        node = it.value,
                        interfaceValuesContext = interfaceValuesContext,
                        parameterValuesContext = parameterValuesContext,
                    )
                },
                genericParameterValues = node.genericParameters.map { ParameterValue.fromNode(it, this, interfaceValuesContext, parameterValuesContext) },
            )
            is ErrorInterfaceExpressionNode -> throw IllegalStateException(
                "Reached NodeBuilder with an error node (${node.message}) that should have been caught by semantic analysis - this is a compiler bug"
            )
        }
    }

    // ---- Layer 2 + 3: which @valid functions hold state, and so get HandshakePorts.ENABLE ----

    private val functionDefinitions = program.functions.associateBy { it.identifier.value }
    private val holdsStateCache = mutableMapOf<String, Boolean>()

    /**
     * Whether a function gets HandshakePorts.ENABLE: it is @valid and holds state — a scan / fold / standing_scan
     * anywhere in its body (map_lifecycles' arguments included), or a call to a @valid function that holds
     * state. Decided from the AST, so a callee's port list is known before its body is built. Exact, because a
     * function-typed parameter is @pure and therefore stateless (type-system.md §1, 3c.3).
     */
    /** A port as the netlist sees it: a channel array `i[c]: D` is c of these, `i$0` … (ChannelArrays). */
    data class PortElement(val name: String, val ast: FunctionIONode, val element: InterfaceDescription.ArrayElement?) {
        val display get() = element?.let { ChannelArrays.display(it.array, it.index) } ?: name
    }

    fun portElements(functionName: String, ports: List<FunctionIONode>, parameterValues: Map<String, ParameterValue<*>>): List<PortElement> =
        ports.flatMap { port ->
            val name = port.identifier.value
            val size = port.size?.let { arraySize(functionName, name, it, parameterValues) }
                ?: return@flatMap listOf(PortElement(name, port, null))
            List(size) { PortElement(ChannelArrays.element(name, it), port, InterfaceDescription.ArrayElement(name, it, size)) }
        }

    /** A channel array's size, 1 to ChannelArrays.MAX_SIZE. */
    fun arraySize(functionName: String, name: String, size: StaticExpressionNode, parameterValues: Map<String, ParameterValue<*>>): Int {
        val value = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(size, parameterValues)
        if (value < BigInteger.ONE || value > BigInteger.valueOf(ChannelArrays.MAX_SIZE.toLong())) {
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidArraySize(functionName, name, value.toLong()), size.span)
        }
        return value.toInt()
    }

    fun needsEnable(functionName: String): Boolean = protocolOf(functionName) == Protocol.VALID && holdsState(functionName)

    private fun holdsState(functionName: String): Boolean {
        holdsStateCache[functionName]?.let { return it }
        holdsStateCache[functionName] = false                 // a recursive cycle adds nothing on its own
        val result = functionDefinitions[functionName]?.statements?.any(::statementHoldsState) ?: false
        holdsStateCache[functionName] = result
        return result
    }

    private fun statementHoldsState(statement: CircuitStatementNode): Boolean = when (statement) {
        is NonConditionalCircuitStatementNode -> expressionHoldsState(statement.statement)
        is ConditionalCircuitStatementNode -> (statement.ifBody + statement.elseBody).any(::statementHoldsState)
    }

    private fun expressionHoldsState(expression: CircuitExpressionNode): Boolean =
        expression is CircuitConnectionExpressionNode && expression.connectedExpression.any { group ->
            group.expressions.any { node ->
                when (node) {
                    is DeclaredFunctionCircuitExpressionNode -> instantiationHoldsState(node.instantiation)
                    is AnonymousFunctionCircuitExpressionNode -> instantiationHoldsState(node.instantiation)
                    is CircuitExpressionNodeCircuitExpression -> expressionHoldsState(node.expression)
                    is RecordInterfaceConstructorExpressionNode -> node.statements.any(::statementHoldsState)
                    else -> false
                }
            }
        }

    private fun instantiationHoldsState(instantiation: InstantiationNode): Boolean {
        val name = instantiation.definitionIdentifier.value
        return when (PredefinedFunctionNames.from(name)) {
            // map_stages, scan_stages, split_stages and join_stages hold their stage trackers, and the lifecycle pair its
            // lane tracker.
            PredefinedFunctionNames.SCAN, PredefinedFunctionNames.FOLD, PredefinedFunctionNames.FOLD_WITH_LAST,
            PredefinedFunctionNames.STANDING_SCAN, PredefinedFunctionNames.MAP_STAGES, PredefinedFunctionNames.SCAN_STAGES,
            PredefinedFunctionNames.SPLIT_STAGES, PredefinedFunctionNames.JOIN_STAGES,
            PredefinedFunctionNames.SPLIT_LIFECYCLES, PredefinedFunctionNames.JOIN_LIFECYCLES,
            PredefinedFunctionNames.TAKE_FRONT, PredefinedFunctionNames.DROP_FRONT, PredefinedFunctionNames.SPLICE,
            PredefinedFunctionNames.TRIM_LAST, PredefinedFunctionNames.REGROUP -> true
            PredefinedFunctionNames.MAP_LIFECYCLES, PredefinedFunctionNames.MAP_CHANNELS -> instantiation.genericParameters
                .filterIsInstance<FunctionInstantiationGenericParameterValueNode>()
                .any { instantiationHoldsState(it.instantiation) }
            null -> protocolOf(name) == Protocol.VALID && holdsState(name)
            else -> false
        }
    }

    // ---- Layer 2: datatypes (type-system.md §4) ----

    private val datatypeDefinitions = program.datatypes.associateBy { it.identifier.value }

    /** Definitions with no generic values, so they can be checked even if nothing uses them. */
    val concreteDatatypeDefinitions get() =
        datatypeDefinitions.values.filter { it.genericInterfaces.isEmpty() && it.genericParameters.isEmpty() }

    // Definitions being built, to reject a datatype containing itself instead of recursing forever.
    private val datatypesInProgress = mutableSetOf<String>()

    fun buildDatatypeWithContext(
        node: DatatypeExpressionNode,

        interfaceValuesContext: Map<String, InterfaceStructure>,
        parameterValuesContext: Map<String, ParameterValue<*>>,
    ): Datatype {
        fun build(inner: DatatypeExpressionNode) = buildDatatypeWithContext(inner, interfaceValuesContext, parameterValuesContext)

        return when (node) {
            is NullDatatypeNode -> Datatype.Null
            is SingleDatatypeNode -> build(node.inner)
            is StreamDatatypeNode -> Datatype.Stream(build(node.inner))
            is InfiniteDatatypeNode -> Datatype.Infinite(build(node.inner))
            is RepeatDatatypeNode -> {
                val count = StaticExpressionEvaluator.evaluateStaticExpressionWithContext(node.count, parameterValuesContext)
                if (count < BigInteger.ONE) {
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidRepeatCount(count.toString()), node.count.span)
                }
                Datatype.Repeat(build(node.inner), count.intValueExact())
            }
            is InterfaceDatatypeNode -> {
                val structure = buildInterfaceWithContext(node.interfaceExpression, interfaceValuesContext, parameterValuesContext)
                val layout = viewLayoutOf(node.interfaceExpression, interfaceValuesContext, parameterValuesContext)
                Datatype.Beat(structure, layout?.base, describeInterface(node.interfaceExpression, structure), layout?.baseBits)
            }
            is DefinedDatatypeNode -> {
                val name = node.identifier.value
                val definition = datatypeDefinitions[name]
                    ?: throw BuilderDiagnosticException(BuilderDiagnosticKind.CannotFindDatatype(name), node.span)
                buildDefinedDatatype(
                    definition = definition,
                    genericInterfaceValues = node.genericInterfaces.map {
                        buildInterfaceWithContext(it.value, interfaceValuesContext, parameterValuesContext)
                    },
                    genericParameterValues = node.genericParameters.map {
                        ParameterValue.fromNode(it, this, interfaceValuesContext, parameterValuesContext)
                    },
                    useSpan = node.span,
                )
            }
            is DatatypeParameterReferenceNode -> {
                val name = node.identifier.value
                (parameterValuesContext[name] as? DatatypeParameterValue)?.value
                    ?: throw BuilderDiagnosticException(BuilderDiagnosticKind.NotADatatypeValue(name), node.span)
            }
            is ErrorDatatypeNode -> throw IllegalStateException(
                "Reached NodeBuilder with an error node (${node.message}) that should have been caught by semantic analysis - this is a compiler bug"
            )
        }
    }

    /**
     * A declared datatype under its generic values. An alias is transparent - the result is what it names. A
     * `seq` is nominal. Either way every beat must be the `of` base or a view of it (the anchoring rule).
     */
    fun buildDefinedDatatype(
        definition: DatatypeDefinitionNode,
        genericInterfaceValues: List<InterfaceStructure>,
        genericParameterValues: List<ParameterValue<*>>,
        useSpan: SourceSpan,
    ): Datatype {
        val name = definition.identifier.value
        val interfaceValues = try {
            GenericValueMatcher.getInterfaceValues(definition.genericInterfaces, genericInterfaceValues)
        } catch (e: GenericArityMismatchException) {
            throw BuilderDiagnosticException(BuilderDiagnosticKind.GenericInterfaceArityMismatch(name, e.expected, e.actual), useSpan)
        }
        val parameterValues = try {
            GenericValueMatcher.getParameterValues(definition.genericParameters, genericParameterValues)
        } catch (e: GenericArityMismatchException) {
            throw BuilderDiagnosticException(BuilderDiagnosticKind.GenericParameterArityMismatch(name, e.expected, e.actual), useSpan)
        }

        if (!datatypesInProgress.add(name)) {
            throw BuilderDiagnosticException(BuilderDiagnosticKind.RecursiveDatatype(name), useSpan)
        }
        try {
            val base = buildInterfaceWithContext(definition.base, interfaceValues, parameterValues)

            fun anchored(stage: String?, datatype: Datatype, span: SourceSpan): Datatype {
                datatype.leaves().forEach { leaf ->
                    val isAnchored = when (leaf) {
                        is Datatype.Beat -> leaf.structure == base || leaf.viewOf == base
                        is Datatype.Seq -> leaf.base == base
                        else -> true
                    }
                    if (!isAnchored) {
                        throw BuilderDiagnosticException(BuilderDiagnosticKind.UnanchoredDatatype(name, stage, leaf.describe()), span)
                    }
                }
                return datatype
            }

            return when (val body = definition.body) {
                is AliasDatatypeBodyNode -> anchored(
                    stage = null,
                    datatype = buildDatatypeWithContext(body.datatype, interfaceValues, parameterValues),
                    span = body.span,
                )
                is SeqDatatypeBodyNode -> Datatype.Seq(
                    name = name,
                    interfaceValues = genericInterfaceValues,
                    parameterValues = genericParameterValues,
                    base = base,
                    stages = body.stages.map { stage ->
                        val datatype = buildDatatypeWithContext(stage.datatype, interfaceValues, parameterValues)
                        stage.identifier.value to anchored(stage.identifier.value, datatype, stage.span)
                    },
                )
            }
        } finally {
            datatypesInProgress.remove(name)
        }
    }

    /** The stages of the `seq` a `stage of` bound names (type-system.md §6): the closed set of datatypes it allows. */
    fun stagesOf(bound: String, span: SourceSpan): List<Datatype> {
        val definition = datatypeDefinitions[bound]
            ?: throw BuilderDiagnosticException(BuilderDiagnosticKind.CannotFindDatatype(bound), span)
        val datatype = buildDefinedDatatype(definition, emptyList(), emptyList(), span)
        return (datatype as? Datatype.Seq)?.stages?.map { it.second }
            ?: throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidStageBound(bound, datatype.describe()), span)
    }

    /** The names of `bound`'s stages whose datatype is `datatype` - several when stages share one. */
    fun stageNamesOf(bound: String, datatype: Datatype, span: SourceSpan): List<String> {
        val seq = buildDefinedDatatype(datatypeDefinitions[bound] ?: return emptyList(), emptyList(), emptyList(), span)
        return (seq as? Datatype.Seq)?.stages?.filter { it.second == datatype }?.map { it.first }.orEmpty()
    }

    /** The wires a channel of this datatype is made of: its base. A `null` channel carries nothing. */
    fun channelStructure(datatype: Datatype, name: String, span: SourceSpan): InterfaceStructure =
        datatype.base ?: throw BuilderDiagnosticException(BuilderDiagnosticKind.NullChannel(name), span)

    // The beats a datatype is made of: a `seq` counts as one leaf, since it was anchored when it was built.
    private fun Datatype.leaves(): List<Datatype> = when (this) {
        is Datatype.Stream -> inner.leaves()
        is Datatype.Infinite -> inner.leaves()
        is Datatype.Repeat -> inner.leaves()
        is Datatype.Beat, is Datatype.Seq, Datatype.Null -> listOf(this)
    }

    // How an interface is written, for diagnostics.
    private fun describeInterface(node: InterfaceExpressionNode, structure: InterfaceStructure): String = when (node) {
        is WireInterfaceExpressionNode -> "wire"
        is VectorInterfaceExpressionNode -> {
            val vector = structure as VectorInterfaceStructure
            "${describeInterface(node.vectoredInterface, vector.vectoredInterface)}[${vector.size}]"
        }
        is IdentifierInterfaceExpressionNode -> node.interfaceIdentifier.value
        is DefinedInterfaceExpressionNode -> node.interfaceIdentifier.value
        is ErrorInterfaceExpressionNode -> "?"
    }

    fun buildModuleInvocationDataWithContext(
        node: InstantiationNode,

        interfaceValuesContext: Map<String, InterfaceStructure>,
        parameterValuesContext: Map<String, ParameterValue<*>>,
    ): Module.Invocation {

        // This supports positional arguments
        val interfaces = node.genericInterfaces.map {
            buildInterfaceWithContext(
                node = it.value,
                interfaceValuesContext = interfaceValuesContext,
                parameterValuesContext = parameterValuesContext,
            )
        }

        // This supports positional arguments. A lambda is not a value: map_stages instantiates it per stage below.
        val parameterValues = node.genericParameters.filterNot { it is LambdaGenericParameterValueNode }.map {
            ParameterValue.fromNode(
                node = it,
                programContext = this,
                interfaceValuesContext = interfaceValuesContext,
                parameterValuesContext = parameterValuesContext,
            )
        }

        val functionName = node.definitionIdentifier.value
        fun invalid(reason: String): Nothing =
            throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidViewConversion(functionName, reason), node.span)

        // Function-typed parameters are @pure (type-system.md §5), so only @pure functions may be passed - except
        // map_lifecycles' and map_channels' F, which may have any protocol at or below the caller's, and is the only
        // argument a coercion mark may sit on (type-system.md §1, 3c design).
        val liftsAFunction = functionName == PredefinedFunctionNames.MAP_LIFECYCLES.gaplName ||
            functionName == PredefinedFunctionNames.MAP_CHANNELS.gaplName
        node.genericParameters.filterIsInstance<FunctionInstantiationGenericParameterValueNode>().forEach { argument ->
            val mark = argument.instantiation.coercion
            if (mark != null && !liftsAFunction) {
                throw BuilderDiagnosticException(BuilderDiagnosticKind.MisplacedCoercion(functionName), mark.span)
            }
            if (liftsAFunction) return@forEach
            val argumentName = argument.instantiation.definitionIdentifier.value
            val argumentProtocol = protocolOf(argumentName)
            if (argumentProtocol != Protocol.PURE) {
                throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.ProtocolFunctionArgument(argumentName, argumentProtocol),
                    argument.span,
                )
            }
        }

        when (PredefinedFunctionNames.from(functionName)) {
            PredefinedFunctionNames.PROJECT, PredefinedFunctionNames.OVERLAY -> {
                if (interfaces.size != 2 || parameterValues.isNotEmpty()) {
                    invalid("expected exactly two interfaces, (base, view), and no parameters")
                }
                val layout = viewLayoutOf(node.genericInterfaces[1].value, interfaceValuesContext, parameterValuesContext)
                    ?: invalid("its second interface must name a view")
                // Structural, not nominal: generic parameters have lost their names by now, and nominal
                // interface checking is deferred (type-system.md §10 item 18).
                if (layout.base != interfaces[0]) invalid("the view's base does not match the first interface")

                return Module.Invocation(
                    gaplFunctionName = functionName,
                    interfaces = interfaces,
                    parameters = ViewLayout.encode(layout.baseBits),
                )
            }
            PredefinedFunctionNames.ZEROS -> {
                if (interfaces.size != 1 || parameterValues.isNotEmpty()) {
                    invalid("expected exactly one interface and no parameters")
                }
            }
            PredefinedFunctionNames.FORK_EAGER, PredefinedFunctionNames.FORK_LAZY -> {
                // fork(T, n) for a single beat of T, or fork(D, n) for a channel of datatype D.
                val datatype = (parameterValues.firstOrNull() as? DatatypeParameterValue)?.value
                val count = (parameterValues.drop(if (datatype != null) 1 else 0).singleOrNull() as? IntegerParameterValue)?.value
                val structure = if (datatype != null) datatype.base.takeIf { interfaces.isEmpty() } else interfaces.singleOrNull()
                if (structure == null || count == null || count < BigInteger.ONE) {
                    throw BuilderDiagnosticException(
                        BuilderDiagnosticKind.InvalidForkCall(
                            functionName, "expected an interface or datatype and a positive branch count, e.g. $functionName(T, 2)",
                        ),
                        node.span,
                    )
                }
                // The datatype rides after the count, so lowerFork finds the count where it always has.
                if (datatype != null) {
                    return Module.Invocation(functionName, listOf(structure), listOf(IntegerParameterValue(count), DatatypeParameterValue(datatype)))
                }
            }
            PredefinedFunctionNames.MAP_LIFECYCLES -> {
                // map_lifecycles(D, F): F applied to each inner lifecycle of D (type-system.md §1, 3c design).
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected map_lifecycles(D, F): a datatype and a function of its inner lifecycles"
                if (interfaces.isNotEmpty() || parameterValues.size != 2) invalidCall(usage)
                val datatype = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                val lifted = parameterValues[1] as? FunctionInstantiationParameterValue ?: invalidCall(usage)
                if (datatype !is Datatype.Stream && datatype !is Datatype.Infinite) {
                    invalidCall("D must be stream(X) or infinite(X), but it is ${datatype.describe()}")
                }
                return Module.Invocation(functionName, emptyList(), listOf(DatatypeParameterValue(datatype), lifted))
            }
            PredefinedFunctionNames.MAP_CHANNELS -> {
                // map_channels(F): F over each channel of the array wired into it (type-system.md §1, "channel
                // arrays"); its count is the array's, so NodeBuilder learns it from the connection.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected map_channels(F): the function to apply to each channel"
                if (interfaces.isNotEmpty() || parameterValues.size != 1) invalidCall(usage)
                val function = parameterValues[0] as? FunctionInstantiationParameterValue ?: invalidCall(usage)
                return Module.Invocation(functionName, emptyList(), listOf(function))
            }
            PredefinedFunctionNames.SCAN, PredefinedFunctionNames.FOLD, PredefinedFunctionNames.FOLD_WITH_LAST,
            PredefinedFunctionNames.STANDING_SCAN -> {
                // scan(T, S, U, step), standing_scan(T, S, U, step), fold(T, A, step), fold_with_last(T, A, step): the
                // type arguments name the beats and the state; the lifecycle is the combinator's (§1, 3c design). The
                // initial state is the second input port, the seed (§1, 3d design).
                val isFold = functionName == PredefinedFunctionNames.FOLD.gaplName ||
                    functionName == PredefinedFunctionNames.FOLD_WITH_LAST.gaplName
                val usage = if (isFold) "expected fold(T, A, step)" else "expected $functionName(T, S, U, step)"
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                if (interfaces.size != (if (isFold) 2 else 3) || parameterValues.size != 1) invalidCall(usage)
                val step = parameterValues[0] as? FunctionInstantiationParameterValue ?: invalidCall(usage)

                fun beat(index: Int) = Datatype.Beat(
                    interfaces[index],
                    viewLayoutOf(node.genericInterfaces[index].value, interfaceValuesContext, parameterValuesContext)?.base,
                    describeInterface(node.genericInterfaces[index].value, interfaces[index]),
                )
                val (input, output) = when (functionName) {
                    PredefinedFunctionNames.FOLD.gaplName, PredefinedFunctionNames.FOLD_WITH_LAST.gaplName ->
                        Datatype.Stream(beat(0)) to beat(1)
                    PredefinedFunctionNames.SCAN.gaplName -> Datatype.Stream(beat(0)) to Datatype.Stream(beat(2))
                    else -> Datatype.Infinite(beat(0)) to Datatype.Infinite(beat(2))
                }
                return Module.Invocation(
                    gaplFunctionName = functionName,
                    interfaces = listOf(interfaces[1]),                    // the state
                    parameters = listOf(DatatypeParameterValue(input), DatatypeParameterValue(output), step),
                )
            }
            PredefinedFunctionNames.MAP_STAGES, PredefinedFunctionNames.SCAN_STAGES -> {
                // map_stages(D, E, { I, O -> f(I, O) }), scan_stages(D, E, S, { I, O -> f(I, O) }): f instantiated once
                // per pair of corresponding stages (type-system.md §1, 3d design). Normalized to D, E, then each
                // stage's instantiation in order; scan_stages keeps its state S as its one interface.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val scans = functionName == PredefinedFunctionNames.SCAN_STAGES.gaplName
                val usage = if (scans) "expected scan_stages(D, E, S, { I, O -> f(I, O) })" else "expected map_stages(D, E, { I, O -> f(I, O) })"
                val lambda = node.genericParameters.filterIsInstance<LambdaGenericParameterValueNode>().singleOrNull() ?: invalidCall(usage)
                if (interfaces.size != (if (scans) 1 else 0) || parameterValues.size != 2) invalidCall(usage)
                val input = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                val output = (parameterValues[1] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                if (lambda.binders.size != 2) invalidCall("its function binds two names, the input and output stage: { I, O -> f(I, O) }")

                val (inputSeq, inputWrapping) = StageLayout.unwrap(input)
                    ?: invalidCall("D must be a seq, or a seq inside stream / infinite, but it is ${input.describe()}")
                val (outputSeq, outputWrapping) = StageLayout.unwrap(output)
                    ?: invalidCall("E must be a seq, or a seq inside stream / infinite, but it is ${output.describe()}")
                if (inputWrapping != outputWrapping) {
                    invalidCall("D and E must wrap their seqs the same way, but they are ${input.describe()} and ${output.describe()}")
                }
                if (inputSeq.stages.size != outputSeq.stages.size) {
                    invalidCall("D and E must have as many stages, but ${inputSeq.name} has ${inputSeq.stages.size} and ${outputSeq.name} ${outputSeq.stages.size}")
                }

                val (inputBinder, outputBinder) = lambda.binders.map { it.value }
                val instantiations = inputSeq.stages.zip(outputSeq.stages).map { (from, to) ->
                    val context = parameterValuesContext +
                        (inputBinder to DatatypeParameterValue(from.second)) + (outputBinder to DatatypeParameterValue(to.second))
                    FunctionInstantiationParameterValue(buildModuleInvocationDataWithContext(lambda.body, interfaceValuesContext, context))
                }
                return Module.Invocation(functionName, interfaces, listOf(DatatypeParameterValue(input), DatatypeParameterValue(output)) + instantiations)
            }
            PredefinedFunctionNames.SPLIT_STAGES, PredefinedFunctionNames.JOIN_STAGES -> {
                // split_stages(D) / join_stages(D): a seq, or a seq inside infinite (type-system.md §1, 3e design). Not inside a
                // stream, whose flags would have to be routed past every stage's channel.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected $functionName(D): a seq, or a seq inside infinite"
                if (interfaces.isNotEmpty() || parameterValues.size != 1) invalidCall(usage)
                val datatype = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                val (_, wrapping) = StageLayout.unwrap(datatype) ?: invalidCall("$usage, but it is ${datatype.describe()}")
                if (wrapping != emptyList<Boolean>() && wrapping != listOf(false)) invalidCall("$usage, but it is ${datatype.describe()}")
                return Module.Invocation(functionName, emptyList(), listOf(DatatypeParameterValue(datatype)))
            }
            PredefinedFunctionNames.TO_STREAM -> {
                // to_stream(T): a single beat of T as a one-beat stream.
                if (interfaces.size != 1 || parameterValues.isNotEmpty()) {
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, "expected to_stream(T): the beat's interface"), node.span)
                }
                val layout = viewLayoutOf(node.genericInterfaces[0].value, interfaceValuesContext, parameterValuesContext)
                val beat = Datatype.Beat(interfaces[0], layout?.base, describeInterface(node.genericInterfaces[0].value, interfaces[0]), layout?.baseBits)
                return Module.Invocation(functionName, interfaces, listOf(DatatypeParameterValue(beat)))
            }
            PredefinedFunctionNames.BUFFER, PredefinedFunctionNames.BUFFER_RAM -> {
                // buffer(D, n), or buffer(T, n) for single beats of T: an n-item FIFO; buffer_ram the same in a RAM.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected $functionName(D, n): the channel's datatype and how many items it holds"
                val (datatype, count) = when {
                    interfaces.size == 1 && parameterValues.size == 1 -> Datatype.Beat(
                        interfaces[0], viewLayoutOf(node.genericInterfaces[0].value, interfaceValuesContext, parameterValuesContext)?.base,
                        describeInterface(node.genericInterfaces[0].value, interfaces[0]),
                    ) to parameterValues[0]
                    interfaces.isEmpty() && parameterValues.size == 2 -> ((parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)) to parameterValues[1]
                    else -> invalidCall(usage)
                }
                val items = (count as? IntegerParameterValue)?.value ?: invalidCall(usage)
                if (items < BigInteger.ONE) invalidCall("a buffer holds at least one item")
                val structure = datatype.base ?: invalidCall("a null datatype has no channel to buffer")
                return Module.Invocation(functionName, listOf(structure), listOf(DatatypeParameterValue(datatype), IntegerParameterValue(items)))
            }
            PredefinedFunctionNames.TAKE_FRONT, PredefinedFunctionNames.DROP_FRONT -> {
                // take_front(V, n) / drop_front(V, n): a stream of vectors V, cut or shifted by n elements.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected $functionName(V, n): a vector interface and how many of its elements"
                if (interfaces.size != 1 || parameterValues.size != 1) invalidCall(usage)
                val vector = interfaces[0] as? VectorInterfaceStructure ?: invalidCall("$usage - V must be a vector, like byte[32]")
                val count = (parameterValues[0] as? IntegerParameterValue)?.value ?: invalidCall(usage)
                if (count < BigInteger.ONE) invalidCall("n must be at least 1")
                val beat = Datatype.Beat(vector, null, describeInterface(node.genericInterfaces[0].value, vector))
                return Module.Invocation(functionName, interfaces, listOf(IntegerParameterValue(count), DatatypeParameterValue(Datatype.Stream(beat))))
            }
            PredefinedFunctionNames.SPLICE -> {
                // splice(D, n): D a stream of vectors, possibly inside infinite - the channel's whole datatype, since
                // a function of two inputs cannot be lifted (type-system.md §1, 3e design).
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected splice(D, n): the channels' datatype, a stream of vectors (maybe inside infinite), and n"
                if (interfaces.isNotEmpty() || parameterValues.size != 2) invalidCall(usage)
                val datatype = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                val count = (parameterValues[1] as? IntegerParameterValue)?.value ?: invalidCall(usage)
                if (count < BigInteger.ONE) invalidCall("n must be at least 1")
                var inner = datatype
                while (inner is Datatype.Infinite) inner = inner.inner
                val vector = ((inner as? Datatype.Stream)?.inner as? Datatype.Beat)?.structure as? VectorInterfaceStructure
                    ?: invalidCall("$usage, but it is ${datatype.describe()}")
                return Module.Invocation(functionName, listOf(vector), listOf(DatatypeParameterValue(datatype), IntegerParameterValue(count)))
            }
            PredefinedFunctionNames.TRIM_LAST -> {
                // trim_last(stream(T), empty): the predicate, `T => boolean`, is an ordinary @pure function argument.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected trim_last(stream(T), empty): the stream and a function T => boolean"
                if (interfaces.isNotEmpty() || parameterValues.size != 2) invalidCall(usage)
                val datatype = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                val empty = parameterValues[1] as? FunctionInstantiationParameterValue ?: invalidCall(usage)
                val beat = ((datatype as? Datatype.Stream)?.inner as? Datatype.Beat) ?: invalidCall("$usage, but it is ${datatype.describe()}")
                return Module.Invocation(functionName, listOf(beat.structure), listOf(DatatypeParameterValue(datatype), empty))
            }
            PredefinedFunctionNames.REGROUP -> {
                // regroup(V_in, V_out): vectors of one element type, one length a whole multiple of the other.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val usage = "expected regroup(V_in, V_out): two vectors of one element type"
                if (interfaces.size != 2 || parameterValues.isNotEmpty()) invalidCall(usage)
                val (from, to) = interfaces.map { it as? VectorInterfaceStructure ?: invalidCall("$usage - both must be vectors, like byte[32]") }
                if (from.vectoredInterface != to.vectoredInterface) invalidCall("$usage, but their elements differ")
                val (narrow, wide) = listOf(from.size, to.size).sorted()
                if (narrow == wide || wide % narrow != 0) invalidCall("the lengths must differ by a whole-number ratio, but they are ${from.size} and ${to.size}")
                val beats = interfaces.mapIndexed { k, structure ->
                    Datatype.Stream(Datatype.Beat(structure, null, describeInterface(node.genericInterfaces[k].value, structure)))
                }
                return Module.Invocation(functionName, interfaces, beats.map { DatatypeParameterValue(it) })
            }
            PredefinedFunctionNames.SPLIT_LIFECYCLES, PredefinedFunctionNames.JOIN_LIFECYCLES -> {
                // split_lifecycles(D, c) / join_lifecycles(D): D's lifecycles - the level under `infinite`, or D's own -
                // handed to c lanes of D in turn and taken back in the same order (type-system.md, "`dispatch` and
                // `collect`"). join_lifecycles reads c from the array wired into it, as map_channels does.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val splits = PredefinedFunctionNames.from(functionName) == PredefinedFunctionNames.SPLIT_LIFECYCLES
                val usage = if (splits) "expected split_lifecycles(D, c): the channel's datatype and how many lanes"
                    else "expected join_lifecycles(D): the lanes' datatype"
                if (interfaces.isNotEmpty() || parameterValues.size != (if (splits) 2 else 1)) invalidCall(usage)
                val datatype = (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                if (LaneLifecycles.streams(datatype) == null) {
                    invalidCall("D's lifecycles must be single beats or streams (inside infinite or not), but D is ${datatype.describe()}")
                }
                if (!splits) return Module.Invocation(functionName, emptyList(), listOf(DatatypeParameterValue(datatype)))
                val lanes = (parameterValues[1] as? IntegerParameterValue)?.value ?: invalidCall(usage)
                if (lanes < BigInteger.ONE) invalidCall("c must be at least 1")
                return Module.Invocation(functionName, emptyList(), listOf(DatatypeParameterValue(datatype), IntegerParameterValue(lanes)))
            }
            PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_LAZY, PredefinedFunctionNames.JOIN_FIELDS,
            PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY, PredefinedFunctionNames.JOIN_ELEMENTS -> {
                // split_fields_*(D) / join_fields(D), split_elements_*(D) / join_elements(D): D the combined channel's
                // datatype, its beats a record (or a vector), each part a channel of D's lifecycle over the part's beat
                // (SplitJoinParts). Written with an interface, D is one beat of it. The count and D ride as fork's do.
                fun invalidCall(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall(functionName, reason), node.span)
                val fields = SplitJoinParts.byFields(PredefinedFunctionNames.from(functionName))!!
                val shape = if (fields) "a record, like pair(A, B)" else "a vector, like word[4]"
                val usage = "expected $functionName(D): the combined channel's datatype, its beats $shape"
                val datatype = when {
                    interfaces.size == 1 && parameterValues.isEmpty() ->
                        Datatype.Beat(interfaces[0], null, describeInterface(node.genericInterfaces[0].value, interfaces[0]))
                    interfaces.isEmpty() && parameterValues.size == 1 -> (parameterValues[0] as? DatatypeParameterValue)?.value ?: invalidCall(usage)
                    else -> invalidCall(usage)
                }
                if (datatype.containsSeq || datatype.base == null) invalidCall("$usage, but it is ${datatype.describe()}")
                val parts = SplitJoinParts.of(datatype, fields) ?: invalidCall("$usage, but its beats are not")
                return Module.Invocation(
                    functionName, listOf(datatype.base!!), listOf(IntegerParameterValue(parts.size.toBigInteger()), DatatypeParameterValue(datatype)),
                )
            }
            PredefinedFunctionNames.DISCARD -> {
                // discard(D), or discard(T) for a single beat of T: normalized to the base's wires plus D.
                val datatype = when {
                    interfaces.size == 1 && parameterValues.isEmpty() -> Datatype.Beat(
                        interfaces[0], viewLayoutOf(node.genericInterfaces[0].value, interfaceValuesContext, parameterValuesContext)?.base,
                        describeInterface(node.genericInterfaces[0].value, interfaces[0]),
                    )
                    interfaces.isEmpty() && parameterValues.size == 1 -> (parameterValues[0] as? DatatypeParameterValue)?.value
                    else -> null
                } ?: throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.InvalidCombinatorCall(functionName, "expected discard(D): the datatype of the channel it drops"),
                    node.span,
                )
                val structure = datatype.base ?: throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.InvalidCombinatorCall(functionName, "a null datatype has no channel to drop"), node.span,
                )
                return Module.Invocation(functionName, listOf(structure), listOf(DatatypeParameterValue(datatype)))
            }
            PredefinedFunctionNames.MAP -> {
                fun invalidMap(reason: String): Nothing =
                    throw BuilderDiagnosticException(BuilderDiagnosticKind.InvalidCombinatorCall("map", reason), node.span)

                // map(D, U, op). D is a datatype - or a bare interface, which arrives as an interface argument.
                val usage = "expected map(D, U, op): the input datatype, the output beat's interface, and a function"
                val datatype = when {
                    interfaces.size == 1 && parameterValues.size == 2 -> (parameterValues[0] as? DatatypeParameterValue)?.value
                    interfaces.size == 2 && parameterValues.size == 1 -> Datatype.Beat(
                        interfaces[0], viewLayoutOf(node.genericInterfaces[0].value, interfaceValuesContext, parameterValuesContext)?.base,
                        describeInterface(node.genericInterfaces[0].value, interfaces[0]),
                    )
                    else -> null
                } ?: invalidMap(usage)
                val op = parameterValues.last() as? FunctionInstantiationParameterValue ?: invalidMap(usage)

                if (datatype.containsSeq) invalidMap("it cannot map over a datatype containing a seq - that is map_stages (stage 3d)")
                if (datatype.base == null) invalidMap("there are no beats to map in a null datatype")

                val beatInterface = node.genericInterfaces.last().value
                val beatStructure = interfaces.last()
                val beat = Datatype.Beat(
                    beatStructure,
                    viewLayoutOf(beatInterface, interfaceValuesContext, parameterValuesContext)?.base,
                    describeInterface(beatInterface, beatStructure),
                )
                return Module.Invocation(
                    gaplFunctionName = functionName,
                    interfaces = listOf(beatStructure),
                    parameters = listOf(DatatypeParameterValue(datatype), DatatypeParameterValue(datatype.withBeat(beat)), op),
                )
            }
            else -> {}
        }

        return Module.Invocation(
            gaplFunctionName = functionName,
            interfaces = interfaces,
            parameters = parameterValues,
        )
    }
}