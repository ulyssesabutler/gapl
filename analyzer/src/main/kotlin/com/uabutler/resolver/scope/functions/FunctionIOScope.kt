package com.uabutler.resolver.scope.functions

import com.uabutler.ast.node.functions.FunctionIONode
import com.uabutler.ast.node.functions.interfaces.DefaultInterfaceTypeNode
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.SemanticTokenKind
import com.uabutler.resolver.scope.interfaces.InterfaceExpressionScope
import com.uabutler.resolver.scope.util.toIdentifierNode
import com.uabutler.resolver.scope.datatypes.DatatypeExpressionScope
import com.uabutler.resolver.scope.staticexpressions.StaticExpressionScope

class FunctionIOScope(
    parentScope: Scope,
    val functionIO: CSTParser.FunctionIOContext,
): Scope by parentScope {

    fun ast(): FunctionIONode {
        val span = SourceSpan.of(functionIO)
        val identifier = functionIO.declaredIdentifier!!.toIdentifierNode()
        semanticTokens.record(identifier.span, SemanticTokenKind.PARAMETER)
        val interfaceType = DefaultInterfaceTypeNode(span)
        val datatype = DatatypeExpressionScope(this, functionIO.interfaceType!!).ast()
        val size = functionIO.arraySize()?.let { StaticExpressionScope(this, it.size!!).ast() }

        return FunctionIONode(span, identifier, interfaceType, datatype, size)
    }

}
