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

/**
 * Channel arrays (type-system.md §1, "channel arrays"): `i[c]: D` is c channels, each its own port with its own
 * handshake; a whole array, or a sub-array, is one group position, and a group of channels never fills one.
 */
class ChannelArrayDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private fun compilesCleanly(gapl: String) = Analyzer.analyzeFull(gapl, defaultOptions).also {
        assertEquals(emptyList(), it.diagnostics.map { d -> d.message })
        assertNotNull(it.modules)
    }

    private val lanes = """
        @ready_valid function lanes(c: integer) i[c]: stream(wire[4]) => o[c]: stream(wire[4]) {
            i => o;
        }
    """.trimIndent()

    @Test
    fun `an array port is one port per element, each with its own handshake`() {
        val result = compilesCleanly(lanes + """

            @ready_valid function top() a[3]: stream(wire[4]) => o[2]: stream(wire[4]), p: stream(wire[4]) {
                declare l[2]: stream(wire[4]);
                a[1:2] => lanes(2) => l;
                l => o;
                a[0] => p;
            }
        """.trimIndent())
        val lanes2 = result.modules!!.single { it.invocation.gaplFunctionName == "lanes" }
        assertEquals(
            listOf("i$0", "i$1", "i$0\$\$valid", "i$1\$\$valid", "i$0\$\$last", "i$1\$\$last", "o$0\$\$ready", "o$1\$\$ready"),
            lanes2.getInputNodes().map { it.name() },
        )
    }

    @Test
    fun `a single-beat element may be indexed further, channel index first`() {
        compilesCleanly("""
            @ready_valid function top() a[2]: wire[4] => x: wire, y: wire[4] {
                a[0][1] => x;
                a[1] => y;
            }
        """.trimIndent())
    }

    @Test
    fun `a group of channels never fills an array port`() {
        val diagnostics = compileFullExpectingDiagnostics(lanes + """

            @ready_valid function top() a: stream(wire[4]), b: stream(wire[4]) => x: stream(wire[4]), y: stream(wire[4]) {
                a, b => lanes(2) => x, y;
            }
        """.trimIndent())
        val kind = assertIs<BuilderDiagnosticKind.ArrayShapeMismatch>(diagnostics.single().kind)
        assertEquals("a group of a channel and a channel", kind.source)
        assertEquals("an array of 2", kind.target)
    }

    @Test
    fun `arrays connect only to arrays of their size`() {
        val diagnostics = compileFullExpectingDiagnostics(lanes + """

            @ready_valid function top() a[3]: stream(wire[4]) => o[3]: stream(wire[4]) {
                a => lanes(2) => o;
            }
        """.trimIndent())
        val kind = assertIs<BuilderDiagnosticKind.ArrayShapeMismatch>(diagnostics.single().kind)
        assertEquals("an array of 3", kind.source)
        assertEquals("an array of 2", kind.target)
    }

    @Test
    fun `an index outside the array is rejected`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            @ready_valid function top() a[2]: wire[4] => x: wire[4] {
                a[2] => x;
            }
        """.trimIndent())
        val kind = assertIs<BuilderDiagnosticKind.ArrayIndexOutOfRange>(diagnostics.first().kind)
        assertEquals("2", kind.index)
        assertEquals(2, kind.size)
    }

    @Test
    fun `an array has no fields`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            @ready_valid function top() a[2]: wire[4] => x: wire[4] {
                a.foo => x;
            }
        """.trimIndent())
        assertIs<BuilderDiagnosticKind.ArrayNeedsIndex>(diagnostics.first().kind)
    }

    @Test
    fun `an array holds at least one channel`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            @ready_valid function top(c: integer) a[c]: wire[4] => x: wire[4] {
                a[0] => x;
            }

            @ready_valid function outer() a: wire[4] => x: wire[4] {
                a => top(0) => x;
            }
        """.trimIndent())
        val kind = assertIs<BuilderDiagnosticKind.InvalidArraySize>(diagnostics.first().kind)
        assertEquals(0L, kind.size)
    }

    @Test
    fun `a declared array of calls is rejected`() {
        val diagnostics = compileExpectingDiagnostics(lanes + """

            @ready_valid function top() a[2]: stream(wire[4]) => o[2]: stream(wire[4]) {
                declare f[2]: lanes(2);
            }
        """.trimIndent())
        assertIs<ResolverDiagnosticKind.ArrayOfCalls>(diagnostics.first().kind)
    }

    // ---- map_channels ----

    private val helpers = """
        function split_nibble() i: wire[8] => hi: wire[4], lo: wire[8] {
            i[4:7] => hi;
            i => lo;
        }

        function sum() a: wire[8], b: wire[8] => o: wire[8] {
            a, b => add(8) => o;
        }

        @ready_valid function one_lane() i[1]: wire[8] => o[1]: wire[8] {
            i => o;
        }
    """.trimIndent()

    @Test
    fun `map_channels takes c from the array and gives one array per output of F`() {
        val result = compilesCleanly(helpers + """

            @ready_valid function top() i[3]: wire[8] => hi[3]: wire[4], lo[3]: wire[8] {
                i => map_channels(split_nibble()@ready_valid) => hi, lo;
            }
        """.trimIndent())
        val top = result.modules!!.single { it.invocation.gaplFunctionName == "top" }
        assertEquals(3, top.getBodyNodes().count { it.name().matches(Regex(".*\\$[0-9]+")) && it is com.uabutler.netlistir.netlist.ModuleInvocationNode })
    }

    @Test
    fun `map_channels needs an array wired into it`() {
        val diagnostics = compileFullExpectingDiagnostics(helpers + """

            @ready_valid function top() i: wire[8] => o[1]: wire[8] {
                i => map_channels(split_nibble()@ready_valid) => o, discard(wire[4]);
            }
        """.trimIndent())
        val kind = assertIs<BuilderDiagnosticKind.InvalidCombinatorCall>(diagnostics.first().kind)
        assertEquals("map_channels", kind.combinator)
    }

    @Test
    fun `map_channels applies a function of one channel`() {
        val diagnostics = compileFullExpectingDiagnostics(helpers + """

            @ready_valid function top() i[2]: wire[8] => o[2]: wire[8] {
                i => map_channels(sum()@ready_valid) => o;
            }
        """.trimIndent())
        assertIs<BuilderDiagnosticKind.InvalidCombinatorCall>(diagnostics.first().kind)
    }

    @Test
    fun `map_channels rejects a function with array ports`() {
        val diagnostics = compileFullExpectingDiagnostics(helpers + """

            @ready_valid function top() i[2]: wire[8] => o[2]: wire[8] {
                i => map_channels(one_lane()) => o;
            }
        """.trimIndent())
        assertIs<BuilderDiagnosticKind.InvalidCombinatorCall>(diagnostics.first().kind)
    }

    // @valid lanes (step 4's fourth part): under @valid an array is one input position, its elements never joined.
    private val validHelpers = """
        function inc() i: wire[8] => o: wire[8] {
            i, literal(8, 1) => add(8) => o;
        }

        function sum() a: wire[8], b: wire[8] => o: wire[8] {
            a, b => add(8) => o;
        }

        function sum_both() i[2]: wire[8] => o: wire[8] {
            i[0], i[1] => add(8) => o;
        }

        @valid function lanes() x[2]: wire[8] => y[2]: wire[8] {
            x => map_channels(inc()@valid) => y;
        }
    """.trimIndent()

    @Test
    fun `a @valid function may take one input array, its lanes separate channels`() {
        compilesCleanly(validHelpers + """

            @valid function top() i[2]: wire[8] => o[2]: wire[8], p[2]: wire[8] {
                i => map_channels(inc()@valid) => o;
                i => lanes() => p;
            }
        """.trimIndent())
    }

    @Test
    fun `a @valid function still takes one input position`() {
        val diagnostics = compileFullExpectingDiagnostics(validHelpers + """

            @valid function top() i[2]: wire[8], j: wire[8] => o[2]: wire[8] {
                i => map_channels(inc()@valid) => o;
            }
        """.trimIndent())
        assertEquals(BuilderDiagnosticKind.ValidFunctionHasMultipleInputs("top", 2), diagnostics.first().kind)
    }

    @Test
    fun `joining two elements in a @valid function is a join`() {
        val diagnostics = compileFullExpectingDiagnostics(validHelpers + """

            @valid function top() i[2]: wire[8] => o: wire[8] {
                i[0], i[1] => sum()@valid => o;
            }
        """.trimIndent())
        assertEquals(BuilderDiagnosticKind.JoinInValidFunction("top", "sum", 2), diagnostics.first().kind)
    }

    @Test
    fun `an island over a function taking an array joins its elements`() {
        val diagnostics = compileFullExpectingDiagnostics(validHelpers + """

            @valid function top() i[2]: wire[8] => o: wire[8] {
                i => sum_both()@valid => o;
            }
        """.trimIndent())
        assertEquals(BuilderDiagnosticKind.JoinInValidFunction("top", "sum_both", 2), diagnostics.first().kind)
    }

    @Test
    fun `an undriven element is named as indexed`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            @ready_valid function top() a: stream(wire[4]) => x: stream(wire[4]) {
                declare l[2]: stream(wire[4]);
                a => l[0];
                l[0] => x;
            }
        """.trimIndent())
        assertEquals(listOf("l[1]"), diagnostics.mapNotNull { (it.kind as? BuilderDiagnosticKind.UndrivenNodeInput)?.nodeName }.distinct())
    }
}
