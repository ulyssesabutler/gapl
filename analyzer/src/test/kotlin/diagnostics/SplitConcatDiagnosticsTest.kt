package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.ChannelBufferFunction
import com.uabutler.netlistir.util.RamFifoFunction
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Stage 3e.1 (type-system.md §1, 3e design): split, concat, to_stream and buffer (and buffer_ram). Behaviour under
 * traffic is covered by the `split-concat` and `buffer-ram` fixtures; these cover the shapes, the protocols each allows, and what is rejected.
 */
class SplitConcatDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val types = """
        interface beat { data: wire[16]; }
        view hdr0 of beat { kind: .data[0:7]; len: .data[8:15]; }
        datatype packet of beat seq { h0: hdr0; body: stream(beat); }
    """.trimIndent()

    private fun build(gapl: String, function: String): MutableModule {
        val result = Analyzer.analyzeFull(gapl, defaultOptions)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!.single { it.invocation.gaplFunctionName == function }
    }

    private inline fun <reified T> singleError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    // ---- accepted ----

    @Test
    fun `split works under both protocols, its outputs keeping step with its input`() {
        build("""
            $types
            @valid function f() i: infinite(packet) => h: infinite(hdr0), b: infinite(stream(beat)) {
                i => split_stages(infinite(packet)) => h, b;
            }
        """.trimIndent(), "f")
        build("""
            $types
            @ready_valid function f() i: packet => h: hdr0, b: stream(beat) {
                i => split_stages(packet) => h, b;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `concat, to_stream and buffer under @ready_valid`() {
        val module = build("""
            $types
            @ready_valid function f() h: infinite(hdr0), b: infinite(stream(beat)), k: beat => o: infinite(packet), s: stream(beat) {
                h => buffer(infinite(hdr0), 3) => declare held: infinite(hdr0);
                held, b => join_stages(infinite(packet)) => o;
                k => to_stream(beat) => s;
            }
        """.trimIndent(), "f")
        val buffers = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction }.filterIsInstance<ChannelBufferFunction>()
        assertEquals(3, buffers.size)                                    // buffer(n) is n one-entry buffers
    }

    @Test
    fun `buffer_ram is one FIFO in a RAM, holding the item's data and flags`() {
        val module = build("""
            $types
            @ready_valid function f() h: infinite(hdr0), b: infinite(stream(beat)) => o: infinite(hdr0), s: infinite(stream(beat)) {
                h => buffer_ram(infinite(hdr0), 3) => o;
                b => buffer_ram(infinite(stream(beat)), 100) => s;
            }
        """.trimIndent(), "f")
        val functions = module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction }
        assertEquals(emptyList(), functions.filterIsInstance<ChannelBufferFunction>())
        assertEquals(listOf(RamFifoFunction(16, 3), RamFifoFunction(17, 100)), functions.filterIsInstance<RamFifoFunction>())
    }

    // ---- rejected ----

    @Test
    fun `split over infinite gives a never-ending lifecycle of each stage, not one stage for the whole run`() {
        val split = singleError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @ready_valid function f() i: infinite(packet) => h: hdr0, b: infinite(stream(beat)) {
                i => split_stages(infinite(packet)) => h, b;
            }
        """.trimIndent())
        assertEquals("infinite(hdr0)", split.sourceDatatype)
        val concat = singleError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @ready_valid function f() h: hdr0, b: infinite(stream(beat)) => o: infinite(packet) {
                h, b => join_stages(infinite(packet)) => o;
            }
        """.trimIndent())
        assertEquals("infinite(hdr0)", concat.targetDatatype)
    }

    @Test
    fun `concat and buffer need @ready_valid`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() h: hdr0 => o: hdr0 {
                h => buffer(hdr0, 1) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `split and concat take a seq, or a seq inside infinite`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(packet) => h: hdr0, b: stream(beat) {
                i => split_stages(stream(packet)) => h, b;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => split_stages(stream(beat)) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `buffer_ram is refused where buffer is`() {
        listOf("@valid function f() h: hdr0 => o: hdr0 { h => buffer_ram(hdr0, 4) => o; }",
               "@ready_valid function f() h: hdr0 => o: hdr0 { h => buffer_ram(hdr0, 0) => o; }",
               "@ready_valid function f() h: hdr0 => o: hdr0 { h => buffer_ram(hdr0, 4)@ready_valid => o; }").forEach {
            singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("$types\n$it")
        }
    }

    @Test
    fun `a buffer holds at least one item, and nothing takes a mark`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function f() h: hdr0 => o: hdr0 {
                h => buffer(hdr0, 0) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(packet) => h: hdr0, b: stream(beat) {
                i => split_stages(infinite(packet))@valid => h, b;
            }
        """.trimIndent())
    }
}
