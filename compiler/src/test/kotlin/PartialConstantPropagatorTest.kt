import com.uabutler.Compiler
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Pass 2 of timing-optimizations.md. */
class PartialConstantPropagatorTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val on = PassEquivalence.options { it.copy(propagateConstants = true) }

    private fun operators(gapl: String) = PassEquivalence.transformed(gapl, on).single { it.invocation.gaplFunctionName == "test" }
        .getBodyNodes().filterIsInstance<PredefinedFunctionNode>().filter { it.predefinedFunction !is LiteralFunction }
        .map { it.predefinedFunction::class.simpleName!! }

    private val identities = """
        function test() x: wire[8], y: wire[8], s: wire[3] => a: wire[8], b: wire[8], c: wire[8], d: wire[8], e: wire[8], f: wire[8], g: wire[8] {
            x, literal(8, 0) => bitwise_and(8) => a;
            x, literal(8, 0) => bitwise_or(8) => declare x_or: wire[8];
            x_or, literal(8, 0) => add(8) => b;
            literal(8, 0), y => bitwise_xor(8) => c;
            x, literal(8, 3) => left_shift(8) => d;
            x, literal(8, 1) => multiply(8) => e;
            literal(8, 5), literal(8, 7) => add(8) => f;
            x, y => bitwise_xor(8) => g;
        }
    """.trimIndent()

    @Test
    fun `identities and constant operators disappear`() {
        // Only x ^ y is left.
        assertEquals(listOf("BitwiseXorFunction"), operators(identities))
    }

    private val selections = """
        function test() x: wire[8], y: wire[8], z: wire[8], c: boolean => a: wire[8], b: wire[8], d: wire[8], e: wire[8], f: wire[8] {
            literal(1, 1), x, y => if_else(wire[8]) => a;
            literal(1, 0), x, y => if_else(wire[8]) => b;

            declare options: wire[8][3];
            x => options[0];
            y => options[1];
            z => options[2];
            literal(2, 2), options => mux(wire[8], 3, 2) => d;

            x, literal(8, 2) => right_shift(8) => e;

            declare conditionals: conditional(wire[8])[2],
            declare default: wire[8]
                => priority(wire[8], 2)
                => f;
            literal(1, 0) => vector_to_wire() => conditionals[0].condition;
            x => conditionals[0].value;
            c => conditionals[1].condition;
            y => conditionals[1].value;
            z => default;
        }
    """.trimIndent()

    @Test
    fun `a mux with a constant selector becomes its input`() {
        val gapl = """
            function test() x: wire[8], y: wire[8] => o: wire[8] {
                literal(1, 1), x, y => if_else(wire[8]) => o;
            }
        """.trimIndent()
        assertTrue(operators(gapl).isEmpty(), operators(gapl).toString())
    }

    @Test
    fun `selections and shifts behave as before`() {
        // The priority's second condition is not constant, so it stays; everything else goes.
        assertEquals(listOf("PriorityFunction"), operators(selections))
        PassEquivalence.check(selections, on, cycles = 100)
    }

    @Test
    fun `identities behave as before`() {
        PassEquivalence.check(identities, on)
    }

    @Test
    fun `every sim-test design behaves as before, flattened`() {
        PassEquivalence.corpus().filter { it.first != "aes" }.forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, on) }.onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
    }

    @Test
    fun `every sim-test design behaves as before, module by module`() {
        val none = { o: Compiler.Options -> o.copy(flattenMode = Flattener.Mode.NONE) }
        PassEquivalence.corpus().forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, none(on), PassEquivalence.options(none)) }
                .onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
    }
}
