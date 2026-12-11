import com.uabutler.Compiler
import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pass 10 of timing-optimizations.md: `max_fanout` on the control nets that fan out widest. */
class FanOutTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    // A @ready_valid fold: a wide state register frozen by lowered handshake control.
    private val design = File("../sim-test/tests/fold-with-last/test.gapl").readText()

    private fun compile(maxFanout: Int?) = Compiler.compile(design, PassEquivalence.options { it.copy(maxFanout = maxFanout) })

    @Test
    fun `without the flag nothing is marked`() {
        assertFalse(compile(null).contains("max_fanout"))
    }

    @Test
    fun `the enable, the ready ports and the widest control nets are marked`() {
        val verilog = compile(16)
        val marked = verilog.lines().filter { "(* max_fanout = 16 *)" in it }.map { it.trim() }
        assertContains(marked, "(* max_fanout = 16 *) input wire enable,")
        assertTrue(marked.any { "i\$\$ready" in it }, marked.joinToString("\n"))
        assertTrue(marked.any { it.startsWith("(* max_fanout = 16 *) wire [0:0]") }, marked.joinToString("\n"))
        // No data port, and no valid: those fan out no wider than the data they travel with.
        assertTrue(marked.none { "\$\$valid" in it || " t," in it || " i," in it }, marked.joinToString("\n"))
    }

    @Test
    fun `a higher limit marks no more internal nets`() {
        fun internal(limit: Int) = compile(limit).lines().count { "max_fanout" in it && "wire [0:0] node" in it }
        assertTrue(internal(1_000_000) <= internal(16))
        assertEquals(0, internal(1_000_000))
    }

    @Test
    fun `only attributes change`() {
        val strip = Regex("""\(\* max_fanout = \d+ \*\) """)
        assertEquals(compile(null), compile(16).replace(strip, ""))
    }
}
