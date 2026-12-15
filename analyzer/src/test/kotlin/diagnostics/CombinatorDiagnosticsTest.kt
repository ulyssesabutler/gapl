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
 * an accumulator attached — and, since 3d.1 (3d design), their seed as a second input port, scan's `final` output
 * and `discard`. Behaviour under traffic is covered by the `accumulators` and `seeded` fixtures in sim-test and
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
            current = if (node is PassThroughNode) node.inputWires()[node.outputWires().indexOf(source)]
                else lastRelaySource(node, source) ?: return node.name()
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
                    i, zero()$protocol => scan(word, word, word, sum_step()) => o, discard(word);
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
                    i, zero()$protocol => fold(word, word, fold_step()) => o;
                }
            """.trimIndent(), "f")
            assertEquals(1, accumulators(module).size, protocol)
            // A single output: no last port.
            assertEquals(listOf("o", "o$\$valid"), module.getOutputNodes().map { it.name() }.filterNot { it.endsWith("ready") }, protocol)
        }
    }

    @Test
    fun `fold_with_last is fold whose step also takes the beat's last`() {
        val lastStep = """
            function last_fold_step() b: last(word), a: word => o: word {
                b.value, a => bitwise_xor(16) => declare t: word;
                b.last, a, t => if_else(word) => o;
            }
        """.trimIndent()
        for (protocol in listOf("@valid", "@ready_valid")) {
            val module = build("""
                $types
                $lastStep
                $protocol function f() i: stream(word) => o: word {
                    i, zero()$protocol => fold_with_last(word, word, last_fold_step()) => o;
                }
            """.trimIndent(), "f")
            assertEquals(1, accumulators(module).size, protocol)
            assertEquals(listOf("o", "o$\$valid"), module.getOutputNodes().map { it.name() }.filterNot { it.endsWith("ready") }, protocol)
        }

        // Each rejects the other's step.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, zero()@valid => fold_with_last(word, word, fold_step()) => o;
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            $lastStep
            @valid function f() i: stream(word) => o: word {
                i, zero()@valid => fold(word, word, last_fold_step()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `standing_scan runs over an infinite channel with no last`() {
        val module = build("""
            $types
            @valid function f() i: infinite(word) => o: infinite(word) {
                i, zero()@valid => standing_scan(word, word, word, plain_step()) => o;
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
                i, zero()@ready_valid => scan(word, word, word, sum_step()) => declare sums: stream(word), discard(word);
                sums, zero()@ready_valid => fold(word, word, fold_step()) => o;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `zeros works as a seed`() {
        build("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, zeros(word)@valid => fold(word, word, fold_step()) => o;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `scan's final state is an output, taken or discarded`() {
        val module = build("""
            $types
            @ready_valid function f() i: stream(word), s: word => o: stream(word), final: word {
                i, s => scan(word, word, word, sum_step()) => o, final;
            }
        """.trimIndent(), "f")
        // `final` is a single: no last port.
        assertEquals(
            listOf("o", "final", "o$\$valid", "final$\$valid", "o$\$last"),
            module.getOutputNodes().map { it.name() }.filterNot { it.endsWith("ready") },
        )
        // Leaving it unconnected is not an option: every output is connected.
        singleBuilderError<BuilderDiagnosticKind.WireCountMismatch>("""
            $types
            @ready_valid function f() i: stream(word) => o: stream(word) {
                i, zero()@ready_valid => scan(word, word, word, sum_step()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a seed may be any channel under @ready_valid`() {
        build("""
            $types
            @ready_valid function f() i: stream(word), s: word, t: word => o: stream(word), c: word {
                i => fork_eager(stream(word), 2) => declare a: stream(word), declare b: stream(word);
                a, s => scan(word, word, word, sum_step()) => o, discard(word);
                b, t => fold(word, word, fold_step()) => c;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `discard drops a channel of any datatype, under its caller's protocol`() {
        build("""
            $types
            @ready_valid function f() i: stream(word), j: word => o: word {
                i => discard(stream(word));
                j => o;
            }
        """.trimIndent(), "f")
        build("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, zero()@valid => fold(word, word, fold_step()) => o;
                i => discard(stream(word));
            }
        """.trimIndent(), "f")
    }

    // ---- rejected ----

    @Test
    fun `a @pure caller cannot use them, and they take no coercion mark`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            function f() i: word => o: word { i => o; }
            function g() i: word => o: word { i, zero() => standing_scan(word, word, word, plain_step()) => o; }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i, zero()@valid => scan(word, word, word, sum_step())@valid => o, discard(word);
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function f() i: stream(word) => o: word {
                i => fork_eager(stream(word), 2) => declare a: stream(word), declare b: stream(word);
                a, zero()@ready_valid => fold(word, word, fold_step()) => o;
                b => discard(stream(word))@ready_valid;
            }
        """.trimIndent())
    }

    @Test
    fun `under @valid a seed must be a constant - anything else is a join`() {
        singleBuilderError<BuilderDiagnosticKind.JoinInValidFunction>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, zero()@valid => fold(word, word, fold_step()) => declare seed: word;
                i, seed => fold(word, word, fold_step()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `the step and seed must have the right shapes`() {
        // scan's step must take last(T): plain_step takes a bare word.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i, zero()@valid => scan(word, word, word, plain_step()) => o, discard(word);
            }
        """.trimIndent())
        // The seed must be the state.
        singleBuilderError<BuilderDiagnosticKind.WireCountMismatch>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, literal(8, 0)@valid => fold(word, word, fold_step()) => o;
            }
        """.trimIndent())
        // Wrong arity: fold takes two interfaces.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i, zero()@valid => fold(word, word, word, fold_step()) => o;
            }
        """.trimIndent())
        // The 3c form, with the initial state as a function argument, is gone.
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: word {
                i => fold(word, word, fold_step(), zero()) => o;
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
                i, zero()@valid => fold(word, word, slow_step()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `lifecycles must match at the connections`() {
        // fold's output is single, not a stream.
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i, zero()@valid => fold(word, word, fold_step()) => o;
            }
        """.trimIndent())
        // scan takes a stream, not an infinite channel: that is standing_scan.
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: infinite(word) => o: stream(word) {
                i, zero()@valid => scan(word, word, word, sum_step()) => o, discard(word);
            }
        """.trimIndent())
    }
}
