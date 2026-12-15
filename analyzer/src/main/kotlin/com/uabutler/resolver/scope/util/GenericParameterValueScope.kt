package com.uabutler.resolver.scope.util

import com.uabutler.ast.node.DatatypeGenericParameterValueNode
import com.uabutler.ast.node.ErrorGenericParameterValueNode
import com.uabutler.ast.node.FunctionInstantiationGenericParameterValueNode
import com.uabutler.ast.node.FunctionReferenceGenericParameterValueNode
import com.uabutler.ast.node.GenericInterfaceValueNode
import com.uabutler.ast.node.GenericParameterValueNode
import com.uabutler.ast.node.InstantiationNode
import com.uabutler.ast.node.LambdaGenericParameterValueNode
import com.uabutler.ast.node.StaticExpressionGenericParameterValueNode
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.DeclaredSymbol
import com.uabutler.resolver.scope.ResolvedSymbol
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.datatypes.DatatypeExpressionScope
import com.uabutler.resolver.scope.interfaces.InterfaceExpressionScope
import com.uabutler.resolver.scope.staticexpressions.StaticExpressionScope
import com.uabutler.util.PredefinedFunctionNames

/**
 * Generic arguments. `calleeName` is the function being instantiated, when there is one: only built-in
 * combinators accept a lambda (type-system.md §6, "Stage-generic functions").
 */
class GenericParameterValueScope(
    override val parentScope: Scope,
    val genericParameterValues: List<CSTParser.ParameterValueContext>,
    val calleeName: String?,
): Scope {
    override fun resolveLocal(name: String): ResolvedSymbol? = null

    override fun symbols(): List<DeclaredSymbol> = emptyList()

    companion object {
        // Built-in combinators that take a lambda (type-system.md §6, "Stage-generic functions").
        val combinatorsAcceptingLambdas: Set<String> = setOf(PredefinedFunctionNames.MAP_STAGES.gaplName, PredefinedFunctionNames.SCAN_STAGES.gaplName)
    }

    // Horrible, hacky bridge between the grammar's lack of caring about a parameter type and the AST very much caring.
    data class ParameterValues(
        val interfaces: List<GenericInterfaceValueNode>,
        val parameters: List<GenericParameterValueNode>,
    )

    // The callee's declared parameter kinds, by position, when the callee is a GAPL function or datatype.
    private val expectedKinds: List<CSTParser.ParameterDefinitionTypeContext?> by lazy {
        val definitions = when (val callee = calleeName?.let { resolveGlobal(it) }) {
            is ResolvedSymbol.Function -> callee.ctx?.parameterDefinitionList()
            is ResolvedSymbol.Datatype -> callee.ctx.parameterDefinitionList()
            else -> null
        }
        definitions?.parameterDefinition()?.map { it.type } ?: emptyList()
    }

    fun ast(): ParameterValues {
        val parameterValues = genericParameterValues.mapIndexed { index, value ->
            // A bare interface passed to a `datatype` parameter is a datatype (`single` of it), not an interface.
            val datatype = value.datatypeExpression()
            val resolved = if (expectedKinds.getOrNull(index) is CSTParser.DatatypeParameterDefinitionTypeContext && datatype != null) {
                DatatypeGenericParameterValueNode(SourceSpan.of(datatype), DatatypeExpressionScope(parentScope, datatype).ast()).toParameterValue()
            } else {
                singleParameter(value)
            }
            withCoercion(resolved, value.protocolAnnotation())
        }
        val interfaces = parameterValues.mapNotNull { it.singleInterface }
        val parameters = parameterValues.mapNotNull { it.singleParameter }
        return ParameterValues(interfaces, parameters)
    }

    // A coercion mark on an argument only means something on a function instantiation.
    private fun withCoercion(value: ParameterValue, annotation: CSTParser.ProtocolAnnotationContext?): ParameterValue {
        if (annotation == null) return value
        val coercion = ProtocolAnnotationScope(parentScope, annotation).ast() ?: return value
        if (coercion.spacing != null) diagnostics.reportError(ResolverDiagnosticKind.SpacingOnCall, coercion.span)
        val argument = value.singleParameter
        if (argument is FunctionInstantiationGenericParameterValueNode) {
            return argument.copy(instantiation = argument.instantiation.copy(coercion = coercion)).toParameterValue()
        }
        diagnostics.reportError(ResolverDiagnosticKind.ProtocolAnnotationOnNonCall, coercion.span)
        return ErrorGenericParameterValueNode(coercion.span, "protocol annotation on something other than a call").toParameterValue()
    }

    private data class ParameterValue(
        val singleInterface: GenericInterfaceValueNode? = null,
        val singleParameter: GenericParameterValueNode? = null,
    )

    private fun GenericInterfaceValueNode.toParameterValue(): ParameterValue = ParameterValue(singleInterface = this)
    private fun GenericParameterValueNode.toParameterValue(): ParameterValue = ParameterValue(singleParameter = this)

    private fun singleParameter(value: CSTParser.ParameterValueContext): ParameterValue {
        value.lambda()?.let { return lambda(it).toParameterValue() }

        val datatype = value.datatypeExpression()!!
        if (datatype !is CSTParser.NamedDatatypeContext) {
            // A datatype constructor (`stream(word)`, ...) can only be a datatype argument.
            return DatatypeGenericParameterValueNode(SourceSpan.of(datatype), DatatypeExpressionScope(parentScope, datatype).ast()).toParameterValue()
        }
        return singleParameter(datatype.expression()!!)
    }

    private fun lambda(lambda: CSTParser.LambdaContext): GenericParameterValueNode {
        val span = SourceSpan.of(lambda)
        if (calleeName == null || calleeName !in combinatorsAcceptingLambdas) {
            diagnostics.reportError(ResolverDiagnosticKind.LambdaNotAccepted(calleeName ?: "this"), span)
        }

        val scope = LambdaScope(parentScope, lambda.Id().map { it.symbol })
        val body = lambda.body!!
        val atom = (body as? CSTParser.AtomExpressionContext)?.atom()
        val resolved = atom?.let { scope.resolve(it.identifier!!) }
        if (atom == null || resolved !is ResolvedSymbol.Function) {
            diagnostics.reportError(ResolverDiagnosticKind.ExpectedCircuitExpressionGotValueExpression, SourceSpan.of(body))
            return ErrorGenericParameterValueNode(span, "a lambda's body must instantiate a function")
        }

        val parameters = GenericParameterValueScope(scope, atom.parameterValues()?.parameterValue() ?: emptyList(), atom.identifier!!.text).ast()
        return LambdaGenericParameterValueNode(
            span = span,
            binders = scope.binders.map { it.toIdentifierNode() },
            body = InstantiationNode(
                span = SourceSpan.of(body),
                definitionIdentifier = atom.identifier!!.toIdentifierNode(),
                genericInterfaces = parameters.interfaces,
                genericParameters = parameters.parameters,
            ),
        )
    }

    private fun singleParameter(value: CSTParser.ExpressionContext): ParameterValue {
        val span = SourceSpan.of(value)

        return when (value) {
            is CSTParser.TrueExpressionContext, is CSTParser.FalseExpressionContext,
            is CSTParser.LiteralExpressionContext, is CSTParser.ParenExpressionContext,
            is CSTParser.MultiplicaitonExpressionContext, is CSTParser.AdditionExpressionContext,
            is CSTParser.RelationalExpressionContext, is CSTParser.EqualityExpressionContext,
            is CSTParser.LogicalAndExpressionContext, is CSTParser.LogicalOrExpressionContext -> {
                StaticExpressionGenericParameterValueNode(span, StaticExpressionScope(parentScope, value).ast()).toParameterValue()
            }

            is CSTParser.AtomExpressionContext -> { // This can be a function, or a static expression.
                val atom = value.atom()!!
                val identifier = atom.identifier!!

                // Datatypes (declared, parameters, lambda binders) are resolved by DatatypeExpressionScope,
                // which records the identifier itself - peek first so it is recorded once.
                when (val peeked = resolveGlobal(identifier.text!!)) {
                    is ResolvedSymbol.Datatype, is ResolvedSymbol.LambdaBinder ->
                        return DatatypeGenericParameterValueNode(span, DatatypeExpressionScope.fromExpression(this, value)).toParameterValue()
                    is ResolvedSymbol.Parameter -> if (peeked.ctx.type is CSTParser.DatatypeParameterDefinitionTypeContext) {
                        return DatatypeGenericParameterValueNode(span, DatatypeExpressionScope.fromExpression(this, value)).toParameterValue()
                    }
                    else -> {}
                }

                when (val declaration = resolve(identifier)) {
                    is ResolvedSymbol.Function -> {
                        val parameterValues = atom.parameterValues()?.parameterValue() ?: emptyList()
                        val parameters = GenericParameterValueScope(this, parameterValues, identifier.text).ast()

                        FunctionInstantiationGenericParameterValueNode(
                            span = span,
                            instantiation = InstantiationNode(
                                span = span,
                                definitionIdentifier = identifier.toIdentifierNode(),
                                genericInterfaces = parameters.interfaces,
                                genericParameters = parameters.parameters,
                            )
                        ).toParameterValue()
                    }

                    is ResolvedSymbol.Parameter -> {
                        when (declaration.ctx.type) {
                            is CSTParser.IntegerParameterDefinitionTypeContext -> {
                                StaticExpressionGenericParameterValueNode(span, StaticExpressionScope(parentScope, value).ast()).toParameterValue()
                            }
                            is CSTParser.FunctionParameterDefinitionTypeContext,
                            is CSTParser.GenericFunctionParameterDefinitionTypeContext -> {
                                FunctionReferenceGenericParameterValueNode(span, identifier.toIdentifierNode()).toParameterValue()
                            }
                            is CSTParser.InterfaceParameterDefinitionTypeContext -> GenericInterfaceValueNode(
                                span, InterfaceExpressionScope(this, value).ast()
                            ).toParameterValue()
                            // A datatype parameter is handled above, before resolving.
                            else -> throw IllegalStateException(
                                "Unexpected parameter definition type ${declaration.ctx.type} - this is a compiler bug"
                            )
                        }
                    }

                    is ResolvedSymbol.Interface -> GenericInterfaceValueNode(
                        span, InterfaceExpressionScope(this, value).ast()
                    ).toParameterValue()

                    null -> ErrorGenericParameterValueNode(span, "unresolved symbol '${identifier.text}'").toParameterValue()

                    else -> {
                        diagnostics.reportError(ResolverDiagnosticKind.CannotUseAsGenericParameterValue(identifier.text!!), span)
                        ErrorGenericParameterValueNode(span, "invalid generic parameter value").toParameterValue()
                    }
                }
            }

            is CSTParser.AccessorExpressionContext, is CSTParser.WireExpressionContext -> GenericInterfaceValueNode(
                span, InterfaceExpressionScope(this, value).ast()
            ).toParameterValue()

            // expression only has these 13 grammar alternatives - unreachable for valid syntax.
            else -> throw IllegalStateException("Unexpected expression context $value - this is a compiler bug")
        }
    }
}

/** A lambda's binders, in scope for its body. */
private class LambdaScope(
    override val parentScope: Scope,
    val binders: List<org.antlr.v4.kotlinruntime.Token>,
): Scope {
    private val byName = binders.associateBy { it.text!! }
    override fun resolveLocal(name: String): ResolvedSymbol? = byName[name]?.let { ResolvedSymbol.LambdaBinder(it) }
    override fun symbols(): List<DeclaredSymbol> = binders.map { DeclaredSymbol(it.text!!, it) }
}
