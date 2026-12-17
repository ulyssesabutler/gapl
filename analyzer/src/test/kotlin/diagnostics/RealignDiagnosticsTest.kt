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
import kotlin.test.assertNotNull

/**
 * Stage 3e.2 (type-system.md §1, 3e design): zip, take_front and drop_front. Behaviour under traffic is covered by
 * the `realign` fixtures; these cover the shapes, the protocols each allows, and what is rejected.
 */
class RealignDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    // zip's output is pair(A, B), a stdlib interface.
    private val withStdLib = defaultOptions.copy(includeStdLib = true)

    private fun compiles(gapl: String) {
        val result = Analyzer.analyzeFull(gapl, withStdLib)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertNotNull(result.modules)
    }

    private inline fun <reified T> singleError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl, withStdLib)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    // ---- accepted ----

    @Test
    fun `take_front works under both protocols, drop_front and zip under @ready_valid`() {
        compiles("""
            @valid function f() i: stream(byte[4]) => o: stream(byte[4]) {
                i => take_front(byte[4], 6) => o;
            }
        """.trimIndent())
        compiles("""
            @ready_valid function f() i: stream(byte[4]) => o: stream(pair(byte[4], byte[4])) {
                i => fork_eager(stream(byte[4]), 2) => declare a: stream(byte[4]), declare b: stream(byte[4]);
                a => drop_front(byte[4], 5) => declare d: stream(byte[4]);
                d, b => join_fields(stream(pair(byte[4], byte[4]))) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `join_fields takes two streams from a function's own ports`() {
        compiles("""
            @ready_valid function f() i: stream(byte[4]), j: stream(wire[8]) => o: stream(pair(byte[4], wire[8])) {
                i, j => join_fields(stream(pair(byte[4], wire[8]))) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `join_fields pairs any lifecycle structure, including single beats`() {
        compiles("""
            @ready_valid function f() a: wire[4], b: byte => o: pair(wire[4], byte) {
                a, b => join_fields(pair(wire[4], byte)) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `splice takes the channels' whole datatype, and trim_last a predicate (3e_3)`() {
        compiles("""
            function zero_byte() b: byte => e: boolean { b, literal(8, 0) => equals(8) => e; }
            @ready_valid function f() a: infinite(stream(byte[4])), b: infinite(stream(byte[4])) => o: infinite(stream(byte[4])) {
                a, b => splice(infinite(stream(byte[4])), 6) => o;
            }
            @ready_valid function g() i: stream(byte) => o: stream(byte) {
                i => trim_last(stream(byte), zero_byte()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `splice and trim_last need @ready_valid, a stream of vectors, and a predicate of the beat`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            function zero_byte() b: byte => e: boolean { b, literal(8, 0) => equals(8) => e; }
            @valid function f() i: stream(byte) => o: stream(byte) {
                i => trim_last(stream(byte), zero_byte()) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() a: stream(wire), b: stream(wire) => o: stream(wire) {
                a, b => splice(stream(wire), 1) => o;              // a wire is not a vector of lanes
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            function wide() b: wire[16] => e: boolean { b[0] => e; }
            @ready_valid function f() i: stream(byte) => o: stream(byte) {
                i => trim_last(stream(byte), wide()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `regroup gathers under both protocols and scatters under @ready_valid (3e_4)`() {
        compiles("""
            @valid function f() i: stream(byte[4]) => o: stream(byte[8]) {
                i => regroup(byte[4], byte[8]) => o;
            }
            @ready_valid function g() i: stream(byte[8]) => o: stream(byte[2]) {
                i => regroup(byte[8], byte[2]) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `regroup needs a whole-number ratio, one element type, and @ready_valid to scatter`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @valid function f() i: stream(byte[8]) => o: stream(byte[4]) {
                i => regroup(byte[8], byte[4]) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: stream(byte[6]) => o: stream(byte[4]) {
                i => regroup(byte[6], byte[4]) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: stream(byte[4]) => o: stream(wire[8]) {
                i => regroup(byte[4], wire[8]) => o;
            }
        """.trimIndent())
    }

    // ---- rejected ----

    @Test
    fun `drop_front and zip need @ready_valid`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @valid function f() i: stream(byte[4]) => o: stream(byte[4]) {
                i => drop_front(byte[4], 1) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `the realigned interface is a vector, and n is at least one`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            interface beat { data: byte[4]; }
            @ready_valid function f() i: stream(beat) => o: stream(beat) {
                i => drop_front(beat, 1) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() i: stream(byte[4]) => o: stream(byte[4]) {
                i => take_front(byte[4], 0) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `join_fields' channels each have D's lifecycle`() {
        singleError<BuilderDiagnosticKind.DatatypeMismatch>("""
            @ready_valid function f() a: stream(byte), b: infinite(byte) => o: stream(pair(byte, byte)) {
                a, b => join_fields(stream(pair(byte, byte))) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            @ready_valid function f() a: stream(byte), b: stream(byte) => o: stream(byte[2]) {
                a, b => join_fields(stream(byte[2])) => o;
            }
        """.trimIndent())
    }
}
