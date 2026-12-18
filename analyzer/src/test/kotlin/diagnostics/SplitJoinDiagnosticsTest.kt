package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The split / join family's side-by-side members (type-system.md, "variable port counts live only in a family of
 * splits and joins"): split_fields_* / join_fields over a record, split_elements_* / join_elements over a vector, D
 * always the combined side. Behaviour under traffic is the `split-join` sim-test fixture's; these cover the shapes,
 * the protocols, and what is rejected - and map_lifecycles' one-output rule, the reason the family takes wrapped
 * datatypes.
 */
class SplitJoinDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val types = """
        interface two { a: wire[8]; b: wire[4]; }
    """.trimIndent()

    private fun compiles(gapl: String) {
        val result = Analyzer.analyzeFull(gapl, defaultOptions)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    private inline fun <reified T> singleError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    // ---- accepted ----

    @Test
    fun `split_fields gives one channel per field, keeping step, and join_fields takes them back`() {
        compiles("""
            $types
            @ready_valid function f() i: infinite(stream(two)) => a: infinite(stream(wire[8])), b: infinite(stream(wire[4])) {
                i => split_fields_eager(infinite(stream(two))) => a, b;
            }
            @ready_valid function g() a: infinite(stream(wire[8])), b: infinite(stream(wire[4])) => o: infinite(stream(two)) {
                a, b => join_fields(infinite(stream(two))) => o;
            }
            @ready_valid function h() i: two => a: wire[8], b: wire[4] {
                i => split_fields_lazy(two) => a, b;
            }
        """.trimIndent())
    }

    @Test
    fun `split_elements gives an array, and join_elements takes one`() {
        compiles("""
            @ready_valid function f() i: stream(wire[8][3]) => o[3]: stream(wire[8]) {
                i => split_elements_eager(stream(wire[8][3])) => o;
            }
            @ready_valid function g() i[3]: stream(wire[8]) => o: stream(wire[8][3]) {
                i => join_elements(stream(wire[8][3])) => o;
            }
            @ready_valid function h() i: wire[8][2] => o: wire[8][2] {
                i => split_elements_lazy(wire[8][2]) => declare l[2]: wire[8];
                l => buffer(wire[8], 1) => declare m0: wire[8];
                l[1] => buffer(wire[8], 1) => declare m1: wire[8];
                declare m[2]: wire[8];
                m0 => m[0];
                m1 => m[1];
                m => join_elements(wire[8][2]) => o;
            }
        """.trimIndent().replace("l => buffer", "l[0] => buffer"))
    }

    // ---- rejected ----

    @Test
    fun `a part has D's lifecycle over its own beat`() {
        val mismatch = singleError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @ready_valid function f() i: infinite(two) => a: wire[8], b: infinite(wire[4]) {
                i => split_fields_eager(infinite(two)) => a, b;
            }
        """.trimIndent())
        assertEquals("infinite(two.a)", mismatch.sourceDatatype)
    }

    @Test
    fun `elements are an array, never a group`() {
        singleError<BuilderDiagnosticKind.ArrayShapeMismatch>("""
            @ready_valid function f() i: wire[8][2] => a: wire[8], b: wire[8] {
                i => split_elements_eager(wire[8][2]) => a, b;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.ArrayShapeMismatch>("""
            @ready_valid function f() a: wire[8], b: wire[8] => o: wire[8][2] {
                a, b => join_elements(wire[8][2]) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a fork's copies are an array, never a group`() {
        for (fork in listOf("fork_eager", "fork_lazy")) {
            singleError<BuilderDiagnosticKind.ArrayShapeMismatch>("""
                @ready_valid function f() i: wire[8] => a: wire[8], b: wire[8] {
                    i => $fork(wire[8], 2) => a, b;
                }
            """.trimIndent())
            compiles("""
                @ready_valid function f() i: wire[8] => o[2]: wire[8] {
                    i => $fork(wire[8], 2) => o;
                }
            """.trimIndent())
        }
    }

    @Test
    fun `fields need a record and elements a vector`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: wire[8][2] => a: wire[8], b: wire[8] {
                i => split_fields_eager(wire[8][2]) => a, b;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function f() a: wire[8], b: wire[4] => o: two {
                a, b => join_elements(two) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `the splits copy as a fork does and the joins wait, so both need @ready_valid`() {
        assertIs<BuilderDiagnosticKind.IllegalProtocolCall>(compileFullExpectingDiagnostics("""
            $types
            @valid function f() i: two => a: wire[8], b: wire[4] {
                i => split_fields_eager(two) => a, b;
            }
        """.trimIndent()).first().kind)
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() a: wire[8] => o: two {
                a => join_fields(two) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `split_lifecycles gives c lanes of the input's datatype, and join_lifecycles takes them back`() {
        compiles("""
            @ready_valid function f() i: infinite(stream(wire[8])) => o: infinite(stream(wire[8])) {
                i => split_lifecycles(infinite(stream(wire[8])), 3) => declare l[3]: infinite(stream(wire[8]));
                l => join_lifecycles(infinite(stream(wire[8]))) => o;
            }
            @ready_valid function g() i: stream(wire[8]) => o[2]: stream(wire[8]) {
                i => split_lifecycles(stream(wire[8]), 2) => o;
            }
            @ready_valid function h() i[4]: infinite(wire[8]) => o: infinite(wire[8]) {
                i => join_lifecycles(infinite(wire[8])) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a lane is the whole run, not one lifecycle of it`() {
        val mismatch = singleError<BuilderDiagnosticKind.DatatypeMismatch>("""
            @ready_valid function f() i: infinite(stream(wire[8])) => o[2]: stream(wire[8]) {
                i => split_lifecycles(infinite(stream(wire[8])), 2) => o;
            }
        """.trimIndent())
        assertEquals("infinite(stream(wire[8]))", mismatch.sourceDatatype)
    }

    @Test
    fun `the lifecycle pair takes arrays, needs @ready_valid, and hands out beats or streams`() {
        singleError<BuilderDiagnosticKind.ArrayShapeMismatch>("""
            @ready_valid function f() i: infinite(wire[8]) => a: infinite(wire[8]), b: infinite(wire[8]) {
                i => split_lifecycles(infinite(wire[8]), 2) => a, b;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() a: infinite(wire[8]), b: infinite(wire[8]) => o: infinite(wire[8]) {
                a, b => join_lifecycles(infinite(wire[8])) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @valid function f() i: infinite(wire[8]) => o[2]: infinite(wire[8]) {
                i => split_lifecycles(infinite(wire[8]), 2) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: infinite(wire[8]) => o[1]: infinite(wire[8]) {
                i => split_lifecycles(infinite(wire[8]), 0) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: infinite(infinite(wire[8])) => o[2]: infinite(infinite(wire[8])) {
                i => split_lifecycles(infinite(infinite(wire[8])), 2) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map_lifecycles lifts a function of one output only`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function two() i: stream(wire[8]) => o: stream(wire[8]), p: stream(wire[8]) {
                i => fork_eager(stream(wire[8]), 2) => declare op[2]: stream(wire[8]);
                op[0] => o;
                op[1] => p;
            }
            @ready_valid function f() i: infinite(stream(wire[8])) => o: infinite(stream(wire[8])), p: infinite(stream(wire[8])) {
                i => map_lifecycles(infinite(stream(wire[8])), two()) => o, p;
            }
        """.trimIndent())
    }
}
