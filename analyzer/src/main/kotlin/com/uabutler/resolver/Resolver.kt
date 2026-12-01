package com.uabutler.resolver

import com.uabutler.ast.node.ProgramNode
import com.uabutler.diagnostics.Diagnostic
import com.uabutler.diagnostics.DiagnosticsCollector
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.DefinitionLink
import com.uabutler.resolver.scope.DefinitionsCollector
import com.uabutler.resolver.scope.ProgramScope
import com.uabutler.resolver.scope.SemanticToken
import com.uabutler.resolver.scope.SemanticTokensCollector

object Resolver {

    data class AnalysisResult(
        val ast: ProgramNode,
        val diagnostics: List<Diagnostic>,
        val definitions: List<DefinitionLink>,
        val semanticTokens: List<SemanticToken>,
    )

    // `stdLibLines`: how many leading lines of `program` are the prepended standard library (0 if none).
    fun analyze(program: CSTParser.ProgramContext, stdLibLines: Int = 0): AnalysisResult {
        val diagnostics = DiagnosticsCollector()
        val definitions = DefinitionsCollector()
        val semanticTokens = SemanticTokensCollector()
        val ast = ProgramScope(program, diagnostics, definitions, semanticTokens, stdLibLines).ast()

        return AnalysisResult(ast, diagnostics.diagnostics(), definitions.definitions(), semanticTokens.tokens())
    }

}
