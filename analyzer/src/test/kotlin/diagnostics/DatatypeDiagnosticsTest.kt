package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Layer-2 datatypes (type-system.md §4): definitions, datatypes in ports / `declare` / generic arguments, and
 * every type check. A `seq` is not compiled yet (stage 3d), so a design using one is accepted only in the sense
 * that its sole diagnostics are `DatatypeNotYetCompiled`. Streams and `map` are in StreamDiagnosticsTest.
 */
class DatatypeDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private fun compilesCleanly(gapl: String, options: Analyzer.Options = defaultOptions) {
        val result = Analyzer.analyzeFull(gapl, options)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertNotNull(result.modules)
    }

    // Every check passed; only the refusal of uncompiled datatypes remains, once per function.
    private fun checksCleanly(gapl: String) {
        val diagnostics = compileFullExpectingDiagnostics(gapl)
        diagnostics.forEach { assertIs<BuilderDiagnosticKind.DatatypeNotYetCompiled>(it.kind, it.message) }
        // No modules, so neither the compiler nor any simulator entry point can run the design.
        assertNull(Analyzer.analyzeFull(gapl, defaultOptions).modules)
    }

    private inline fun <reified T> singleBuilderError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    private inline fun <reified T> singleResolverError(gapl: String): T {
        val diagnostics = compileExpectingDiagnostics(gapl)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    private val types = """
        interface beat { data: wire[16]; keep: wire[2]; }
        view eth of beat { dst: .data[0:7]; }
        view ip of beat { proto: .data[8:15]; }

        datatype packet of beat seq {
            h0: single(eth);
            h1: ip;
            body: stream(beat);
        }
        datatype packets of beat infinite(packet)
        datatype words of beat stream(beat)
    """.trimIndent()

    // ---- accepted ----

    @Test
    fun `single datatypes compile like the interfaces they are`() {
        compilesCleanly("""
            interface word wire[8]
            datatype w of word single(word)

            function f() i: single(word) => o: w {
                i => declare d: w;
                d => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a datatype parameter takes a bare interface as single of it`() {
        compilesCleanly("""
            interface word wire[8]

            function pass(D: datatype) i: D => o: D {
                i => o;
            }

            function top() i: word => o: word {
                i => pass(word) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `multi-beat ports, declared channels and calls pass every check`() {
        checksCleanly("""
            $types

            @valid function relay() i: packets => o: infinite(packet) {
                i => declare d: infinite(packet);
                d => o;
            }

            @valid function top() i: packets => o: packets {
                i => relay() => o;
            }
        """.trimIndent())
    }

    @Test
    fun `an alias is transparent`() {
        compilesCleanly("""
            $types

            @valid function f() i: words => o: stream(beat) {
                i => o;
            }
        """.trimIndent())
    }

    @Test
    fun `one bounded input beside an infinite one is fine`() {
        checksCleanly("""
            $types

            @ready_valid function f() needle: single(beat), haystack: words, more: packets => n: beat, o: words, m: packets {
                needle => n;
                haystack => o;
                more => m;
            }
        """.trimIndent())
    }

    // ---- definitions ----

    @Test
    fun `a stage that is neither the base nor a view of it is rejected`() {
        val kind = singleBuilderError<BuilderDiagnosticKind.UnanchoredDatatype>("""
            interface beat { data: wire[16]; }
            interface other { x: wire[4]; }
            datatype bad of beat seq { h: other; body: stream(beat); }
        """.trimIndent())
        assertEquals("h", kind.stage)
    }

    @Test
    fun `an alias over a different base is rejected`() {
        singleBuilderError<BuilderDiagnosticKind.UnanchoredDatatype>("""
            interface beat { data: wire[16]; }
            interface other { x: wire[4]; }
            datatype bad of beat stream(other)
        """.trimIndent())
    }

    @Test
    fun `a datatype containing itself is rejected`() {
        singleBuilderError<BuilderDiagnosticKind.RecursiveDatatype>("""
            interface beat { data: wire[16]; }
            datatype loop of beat seq { h: beat; rest: loop; }
        """.trimIndent())
    }

    @Test
    fun `a repeat count below one is rejected`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidRepeatCount>("""
            interface beat { data: wire[16]; }
            datatype none of beat repeat(beat, 0)
        """.trimIndent())
    }

    @Test
    fun `choice is not yet supported`() {
        singleResolverError<ResolverDiagnosticKind.ChoiceNotYetSupported>("""
            interface beat { data: wire[16]; }
            datatype either of beat choice { a: beat; b: stream(beat); }
        """.trimIndent())
    }

    @Test
    fun `duplicate stage names are rejected`() {
        singleResolverError<ResolverDiagnosticKind.Redeclaration>("""
            interface beat { data: wire[16]; }
            datatype twice of beat seq { a: beat; a: stream(beat); }
        """.trimIndent())
    }

    @Test
    fun `a stage bound must name a datatype`() {
        singleResolverError<ResolverDiagnosticKind.NotADatatype>("""
            interface beat { data: wire[16]; }
            function f(I: datatype stage of beat) i: I => o: I { i => o; }
        """.trimIndent())
    }

    // ---- ports ----

    @Test
    fun `a @pure function's ports must be single`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            $types
            function f() i: words => o: words { i => o; }
        """.trimIndent())
        val ports = diagnostics.map { assertIs<BuilderDiagnosticKind.MultiBeatPortInPureFunction>(it.kind).portName }
        assertEquals(listOf("i", "o"), ports)
    }

    @Test
    fun `two bounded inputs are ambiguous`() {
        singleBuilderError<BuilderDiagnosticKind.MultipleBoundedInputs>("""
            $types
            @ready_valid function f() a: words, b: packet => o: words, p: packet {
                a => o;
                b => p;
            }
        """.trimIndent())
    }

    @Test
    fun `a null port is rejected`() {
        singleBuilderError<BuilderDiagnosticKind.NullChannel>("""
            @valid function f() i: null => o: wire { }
        """.trimIndent())
    }

    // ---- bodies ----

    @Test
    fun `a multi-beat channel cannot be accessed`() {
        singleBuilderError<BuilderDiagnosticKind.AccessorOnMultiBeatChannel>("""
            $types
            @valid function f() i: words => o: words {
                i.data => declare x: wire[16];
                i => o;
            }
        """.trimIndent())
    }

    @Test
    fun `constructor applications must match`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: words => o: infinite(beat) { i => o; }
        """.trimIndent())
    }

    @Test
    fun `structurally identical declarations are distinct`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            interface beat { data: wire[16]; }
            datatype a of beat seq { h: beat; body: stream(beat); }
            datatype b of beat seq { h: beat; body: stream(beat); }
            @valid function f() i: a => o: b { i => o; }
        """.trimIndent())
    }

    @Test
    fun `a multi-beat channel cannot feed a single port`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: words => o: beat { i => o; }
        """.trimIndent())
    }

    @Test
    fun `a datatype used as a node must be declared`() {
        singleResolverError<ResolverDiagnosticKind.DatatypeNeedsDeclaration>("""
            $types
            @valid function f() i: packet => o: packet { i => packet => o; }
        """.trimIndent())
    }

    // ---- generic arguments ----

    @Test
    fun `a lambda is rejected outside built-in combinators`() {
        singleResolverError<ResolverDiagnosticKind.LambdaNotAccepted>("""
            interface word wire[8]
            function g(D: datatype) i: D => o: D { i => o; }
            function f() i: word => o: word { i => g({ I -> g(I) }) => o; }
        """.trimIndent())
    }

    @Test
    fun `only built-in combinators may declare a generic function parameter`() {
        singleResolverError<ResolverDiagnosticKind.GenericFunctionParameterNotAllowed>("""
            interface word wire[8]
            function f(op: (I: datatype) -> I => I) i: word => o: word { i => o; }
        """.trimIndent())
    }
}
