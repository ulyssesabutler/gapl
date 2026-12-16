package com.uabutler.ast.node.functions.circuits

import com.uabutler.ast.node.GAPLNode
import com.uabutler.ast.node.IdentifierNode
import com.uabutler.ast.node.InstantiationNode
import com.uabutler.ast.node.ProtocolAnnotationNode
import com.uabutler.ast.node.datatypes.DatatypeExpressionNode
import com.uabutler.ast.node.functions.interfaces.InterfaceTypeNode
import com.uabutler.ast.node.interfaces.InterfaceExpressionNode
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.diagnostics.SourceSpan

sealed interface CircuitExpressionNode: GAPLNode

data class CircuitConnectionExpressionNode(
    override val span: SourceSpan,
    val connectedExpression: List<CircuitGroupExpressionNode>,
): CircuitExpressionNode

data class CircuitGroupExpressionNode(
    override val span: SourceSpan,
    val expressions: List<CircuitNodeExpressionNode>,
): GAPLNode

sealed interface CircuitNodeExpressionNode: GAPLNode

data class DeclaredInterfaceCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val interfaceType: InterfaceTypeNode,
    val type: InterfaceExpressionNode,
    // A channel array's size (`declare x[c]: word`), or null for one.
    val size: StaticExpressionNode? = null,
): CircuitNodeExpressionNode

/** `declare d: infinite(packet)` - a named channel whose type is a datatype rather than an interface. */
data class DeclaredDatatypeCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val datatype: DatatypeExpressionNode,
    // A channel array's size (`declare lanes[c]: stream(word)`), or null for one.
    val size: StaticExpressionNode? = null,
): CircuitNodeExpressionNode

data class DeclaredFunctionCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val instantiation: InstantiationNode,
): CircuitNodeExpressionNode

data class DeclaredGenericFunctionCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val functionIdentifier: IdentifierNode,
    val coercion: ProtocolAnnotationNode? = null,
): CircuitNodeExpressionNode

data class AnonymousInterfaceCircuitExpressionNode(
    override val span: SourceSpan,
    val interfaceType: InterfaceTypeNode,
    val type: InterfaceExpressionNode,
): CircuitNodeExpressionNode

// Only an intermediate in the resolver: a datatype in a declaration's type position, before it is named.
data class AnonymousDatatypeCircuitExpressionNode(
    override val span: SourceSpan,
    val datatype: DatatypeExpressionNode,
): CircuitNodeExpressionNode

data class AnonymousFunctionCircuitExpressionNode(
    override val span: SourceSpan,
    val instantiation: InstantiationNode,
): CircuitNodeExpressionNode

data class AnonymousGenericFunctionCircuitExpressionNode(
    override val span: SourceSpan,
    val functionIdentifier: IdentifierNode,
    val coercion: ProtocolAnnotationNode? = null,
): CircuitNodeExpressionNode

data class ReferenceCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val singleAccesses: List<SingleAccessOperationNode>,
    val multipleAccess: MultipleAccessOperationNode?,
): CircuitNodeExpressionNode

data class ProtocolAccessorCircuitExpressionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val memberIdentifier: IdentifierNode,
): CircuitNodeExpressionNode

data class RecordInterfaceConstructorExpressionNode(
    override val span: SourceSpan,
    val statements: List<CircuitStatementNode>,
): CircuitNodeExpressionNode

data class CircuitExpressionNodeCircuitExpression(
    override val span: SourceSpan,
    val expression: CircuitExpressionNode,
): CircuitNodeExpressionNode

data class ErrorCircuitNodeExpressionNode(
    override val span: SourceSpan,
    val message: String,
): CircuitNodeExpressionNode
