package com.uabutler.ast.node.functions

import com.uabutler.ast.node.GAPLNode
import com.uabutler.ast.node.IdentifierNode
import com.uabutler.ast.node.datatypes.DatatypeExpressionNode
import com.uabutler.ast.node.functions.interfaces.InterfaceTypeNode
import com.uabutler.ast.node.interfaces.InterfaceExpressionNode
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.diagnostics.SourceSpan

data class AbstractFunctionIONode(
    override val span: SourceSpan,
    val interfaceType: InterfaceTypeNode,
    val interfaceExpression: InterfaceExpressionNode,
): GAPLNode

data class FunctionIONode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val interfaceType: InterfaceTypeNode,
    // The port's lifecycle; a bare interface is `single` of it (InterfaceDatatypeNode).
    val datatype: DatatypeExpressionNode,
    // A channel array's size (`i[c]: D`), or null for one channel.
    val size: StaticExpressionNode? = null,
): GAPLNode
