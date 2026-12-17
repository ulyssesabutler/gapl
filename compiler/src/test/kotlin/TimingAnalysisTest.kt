import com.uabutler.Analyzer
import com.uabutler.Compiler
import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Pass 1 of timing-optimizations.md: arrival times, the critical path and loops' iteration bounds. */
class TimingAnalysisTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    companion object {
        /** add 5, xor 2, everything else 1 (registers and literals are 0 regardless). */
        val delay = object : PropagationDelay {
            override fun forNode(node: Node) = when ((node as? PredefinedFunctionNode)?.predefinedFunction) {
                is AdditionFunction -> 5
                is BitwiseXorFunction -> 2
                else -> 1
            }
        }

        fun options(timingReport: Boolean = false) = Compiler.Options(
            flattenMode = null,
            literalSimplification = true,
            constantSimplification = false,
            includeStdLib = false,
            retime = null,
            retimingClockPeriod = null,
            retimingSolverId = null,
            retimingMinClockPeriodSolverId = null,
            retimingMaintainTiming = false,
            delayModel = delay,
            timingReport = timingReport,
        )

        fun flattened(gapl: String, top: String = "test"): Module {
            val analysis = Analyzer.analyzeFull(gapl, options().analyzerOptions)
            assertTrue(analysis.diagnostics.isEmpty(), analysis.diagnostics.joinToString())
            return Compiler.runNetlistTransformers(analysis.modules!!, options())
                .single { it.invocation.gaplFunctionName == top }
        }
    }

    @Test
    fun `a feed-forward chain's critical path is the sum of its operators`() {
        val module = flattened("""
            function test() a: wire[8], b: wire[8], c: wire[8] => o: wire[8] {
                a, b => add(8) => declare s: wire[8];
                s, c => bitwise_xor(8) => declare t: wire[8];
                t => register(wire[8]) => o;
            }
        """.trimIndent())
        val critical = assertNotNull(TimingAnalysis(module, delay).criticalPath())
        assertEquals(7, critical.arrival)
        assertEquals(listOf(0, 5, 7), critical.steps.map { it.arrival })
        assertTrue(TimingAnalysis(module, delay).loops().isEmpty())
    }

    @Test
    fun `a loop through one register is bounded by its whole delay`() {
        val module = flattened("""
            function test() i: wire[8] => o: wire[8] {
                declare r: wire[8];
                r, i => add(8) => declare a: wire[8];
                a, i => add(8) => declare b: wire[8];
                b => register(wire[8]) => r;
                r => o;
            }
        """.trimIndent())
        val loop = TimingAnalysis(module, delay).loops().single()
        assertEquals(10.0, loop.bound)
        assertEquals(1, loop.registers.size)
    }

    @Test
    fun `a loop through two registers is bounded by its mean`() {
        val module = flattened("""
            function test() i: wire[8] => o: wire[8] {
                declare r1: wire[8];
                declare r2: wire[8];
                r1, i => add(8) => register(wire[8]) => r2;
                r2, i => add(8) => declare x: wire[8];
                x, i => add(8) => register(wire[8]) => r1;
                r1 => o;
            }
        """.trimIndent())
        val loop = TimingAnalysis(module, delay).loops().single()
        assertEquals(7.5, loop.bound)
        assertEquals(15, loop.delay)
        assertEquals(2, loop.registers.size)
    }

    @Test
    fun `the heaviest cycle is the one reported`() {
        // Two cycles through register 0: one alone (weight 4), one via register 1 (3 + 9, mean 6).
        val weight = arrayOf(intArrayOf(4, 3), intArrayOf(9, -1))
        val cycle = assertNotNull(TimingAnalysis.maximumMeanCycle(weight))
        assertEquals(setOf(0, 1), cycle.toSet())
    }

    @Test
    fun `the report names the loop's source lines`() {
        val gapl = """
            function test() i: wire[8] => o: wire[8] {
                declare r: wire[8];
                r, i => add(8) => declare a: wire[8];
                a => register(wire[8]) => r;
                r => o;
            }
        """.trimIndent()
        val report = assertNotNull(Compiler.compileWithReport(gapl, options(timingReport = true)).timingReport)
        assertContains(report, "loop 1: bound 0.005 ns")  // the test model's delays are picoseconds
        assertContains(report, "line 3 in test | r, i => add(8) => declare a: wire[8];")
    }

    @Test
    fun `asking for a report does not change the Verilog`() {
        val gapl = """
            function test() i: wire[8] => o: wire[8] {
                declare r: wire[8];
                r, i => add(8) => declare a: wire[8];
                a => register(wire[8]) => r;
                r => o;
            }
        """.trimIndent()
        assertEquals(
            Compiler.compile(gapl, options()),
            Compiler.compileWithReport(gapl, options(timingReport = true)).verilog,
        )
    }
}
