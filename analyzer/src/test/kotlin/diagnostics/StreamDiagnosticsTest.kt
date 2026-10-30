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
            if (node !is PassThroughNode) return node.name()
            current = node.inputWires()[node.outputWires().indexOf(source)]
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
        singleBuilderError<BuilderDiagnosticKind.InvalidMapCall>("""
            $types
            @valid function f() i: stream(word) => o: stream(word) {
                i => map(stream(word), word, narrow()) => o;
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidMapCall>("""
            $types
            @valid function f() i: stream(beat) => o: stream(beat) {
                i => map(stream(beat), beat, narrow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map cannot cover a seq - that is map_stages`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidMapCall>("""
            $types
            datatype packet of beat seq { h: beat; body: stream(beat); }
            @valid function f() i: packet => o: packet {
                i => map(packet, word, narrow()) => o;
            }
        """.trimIndent())
    }

    @Test
    fun `map needs a protocol'd caller and takes no coercion mark`() {
        singleBuilderError<BuilderDiagnosticKind.InvalidMapCall>("""
            $types
            function f() i: beat => o: word {
                i => map(beat, word, narrow()) => o;
            }
        """.trimIndent())
        singleBuilderError<BuilderDiagnosticKind.InvalidMapCall>("""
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
    fun `a second stream level is not compiled yet`() {
        singleBuilderError<BuilderDiagnosticKind.DatatypeNotYetCompiled>("""
            $types
            @valid function f() i: stream(stream(beat)) => o: stream(stream(beat)) {
                i => o;
            }
        """.trimIndent())
    }
}
