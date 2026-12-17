import com.uabutler.Compiler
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

    @Test
    fun `a clock period with no time left for logic is refused`() {
        assertThrows<RetimingInfeasibleException> {
            compile(model("addition:\n  default: 1\ndefault: 0\nregisterOverhead: 3\n"), 2000)
        }
    }
}
