import com.uabutler.Compiler
import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.netlistir.util.MultiAdditionFunction
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import com.uabutler.util.YamlDelayModel
import org.junit.jupiter.api.BeforeEach
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Pass 4 of timing-optimizations.md. */
class MultiOperandAdderTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    /** add 5, a three-operand add 6, xor 2. */
    private fun delay(multiAddition: Int) = object : PropagationDelay {
        override fun forNode(node: Node) = when ((node as? PredefinedFunctionNode)?.predefinedFunction) {
            is AdditionFunction -> 5
            is MultiAdditionFunction -> multiAddition
            is BitwiseXorFunction -> 2
            else -> 1
        }
    }

    private fun options(multiAddition: Int = 6) = PassEquivalence.options { it.copy(delayModel = delay(multiAddition), multiOperandAdd = true) }

    private fun module(gapl: String, options: Compiler.Options) =
        PassEquivalence.transformed(gapl, options).single { it.invocation.gaplFunctionName == "test" }

    private fun functions(gapl: String, options: Compiler.Options) = module(gapl, options).getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction::class.simpleName!! }.sorted()

    private val together = """
        function test() a: wire[8], b: wire[8], c: wire[8] => o: wire[8] {
            a, b => add(8) => declare s: wire[8];
            s, c => add(8) => register(wire[8]) => o;
        }
    """.trimIndent()

    @Test
    fun `operands arriving together share one adder`() {
        val fused = module(together, options())
        assertEquals(listOf("MultiAdditionFunction", "RegisterFunction"), functions(together, options()))
        assertEquals(6, assertNotNull(TimingAnalysis(fused, delay(6)).criticalPath()).arrival)
        assertContains(Compiler.compile(together, options()), " + ")
    }

    @Test
    fun `a late operand keeps its own two-input add`() {
        // c arrives at 4, a + b at 5: fused, everything would wait for c and take 6 more (10); as it is, 10 too.
        val gapl = """
            function test() a: wire[8], b: wire[8], x: wire[8], y: wire[8] => o: wire[8] {
                x, y => bitwise_xor(8) => declare x1: wire[8];
                x1, y => bitwise_xor(8) => declare c: wire[8];
                a, b => add(8) => declare s: wire[8];
                s, c => add(8) => register(wire[8]) => o;
            }
        """.trimIndent()
        assertEquals(2, functions(gapl, options()).count { it == "AdditionFunction" })
    }

    @Test
    fun `without a measured multi-operand add the model never fuses`() {
        val yaml = File.createTempFile("delay", ".yaml").apply {
            writeText("addition:\n  default: 5\ndefault: 1\n")
            deleteOnExit()
        }
        val model = YamlDelayModel(yaml)
        val opts = PassEquivalence.options { it.copy(delayModel = model, multiOperandAdd = true) }
        assertEquals(listOf("AdditionFunction", "AdditionFunction", "RegisterFunction"), functions(together, opts))
    }

    @Test
    fun `fused adds behave as before`() {
        PassEquivalence.check(together, options(), cycles = 60)
    }

    @Test
    fun `every sim-test design behaves as before, fusing everywhere it can`() {
        // A three-operand add as cheap as anything: fuse wherever the shape allows.
        PassEquivalence.corpus().filter { it.first != "aes" }.forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, options(multiAddition = 1)) }
                .onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
        val none = { o: Compiler.Options -> o.copy(flattenMode = Flattener.Mode.NONE) }
        PassEquivalence.corpus().forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, none(options(multiAddition = 1)), PassEquivalence.options(none)) }
                .onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
    }
}
