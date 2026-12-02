package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Stage 3d.2 (type-system.md §1, 3d sub-steps): a static `if` may compare datatypes, so a function generic over a
 * datatype elaborates only the branch for the one it is instantiated with (§6, "Stage-generic functions"). The
 * untaken branch is never built: a branch that would not even compile for an instantiation is harmless there.
 */
class StaticTypeIfDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val types = """
        interface word wire[16]

        function a() i: word => o: word { i => o; }
        function b() i: word => o: word { i => o; }
    """.trimIndent()

    // Which of a and b each instantiation of `function` calls, by its invocation's parameters.
    private fun callees(gapl: String, function: String): Map<String, List<String>> {
        val result = Analyzer.analyzeFull(gapl, defaultOptions)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!
            .filter { it.invocation.gaplFunctionName == function }
            .associate { module ->
                module.invocation.parameters.joinToString() to module.getBodyNodes()
                    .filterIsInstance<ModuleInvocationNode>().map { it.invocation.gaplFunctionName }
            }
    }

    @Test
    fun `a datatype parameter selects its branch, constructors included`() {
        val calls = callees("""
            $types
            function pick(D: datatype) i: word => o: word {
                if (D == stream(word)) { i => a() => o; } else { i => b() => o; }
            }
            function top() i: word => o: word, p: word {
                i => pick(stream(word)) => o;
                i => pick(word) => p;
            }
        """.trimIndent(), "pick")
        assertEquals(setOf(listOf("a"), listOf("b")), calls.values.toSet())
    }

    @Test
    fun `!= is the negation, and a name on either side works`() {
        val calls = callees("""
            $types
            function pick(D: datatype) i: word => o: word {
                if (word != D) { i => a() => o; } else { i => b() => o; }
            }
            function top() i: word => o: word, p: word {
                i => pick(infinite(word)) => o;
                i => pick(word) => p;
            }
        """.trimIndent(), "pick")
        assertEquals(setOf(listOf("a"), listOf("b")), calls.values.toSet())
    }

    @Test
    fun `the branch not taken is never elaborated`() {
        // For T = wire[8], `i => o` would connect 8 wires to 16 - an error, if it were built.
        callees("""
            $types
            function widen(T: interface) i: T => o: word {
                if (T == wire[16]) { i => o; } else { literal(16, 7) => o; }
            }
            function top() i: word, j: wire[8] => o: word, p: word {
                i => widen(wire[16]) => o;
                j => widen(wire[8]) => p;
            }
        """.trimIndent(), "widen")
    }

    @Test
    fun `integer predicates are unchanged`() {
        val calls = callees("""
            $types
            function pick(N: integer) i: word => o: word {
                if (N == 2) { i => a() => o; } else { i => b() => o; }
            }
            function top() i: word => o: word, p: word {
                i => pick(2) => o;
                i => pick(3) => p;
            }
        """.trimIndent(), "pick")
        assertEquals(setOf(listOf("a"), listOf("b")), calls.values.toSet())
    }

    @Test
    fun `an integer compared with a datatype is one clear error, either way round`() {
        for ((predicate, integer, datatype) in listOf(
            Triple("N == stream(word)", "N", "stream(word)"),
            Triple("T != 3", "3", "T"),
            Triple("word == N + 1", "N+1", "word"),
        )) {
            val diagnostics = compileFullExpectingDiagnostics("""
                $types
                function pick(N: integer, T: datatype) i: word => o: word {
                    if ($predicate) { i => a() => o; } else { i => b() => o; }
                }
            """.trimIndent())
            val kind = assertIs<ResolverDiagnosticKind.IntegerComparedWithDatatype>(diagnostics.single().kind, predicate)
            assertEquals(integer to datatype, kind.integerText to kind.datatypeText, predicate)
        }
    }
}
