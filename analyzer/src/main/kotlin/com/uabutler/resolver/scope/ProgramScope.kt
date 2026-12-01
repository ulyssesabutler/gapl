package com.uabutler.resolver.scope

import com.uabutler.ast.node.ProgramNode
import com.uabutler.diagnostics.DiagnosticsCollector
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.functions.FunctionDefinitionScope
import com.uabutler.resolver.scope.interfaces.InterfaceDefinitionScope
import com.uabutler.resolver.scope.util.declaredIdentifierToken
import com.uabutler.resolver.scope.datatypes.DatatypeDefinitionScope

class ProgramScope(
    val program: CSTParser.ProgramContext,
    override val diagnostics: DiagnosticsCollector,
    override val definitions: DefinitionsCollector,
    override val semanticTokens: SemanticTokensCollector,
    private val stdLibLines: Int = 0,
): Scope {

    override val parentScope: Scope? = null

    private val interfaces = program.interfaceDefinition().associateBy { it.declaredIdentifierToken.text!! }
    private val functions = program.functionDefinition().associateBy { it.declaredIdentifier!!.text!! }
    private val datatypes = program.datatypeDefinition().associateBy { it.declaredIdentifier!!.text!! }

    override fun resolveLocal(name: String): ResolvedSymbol? {
        interfaces[name]?.let { return ResolvedSymbol.Interface(it) }
        datatypes[name]?.let { return ResolvedSymbol.Datatype(it) }
        functions[name]?.let { return ResolvedSymbol.Function(it) }
        return null
    }

    // From the definitions themselves, not the maps above, which keep one definition per name - so that a second
    // definition of a name is reported rather than silently replacing the first - in source order, so the one
    // reported is always the later (the user's, when the earlier is the prepended stdlib's).
    override fun symbols(): List<DeclaredSymbol> {
        return (program.interfaceDefinition().map { DeclaredSymbol(it.declaredIdentifierToken.text!!, it.declaredIdentifierToken) } +
            program.functionDefinition().map { DeclaredSymbol(it.declaredIdentifier!!.text!!, it.declaredIdentifier!!) } +
            program.datatypeDefinition().map { DeclaredSymbol(it.declaredIdentifier!!.text!!, it.declaredIdentifier!!) })
            .sortedWith(compareBy({ it.token.line }, { it.token.charPositionInLine }))
    }

    override fun isStandardLibrary(token: org.antlr.v4.kotlinruntime.Token) = token.line <= stdLibLines

    fun ast(): ProgramNode {
        validateSymbols()

        val interfaceNodes = program.interfaceDefinition().map { InterfaceDefinitionScope(this, it).ast() }
        val functionNodes = program.functionDefinition().map { FunctionDefinitionScope(this, it).ast() }
        val datatypeNodes = program.datatypeDefinition().map { DatatypeDefinitionScope(this, it).ast() }

        return ProgramNode(SourceSpan.of(program), interfaceNodes, functionNodes, datatypeNodes)
    }

}
