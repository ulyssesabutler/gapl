package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.ModuleInvocationNode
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
 * Stage 3b (type-system.md, "3b design"): a stream channel's `last` port, wired along `valid`'s path, and
 * `map`. Behaviour under real traffic is covered by the `streams` fixture in sim-test and verilator-test;
 * these tests cover the ports, where each `last` comes from, and what is rejected.
 */
class StreamDiagnosticsTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val types = """
        interface beat { data: wire[16]; keep: wire[2]; }
        interface word wire[8]

        function narrow() i: beat => o: word {
            i.data[0:7] => o;
        }
    """.trimIndent()

    private fun build(gapl: String, function: String): MutableModule {
        val result = Analyzer.analyzeFull(gapl, defaultOptions)
        assertEquals(emptyList(), result.diagnostics.map { it.message })
        return result.modules!!.single { it.invocation.gaplFunctionName == function }
    }

    private inline fun <reified T> singleBuilderError(gapl: String): T {
        val diagnostics = compileFullExpectingDiagnostics(gapl)
        assertEquals(1, diagnostics.size, diagnostics.joinToString { it.message })
        return assertIs<T>(diagnostics.single().kind)
    }

    // The node driving this one-bit input wire, looking back through pass-throughs (declared nodes, relays).
    private fun driverOf(module: MutableModule, wire: InputWire): String {
        var current = wire
        while (true) {
            val source = module.getConnectionForInputWireOrNull(current)!!.source
            val node = source.parentWireVector.parentGroup.parentNode
            current = if (node is PassThroughNode) node.inputWires()[node.outputWires().indexOf(source)]
                else lastRelaySource(node, source) ?: return node.name()
        }
    }

    private fun driverOfOutput(module: MutableModule, port: String) =
        driverOf(module, module.getOutputNode(port).inputWires().single())

    // ---- ports and wiring ----

    @Test
    fun `a stream port gets a last beside its valid, and map carries it through`() {
        val valid = build("""
            $types
            @valid function f() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, narrow()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last"), valid.getInputNodes().map { it.name() })
        assertEquals(listOf("o", "o$\$valid", "o$\$last"), valid.getOutputNodes().map { it.name() })
        assertEquals("i$\$last", driverOfOutput(valid, "o$\$last"))

        val readyValid = build("""
            $types
            @ready_valid function f() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, narrow()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last", "o$\$ready"), readyValid.getInputNodes().map { it.name() })
        assertEquals(listOf("o", "o$\$valid", "o$\$last", "i$\$ready"), readyValid.getOutputNodes().map { it.name() })
        assertEquals("i$\$last", driverOfOutput(readyValid, "o$\$last"))
    }

    @Test
    fun `a channel with no stream level has no last`() {
        val module = build("""
            $types
            @valid function f() i: infinite(beat) => o: infinite(word) {
                i => map(infinite(beat), word, narrow()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid"), module.getInputNodes().map { it.name() })
    }

    @Test
    fun `map keeps an outer infinite and the one last inside it`() {
        val module = build("""
            $types
            @valid function f() i: infinite(stream(beat)) => o: infinite(stream(word)) {
                i => map(infinite(stream(beat)), word, narrow()) => o;
            }
        """.trimIndent(), "f")
        assertEquals("i$\$last", driverOfOutput(module, "o$\$last"))
    }

    @Test
    fun `map over a bare interface is an island under another name`() {
        build("""
            $types
            @valid function f() i: beat => o: word {
                i => map(beat, word, narrow()) => o;
            }
        """.trimIndent(), "f")
    }

    @Test
    fun `a call to a stream function wires its last port`() {
        val module = build("""
            $types
            @valid function g() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, narrow()) => o;
            }
            @valid function f() i: stream(beat) => o: stream(word) {
                i => g() => o;
            }
        """.trimIndent(), "f")
        val call = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().single()
        val calleeLast = call.inputWireVectorGroups.single { it.identifier == "i$\$last" }.wires().single()
        assertEquals("i$\$last", driverOf(module, calleeLast))
        assertEquals(call.name(), driverOfOutput(module, "o$\$last"))
    }

    @Test
    fun `a @valid stream function as a @ready_valid island takes and gives its last`() {
        val module = build("""
            $types
            @valid function g() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, narrow()) => o;
            }
            @ready_valid function f() i: stream(beat) => o: stream(word) {
                i => g()@ready_valid => o;
            }
        """.trimIndent(), "f")
        val call = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().single()
        val calleeLast = call.inputWireVectorGroups.single { it.identifier == "i$\$last" }.wires().single()
        assertEquals("i$\$last", driverOf(module, calleeLast))
        assertEquals(call.name(), driverOfOutput(module, "o$\$last"))
    }

    @Test
    fun `explicit forks of a stream copy its last to every branch`() {
        for (fork in listOf("fork_eager", "fork_lazy")) {
            val module = build("""
                $types
                @ready_valid function f() i: stream(beat) => a: stream(beat), b: stream(beat) {
                    i => $fork(stream(beat), 2) => a, b;
                }
            """.trimIndent(), "f")
            assertEquals("i$\$last", driverOfOutput(module, "a$\$last"), fork)
            assertEquals("i$\$last", driverOfOutput(module, "b$\$last"), fork)
        }
    }

    @Test
    fun `an implicit @valid fork of a stream copies its last too`() {
        val module = build("""
            $types
            @valid function f() i: stream(beat) => a: stream(beat), b: stream(word) {
                i => a;
                i => map(stream(beat), word, narrow()) => b;
            }
        """.trimIndent(), "f")
        assertEquals("i$\$last", driverOfOutput(module, "a$\$last"))
        assertEquals("i$\$last", driverOfOutput(module, "b$\$last"))
    }

    // ---- rejected ----

    @Test
    fun `map's output datatype replaces the beat`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => map(stream(beat), word, narrow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map's function must fit the beats on both sides`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => map(stream(word), word, narrow()) => o;
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => map(stream(beat), beat, narrow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map cannot cover a seq - that is map_stages`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            datatype packet of beat seq { h: beat; body: stream(beat); }
            @valid function f() i: packet => o: packet {
                i => map(packet, word, narrow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map needs a protocol'd caller and takes no coercion mark`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            function f() i: beat => o: word {
                i => map(beat, word, narrow()) => o;
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidCombinatorCall>("""
            $types
            @valid function f() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, narrow())@valid => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map's function must be combinational`() {
        singleBuilderError<BuilderDiagnosticKind.IslandContainsRegister>("""
            $types
            function slow() i: beat => o: word {
                i.data[0:7] => register(word) => o;
            }
            @valid function f() i: stream(beat) => o: stream(word) {
                i => map(stream(beat), word, slow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a stream cannot enter an island, which takes single beats`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: stream(beat) => o: word {
                i => narrow()@valid => o;
            }
        """.trimIndent())
    }

    @Test
    fun `a seq channel passes through, carrying its flags`() {
        val module = build("""
            $types
            datatype packet of beat seq { h: beat; body: stream(beat); }
            @valid function f() i: packet => o: packet {
                i => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last"), module.getInputNodes().map { it.name() })
    }

    // ---- nested streams (3c.1): one flag per stream level, numbered by depth from the top ----

    @Test
    fun `a nested stream gets one last per level, outermost first, and map carries each to its own depth`() {
        val module = build("""
            $types
            @valid function f() i: stream(stream(beat)) => o: stream(stream(word)) {
                i => map(stream(stream(beat)), word, narrow()) => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last", "i$\$last1"), module.getInputNodes().map { it.name() })
        assertEquals(listOf("o", "o$\$valid", "o$\$last", "o$\$last1"), module.getOutputNodes().map { it.name() })
        assertEquals("i$\$last", driverOfOutput(module, "o$\$last"))
        assertEquals("i$\$last1", driverOfOutput(module, "o$\$last1"))
    }

    @Test
    fun `an outer infinite adds no flag`() {
        val module = build("""
            $types
            @valid function f() i: infinite(stream(stream(beat))) => o: infinite(stream(stream(beat))) {
                i => o;
            }
        """.trimIndent(), "f")
        assertEquals(listOf("i", "i$\$valid", "i$\$last", "i$\$last1"), module.getInputNodes().map { it.name() })
        assertEquals("i$\$last1", driverOfOutput(module, "o$\$last1"))
    }

    @Test
    fun `calls, explicit forks and coercion C carry every level`() {
        val call = build("""
            $types
            @valid function g() i: stream(stream(beat)) => o: stream(stream(word)) {
                i => map(stream(stream(beat)), word, narrow()) => o;
            }
            @valid function f() i: stream(stream(beat)) => o: stream(stream(word)) {
                i => g() => o;
            }
        """.trimIndent(), "f")
        val node = call.getBodyNodes().filterIsInstance<ModuleInvocationNode>().single()
        for ((depth, name) in listOf("i$\$last", "i$\$last1").withIndex()) {
            val calleeLast = node.inputWireVectorGroups.single { it.identifier == name }.wires().single()
            assertEquals(name, driverOf(call, calleeLast), "depth $depth into the callee")
        }
        assertEquals(node.name(), driverOfOutput(call, "o$\$last1"))

        for (fork in listOf("fork_eager", "fork_lazy")) {
            val module = build("""
                $types
                @ready_valid function f() i: stream(stream(beat)) => a: stream(stream(beat)), b: stream(stream(beat)) {
                    i => $fork(stream(stream(beat)), 2) => a, b;
                }
            """.trimIndent(), "f")
            for (port in listOf("a", "b")) {
                assertEquals("i$\$last", driverOfOutput(module, "$port$\$last"), fork)
                assertEquals("i$\$last1", driverOfOutput(module, "$port$\$last1"), fork)
            }
        }

        val coerced = build("""
            $types
            @valid function g() i: stream(stream(beat)) => o: stream(stream(word)) {
                i => map(stream(stream(beat)), word, narrow()) => o;
            }
            @ready_valid function f() i: stream(stream(beat)) => o: stream(stream(word)) {
                i => g()@ready_valid => o;
            }
        """.trimIndent(), "f")
        val island = coerced.getBodyNodes().filterIsInstance<ModuleInvocationNode>().single()
        val calleeLast1 = island.inputWireVectorGroups.single { it.identifier == "i$\$last1" }.wires().single()
        assertEquals("i$\$last1", driverOf(coerced, calleeLast1))
        assertEquals(island.name(), driverOfOutput(coerced, "o$\$last1"))
    }

    @Test
    fun `nesting levels must match at a connection`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeMismatch>("""
            $types
            @valid function f() i: stream(stream(beat)) => o: stream(beat) { i => o; }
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
