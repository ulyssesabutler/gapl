package com.uabutler.resolver.scope

import com.uabutler.parsers.generated.CSTParser

sealed interface ResolvedSymbol {
    // ctx is null for predefined builtin functions, which have no declaration site in user source.
    data class Function(val ctx: CSTParser.FunctionDefinitionContext?): ResolvedSymbol
    data class Interface(val ctx: CSTParser.InterfaceDefinitionContext): ResolvedSymbol
    data class Datatype(val ctx: CSTParser.DatatypeDefinitionContext): ResolvedSymbol
    // A lambda's binder (`{ I, O -> ... }`): stands for a datatype the receiving combinator supplies.
    data class LambdaBinder(val token: org.antlr.v4.kotlinruntime.Token): ResolvedSymbol
    data class Parameter(val ctx: CSTParser.ParameterDefinitionContext): ResolvedSymbol
    data class CircuitNode(val ctx: CSTParser.DeclaredCircuitExpressionContext): ResolvedSymbol
    data class FunctionIO(val ctx: CSTParser.FunctionIOContext): ResolvedSymbol
}
