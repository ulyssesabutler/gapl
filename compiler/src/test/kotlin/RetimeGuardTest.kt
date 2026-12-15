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
 * Retiming a protocol'd function would break its handshake (it adds latency at the module boundary), so a
 * design using a protocol is retimed island by island (stage 2d of type-system.md; see IslandRetimingTest),
 * which needs a monolithic solver.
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

    private val inc = """
        function inc() i: wire[8] => o: wire[8] {
            i, literal(8, 1) => add(8) => o;
        }
    """.trimIndent()

    private val readyValidDesign = inc + """

        @ready_valid function test() i: wire[8] => o: wire[8] {
            i => inc()@ready_valid => o;
        }
    """.trimIndent()

    private val validDesign = inc + """

        @valid function test() i: wire[8] => o: wire[8] {
            i => inc()@valid => o;
        }
    """.trimIndent()

    @Test
    fun `a @ready_valid design retimes island by island, keeping the island's module`() {
        val verilog = Compiler.compile(readyValidDesign, options(unitDelay))
        assertTrue("module test" in verilog && "module inc" in verilog, verilog)
    }

    @Test
    fun `a protocol'd design is refused a hierarchical solver`() {
        val error = assertFailsWith<InvalidCompilerOptionsException> {
            Compiler.compile(readyValidDesign, options(unitDelay).copy(flattenMode = com.uabutler.netlistir.transformer.Flattener.Mode.NONE))
        }
        assertContains(error.message!!, "monolithic")
    }

    @Test
    fun `a @valid design retimes island by island, keeping the island's module`() {
        val verilog = Compiler.compile(validDesign, options(unitDelay))
        assertTrue("module test" in verilog && "module inc" in verilog, verilog)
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
