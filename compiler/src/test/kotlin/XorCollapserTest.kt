import com.uabutler.Compiler
import com.uabutler.netlistir.analysis.TimingAnalysis
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.util.AdditionFunction
import com.uabutler.netlistir.util.BitwiseXorFunction
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Collapsing linear (XOR) logic (todo.md, "Collapse linear (XOR) logic before retiming"). */
class XorCollapserTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    /** add 5, xor and mux 2 at any width, everything else 1. */
    private val delay = object : PropagationDelay {
        override fun forNode(node: Node) = when ((node as? PredefinedFunctionNode)?.predefinedFunction) {
            is AdditionFunction -> 5
            is BitwiseXorFunction, is MuxFunction -> 2
            else -> 1
        }
    }

    private val options = PassEquivalence.options { it.copy(delayModel = delay, collapseXor = true) }
    private val without = PassEquivalence.options { it.copy(delayModel = delay) }

    private fun module(gapl: String, options: Compiler.Options) =
        PassEquivalence.transformed(gapl, options).single { it.invocation.gaplFunctionName == "test" }

    private fun functions(gapl: String, options: Compiler.Options) = module(gapl, options).getBodyNodes()
        .filterIsInstance<PredefinedFunctionNode>().map { it.predefinedFunction.toString() }.sorted()

    private fun arrival(gapl: String, options: Compiler.Options) =
        assertNotNull(TimingAnalysis(module(gapl, options), delay).criticalPath()).arrival

    /** A byte of CRC32, as netfpga's processor computes it: eight rounds of a shift and a conditional XOR. */
    private val crc = """
        function round() crc_in: wire[32] => crc_out: wire[32] {
            crc_in => single_shift_right(32) => declare shifted: wire[32];
            shifted, literal(32, 3988292384) => bitwise_xor(32) => declare xored: wire[32];
            crc_in[0], xored, shifted => if_else(wire[32]) => crc_out;
        }

        function test() i: wire[8], crc: wire[32] => o: wire[32] {
            i => left_pad(8, 24) => declare padded: wire[32];
            crc, padded => bitwise_xor(32) => iterate(wire[32], 8, round()) => register(wire[32]) => o;
        }
    """.trimIndent()

    @Test
    fun `a byte of CRC32 becomes a shallow tree of one-bit XORs per bit`() {
        val before = arrival(crc, without)
        val after = arrival(crc, options)
        // Nine XORs and eight muxes in a chain, 34; collapsed, each bit has at most 40 sources, 6 levels, 12.
        assertEquals(34, before)
        assertTrue(after <= 12, "arrival $after")
        val kinds = functions(crc, options).distinct()
        assertEquals(listOf("BitwiseXorFunction(size=1)"), kinds.filter { "Literal" !in it && "Register" !in it })
    }

    @Test
    fun `a collapsed CRC32 behaves as before`() {
        PassEquivalence.check(crc, options, without, cycles = 60)
    }

    @Test
    fun `a mux between x and x ^ K is x ^ s where K has a 1, and x elsewhere`() {
        val gapl = """
            function test() s: boolean, x: wire[4], y: wire[4] => o: wire[4] {
                x, y => bitwise_xor(4) => declare v: wire[4];
                v, literal(4, 5) => bitwise_xor(4) => declare k: wire[4];
                s, k, v => if_else(wire[4]) => register(wire[4]) => o;
            }
        """.trimIndent()
        // Bits 0 and 2 are x ^ y ^ s, two XORs each; bits 1 and 3 are x ^ y, one each: six in all.
        assertEquals(6, functions(gapl, options).count { it == "BitwiseXorFunction(size=1)" })
        assertEquals(4, arrival(gapl, options))
        PassEquivalence.check(gapl, options, without, cycles = 60)
    }

    @Test
    fun `logic that is not linear is a source and stays`() {
        val gapl = """
            function test() a: wire[8], b: wire[8], c: wire[8] => o: wire[8] {
                a, b => add(8) => declare s: wire[8];
                s, c => bitwise_and(8) => declare t: wire[8];
                t, a => bitwise_xor(8) => declare u: wire[8];
                u, b => bitwise_xor(8) => register(wire[8]) => o;
            }
        """.trimIndent()
        val kinds = functions(gapl, options)
        assertTrue("AdditionFunction(size=8)" in kinds && "BitwiseAndFunction(size=8)" in kinds, kinds.toString())
        PassEquivalence.check(gapl, options, without, cycles = 60)
    }

    @Test
    fun `a region is kept when collapsing would not finish earlier`() {
        val gapl = """
            function test() a: wire[8], b: wire[8] => o: wire[8] {
                a, b => bitwise_xor(8) => register(wire[8]) => o;
            }
        """.trimIndent()
        assertEquals(functions(gapl, without), functions(gapl, options))
    }

    @Test
    fun `a region is kept when collapsing would grow it`() {
        // t is shared by four roots: 3 + 4 XORs as written, 4 x 4 collapsed - earlier (6, not 8), but bigger.
        val gapl = """
            function test() a: wire, b: wire, c: wire, d: wire, e: wire[4] => o: wire[4] {
                a, b => bitwise_xor(1) => declare ab: wire;
                ab, c => bitwise_xor(1) => declare abc: wire;
                abc, d => bitwise_xor(1) => declare t: wire;
                t, e[0] => bitwise_xor(1) => o[0];
                t, e[1] => bitwise_xor(1) => o[1];
                t, e[2] => bitwise_xor(1) => o[2];
                t, e[3] => bitwise_xor(1) => o[3];
            }
        """.trimIndent()
        assertEquals(functions(gapl, without), functions(gapl, options))
    }

    @Test
    fun `a loop's own value enters its tree last`() {
        val gapl = """
            function test() a: wire[8], b: wire[8], c: wire[8] => o: wire[8] {
                declare state: wire[8];
                state, a => bitwise_xor(8) => declare x: wire[8];
                x, b => bitwise_xor(8) => declare y: wire[8];
                y, c => bitwise_xor(8) => register(wire[8]) => state;
                state => o;
            }
        """.trimIndent()
        fun bound(options: Compiler.Options) = TimingAnalysis(module(gapl, options), delay).loops().maxOf { it.bound }
        assertEquals(6.0, bound(without))
        assertEquals(2.0, bound(options))
        PassEquivalence.check(gapl, options, without, cycles = 60)
    }

    @Test
    fun `every sim-test design behaves as before, collapsed`() {
        PassEquivalence.corpus().filter { it.first != "aes" }.forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, options, without) }
                .onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
        val none = { o: Compiler.Options -> o.copy(flattenMode = Flattener.Mode.NONE) }
        PassEquivalence.corpus().forEach { (name, gapl) ->
            runCatching { PassEquivalence.check(gapl, none(options), none(without)) }
                .onFailure { throw AssertionError("$name: ${it.message}", it) }
        }
    }
}
