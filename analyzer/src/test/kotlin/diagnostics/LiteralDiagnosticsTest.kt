package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Integer literals: decimal, or hexadecimal after `0x`, with `_` between digits. A vector's width is a static
 * expression, so a width written in hex must equal the decimal it means - and a wrong one must still be caught.
 */
class LiteralDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private fun compiles(gapl: String) {
        val result = Analyzer.analyzeFull(gapl, defaultOptions)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertNotNull(result.modules)
    }

    @Test
    fun `hex and underscores mean the decimal value`() {
        compiles("""
            function f() i: wire[0x10] => o: wire[16] { i => o; }
            function g() i: wire[0X1_0] => o: wire[1_6] { i => o; }
            function h() null => o: wire[32] { literal(32, 0x9E37_79B9) => o; }
        """.trimIndent())
    }

    @Test
    fun `a hex width that does not match is still a mismatch`() {
        val diagnostics = compileFullExpectingDiagnostics("""
            function f() i: wire[0x11] => o: wire[16] { i => o; }
        """.trimIndent())
        assertIs<BuilderDiagnosticKind.WireCountMismatch>(diagnostics.single().kind)
    }
}
