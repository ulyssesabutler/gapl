package com.uabutler.resolver.scope.functions.circuits

import com.uabutler.ast.node.functions.circuits.CircuitStatementNode
import com.uabutler.ast.node.functions.circuits.ConditionalCircuitStatementNode
import com.uabutler.ast.node.functions.circuits.NonConditionalCircuitStatementNode
import com.uabutler.ast.node.staticexpressions.DatatypeComparisonStaticExpressionNode
import com.uabutler.ast.node.staticexpressions.EqualsStaticExpressionNode
import com.uabutler.ast.node.staticexpressions.ErrorStaticExpressionNode
import com.uabutler.ast.node.staticexpressions.NotEqualsStaticExpressionNode
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTLexer
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.DeclaredSymbol
import com.uabutler.resolver.scope.ResolvedSymbol
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.datatypes.DatatypeExpressionScope
import com.uabutler.resolver.scope.functions.FunctionDefinitionScope.Companion.declarationsFromCircuitExpression
import com.uabutler.resolver.scope.staticexpressions.StaticExpressionScope

class CircuitStatementScope(
    parentScope: Scope,
    val circuitStatement: CSTParser.CircuitStatementContext,
): Scope by parentScope {

    fun ast(): CircuitStatementNode {
        val span = SourceSpan.of(circuitStatement)

        return when (circuitStatement) {
            is CSTParser.ConditionalCircuitStatementContext -> {
                val conditional = circuitStatement.conditional()!!
                val predicate = predicate(conditional.predicate!!)
                val ifBody = CircuitStatementConditionalBodyScope(this, conditional.ifBody).ast()
                val elseBody = conditional.elseBody?.let { CircuitStatementConditionalBodyScope(this, it).ast() } ?: emptyList()

                ConditionalCircuitStatementNode(span, predicate, ifBody, elseBody)
            }
            is CSTParser.NonConditionalCircuitStatementContext -> {
                val statement = CircuitExpressionScope(this, circuitStatement.circuitExpression()!!).ast()
                NonConditionalCircuitStatementNode(span, statement)
            }
            else -> throw IllegalStateException("Unexpected circuit statement context $circuitStatement")
        }
    }

    /*
     * `a == b` parses as a comparison of two datatype expressions whatever a and b are. It compares datatypes if
     * either side is one - a constructor, or a name for a datatype, interface or datatype-kind parameter - and
     * integers otherwise, as every static `if` did before 3d.2.
     */
    private fun predicate(ctx: CSTParser.ConditionalPredicateContext): StaticExpressionNode {
        val span = SourceSpan.of(ctx)
        return when (ctx) {
            is CSTParser.ExpressionPredicateContext -> StaticExpressionScope(this, ctx.expression()!!).ast()
            is CSTParser.ComparisonPredicateContext -> {
                val lhs = ctx.lhs!!
                val rhs = ctx.rhs!!
                val equal = ctx.op?.type == CSTLexer.Tokens.Equals
                // One side a datatype and the other an integer: resolving either way would report a confusing error
                // on the integer side ("not an interface-typed generic parameter", "expected an interface expression").
                val integerSide = listOf(lhs, rhs).firstOrNull(::isInteger)
                val datatypeSide = listOf(lhs, rhs).firstOrNull(::isDatatype)
                if (integerSide != null && datatypeSide != null) {
                    diagnostics.reportError(
                        ResolverDiagnosticKind.IntegerComparedWithDatatype(integerSide.text, datatypeSide.text),
                        span,
                    )
                    return ErrorStaticExpressionNode(span, "an integer compared with a datatype")
                }
                if (isDatatype(lhs) || isDatatype(rhs)) {
                    DatatypeComparisonStaticExpressionNode(span, DatatypeExpressionScope(this, lhs).ast(), DatatypeExpressionScope(this, rhs).ast(), equal)
                } else {
                    // Neither is a datatype, so both are plain expressions (anything else is a constructor).
                    val left = StaticExpressionScope(this, (lhs as CSTParser.NamedDatatypeContext).expression()!!).ast()
                    val right = StaticExpressionScope(this, (rhs as CSTParser.NamedDatatypeContext).expression()!!).ast()
                    if (equal) EqualsStaticExpressionNode(span, left, right) else NotEqualsStaticExpressionNode(span, left, right)
                }
            }
            else -> throw IllegalStateException("Unexpected predicate context $ctx")
        }
    }

    // Certainly an integer: a literal, arithmetic, or an integer parameter. A name of anything else is not.
    private fun isInteger(ctx: CSTParser.DatatypeExpressionContext): Boolean {
        fun integer(expression: CSTParser.ExpressionContext): Boolean = when (expression) {
            is CSTParser.LiteralExpressionContext, is CSTParser.MultiplicaitonExpressionContext,
            is CSTParser.AdditionExpressionContext -> true
            is CSTParser.ParenExpressionContext -> integer(expression.expression()!!)
            is CSTParser.AtomExpressionContext -> expression.atom()!!.identifier?.text?.let { name ->
                (resolveGlobal(name) as? ResolvedSymbol.Parameter)?.ctx?.type is CSTParser.IntegerParameterDefinitionTypeContext
            } ?: false
            else -> false
        }
        return (ctx as? CSTParser.NamedDatatypeContext)?.expression()?.let(::integer) ?: false
    }

    private fun isDatatype(ctx: CSTParser.DatatypeExpressionContext): Boolean {
        val expression = (ctx as? CSTParser.NamedDatatypeContext)?.expression() ?: return true
        return isTypeExpression(expression)
    }

    // A name that denotes a type (possibly indexed, `word[4]`), or `wire`.
    private fun isTypeExpression(expression: CSTParser.ExpressionContext): Boolean = when (expression) {
        is CSTParser.WireExpressionContext -> true
        is CSTParser.AccessorExpressionContext -> isTypeExpression(expression.expression()!!)
        is CSTParser.ParenExpressionContext -> isTypeExpression(expression.expression()!!)
        is CSTParser.AtomExpressionContext -> when (val symbol = resolveGlobal(expression.atom()!!.identifier!!.text!!)) {
            is ResolvedSymbol.Datatype, is ResolvedSymbol.Interface, is ResolvedSymbol.LambdaBinder -> true
            is ResolvedSymbol.Parameter -> symbol.ctx.type is CSTParser.DatatypeParameterDefinitionTypeContext ||
                symbol.ctx.type is CSTParser.InterfaceParameterDefinitionTypeContext
            else -> false
        }
        else -> false
    }

}

class CircuitStatementConditionalBodyScope(
    override val parentScope: Scope,
    val body: CSTParser.ConditionalCircuitBodyContext?,
): Scope {

    private val declaredNodes = body?.circuitStatement()
        ?.filterIsInstance<CSTParser.NonConditionalCircuitStatementContext>()
        ?.map { it.circuitExpression()!! }
        ?.flatMap { declarationsFromCircuitExpression(it) }
        ?: emptyList()

    private val nodes = declaredNodes.associateBy { it.declaredIdentifier!!.text!! }

    override fun resolveLocal(name: String): ResolvedSymbol? {
        return nodes[name]?.let { ResolvedSymbol.CircuitNode(it) }
    }

    override fun symbols(): List<DeclaredSymbol> {
        return declaredNodes.map { DeclaredSymbol(it.declaredIdentifier!!.text!!, it.declaredIdentifier!!) }
    }

    fun ast(): List<CircuitStatementNode> {
        return body?.circuitStatement()?.map { CircuitStatementScope(this, it).ast() } ?: emptyList()
    }

}
