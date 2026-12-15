import com.uabutler.Compiler
import com.uabutler.InvalidCompilerOptionsException
import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.simengine.Engine
import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Stage 2d, steps 1 and 2: `--retime` on a design using a protocol retimes each island over a call alone and
 * pipelines its control to the latency it gained - a `@valid` island's `valid` and `last` delayed, a `@ready_valid`
 * island stalling as a whole, a `@ready_valid` loop taking one item per latency + 1 cycles, a coercion-C callee held. Behaviour is checked latency-insensitively: a design's meaning is the sequence of items on
 * each channel, not the cycle each arrives in, so each design runs on its own (under `@ready_valid` they accept
 * inputs on different cycles) and only what crossed each output is compared.
 */
class IslandRetimingTest {

    @BeforeEach
    fun quiet() = Logger.setLevel(Logger.Level.WARN)

    private fun retimed(period: Int) = PassEquivalence.options {
        it.copy(retime = TimingAnalysisTest.delay, retimingClockPeriod = period)
    }

    private val functions = """
        interface word wire[16]

        function chain() i: word => o: word {
            i, i => add(16) => declare a: word;
            a, i => add(16) => declare b: word;
            b, a => add(16) => declare c: word;
            c, b => bitwise_xor(16) => o;
        }

        function twice() i: word => o: word {
            i, i => add(16) => o;
        }

        function both() x: word, y: word => s: word, d: word {
            x, y => add(16) => declare t: word;
            t, x => add(16) => declare u: word;
            u, y => add(16) => s;
            x, y => bitwise_xor(16) => d;
        }
    """.trimIndent()

    private val validDesign = functions + """

        @valid function test() i: stream(word) => o: stream(word), p: word {
            i => map(stream(word), word, chain()) => o;
            literal(16, 7)@valid => declare k: word;
            k => twice()@valid => p;
        }
    """.trimIndent()

    private val readyValidDesign = functions + """

        @ready_valid function test() i: stream(word), x: word, y: word => o: stream(word), s: word, d: word {
            i => map(stream(word), word, chain()) => o;
            x, y => both()@ready_valid => s, d;
        }
    """.trimIndent()

    private fun controls(modules: List<Module>) = modules.flatMap { it.getBodyNodes() }
        .filterIsInstance<PredefinedFunctionNode>()
        .map { it.predefinedFunction }

    private fun module(modules: List<Module>, name: String) = modules.single { it.invocation.gaplFunctionName == name }

    private fun pipelined(module: Module) = module.getBodyNodes().any { it is PredefinedFunctionNode && it.predefinedFunction.isRegister }

    @Test
    fun `a deep @valid island gains latency and its valid and last are delayed to match`() {
        val modules = PassEquivalence.transformed(validDesign, retimed(5))
        assertTrue(pipelined(module(modules, "chain")), "chain was not pipelined")
        val delays = controls(listOf(module(modules, "test"))).filterIsInstance<ValidDelayFunction>()
        assertEquals(setOf(3, 0), delays.map { it.depth }.toSet())    // three adds of 5 at a period of 5; twice is one
        assertEquals(1, delays.single { it.depth == 3 }.lastCount)   // the stream's `last` rides with `valid`
        assertEquals(3, equivalent(validDesign, retimed(5)))
    }

    @Test
    fun `a deep @ready_valid island stalls as a whole, its callee frozen through island enable`() {
        val modules = PassEquivalence.transformed(readyValidDesign, retimed(5))
        val islands = controls(listOf(module(modules, "test"))).filterIsInstance<IslandControlFunction>()
        assertEquals(setOf(3, 2), islands.map { it.depth }.toSet())
        assertEquals(1, islands.single { it.depth == 3 }.lastCount)
        listOf("chain", "both").forEach { name ->
            assertTrue(module(modules, name).getInputNodes().any { it.name() == HandshakePorts.ENABLE }, "$name has no island enable")
        }
        assertEquals(3, equivalent(readyValidDesign, retimed(5)))
    }

    @Test
    fun `a multi-output island's shallow output is delayed to its deep one's latency`() {
        val both = module(PassEquivalence.transformed(readyValidDesign, retimed(5)), "both")
        assertEquals(2, latencyIgnoringHold(both))
    }

    // IslandRetimer.latency walks first inputs, and a held register's mux has the enable first: count instead the
    // registers in front of each output along data inputs.
    private fun latencyIgnoringHold(module: Module): Int {
        val mutable = module.toMutableModule()
        val depths = mutable.getOutputNodes().map { output ->
            var wire = mutable.getConnectionForInputWire(output.inputWires().first()).source
            var count = 0
            while (true) {
                val node = wire.parentWireVector.parentGroup.parentNode
                if (node !is PredefinedFunctionNode || node.inputWires().isEmpty()) break
                val function = node.predefinedFunction
                val next = when {
                    function.isRegister -> { count++; node.inputWires()[node.outputWires().indexOf(wire)] }
                    function is com.uabutler.netlistir.util.MuxFunction -> node.inputWires()[1 + node.inputWires().size / 2 + node.outputWires().indexOf(wire)]
                    else -> node.inputWires().first()
                }
                wire = mutable.getConnectionForInputWire(next).source
            }
            count
        }
        assertEquals(1, depths.toSet().size, "outputs at different depths: $depths")
        return depths.first()
    }

    @Test
    fun `without a target the minimum period is found per island`() {
        equivalent(validDesign, retimed(5).copy(retimingClockPeriod = null))
        equivalent(readyValidDesign, retimed(5).copy(retimingClockPeriod = null))
    }

    @Test
    fun `every sim-test design behaves the same retimed`() {
        val protocol = PassEquivalence.corpus().filter { (name, gapl) -> name != "aes" && ("@valid" in gapl || "@ready_valid" in gapl) }
        assertTrue(protocol.size >= 15, "expected the protocol fixtures, found ${protocol.map { it.first }}")
        val pipelined = protocol.filter { (name, gapl) ->
            runCatching { equivalent(gapl, retimed(5)) > 0 }.getOrElse { throw AssertionError("$name: ${it.message}", it) }
        }.map { it.first }
        assertTrue(pipelined.any { name -> "@ready_valid" in protocol.toMap().getValue(name) }, "no @ready_valid fixture was pipelined: $pipelined")
        assertTrue(pipelined.any { name -> "@ready_valid" !in protocol.toMap().getValue(name) }, "no @valid fixture was pipelined: $pipelined")
    }

    // Step 2: accumulators under @ready_valid over deep steps (a scan, a fold, a standing scan), and coercion C over
    // a @valid callee holding a pipelined island and a @valid fold whose deep step must stay combinational.
    private val loopsDesign = """
        interface word wire[16]

        // A deep running sum: three dependent adds per beat.
        function deep_sum() b: last(word), s: word => o: word, next: word {
            b.value, s => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            u, s => add(16) => declare v: word;
            v => next;
            b.last, v, u => if_else(word) => o;
        }

        function deep_mix() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, a => add(16) => declare u: word;
            u, b => bitwise_xor(16) => o;
        }

        function deep_total() b: word, s: word => o: word, next: word {
            b, s => add(16) => declare t: word;
            t, s => add(16) => next;
            t => o;
        }

        function deep_mix_valid() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, a => add(16) => declare u: word;
            u, b => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        function chain() i: word => o: word {
            i, i => add(16) => declare a: word;
            a, i => add(16) => declare b: word;
            b, a => bitwise_xor(16) => o;
        }

        // Coercion C over a @valid callee holding a pipelined island and a (combinational) fold.
        @valid function per_packet() i: stream(word) => o: word {
            i => map(stream(word), word, chain()) => declare c: stream(word);
            c, zero()@valid => fold(word, word, deep_mix_valid()) => o;
        }

        @ready_valid function test() i: stream(word), j: infinite(word), k: infinite(stream(word)) => sums: stream(word), check: word, totals: infinite(word), packets: infinite(word) {
            i => fork_eager(stream(word), 2) => declare a: stream(word), declare b: stream(word);
            a, zero()@ready_valid => scan(word, word, word, deep_sum()) => sums, discard(word);
            b, zero()@ready_valid => fold(word, word, deep_mix()) => check;
            j, zero()@ready_valid => standing_scan(word, word, word, deep_total()) => totals;
            k => map_lifecycles(infinite(stream(word)), per_packet()@ready_valid) => packets;
        }
    """.trimIndent()

    @Test
    fun `a @ready_valid loop takes one item per latency + 1 cycles, its state stored as each leaves`() {
        val modules = PassEquivalence.transformed(loopsDesign, retimed(5))
        val loops = controls(listOf(module(modules, "test"))).filterIsInstance<IslandControlFunction>().filter { it.accumulator }
        assertEquals(listOf(1, 2, 3), loops.map { it.depth }.filter { it > 0 }.sorted())
        assertTrue(equivalent(loopsDesign, retimed(5)) >= 3)
    }

    @Test
    fun `coercion C holds its @valid callee's pipeline through island enable`() {
        val modules = PassEquivalence.transformed(loopsDesign, retimed(5))
        val callee = module(modules, "per_packet")
        assertTrue(callee.getInputNodes().any { it.name() == HandshakePorts.ENABLE }, "per_packet has no island enable")
        val delays = controls(listOf(callee)).filterIsInstance<ValidDelayFunction>()
        assertTrue(delays.any { it.depth == 2 && it.held }, "per_packet's map is not a held delay of 2: $delays")
        val c = controls(listOf(module(modules, "test"))).filterIsInstance<IslandControlFunction>().single { it.pipelinedCallee }
        assertEquals(1, c.depth)
        assertTrue(pipelined(module(modules, "chain")))
        assertTrue(!pipelined(module(modules, "deep_mix_valid")), "a @valid loop's step must stay combinational until @valid(k)")
    }

    @Test
    fun `a hierarchical solver is refused for a protocol'd design`() {
        val options = retimed(5).copy(flattenMode = Flattener.Mode.NONE)
        assertFailsWith<InvalidCompilerOptionsException> { PassEquivalence.transformed(validDesign, options) }
        assertFailsWith<InvalidCompilerOptionsException> { PassEquivalence.transformed(readyValidDesign, options) }
    }

    @Test
    fun `designs without a protocol retime as before`() {
        val gapl = """
            function test() i: wire[16] => o: wire[16] {
                i, i => add(16) => declare a: wire[16];
                a, i => add(16) => o;
            }
        """.trimIndent()
        val modules = PassEquivalence.transformed(gapl, retimed(5))
        assertEquals(listOf("test"), modules.map { it.invocation.gaplFunctionName })
    }

    /**
     * Runs the unretimed and the retimed design, each on its own, with the same items on every input channel (from
     * a per-channel generator) and random gaps and back-pressure, and asserts every output carried the same items.
     * A source holds an item until it is taken (`@valid` takes it at once). Returns the deepest island control.
     */
    private fun equivalent(gapl: String, options: Compiler.Options, items: Int = 30, seed: Int = 7): Int {
        val reference = PassEquivalence.transformed(gapl, PassEquivalence.options())
        val candidate = PassEquivalence.transformed(gapl, options)
        val depth = controls(candidate).maxOfOrNull {
            when (it) { is ValidDelayFunction -> it.depth; is IslandControlFunction -> it.depth; else -> 0 }
        } ?: 0

        val top = reference.single { it.invocation.gaplFunctionName == "test" }.invocation
        val expected = run(reference, top, items, seed)
        val actual = run(candidate, top, items, seed)
        assertEquals(expected.rejection, actual.rejection, "only one design rejected its input")
        assertTrue(expected.beats.values.any { it.isNotEmpty() }, "no output ever carried an item - the test drives nothing")
        expected.beats.forEach { (output, want) ->
            val got = actual.beats.getValue(output)
            val common = minOf(want.size, got.size)
            assertEquals(want.take(common), got.take(common), "$output's items differ")
            // Always-valid (constant) outputs run ahead or behind by the latency; anything else must match exactly.
            if (expected.rejection == null && !expected.constant.getValue(output)) assertEquals(want.size, got.size, "$output carried a different number of items")
        }
        return depth
    }

    private class Run(val beats: Map<String, List<List<Boolean>>>, val constant: Map<String, Boolean>, val rejection: String?)

    private fun run(modules: List<Module>, top: Module.Invocation, items: Int, seed: Int, maxCycles: Int = 600, drain: Int = 60): Run {
        val engine = Engine.build(modules, top)
        val module = engine.top.module
        fun input(name: String) = module.getInputNode(name).outputWires()
        fun write(name: String, bits: List<Boolean>) = input(name).zip(bits).forEach { (w, v) -> engine.top.write(w, v) }
        fun read(name: String) = module.getOutputNode(name).inputWires().map { engine.top.read(it) }
        val inputNames = module.getInputNodes().map { it.name() }.toSet()
        val outputNames = module.getOutputNodes().map { it.name() }.toSet()
        val inChannels = inputNames.filter { !HandshakePorts.isHandshakePort(it) }.sorted()
        val outChannels = outputNames.filter { !HandshakePorts.isHandshakePort(it) }.sorted()
        fun lasts(channel: String, names: Set<String>) = names.filter { it.startsWith("$channel\$\$last") }.sortedBy { it.length }

        // Each channel's items come from its own generator, so both designs see the same ones whatever they accept when.
        val generators = inChannels.associateWith { Random(seed * 31 + inChannels.indexOf(it)) }
        val remaining = inChannels.associateWith { items }.toMutableMap()
        fun nextItem(channel: String): List<Boolean> {
            val random = generators.getValue(channel)
            val data = input(channel).map { random.nextBoolean() }
            // Flags outermost first; an outer one implies every inner one.
            val flags = lasts(channel, inputNames).map { random.nextInt(4) == 0 }.toMutableList()
            for (k in flags.indices.reversed().drop(1)) flags[k] = flags[k] && flags[k + 1]
            return data + flags
        }
        val presented = mutableMapOf<String, List<Boolean>>()
        val timing = Random(seed + 1)
        val beats = outChannels.associateWith { mutableListOf<List<Boolean>>() }
        val validCycles = outChannels.associateWith { 0 }.toMutableMap()
        var cycles = 0
        var idle = 0

        while (cycles < maxCycles && idle < drain) {
            cycles++
            inChannels.forEach { channel ->
                if (channel !in presented && remaining.getValue(channel) > 0 && timing.nextInt(4) != 0) {
                    presented[channel] = nextItem(channel)
                    remaining[channel] = remaining.getValue(channel) - 1
                }
                val item = presented[channel]
                val width = input(channel).size
                write(channel, item?.take(width) ?: List(width) { false })
                lasts(channel, inputNames).forEachIndexed { k, flag -> write(flag, listOf(item?.get(width + k) ?: false)) }
                write(HandshakePorts.valid(channel), listOf(item != null))
            }
            if (HandshakePorts.ENABLE in inputNames) write(HandshakePorts.ENABLE, listOf(true))
            outChannels.forEach { channel ->
                if (HandshakePorts.ready(channel) in inputNames) write(HandshakePorts.ready(channel), listOf(timing.nextInt(3) != 0))
            }

            runCatching { engine.settle() }.exceptionOrNull()?.let { return Run(beats, validCycles.mapValues { false }, it.message) }
            var moved = false
            outChannels.forEach { channel ->
                val valid = read(HandshakePorts.valid(channel)).single()
                if (valid) validCycles[channel] = validCycles.getValue(channel) + 1
                val ready = HandshakePorts.ready(channel) !in inputNames || input(HandshakePorts.ready(channel)).let { w -> engine.top.read(w.single()) }
                if (valid && ready) {
                    beats.getValue(channel) += read(channel) + lasts(channel, outputNames).flatMap(::read)
                    moved = true
                }
            }
            inChannels.filter { it in presented }.forEach { channel ->
                val taken = HandshakePorts.ready(channel) !in outputNames || read(HandshakePorts.ready(channel)).single()
                if (taken) { presented.remove(channel); moved = true }
            }
            runCatching { engine.tick() }.exceptionOrNull()?.let { return Run(beats, validCycles.mapValues { false }, it.message) }
            val sourcesDone = inChannels.all { it !in presented && remaining.getValue(it) == 0 }
            idle = if (sourcesDone && !moved) idle + 1 else 0
        }
        // A channel valid on every cycle is a constant island's: it never runs dry, so its count is the run's length.
        return Run(beats, validCycles.mapValues { (_, n) -> n == cycles }, null)
    }
}
