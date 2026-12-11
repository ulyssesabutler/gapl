import com.uabutler.Compiler
import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Pass 3 of timing-optimizations.md. */
class ReassociatorTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val on = PassEquivalence.options { it.copy(reassociate = true) }

    private fun module(gapl: String, options: Compiler.Options) =
        PassEquivalence.transformed(gapl, options).single { it.invocation.gaplFunctionName == "test" }

    // An MD5-shaped step: the state goes in first, so as written it crosses every add on the loop.
    private val loop = """
        function test() m: wire[8], k: wire[8], j: wire[8] => o: wire[8] {
            declare r: wire[8];
            r, m => add(8) => declare s1: wire[8];
            s1, k => add(8) => declare s2: wire[8];
            s2, j => add(8) => register(wire[8]) => r;
            r => o;
        }
    """.trimIndent()

    @Test
    fun `a loop's own operand is added last`() {
        val before = TimingAnalysis(module(loop, PassEquivalence.options()), TimingAnalysisTest.delay).loops().single()
        val after = TimingAnalysis(module(loop, on), TimingAnalysisTest.delay).loops().single()
        assertEquals(15.0, before.bound)
        assertEquals(5.0, after.bound)
    }

    // d arrives late (after two xors); a, b, c early: d should meet the tree only once, at the end.
    private val feedForward = """
        function test() a: wire[8], b: wire[8], c: wire[8], x: wire[8], y: wire[8] => o: wire[8] {
            x, y => bitwise_xor(8) => declare x1: wire[8];
            x1, y => bitwise_xor(8) => declare d: wire[8];
            d, a => add(8) => declare s1: wire[8];
            s1, b => add(8) => declare s2: wire[8];
            s2, c => add(8) => register(wire[8]) => o;
        }
    """.trimIndent()

    @Test
    fun `the latest operand is combined last`() {
        val before = assertNotNull(TimingAnalysis(module(feedForward, PassEquivalence.options()), TimingAnalysisTest.delay).criticalPath())
        val after = assertNotNull(TimingAnalysis(module(feedForward, on), TimingAnalysisTest.delay).criticalPath())
        assertEquals(4 + 15, before.arrival)
        // (a + b) + (c + d): c + d finishes at 9, a + b at 5, so 14 - better than adding d last, at 15.
        assertEquals(14, after.arrival)
    }

    @Test
    fun `a value used twice ends the tree`() {
        val gapl = """
            function test() a: wire[8], b: wire[8], c: wire[8] => o: wire[8], p: wire[8] {
                a, b => add(8) => declare s: wire[8];
                s, c => add(8) => o;
                s => p;
            }
        """.trimIndent()
        assertEquals(
            module(gapl, PassEquivalence.options()).getBodyNodes().size,
            module(gapl, on).getBodyNodes().size,
        )
        PassEquivalence.check(gapl, on)
    }

    @Test
    fun `rebuilt trees behave as before`() {
        PassEquivalence.check(loop, on, cycles = 60)
        PassEquivalence.check(feedForward, on, cycles = 60)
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
