package com.uabutler.ast.node.datatypes

import com.uabutler.ast.node.GAPLNode
import com.uabutler.ast.node.GenericInterfaceDefinitionNode
import com.uabutler.ast.node.GenericInterfaceValueNode
import com.uabutler.ast.node.GenericParameterDefinitionNode
import com.uabutler.ast.node.GenericParameterValueNode
import com.uabutler.ast.node.IdentifierNode
import com.uabutler.ast.node.interfaces.InterfaceExpressionNode
import com.uabutler.ast.node.staticexpressions.StaticExpressionNode
import com.uabutler.diagnostics.SourceSpan

/**
 * Layer 2 (brainstorming/claude/type-system.md §4): a datatype is a lifecycle over beats of one base
 * interface. Wherever a datatype is expected, a bare interface means `single` of it.
 */
sealed interface DatatypeExpressionNode : GAPLNode

data class NullDatatypeNode(override val span: SourceSpan) : DatatypeExpressionNode

data class SingleDatatypeNode(override val span: SourceSpan, val inner: DatatypeExpressionNode) : DatatypeExpressionNode

data class StreamDatatypeNode(override val span: SourceSpan, val inner: DatatypeExpressionNode) : DatatypeExpressionNode

data class InfiniteDatatypeNode(override val span: SourceSpan, val inner: DatatypeExpressionNode) : DatatypeExpressionNode

data class RepeatDatatypeNode(
    override val span: SourceSpan,
    val inner: DatatypeExpressionNode,
    val count: StaticExpressionNode,
) : DatatypeExpressionNode

/** A bare interface (or view) in a datatype position: one beat of it. */
data class InterfaceDatatypeNode(
    override val span: SourceSpan,
    val interfaceExpression: InterfaceExpressionNode,
) : DatatypeExpressionNode

/** A reference to a declared `datatype`. */
data class DefinedDatatypeNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val genericInterfaces: List<GenericInterfaceValueNode>,
    val genericParameters: List<GenericParameterValueNode>,
) : DatatypeExpressionNode

/** A generic `datatype` parameter, or a lambda binder standing for one. */
data class DatatypeParameterReferenceNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
) : DatatypeExpressionNode

data class ErrorDatatypeNode(override val span: SourceSpan, val message: String) : DatatypeExpressionNode

data class DatatypeStageNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val datatype: DatatypeExpressionNode,
) : GAPLNode

sealed interface DatatypeBodyNode : GAPLNode

data class AliasDatatypeBodyNode(override val span: SourceSpan, val datatype: DatatypeExpressionNode) : DatatypeBodyNode

data class SeqDatatypeBodyNode(override val span: SourceSpan, val stages: List<DatatypeStageNode>) : DatatypeBodyNode

data class DatatypeDefinitionNode(
    override val span: SourceSpan,
    val identifier: IdentifierNode,
    val genericInterfaces: List<GenericInterfaceDefinitionNode>,
    val genericParameters: List<GenericParameterDefinitionNode>,
    val base: InterfaceExpressionNode,
    val body: DatatypeBodyNode,
) : GAPLNode
