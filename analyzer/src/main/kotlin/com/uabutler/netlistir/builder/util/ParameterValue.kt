package com.uabutler.netlistir.builder.util

import com.uabutler.ast.node.DatatypeGenericParameterValueNode
import com.uabutler.ast.node.ErrorGenericParameterValueNode
import com.uabutler.ast.node.FunctionInstantiationGenericParameterValueNode
import com.uabutler.ast.node.FunctionReferenceGenericParameterValueNode
import com.uabutler.ast.node.GenericParameterValueNode
import com.uabutler.ast.node.LambdaGenericParameterValueNode
import com.uabutler.ast.node.StaticExpressionGenericParameterValueNode
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.netlistir.netlist.Module
import java.math.BigInteger


sealed interface ParameterValue<T> {
    val value: T

    companion object {
        fun fromNode(
            node: GenericParameterValueNode,

            programContext: ProgramContext,

            interfaceValuesContext: Map<String, InterfaceStructure>,
            parameterValuesContext: Map<String, ParameterValue<*>>,
        ): ParameterValue<*> {
            return when (node) {
                is StaticExpressionGenericParameterValueNode -> {
                    IntegerParameterValue(
                        StaticExpressionEvaluator.evaluateStaticExpressionWithContext(
                            staticExpression = node.value,
                            context = parameterValuesContext,
                        )
                    )
                }

                is FunctionInstantiationGenericParameterValueNode -> {
                    FunctionInstantiationParameterValue(
                        programContext.buildModuleInvocationDataWithContext(
                            node = node.instantiation,
                            interfaceValuesContext = interfaceValuesContext,
                            parameterValuesContext = parameterValuesContext,
                        )
                    )
                }

                is FunctionReferenceGenericParameterValueNode -> {
                    try {
                        parameterValuesContext[node.functionIdentifier.value]!!
                    } catch (_: NullPointerException) {
                        throw BuilderDiagnosticException(BuilderDiagnosticKind.UnableToFindFunctionReference(node.functionIdentifier.value), node.span)
                    }
                }

                is DatatypeGenericParameterValueNode -> DatatypeParameterValue(
                    programContext.buildDatatypeWithContext(node.datatype, interfaceValuesContext, parameterValuesContext)
                )

                // Only built-in combinators take a lambda, and none exists before stage 3d - the resolver rejects every one.
                is LambdaGenericParameterValueNode -> throw IllegalStateException(
                    "Reached NodeBuilder with a lambda, which semantic analysis should have rejected - this is a compiler bug"
                )

                is ErrorGenericParameterValueNode -> throw IllegalStateException(
                    "Reached NodeBuilder with an error node (${node.message}) that should have been caught by semantic analysis - this is a compiler bug"
                )
            }
        }
    }
}

data class IntegerParameterValue(
    override val value: BigInteger
): ParameterValue<BigInteger>

data class FunctionInstantiationParameterValue(
    override val value: Module.Invocation
): ParameterValue<Module.Invocation>

data class DatatypeParameterValue(
    override val value: Datatype
): ParameterValue<Datatype>
