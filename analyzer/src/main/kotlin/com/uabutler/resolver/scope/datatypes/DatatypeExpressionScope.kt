package com.uabutler.resolver.scope.datatypes

import com.uabutler.ast.node.datatypes.DatatypeExpressionNode
import com.uabutler.ast.node.datatypes.DatatypeParameterReferenceNode
import com.uabutler.ast.node.datatypes.DefinedDatatypeNode
import com.uabutler.ast.node.datatypes.ErrorDatatypeNode
import com.uabutler.ast.node.datatypes.InfiniteDatatypeNode
import com.uabutler.ast.node.datatypes.InterfaceDatatypeNode
import com.uabutler.ast.node.datatypes.NullDatatypeNode
import com.uabutler.ast.node.datatypes.RepeatDatatypeNode
import com.uabutler.ast.node.datatypes.SingleDatatypeNode
import com.uabutler.ast.node.datatypes.StreamDatatypeNode
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.ResolvedSymbol
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.interfaces.InterfaceExpressionScope
import com.uabutler.resolver.scope.staticexpressions.StaticExpressionScope
import com.uabutler.resolver.scope.util.GenericParameterValueScope
import com.uabutler.resolver.scope.util.toIdentifierNode

/** Resolves a datatype expression. A name may be a declared datatype, a `datatype` parameter, or an interface. */
class DatatypeExpressionScope(
    parentScope: Scope,
    val datatype: CSTParser.DatatypeExpressionContext,
): Scope by parentScope {

    fun ast(): DatatypeExpressionNode {
        val span = SourceSpan.of(datatype)
        return when (datatype) {
            is CSTParser.NullDatatypeContext -> NullDatatypeNode(span)
            is CSTParser.SingleDatatypeContext -> SingleDatatypeNode(span, DatatypeExpressionScope(this, datatype.datatypeExpression()!!).ast())
            is CSTParser.StreamDatatypeContext -> StreamDatatypeNode(span, DatatypeExpressionScope(this, datatype.datatypeExpression()!!).ast())
            is CSTParser.InfiniteDatatypeContext -> InfiniteDatatypeNode(span, DatatypeExpressionScope(this, datatype.datatypeExpression()!!).ast())
            is CSTParser.RepeatDatatypeContext -> RepeatDatatypeNode(
                span = span,
                inner = DatatypeExpressionScope(this, datatype.datatypeExpression()!!).ast(),
                count = StaticExpressionScope(this, datatype.count!!).ast(),
            )
            is CSTParser.NamedDatatypeContext -> fromExpression(this, datatype.expression()!!)
            else -> throw IllegalStateException("Unexpected datatype expression context $datatype")
        }
    }

    companion object {
        /**
         * A name in a datatype position. Peeks first (resolveGlobal records nothing), so the identifier is
         * resolved - and its definition link and semantic token recorded - exactly once, by whichever scope
         * ends up owning it.
         */
        fun fromExpression(scope: Scope, expression: CSTParser.ExpressionContext): DatatypeExpressionNode {
            val span = SourceSpan.of(expression)
            val atom = (expression as? CSTParser.AtomExpressionContext)?.atom()
                ?: return InterfaceDatatypeNode(span, InterfaceExpressionScope(scope, expression).ast())
            val identifier = atom.identifier!!

            val peeked = scope.resolveGlobal(identifier.text!!)
            return when {
                peeked is ResolvedSymbol.Datatype -> {
                    scope.resolve(identifier)
                    val values = atom.parameterValues()?.parameterValue() ?: emptyList()
                    val parameters = GenericParameterValueScope(scope, values, calleeName = identifier.text).ast()
                    DefinedDatatypeNode(span, identifier.toIdentifierNode(), parameters.interfaces, parameters.parameters)
                }
                peeked is ResolvedSymbol.LambdaBinder -> {
                    scope.resolve(identifier)
                    DatatypeParameterReferenceNode(span, identifier.toIdentifierNode())
                }
                peeked is ResolvedSymbol.Parameter && peeked.ctx.type is CSTParser.DatatypeParameterDefinitionTypeContext -> {
                    scope.resolve(identifier)
                    if (atom.parameterValues() != null) {
                        scope.diagnostics.reportError(ResolverDiagnosticKind.UnexpectedGenericInterfaceParameters(identifier.text!!), span)
                        return ErrorDatatypeNode(span, "unexpected parameters")
                    }
                    DatatypeParameterReferenceNode(span, identifier.toIdentifierNode())
                }
                else -> InterfaceDatatypeNode(span, InterfaceExpressionScope(scope, expression).ast())
            }
        }
    }
}
