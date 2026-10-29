package com.uabutler.resolver.scope.datatypes

import com.uabutler.ast.node.datatypes.AliasDatatypeBodyNode
import com.uabutler.ast.node.datatypes.DatatypeDefinitionNode
import com.uabutler.ast.node.datatypes.DatatypeStageNode
import com.uabutler.ast.node.datatypes.SeqDatatypeBodyNode
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.DeclaredSymbol
import com.uabutler.resolver.scope.ProgramScope
import com.uabutler.resolver.scope.ResolvedSymbol
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.SemanticTokenKind
import com.uabutler.resolver.scope.interfaces.InterfaceExpressionScope
import com.uabutler.resolver.scope.util.GenericParameterDefinitionScope
import com.uabutler.resolver.scope.util.toIdentifierNode

/** `datatype name(params) of base body` - see type-system.md §4, "Definition syntax". */
class DatatypeDefinitionScope(
    override val parentScope: ProgramScope,
    val definition: CSTParser.DatatypeDefinitionContext,
): Scope {

    private val parameterDefinitions = definition.parameterDefinitionList()?.parameterDefinition() ?: emptyList()
    private val genericParameters = parameterDefinitions.associateBy { it.declaredIdenfier!!.text!! }

    override fun resolveLocal(name: String): ResolvedSymbol? = genericParameters[name]?.let { ResolvedSymbol.Parameter(it) }

    override fun symbols(): List<DeclaredSymbol> =
        parameterDefinitions.map { DeclaredSymbol(it.declaredIdenfier!!.text!!, it.declaredIdenfier!!) }

    fun ast(): DatatypeDefinitionNode {
        val identifier = definition.declaredIdentifier!!.toIdentifierNode()
        semanticTokens.record(identifier.span, SemanticTokenKind.INTERFACE)
        val parameters = GenericParameterDefinitionScope(this, parameterDefinitions).ast()
        val base = InterfaceExpressionScope(this, definition.base!!).ast()

        val body = when (val body = definition.body!!) {
            is CSTParser.AliasDatatypeBodyContext ->
                AliasDatatypeBodyNode(SourceSpan.of(body), DatatypeExpressionScope(this, body.datatypeExpression()!!).ast())
            is CSTParser.CompoundDatatypeBodyContext -> {
                if (body.kind!!.type == CSTParser.Tokens.Choice) {
                    diagnostics.reportError(ResolverDiagnosticKind.ChoiceNotYetSupported, SourceSpan.of(body.kind!!))
                }
                val seen = mutableSetOf<String>()
                val stages = body.datatypeStage().map { stage ->
                    val stageIdentifier = stage.declaredIdentifier!!.toIdentifierNode()
                    if (!seen.add(stageIdentifier.value)) {
                        diagnostics.reportError(ResolverDiagnosticKind.Redeclaration(stageIdentifier.value), stageIdentifier.span)
                    }
                    DatatypeStageNode(SourceSpan.of(stage), stageIdentifier, DatatypeExpressionScope(this, stage.datatypeExpression()!!).ast())
                }
                SeqDatatypeBodyNode(SourceSpan.of(body), stages)
            }
            else -> throw IllegalStateException("Unexpected datatype body $body")
        }

        return DatatypeDefinitionNode(
            span = SourceSpan.of(definition),
            identifier = identifier,
            genericInterfaces = parameters.interfaceDefinitions,
            genericParameters = parameters.parameterDefinitions,
            base = base,
            body = body,
        )
    }
}
