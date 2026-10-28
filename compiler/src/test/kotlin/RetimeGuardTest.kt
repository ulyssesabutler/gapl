import com.uabutler.Compiler
import com.uabutler.InvalidCompilerOptionsException
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Retiming a protocol'd function would break its handshake (it adds latency at the module boundary), and
 * doing it correctly is stage 2d of type-system.md, deferred until after layer 2 - so until then the
 * compiler refuses `--retime` on any design that uses @valid or @ready_valid.
 */
class RetimeGuardTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val unitDelay = object : PropagationDelay {
        override fun forNode(node: com.uabutler.netlistir.netlist.Node) = 1
    }

    private fun options(retime: PropagationDelay?) = Compiler.Options(
        flattenMode = null,
        literalSimplification = true,
        constantSimplification = false,
        includeStdLib = false,
        retime = retime,
        retimingClockPeriod = null,
        retimingSolverId = null,
        retimingMinClockPeriodSolverId = null,
        retimingMaintainTiming = false,
    )

    private val protocolDesign = """
        function inc() i: wire[8] => o: wire[8] {
            i, literal(8, 1) => add(8) => o;
        }

        @valid function test() i: wire[8] => o: wire[8] {
            i => inc()@valid => o;
        }
    """.trimIndent()

    @Test
    fun `retiming a design that uses a protocol is refused`() {
        val error = assertFailsWith<InvalidCompilerOptionsException> { Compiler.compile(protocolDesign, options(unitDelay)) }
        assertContains(error.message!!, "test")
    }

    @Test
    fun `the same design compiles unretimed`() {
        assertTrue(Compiler.compile(protocolDesign, options(retime = null)).contains("module test"))
    }

    @Test
    fun `a design without protocols still retimes`() {
        val design = """
            function test() i: wire[8] => o: wire[8] {
                i => register(wire[8]) => declare r: wire[8];
                r, literal(8, 1) => add(8) => o;
            }
        """.trimIndent()
        assertTrue(Compiler.compile(design, options(unitDelay)).contains("module test"))
    }
}
