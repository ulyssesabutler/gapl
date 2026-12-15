package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.util.Logger
import diagnostics.AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics
import diagnostics.AnalyzerDiagnosticsTestUtil.defaultOptions
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Stage 3c.3 (type-system.md §1, 3c design): map_lifecycles(D, F) lifts F over D's inner lifecycles. These cover
 * where each `last` flag comes from (the outer one routed around F, F's own shifted down a depth), the coercion
 * mark on the argument, and what is rejected. Behaviour is covered by the `nested-streams` fixtures.
 */
class MapLifecyclesDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val withStdLib = defaultOptions.copy(includeStdLib = true)

    private val types = """
        interface word wire[16]

        function sum_step() b: last(word), s: word => o: word, next: word {
            b.value, s => add(16) => declare t: word;
            t => next;
            t => o;
        }

        function fold_step() b: word, a: word => o: word {
            b, a => bitwise_xor(16) => o;
        }

        function inc() i: word => o: word {
            i, literal(16, 1) => add(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        @valid function per_packet() i: stream(word) => o: word {
            i, zero()@valid => fold(word, word, fold_step()) => o;
        }

        // A scan has a seed port since 3d.1, so lifting one means wrapping it: F takes one channel.
        @valid function sums() i: stream(word) => o: stream(word) {
            i, zero()@valid => scan(word, word, word, sum_step()) => o, discard(word);
        }
    """.trimIndent()

    private fun build(gapl: String, function: String): MutableModule {
        val result = Analyzer.analyzeFull(gapl, withStdLib)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!.single { it.invocation.gaplFunctionName == function }
    }

    private inline fun <reified T> singleError(gapl: String): T {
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

    // ---- flags ----

    @Test
    fun `a stream function lifted over a bounded outer stream keeps both flags at their depths`() {
        // An inline combinator, so the flags can be traced to the input; a lifted call (sums) is wired the same
        // way, through the callee's ports, and the nested-streams fixtures check it end to end.
        val module = build("""
            $types
            @valid function f() i: stream(stream(word)) => o: stream(stream(word)) {
                i => map_lifecycles(stream(stream(word)), map(stream(word), word, inc())) => o;
            }
        """.trimIndent(), "f")
        assertEquals("i$\$last", driverOfOutput(module, "o$\$last"))       // routed around the map
        assertEquals("i$\$last1", driverOfOutput(module, "o$\$last1"))     // the map's own, one depth down
        build("""
            $types
            @valid function f() i: stream(stream(word)) => o: stream(stream(word)) {
                i => map_lifecycles(stream(stream(word)), sums()) => o;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `a fold lifted over a stream emits one value per inner lifecycle, carrying the outer flag`() {
        val module = build("""
            $types
            @valid function f() i: stream(stream(word)) => o: stream(word) {
                i => map_lifecycles(stream(stream(word)), per_packet()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("o", "o$\$valid", "o$\$last"), module.getOutputNodes().map { it.name() })
        assertEquals("i$\$last", driverOfOutput(module, "o$\$last"))
    }

    @Test
    fun `over an infinite outer there is no outer flag`() {
        val module = build("""
            $types
            @valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("o", "o$\$valid"), module.getOutputNodes().map { it.name() })
    }

    @Test
    fun `lifts nest, each adding one depth`() {
        val module = build("""
            $types
            @valid function f() i: stream(stream(stream(word))) => o: stream(stream(stream(word))) {
                i => map_lifecycles(stream(stream(stream(word))),
                        map_lifecycles(stream(stream(word)), map(stream(word), word, inc()))) => o;
            }
        """.trimIndent(), "f")
        assertEquals("i$\$last", driverOfOutput(module, "o$\$last"))
        assertEquals("i$\$last1", driverOfOutput(module, "o$\$last1"))
        assertEquals("i$\$last2", driverOfOutput(module, "o$\$last2"))
    }

    // ---- coercion marks ----

    @Test
    fun `lifting a function of a lower protocol needs the mark on the argument, and only then`() {
        build("""
            $types
            @ready_valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet()@ready_valid) => o;
            }
        """.trimIndent(), "f")
        singleError<BuilderDiagnosticKind.MissingCoercion>("""
            $types
            @ready_valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet()) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.UnnecessaryCoercion>("""
            $types
            @valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet()@valid) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a mark belongs on the argument, and only map_lifecycles' argument`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet())@valid => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.MisplacedCoercion>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => map(stream(word), word, inc()@valid) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a higher protocol cannot be lifted into a lower one`() {
        singleError<BuilderDiagnosticKind.IllegalProtocolCall>("""
            $types
            @ready_valid function rv() i: stream(word) => o: word {
                i, zero()@ready_valid => fold(word, word, fold_step()) => o;
            }
            @valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), rv()) => o;
            }
        """.trimIndent())
    }

    // ---- the freeze input (3c.3): stateful @valid functions get `island$$enable` ----

    private fun driverNodeOf(module: MutableModule, wire: InputWire): com.uabutler.netlistir.netlist.Node {
        var current = wire
        while (true) {
            val source = module.getConnectionForInputWireOrNull(current)!!.source
            val node = source.parentWireVector.parentGroup.parentNode
            current = if (node is PassThroughNode) node.inputWires()[node.outputWires().indexOf(source)]
                else lastRelaySource(node, source) ?: return node
        }
    }

    private fun calleeEnable(module: MutableModule): InputWire = module.getBodyNodes()
        .filterIsInstance<com.uabutler.netlistir.netlist.ModuleInvocationNode>().single()
        .inputWireVectorGroups.single { it.identifier == "island$\$enable" }.wires().single() as InputWire

    @Test
    fun `only a @valid function that holds state gets the freeze input`() {
        val stateless = build("""
            $types
            @valid function f() i: stream(word) => o: stream(word) { i => map(stream(word), word, inc()) => o; }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last"), stateless.getInputNodes().map { it.name() })

        // Holding state through a callee counts: per_packet folds.
        val transitive = build("""
            $types
            @valid function f() i: stream(word) => o: word { i => per_packet() => o; }
        """.trimIndent(), "f")
        assertEquals("island$\$enable", transitive.getInputNodes().last().name())
        assertEquals("island$\$enable", driverNodeOf(transitive, calleeEnable(transitive)).name())
    }

    @Test
    fun `under coercion C the callee's freeze input is the island's fire`() {
        val module = build("""
            $types
            @ready_valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), per_packet()@ready_valid) => o;
            }
        """.trimIndent(), "f")
        val driver = driverNodeOf(module, calleeEnable(module))
        assertIs<com.uabutler.netlistir.util.IslandControlFunction>((driver as com.uabutler.netlistir.netlist.PredefinedFunctionNode).predefinedFunction)
        // A @ready_valid function never has the input: its accumulators take fire from their own control.
        assertEquals(false, module.getInputNodes().any { it.name() == "island$\$enable" })
    }

    // ---- shapes ----

    @Test
    fun `D must be stream or infinite, and F must take exactly D's inner lifecycle on one channel`() {
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: repeat(word, 2) => o: repeat(word, 2) {
                i => map_lifecycles(repeat(word, 2), per_packet()) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(stream(stream(word))) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(stream(word))), per_packet()) => o;
            }
        """.trimIndent())
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @ready_valid function two() a: stream(word), b: word => o: word, p: word {
                a, zero()@ready_valid => fold(word, word, fold_step()) => o;
                b => p;
            }
            @ready_valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), two()) => o;
            }
        """.trimIndent())
        // A combinator with a seed port is such an F too.
        singleError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: infinite(stream(word)) => o: infinite(word) {
                i => map_lifecycles(infinite(stream(word)), fold(word, word, fold_step())) => o;
            }
        """.trimIndent())
    }
}


// Island control carries `last` flags beside `valid`: a `@valid` island's delay (output i > 0 from input i) and a
// `@ready_valid` island's control (its last_out_k from last_in_k). Unretimed they are relays for them. Returns the
// input a relayed output comes from, or null.
private fun lastRelaySource(node: com.uabutler.netlistir.netlist.Node, source: com.uabutler.netlistir.netlist.OutputWire): com.uabutler.netlistir.netlist.InputWire? {
    if (node !is com.uabutler.netlistir.netlist.PredefinedFunctionNode) return null
    val index = node.outputWires().indexOf(source)
    return when (val function = node.predefinedFunction) {
        is com.uabutler.netlistir.util.ValidDelayFunction -> if (index > 0) node.inputWires()[index] else null
        is com.uabutler.netlistir.util.IslandControlFunction ->
            (0 until function.lastCount).firstOrNull { function.lastOut(it) == index }?.let { node.inputWires()[function.lastIn(it)] }
        else -> null
    }
}
