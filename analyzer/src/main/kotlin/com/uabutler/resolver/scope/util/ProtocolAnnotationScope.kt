package com.uabutler.resolver.scope.util

import com.uabutler.ast.node.ProtocolAnnotationNode
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.parsers.generated.CSTParser
import com.uabutler.resolver.scope.Scope
import com.uabutler.resolver.scope.SemanticTokenKind
import com.uabutler.resolver.scope.staticexpressions.integerLiteralValue
import com.uabutler.util.Protocol
import com.uabutler.util.Spacing
import java.math.BigInteger

/** Resolves `@name` (or `@valid(k)` / `@valid(*)`) to a protocol, or reports it and returns null if the name isn't one. */
class ProtocolAnnotationScope(
    parentScope: Scope,
    val annotation: CSTParser.ProtocolAnnotationContext,
): Scope by parentScope {

    fun ast(): ProtocolAnnotationNode? {
        val span = SourceSpan.of(annotation)
        val name = annotation.protocol!!.text!!
        val protocol = Protocol.from(name) ?: run {
            diagnostics.reportError(ResolverDiagnosticKind.UnknownProtocol(name), span)
            return null
        }
        // `@valid` only: a spacing's number (or `*`) gets its own token from the lexical pass.
        semanticTokens.record(SourceSpan.of(annotation.start!!, annotation.protocol!!), SemanticTokenKind.KEYWORD)
        val spacing = annotation.free?.let { Spacing.Free } ?: annotation.cycles?.let { token ->
            val cycles = integerLiteralValue(token.text!!)
            if (cycles < BigInteger.ONE || cycles > BigInteger.valueOf(MAX_SPACING.toLong())) {
                diagnostics.reportError(ResolverDiagnosticKind.InvalidSpacing(token.text!!), span)
                return null
            }
            Spacing.Fixed(cycles.toInt())
        }
        if (spacing != null && protocol != Protocol.VALID) {
            diagnostics.reportError(ResolverDiagnosticKind.SpacingOnNonValid(protocol), span)
            return null
        }
        return ProtocolAnnotationNode(span, protocol, spacing)
    }

    companion object {
        // Far beyond any useful spacing; keeps the cycle counters it sizes small.
        const val MAX_SPACING = 1 shl 16
    }
}
