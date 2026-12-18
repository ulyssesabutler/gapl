import com.uabutler.Compiler
import com.uabutler.util.Logger
import com.uabutler.verilogir.module.statement.expression.IntLiteral
import org.junit.jupiter.api.BeforeEach
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * Verilog reads a bare decimal as a signed 32-bit integer, so a constant of 2^31 or more going into a wider wire was
 * cut to 32 bits (Vivado, silently) or refused (Verilator). netfpga's direct/aes-ctr found it: its 128-bit key reached
 * the board as its low 32 bits.
 */
class VerilogLiteralTest {

    @BeforeEach
    fun `quiet logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    @Test
    fun `a wide constant is written with its width`() {
        val key = BigInteger("2b7e151628aed2a6abf7158809cf4f3c", 16)
        assertEquals("128'h2b7e151628aed2a6abf7158809cf4f3c", IntLiteral(key, 128).verilogSerialize())
        assertEquals("33'h80000000", IntLiteral(BigInteger.ONE.shiftLeft(31), 33).verilogSerialize())
    }

    @Test
    fun `every other constant stays a bare decimal, as before`() {
        // Small enough to be read right at any width, or in 32 bits or fewer, where the bit pattern is right as it is.
        assertEquals("2147483647", IntLiteral(BigInteger.ONE.shiftLeft(31) - BigInteger.ONE, 128).verilogSerialize())
        assertEquals("4294967295", IntLiteral(BigInteger.ONE.shiftLeft(32) - BigInteger.ONE, 32).verilogSerialize())
        assertEquals("0", IntLiteral(BigInteger.ZERO).verilogSerialize())
    }

    @Test
    fun `a wide literal and a wide register reset reach the Verilog sized`() {
        val design = """
            function top() i: wire[64] => o: wire[64], r: wire[64] {
                literal(64, 18446744073709551615) => o;
                i => declare state: integer_register(64, 9223372036854775808) => r;
            }
        """.trimIndent()
        val verilog = Compiler.compile(design, PassEquivalence.options { it })
        assertContains(verilog, "64'hffffffffffffffff")
        assertContains(verilog, "64'h8000000000000000")
    }
}
