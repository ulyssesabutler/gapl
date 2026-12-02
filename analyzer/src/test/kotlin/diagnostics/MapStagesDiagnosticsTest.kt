package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.ResolverDiagnosticKind
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.ChannelBufferFunction
import com.uabutler.netlistir.util.StageTrackerFunction
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Stage 3d.4 (type-system.md §1, 3d design): map_stages(D, E, { I, O -> f(I, O) }) instantiates f once per pair of
 * corresponding stages, with an input-side and an output-side stage tracker. Behaviour under traffic is covered by
 * the `stages` and `stages-valid` fixtures; these cover the structure, the `stage of` bound, coverage, and what is
 * rejected.
 */
class MapStagesDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val withStdLib = defaultOptions.copy(includeStdLib = true)

    private val types = """
        interface beat { data: wire[16]; }
        view hdr0 of beat { kind: .data[0:7]; len: .data[8:15]; }
        view hdr1 of beat { a: .data[0:7]; b: .data[8:15]; }

        datatype packet of beat seq { h0: hdr0; h1: hdr1; body: stream(beat); }
        datatype summary of beat seq { h0: hdr0; h1: hdr1; total: beat; }
        datatype short of beat seq { h0: hdr0; body: stream(beat); }

        function add_step() b: beat, a: beat => o: beat {
            b.data, a.data => add(16) => o.data;
        }

        function zero() null => o: beat {
            literal(16, 0) => o.data;
        }

        @valid function same(I: datatype stage of packet, O: datatype stage of packet) i: I => o: O {
            i => o;
        }

        @valid function summarize(I: datatype stage of packet, O: datatype stage of summary) i: I => o: O {
            if (I == stream(beat)) { i, zero()@valid => fold(beat, beat, add_step()) => o; }
            else { i => o; }
        }
    """.trimIndent()

    private fun build(gapl: String, function: String): MutableModule {
        val result = Analyzer.analyzeFull(gapl, withStdLib)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!.single { it.invocation.gaplFunctionName == function }
    }

    private inline fun <reified T> singleError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl, withStdLib)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    // ---- accepted ----

    @Test
    fun `one instantiation per stage, and a tracker on each side`() {
        val module = build("""
            $types
            @valid function f() i: infinite(packet) => o: infinite(summary) {
                i => map_stages(infinite(packet), infinite(summary), { I, O -> summarize(I, O) }) => o;
            }
        """.trimIndent(), "f")
        val calls = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().map { it.invocation }
        assertEquals(3, calls.size)
        assertEquals(3, calls.toSet().size)                              // one per stage, each its own instantiation
        assertEquals(setOf("summarize"), calls.map { it.gaplFunctionName }.toSet())
        val trackers = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction }.filterIsInstance<StageTrackerFunction>()
        assertEquals(listOf(listOf(false, false, true), listOf(false, false, false)), trackers.map { it.streamStages })
    }

    @Test
    fun `works under @ready_valid, and inside a stream of seqs`() {
        build("""
            $types
            @ready_valid function rv(I: datatype stage of packet, O: datatype stage of packet) i: I => o: O { i => o; }
            @ready_valid function f() i: stream(packet) => o: stream(packet) {
                i => map_stages(stream(packet), stream(packet), { I, O -> rv(I, O) }) => o;
            }
        """.trimIndent(), "f")
    }

    // ---- the stage-of bound and coverage ----

    @Test
    fun `a stage-generic function instantiated outside its bound is rejected`() {
        singleError<BuilderDiagnosticKind.NotAStageOf>("""
            $types
            @valid function f() i: beat => o: beat {
                i => same(beat, beat) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a stage no branch covers leaves its instantiation's output undriven, and the error names the stage`() {
        val error = singleError<BuilderDiagnosticKind.UndrivenOutputPort>("""
            $types
            @valid function partial(I: datatype stage of packet, O: datatype stage of summary) i: I => o: O {
                if (I != stream(beat)) { i => o; }
            }
            @valid function f() i: infinite(packet) => o: infinite(summary) {
                i => map_stages(infinite(packet), infinite(summary), { I, O -> partial(I, O) }) => o;
            }
        """.trimIndent())
        assertEquals("I = packet's 'body', O = summary's 'total'", error.stage)

        // Stages sharing a datatype share an instantiation, so all of them are named.
        val shared = singleError<BuilderDiagnosticKind.UndrivenOutputPort>("""
            $types
            datatype twin of beat seq { a: hdr0; b: hdr0; body: stream(beat); }
            @valid function partial(I: datatype stage of twin) i: I => o: I {
                if (I == stream(beat)) { i => o; }
            }
            @valid function f() i: infinite(twin) => o: infinite(twin) {
                i => map_stages(infinite(twin), infinite(twin), { I, O -> partial(I) }) => o;
            }
        """.trimIndent())
        assertEquals("I = twin's 'a' or 'b'", shared.stage)
    }

    // ---- rejected ----

    @Test
    fun `D and E must have as many stages, wrapped the same way`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function any(I: datatype, O: datatype) i: I => o: O { i => o; }
            @valid function f() i: infinite(packet) => o: infinite(short) {
                i => map_stages(infinite(packet), infinite(short), { I, O -> any(I, O) }) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(packet) => o: stream(packet) {
                i => map_stages(infinite(packet), stream(packet), { I, O -> same(I, O) }) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function any(I: datatype, O: datatype) i: I => o: O { i => o; }
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => map_stages(stream(beat), stream(beat), { I, O -> any(I, O) }) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `f must have the caller's protocol, and map_stages takes no mark`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function f() i: infinite(packet) => o: infinite(packet) {
                i => map_stages(infinite(packet), infinite(packet), { I, O -> same(I, O) }) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(packet) => o: infinite(packet) {
                i => map_stages(infinite(packet), infinite(packet), { I, O -> same(I, O) })@valid => o;
            }
        """.trimIndent())
    }

    @Test
    fun `f's ports must be the stages'`() {
        // `fixed` takes hdr0 whatever the stage, so the h1 and body instantiations do not fit.
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function fixed(I: datatype, O: datatype) i: hdr0 => o: hdr0 { i => o; }
            @valid function f() i: infinite(packet) => o: infinite(packet) {
                i => map_stages(infinite(packet), infinite(packet), { I, O -> fixed(I, O) }) => o;
            }
        """.trimIndent())
    }

    // ---- scan_stages (3d.5) ----

    private val stepping = """
        @ready_valid function step(I: datatype stage of packet, O: datatype stage of packet) i: I, s: beat => o: O, s_end: beat {
            i => o;
            s => s_end;
        }
    """.trimIndent()

    @Test
    fun `scan_stages threads its state through a buffer between each pair of stages`() {
        val module = build("""
            $types
            $stepping
            @ready_valid function f() i: infinite(packet), t: beat => o: infinite(packet), final: beat {
                i, t => scan_stages(infinite(packet), infinite(packet), beat, { I, O -> step(I, O) }) => o, final;
            }
        """.trimIndent(), "f")
        val functions = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction }
        assertEquals(2, functions.filterIsInstance<ChannelBufferFunction>().size)   // three stages, two handoffs
        assertEquals(2, functions.filterIsInstance<StageTrackerFunction>().size)
    }

    @Test
    fun `scan_stages is @ready_valid only, and f must take and produce the state`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function vstep(I: datatype stage of packet, O: datatype stage of packet) i: I, s: beat => o: O, s_end: beat {
                i => o;
                s => s_end;
            }
            @valid function f() i: infinite(packet) => o: infinite(packet), final: beat {
                i, zero()@valid => scan_stages(infinite(packet), infinite(packet), beat, { I, O -> vstep(I, O) }) => o, final;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function stateless(I: datatype stage of packet, O: datatype stage of packet) i: I => o: O { i => o; }
            @ready_valid function f() i: infinite(packet), t: beat => o: infinite(packet), final: beat {
                i, t => scan_stages(infinite(packet), infinite(packet), beat, { I, O -> stateless(I, O) }) => o, final;
            }
        """.trimIndent())
    }

    @Test
    fun `only stage combinators take a lambda`() {
        val diagnostics = compileExpectingDiagnostics("""
            $types
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => map(stream(beat), beat, { I, O -> same(I, O) }) => o;
            }
        """.trimIndent(), withStdLib)
        assertIs<ResolverDiagnosticKind.LambdaNotAccepted>(diagnostics.first().kind)
    }
}
