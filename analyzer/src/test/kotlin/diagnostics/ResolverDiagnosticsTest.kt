package diagnostics

import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileExpectingDiagnostics
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ResolverDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    @Test
    fun `a definition named like a built-in is rejected as a clash, not a redeclaration`() {
        val topLevel = compileExpectingDiagnostics("""
            function split_stages() i: wire => o: wire { i => o; }
        """.trimIndent())
        assertEquals("split_stages", assertIs<ResolverDiagnosticKind.BuiltInNameClash>(topLevel.single().kind).name)

        // Locals too: resolution looks built-ins up first, so a node named `join_fields` could never be used.
        val local = compileExpectingDiagnostics("""
            function f() i: wire => o: wire { i => declare join_fields: wire; join_fields => o; }
        """.trimIndent())
        assertIs<ResolverDiagnosticKind.BuiltInNameClash>(local.first().kind)

        val duplicate = compileExpectingDiagnostics("""
            function f() i: wire => o: wire { i => o; }
            function f() i: wire => o: wire { i => o; }
        """.trimIndent())
        assertIs<ResolverDiagnosticKind.Redeclaration>(duplicate.single().kind)
    }

    @Test
    fun `a definition named like a stdlib one is rejected, at the user's definition`() {
        val diagnostics = compileExpectingDiagnostics("""
            interface boolean wire
            function vector_map() i: wire => o: wire { i => o; }
        """.trimIndent(), AnalyzerDiagnosticsTestUtil.defaultOptions.copy(includeStdLib = true))

        assertEquals(listOf("boolean", "vector_map"),
            diagnostics.map { assertIs<ResolverDiagnosticKind.StandardLibraryNameClash>(it.kind).name })
        // Reported against the user's source, not the prepended stdlib.
        assertEquals(listOf(1, 2), diagnostics.map { it.span.startLine })
    }

    @Test
    fun `accessor on a function instantiation reports a diagnostic`() {
        val gapl = """
            function top() i: wire => o: wire {
                i => register(wire)[0] => o;
            }
        """.trimIndent()

        val diagnostics = compileExpectingDiagnostics(gapl)

        assertEquals(1, diagnostics.size)
        assertIs<ResolverDiagnosticKind.UnexpectedAccessorOnCircuitExpression>(diagnostics.first().kind)
    }

    @Test
    fun `value expression used as a circuit expression reports a diagnostic`() {
        val gapl = """
            function bad() i: wire => o: wire {
                i => 5 => o;
            }
        """.trimIndent()

        val diagnostics = compileExpectingDiagnostics(gapl)

        assertEquals(1, diagnostics.size)
        assertIs<ResolverDiagnosticKind.ExpectedCircuitExpressionGotValueExpression>(diagnostics.first().kind)
    }
}
