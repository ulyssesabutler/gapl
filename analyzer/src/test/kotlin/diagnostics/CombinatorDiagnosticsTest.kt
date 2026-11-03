package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.AccumulatorFunction
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Stage 3c.2 (type-system.md §1, 3c design): `scan`, `fold` and `standing_scan` — islands over their step with
 * an accumulator attached. Behaviour under traffic is covered by the `accumulators` fixtures in sim-test and
 * verilator-test; these cover the ports, the structure, and what is rejected. A clean compile also shows the
 * accumulator's declared combinational paths keep the loop detector from seeing the state loop as combinational.
 */
class CombinatorDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val types = """
        interface word wire[16]

        // Running sum; the last beat's output is inverted, to show `last` reaching the step.
        function sum_step() b: last(word), s: word => o: word, next: word {
            b.value, s => add(16) => declare t: word;
            t => next;
            t => bitwise_not(16) => declare inverted: word;
            b.last, inverted, t => if_else(word) => o;
        }

        function plain_step() b: word, s: word => o: word, next: word {
            b, s => add(16) => declare t: word;
            t => next;
            t => o;
        }

        function fold_step() b: word, a: word => o: word {
            b, a => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }
    """.trimIndent()

    // last(T) and if_else are stdlib definitions.
    private val withStdLib = defaultOptions.copy(includeStdLib = true)

    private fun build(gapl: String, function: String): MutableModule {
        val result = Analyzer.analyzeFull(gapl, withStdLib)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!.single { it.invocation.gaplFunctionName == function }
    }

    private inline fun <reified T> singleBuilderError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl, withStdLib)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    private fun driverOfOutput(module: MutableModule, port: String): String {
        var current = module.getOutputNode(port).inputWires().single() as InputWire
        while (true) {
            val source = module.getConnectionForInputWireOrNull(current)!!.source
            val node = source.parentWireVector.parentGroup.parentNode
            if (node !is PassThroughNode) return node.name()
            current = node.inputWires()[node.outputWires().indexOf(source)]
        }
    }

    private fun accumulators(module: MutableModule) =
        module.getBodyNodes().filterIsInstance<PredefinedFunctionNode>().filter { it.predefinedFunction is AccumulatorFunction }

    // ---- accepted ----

    @Test
    fun `scan keeps the stream, carries last, and holds one accumulator, under both protocols`() {
        for (protocol in listOf("@valid", "@ready_valid")) {
            val module = build("""
                $types
                $protocol function f() i: stream(word) => o: stream(word) {
                    i => scan(word, word, word, sum_step(), zero()) => o;
                }
            """.trimIndent(), "f")
            assertEquals(1, accumulators(module).size, protocol)
            assertEquals(16, (accumulators(module).single().predefinedFunction as AccumulatorFunction).width, protocol)
            assertEquals("i$\$last", driverOfOutput(module, "o$\$last"), protocol)
        }
    }

    @Test
    fun `fold reduces a stream to one value per lifecycle, under both protocols`() {
        for (protocol in listOf("@valid", "@ready_valid")) {
            val module = build("""
                $types
                $protocol function f() i: stream(word) => o: word {
                    i => fold(word, word, fold_step(), zero()) => o;
                }
            """.trimIndent(), "f")
            assertEquals(1, accumulators(module).size, protocol)
            // A single output: no last port.
            assertEquals(listOf("o", "o$\$valid"), module.getOutputNodes().map { it.name() }.filterNot { it.endsWith("ready") }, protocol)
        }
    }

    @Test
    fun `standing_scan runs over an infinite channel with no last`() {
        val module = build("""
            $types
            @valid function f() i: infinite(word) => o: infinite(word) {
                i => standing_scan(word, word, word, plain_step(), zero()) => o;
            }
        """.trimIndent(), "f")
        // No last; and, holding state under @valid, the freeze input (3c.3).
        assertEquals(listOf("i", "i$\$valid", "island$\$enable"), module.getInputNodes().map { it.name() })
        assertEquals(1, accumulators(module).size)
    }

    @Test
    fun `combinators compose - a fold over the output of a scan`() {
        build("""
            $types
            @ready_valid function f() i: stream(word) => o: word {
                i => scan(word, word, word, sum_step(), zero()) => fold(word, word, fold_step(), zero()) => o;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `zeros works as an init`() {
        build("""
            $types
            @valid function f() i: stream(word) => o: word {
                i => fold(word, word, fold_step(), zeros(word)) => o;
            }
        """.trimIndent(), "f")
    }

    // ---- rejected ----

    @Test
    fun `a @pure caller cannot use them, and they take no coercion mark`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            function f() i: word => o: word { i => o; }
            function g() i: word => o: word { i => standing_scan(word, word, word, plain_step(), zero()) => o; }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => scan(word, word, word, sum_step(), zero())@valid => o;
            }
        """.trimIndent())
    }

    @Test
    fun `the step and init must have the right shapes`() {
        // scan's step must take last(T): plain_step takes a bare word.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => scan(word, word, word, plain_step(), zero()) => o;
            }
        """.trimIndent())
        // init must take no inputs.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            function not_constant() i: word => o: word { i => o; }
            @valid function f() i: stream(word) => o: word {
                i => fold(word, word, fold_step(), not_constant()) => o;
            }
        """.trimIndent())
        // Wrong arity: fold takes two interfaces.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i => fold(word, word, word, fold_step(), zero()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `the step must be combinational`() {
        singleBuilderError<BuilderDiagnosticKind.IslandContainsRegister>("""
            $types
            function slow_step() b: word, a: word => o: word {
                b, a => bitwise_xor(16) => register(word) => o;
            }
            @valid function f() i: stream(word) => o: word {
                i => fold(word, word, slow_step(), zero()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `lifecycles must match at the connections`() {
        // fold's output is single, not a stream.
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => fold(word, word, fold_step(), zero()) => o;
            }
        """.trimIndent())
        // scan takes a stream, not an infinite channel: that is standing_scan.
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: infinite(word) => o: stream(word) {
                i => scan(word, word, word, sum_step(), zero()) => o;
            }
        """.trimIndent())
    }
}
