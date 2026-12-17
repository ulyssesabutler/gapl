import com.uabutler.Analyzer
import com.uabutler.Compiler
import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.RetimingInfeasibleException
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import com.uabutler.util.YamlDelayModel
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The delay model's units and composition (timing-optimizations.md, "the delay model, remeasured and composed per
 * path"): nanoseconds in the YAML, picoseconds inside; one register overhead and one margin per path.
 */
class DelayModelTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private fun model(yaml: String) = YamlDelayModel(File.createTempFile("delay", ".yaml").apply {
        writeText(yaml.trimIndent())
        deleteOnExit()
    })

    /** A loop of two adds through one register: 2 ns of logic at 1 ns an add. */
    private val loop = """
        function test() i: wire[8] => o: wire[8] {
            declare r: wire[8];
            r, i => add(8) => declare a: wire[8];
            a, i => add(8) => declare b: wire[8];
            b => register(wire[8]) => r;
            r => o;
        }
    """.trimIndent()

    private fun compile(model: PropagationDelay, picoseconds: Int) =
        Compiler.compile(loop, PassEquivalence.options { it.copy(retime = model, retimingClockPeriod = picoseconds) })

    @Test
    fun `nanoseconds are read as picoseconds, decimals included`() {
        val m = model("""
            addition:
              default: 0.43
            registerOverhead: 0.6
            margin: 1.1
            default: 1
        """)
        assertEquals(600, m.registerOverhead)
        assertEquals(1.1, m.margin)
        // 0.43 ns of logic needs ceil(473) + 600 ps; 2 ns allows floor(1400 / 1.1).
        assertEquals(1073, m.periodFor(430))
        assertEquals(1272, m.logicBudget(2000))
    }

    @Test
    fun `a model of whole nanoseconds means what it meant`() {
        val m = model("addition:\n  default: 5\ndefault: 1\n")
        assertEquals(0, m.registerOverhead)
        assertEquals(1.0, m.margin)
        assertEquals(5000, m.logicBudget(5000))
        assertEquals(5000, m.periodFor(5000))
    }

    @Test
    fun `the register overhead and the margin are paid once per path`() {
        // The loop cannot be retimed below its 2 ns of logic: a 2 ns clock fits it bare, not with either added.
        assertTrue(compile(model("addition:\n  default: 1\ndefault: 0\n"), 2000).contains("module test"))
        assertThrows<RetimingInfeasibleException> {
            compile(model("addition:\n  default: 1\ndefault: 0\nregisterOverhead: 0.25\n"), 2000)
        }
        assertThrows<RetimingInfeasibleException> {
            compile(model("addition:\n  default: 1\ndefault: 0\nmargin: 1.2\n"), 2000)
        }
        // Once per path, not per add: 2 ns × 1.2 + 0.25 ns = 2.65 ns fits, though two adds each paying both would not.
        assertTrue(compile(model("addition:\n  default: 1\ndefault: 0\nregisterOverhead: 0.25\nmargin: 1.2\n"), 2650)
            .contains("module test"))
    }

    private val priced = """
        mux:
          default: 2
        lookup:
          default: 0.5
        leftShift:
          default: 1
        constantShift:
          default: 0
        lessThan:
          widths:
            - index: 1
              until: 9
              delay: 0.3
          default: 0.9
        default: 0
    """

    /** The critical path of [body], in a function `test() s: wire[2], x: wire[16], y: wire[16]`, under [yaml]. */
    private fun criticalPath(yaml: String, outputs: String, body: String): Int {
        val m = model(yaml)
        val gapl = "function test() s: wire[2], x: wire[16], y: wire[16] => $outputs {\n$body\n}"
        val analysis = Analyzer.analyzeFull(gapl, PassEquivalence.options().copy(includeStdLib = false).analyzerOptions)
        assertTrue(analysis.diagnostics.isEmpty(), analysis.diagnostics.joinToString())
        val module = Compiler.runNetlistTransformers(analysis.modules!!, PassEquivalence.options {
            it.copy(includeStdLib = false, delayModel = m)
        }).single { it.invocation.gaplFunctionName == "test" }
        return TimingAnalysis(module, m).criticalPath()!!.arrival
    }

    private val table = """
        declare table: wire[16][4];
        literal(16, 1) => table[0];
        literal(16, 2) => table[1];
        literal(16, 4) => table[2];
        literal(16, 8) => table[3];
    """.trimIndent()

    @Test
    fun `a mux over literals is a lookup table, a mux over anything else is not`() {
        assertEquals(500, criticalPath(priced, "o: wire[16]", "$table\ns, table => mux(wire[16], 4, 2) => o;"))
        assertEquals(2000, criticalPath(priced, "o: wire[16]",
            "declare data: wire[16][4];\nx => data[0];\ny => data[1];\nx => data[2];\ny => data[3];\n" +
                "s, data => mux(wire[16], 4, 2) => o;"))
        // Without a `lookup` entry, priced as any mux: an older model keeps its meaning.
        assertEquals(2000, criticalPath("mux:\n  default: 2\ndefault: 0\n", "o: wire[16]",
            "$table\ns, table => mux(wire[16], 4, 2) => o;"))
    }

    @Test
    fun `a shift by a literal is wiring, a shift by a wire is not`() {
        assertEquals(0, criticalPath(priced, "o: wire[16]", "x, literal(16, 3) => left_shift(16) => o;"))
        assertEquals(1000, criticalPath(priced, "o: wire[16]", "x, y => left_shift(16) => o;"))
    }

    @Test
    fun `each size finds its own slice among several`() {
        val slices = """
            mux:
              widths:
                - index: 1
                  until: 3
                  delay: 0.1
                - index: 3
                  until: 5
                  delay: 0.2
                - index: 5
                  until: 17
                  delay: 0.3
              default: 0.4
            default: 0
        """
        fun mux(n: Int, s: Int) = criticalPath(slices, "o: wire[16]",
            "declare data: wire[16][$n];\n" + (0 until n).joinToString("\n") { "x => data[$it];" } +
                "\nliteral($s, 0) => declare sel: wire[$s];\nsel, data => mux(wire[16], $n, $s) => o;")
        assertEquals(listOf(100, 200, 300, 400), listOf(mux(2, 1), mux(4, 2), mux(16, 4), mux(32, 5)))
    }

    @Test
    fun `a comparison is sized by what it compares, not its one-bit result`() {
        assertEquals(900, criticalPath(priced, "o: wire", "x, y => less_than(16) => o;"))
    }

    @Test
    fun `a clock period with no time left for logic is refused`() {
        assertThrows<RetimingInfeasibleException> {
            compile(model("addition:\n  default: 1\ndefault: 0\nregisterOverhead: 3\n"), 2000)
        }
    }
}
