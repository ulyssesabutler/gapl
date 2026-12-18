import com.uabutler.Compiler
import com.uabutler.InvalidCompilerOptionsException
import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.util.IslandControlFunction
import com.uabutler.netlistir.util.LaneScheduleFunction
import com.uabutler.netlistir.util.LifecycleFlagQueueFunction
import com.uabutler.netlistir.util.LiteralFunction
import com.uabutler.netlistir.util.StageDelayFunction
import com.uabutler.netlistir.util.ValidDelayFunction
import com.uabutler.netlistir.util.isRegister
import com.uabutler.simengine.Engine
import com.uabutler.netlistir.transformer.SpacingException
import com.uabutler.util.Logger
import com.uabutler.util.Spacing
import org.junit.jupiter.api.BeforeEach
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Stage 2d, steps 1 to 3: `--retime` on a design using a protocol retimes each island over a call alone and
 * pipelines its control to the latency it gained - a `@valid` island's `valid` and `last` delayed, a `@ready_valid`
 * island stalling as a whole, a loop taking one item per latency + 1 cycles (under `@valid`, within its spacing), a
 * coercion-C callee held and spaced. Behaviour is checked latency-insensitively: a design's meaning is the sequence of items on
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

    private val lateConstantDesign = """
        interface word wire[16]

        function late_constant() i: word => o: word, k: word {
            i, i => add(16) => declare a: word;
            a, i => add(16) => declare b: word;
            b, literal(16, 3) => add(16) => o;
            literal(16, 9) => k;
        }

        @ready_valid function test() i: word => o: word, k: word {
            i => late_constant()@ready_valid => o, k;
        }
    """.trimIndent()

    // A constant delayed is the same constant, so retiming never puts a register after a literal: it would reset to
    // 0, and before a lookup table it hides the table from synthesis (netfpga's AES S-boxes). An output driven by a
    // literal alone then has no registers, and says nothing about the island's latency.
    @Test
    fun `no register is put after a literal, and a constant output does not count toward latency`() {
        val island = module(PassEquivalence.transformed(lateConstantDesign, retimed(5)), "late_constant")
        fun sourceNode(wire: com.uabutler.netlistir.netlist.InputWire) =
            island.getConnectionForInputWire(wire).source.parentWireVector.parentGroup.parentNode
        val registers = island.getBodyNodes().filter { it is PredefinedFunctionNode && it.predefinedFunction.isRegister }
        assertTrue(registers.isNotEmpty(), "late_constant was not pipelined")
        // A held register's input comes through its hold mux: look through it.
        val registerSources = registers.flatMap { register ->
            register.inputWires().map(::sourceNode).flatMap { source ->
                if (source is PredefinedFunctionNode && source.predefinedFunction is com.uabutler.netlistir.util.MuxFunction)
                    source.inputWires().map(::sourceNode)
                else listOf(source)
            }
        }
        assertTrue(
            registerSources.none { it is PredefinedFunctionNode && it.predefinedFunction is LiteralFunction },
            "a register holds a literal",
        )
        assertEquals(2, latencyIgnoringHold(island) { it == "o" })
        val k = island.getOutputNodes().single { it.name() == "k" }
        assertTrue(k.inputWires().all { sourceNode(it).let { n -> n is PredefinedFunctionNode && n.predefinedFunction is LiteralFunction } })
        assertEquals(2, equivalent(lateConstantDesign, retimed(5)))
    }

    @Test
    fun `a multi-output island's shallow output is delayed to its deep one's latency`() {
        val both = module(PassEquivalence.transformed(readyValidDesign, retimed(5)), "both")
        assertEquals(2, latencyIgnoringHold(both))
    }

    // IslandRetimer.latency walks first inputs, and a held register's mux has the enable first: count instead the
    // registers in front of each output along data inputs.
    private fun latencyIgnoringHold(module: Module, output: (String) -> Boolean = { true }): Int {
        val mutable = module.toMutableModule()
        val depths = mutable.getOutputNodes().filter { output(it.name()) }.map { output ->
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
        val tooSlow = mutableListOf<String>()
        val pipelined = protocol.filter { (name, gapl) ->
            runCatching { equivalent(gapl, retimed(5)) > 0 }.getOrElse {
                // Step 3: a plain @valid loop whose step needs pipelining cannot keep one item per cycle.
                if (it is SpacingException && "the loop over" in it.message!!) false.also { tooSlow += name }
                else throw AssertionError("$name: ${it.message}", it)
            }
        }.map { it.first }
        assertTrue(tooSlow.isNotEmpty(), "no fixture had a @valid loop too slow for its spacing at period 5")
        assertTrue(pipelined.size >= 8, "only $pipelined pipelined (spacing errors: $tooSlow)")
        assertTrue(pipelined.any { name -> "@ready_valid" in protocol.toMap().getValue(name) }, "no @ready_valid fixture was pipelined: $pipelined")
        assertTrue(pipelined.any { name -> "@ready_valid" !in protocol.toMap().getValue(name) }, "no @valid fixture was pipelined: $pipelined")
    }

    // Step 2: accumulators under @ready_valid over deep steps (a scan, a fold, a standing scan), and coercion C over
    // a @valid callee holding a pipelined island and (step 3) a @valid(*) fold over a deep step.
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
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        // fold_with_last's step: the last beat of a packet mixes differently.
        function deep_mix_last() b: last(word), a: word => o: word {
            b.value, a => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            b.last, t, u => if_else(word) => declare w: word;
            w, a => bitwise_xor(16) => o;
        }

        function deep_total() b: word, s: word => o: word, next: word {
            b, s => add(16) => declare t: word;
            t, s => add(16) => next;
            t => o;
        }

        function deep_mix_valid() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        function chain() i: word => o: word {
            i, i => add(16) => declare a: word;
            a, i => add(16) => declare b: word;
            b, a => bitwise_xor(16) => o;
        }

        // Coercion C over a @valid callee holding a pipelined island and a pipelined fold (one item per 3 cycles).
        @valid(*) function per_packet() i: stream(word) => o: word {
            i => map(stream(word), word, chain()) => declare c: stream(word);
            c, zero()@valid => fold(word, word, deep_mix_valid()) => o;
        }

        @ready_valid function test() i: stream(word), j: infinite(word), k: infinite(stream(word)) => sums: stream(word), check: word, ends: word, totals: infinite(word), packets: infinite(word) {
            i => fork_eager(stream(word), 3) => declare copy[3]: stream(word);
            copy[0], zero()@ready_valid => scan(word, word, word, deep_sum()) => sums, discard(word);
            copy[1], zero()@ready_valid => fold(word, word, deep_mix()) => check;
            copy[2], zero()@ready_valid => fold_with_last(word, word, deep_mix_last()) => ends;
            j, zero()@ready_valid => standing_scan(word, word, word, deep_total()) => totals;
            k => map_lifecycles(infinite(stream(word)), per_packet()@ready_valid) => packets;
        }
    """.trimIndent()

    @Test
    fun `a @ready_valid loop takes one item per latency + 1 cycles, its state stored as each leaves`() {
        val modules = PassEquivalence.transformed(loopsDesign, retimed(5))
        val loops = controls(listOf(module(modules, "test"))).filterIsInstance<IslandControlFunction>().filter { it.accumulator }
        assertEquals(listOf(1, 2, 2, 3), loops.map { it.depth }.filter { it > 0 }.sorted())
        assertTrue(equivalent(loopsDesign, retimed(5), varied = true) >= 3)
    }

    // Step 4: map_channels over loops - the lanes share each loop's pipelined step. At period 5 deep_mix takes two
    // cycles, a turn every 3 - two lanes leave a slot idle, five take turns every 5 - deep_sum three, every 4, and
    // deep_total one, every 2.
    private val lanesDesign = """
        interface word wire[16]

        function deep_sum() b: last(word), s: word => o: word, next: word {
            b.value, s => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            u, s => add(16) => declare v: word;
            v => next;
            b.last, v, u => if_else(word) => o;
        }

        function deep_mix() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        function deep_mix_last() b: last(word), a: word => o: word {
            b.value, a => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            b.last, t, u => if_else(word) => declare w: word;
            w, a => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        function pair_sum() a: word, b: word => o: word {
            a, b => add(16) => o;
        }

        function deep_total() b: word, s: word => o: word, next: word {
            b, s => add(16) => declare t: word;
            t, s => add(16) => next;
            t => o;
        }

        @ready_valid function total() i: stream(word) => o: word {
            i, zero()@ready_valid => fold(word, word, deep_mix()) => o;
        }

        @ready_valid function total_last() i: stream(word) => o: word {
            i, zero()@ready_valid => fold_with_last(word, word, deep_mix_last()) => o;
        }

        // Two outputs: the per-beat sums, with their `last`, and the final one.
        @ready_valid function running() i: stream(word) => o: stream(word), f: word {
            i, zero()@ready_valid => scan(word, word, word, deep_sum()) => o, f;
        }

        @ready_valid function standing() i: infinite(word) => o: infinite(word) {
            i, zero()@ready_valid => standing_scan(word, word, word, deep_total()) => o;
        }

        @ready_valid function test() a[2]: stream(word), b[5]: stream(word), c[3]: stream(word), d[2]: stream(word), e[2]: stream(word), h[2]: infinite(word) => p[2]: word, q[5]: word, r[3]: stream(word), f[3]: word, s: word, t[2]: word, u[2]: infinite(word) {
            a => map_channels(total()) => p;
            b => map_channels(total()) => q;
            c => map_channels(running()) => r, f;
            // Coupled consumers: one join over both lanes' results, so a lane whose result waits must not stall the other.
            d => map_channels(total()) => declare g[2]: word;
            g[0], g[1] => pair_sum()@ready_valid => s;
            e => map_channels(total_last()) => t;
            h => map_channels(standing()) => u;
        }
    """.trimIndent()

    @Test
    fun `map_channels' lanes share their loop's pipelined step, taking turns`() {
        val modules = PassEquivalence.transformed(lanesDesign, retimed(5))
        val test = module(modules, "test")
        val steps = test.getBodyNodes().filterIsInstance<ModuleInvocationNode>().groupingBy { it.invocation.gaplFunctionName }.eachCount()
        // One step per map_channels call, not one per lane; the lanes' functions are inlined away.
        assertEquals(mapOf("deep_mix" to 3, "deep_sum" to 1, "deep_mix_last" to 1, "deep_total" to 1), steps.filterKeys { it.startsWith("deep") })
        assertTrue(modules.none { it.invocation.gaplFunctionName in setOf("total", "running", "total_last", "standing") })
        val schedules = controls(listOf(test)).filterIsInstance<LaneScheduleFunction>().map { it.lanes to it.period }.sortedWith(compareBy({ it.first }, { it.second }))
        assertEquals(listOf(2 to 2, 2 to 3, 2 to 3, 2 to 3, 3 to 4, 5 to 5), schedules)
        val lanes = controls(listOf(test)).filterIsInstance<IslandControlFunction>().filter { it.lane }
        assertEquals(16, lanes.size)
        assertEquals(listOf(1, 2, 3), lanes.map { it.depth }.distinct().sorted())
        assertTrue(equivalent(lanesDesign, retimed(5), items = 40, varied = true) >= 2)
    }

    // Step 4, @valid lanes: an item cannot wait for its turn by holding `ready` low, so it is held until its turn and
    // its result until a fixed L + P cycles after it arrived. @valid(*) is chosen at least P so that lanes can share:
    // here 5, for q's five lanes, so every other group's items arrive at any phase of their turns.
    private val validLaneFunctions = """
        interface word wire[16]

        function deep_sum() b: last(word), s: word => o: word, next: word {
            b.value, s => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            u, s => add(16) => declare v: word;
            v => next;
            b.last, v, u => if_else(word) => o;
        }

        function deep_mix() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        function deep_mix_last() b: last(word), a: word => o: word {
            b.value, a => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            b.last, t, u => if_else(word) => declare w: word;
            w, a => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        @valid(*) function total() i: stream(word) => o: word {
            i, zero()@valid => fold(word, word, deep_mix()) => o;
        }

        @valid(*) function total_last() i: stream(word) => o: word {
            i, zero()@valid => fold_with_last(word, word, deep_mix_last()) => o;
        }

        @valid(*) function running() i: stream(word) => o: stream(word), f: word {
            i, zero()@valid => scan(word, word, word, deep_sum()) => o, f;
        }
    """.trimIndent()

    private val validLanesDesign = validLaneFunctions + """

        @valid(*) function test() i[5]: stream(word) => p[3]: word, q[5]: word, r[2]: stream(word), f[2]: word, t[2]: word {
            i[0:2] => map_channels(total()) => p;
            i => map_channels(total()) => q;
            i[3:4] => map_channels(running()) => r, f;
            i[1:2] => map_channels(total_last()) => t;
        }
    """.trimIndent()

    // A declared @valid(4) is never raised: three lanes share (a turn every 3), five inside a @valid(*) beneath it
    // cannot (they would need 5) and stay copies.
    private val fixedLanesDesign = validLaneFunctions + """

        @valid(*) function inner() x[5]: stream(word) => y[5]: word {
            x => map_channels(total()) => y;
        }

        @valid(4) function test() i[5]: stream(word) => p[3]: word, q[5]: word {
            i[0:2] => map_channels(total()) => p;
            i => inner() => q;
        }
    """.trimIndent()

    private fun stepCalls(module: Module) =
        module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().groupingBy { it.invocation.gaplFunctionName }.eachCount().filterKeys { it.startsWith("deep") }

    @Test
    fun `@valid lanes share their loop's step, each item's result offered a fixed latency after it arrived`() {
        val modules = PassEquivalence.transformed(validLanesDesign, retimed(5))
        val test = module(modules, "test")
        assertEquals(Spacing.Chosen(5), test.spacing)
        assertEquals(mapOf("deep_mix" to 2, "deep_sum" to 1, "deep_mix_last" to 1), stepCalls(test))
        val schedules = controls(listOf(test)).filterIsInstance<LaneScheduleFunction>().map { it.lanes to it.period }.sortedWith(compareBy({ it.first }, { it.second }))
        assertEquals(listOf(2 to 3, 2 to 4, 3 to 3, 5 to 5), schedules)
        val lanes = controls(listOf(test)).filterIsInstance<ValidDelayFunction>().filter { it.lane }
        assertEquals(12, lanes.size)
        assertTrue(equivalent(validLanesDesign, retimed(5), items = 60, varied = true) >= 2)
    }

    @Test
    fun `a declared @valid(k) is never raised for lanes to share`() {
        val modules = PassEquivalence.transformed(fixedLanesDesign, retimed(5))
        val test = module(modules, "test")
        assertEquals(Spacing.Fixed(4), test.spacing)
        assertEquals(mapOf("deep_mix" to 1), stepCalls(test))
        assertEquals(Spacing.Chosen(3), module(modules, "inner").spacing)
        assertEquals(5, module(modules, "inner").getBodyNodes().filterIsInstance<ModuleInvocationNode>().count { it.invocation.gaplFunctionName == "total" })
        assertTrue(equivalent(fixedLanesDesign, retimed(5), items = 60, varied = true) >= 2)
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
        assertTrue(pipelined(module(modules, "deep_mix_valid")))
    }

    // Step 3: @valid loops within a spacing - declared (spaced_fold) or chosen (free_scan, outer, per_packet).
    private val spacedFunctions = """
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
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        // fold_with_last's step: the last beat of a packet mixes differently.
        function deep_mix_last() b: last(word), a: word => o: word {
            b.value, a => add(16) => declare t: word;
            t, b.value => add(16) => declare u: word;
            b.last, t, u => if_else(word) => declare w: word;
            w, a => bitwise_xor(16) => o;
        }

        function deep_total() b: word, s: word => o: word, next: word {
            b, s => add(16) => declare t: word;
            t, s => add(16) => next;
            t => o;
        }

        function deep_mix_valid() b: word, a: word => o: word {
            b, a => add(16) => declare t: word;
            t, b => add(16) => declare u: word;
            u, a => bitwise_xor(16) => o;
        }

        function zero() null => o: word {
            literal(16, 0) => o;
        }

        function chain() i: word => o: word {
            i, i => add(16) => declare a: word;
            a, i => add(16) => declare b: word;
            b, a => bitwise_xor(16) => o;
        }

        // A @valid loop over a deep step: one item per 3 cycles at a period of 5.
        @valid(4) function spaced_fold() i: stream(word) => o: word {
            i, zero()@valid => fold(word, word, deep_mix_valid()) => o;
        }

        @valid(4) function spaced_fold_last() i: stream(word) => o: word {
            i, zero()@valid => fold_with_last(word, word, deep_mix_last()) => o;
        }

        // The compiler's choice: one item per 4 cycles.
        @valid(*) function free_scan() i: stream(word) => o: stream(word) {
            i, zero()@valid => scan(word, word, word, deep_sum()) => o, discard(word);
        }

        // A @valid(*) caller of a @valid(*) callee takes its k.
        @valid(*) function outer() i: stream(word) => o: stream(word) {
            i => free_scan() => o;
        }

        @valid(*) function per_packet() i: stream(word) => o: word {
            i => map(stream(word), word, chain()) => declare c: stream(word);
            c, zero()@valid => fold(word, word, deep_mix_valid()) => o;
        }
    """.trimIndent()

    private val validSpacedDesign = spacedFunctions + """

        @valid(4) function test() i: stream(word) => o: word, p: word {
            i => spaced_fold() => o;
            i => spaced_fold_last() => p;
        }
    """.trimIndent()

    private val readyValidSpacedDesign = spacedFunctions + """

        @ready_valid function test() i: stream(word), k: infinite(stream(word)) => sums: stream(word), packets: infinite(word) {
            i => outer()@ready_valid => sums;
            k => map_lifecycles(infinite(stream(word)), per_packet()@ready_valid) => packets;
        }
    """.trimIndent()

    @Test
    fun `a @valid loop is pipelined within its spacing`() {
        val modules = PassEquivalence.transformed(validSpacedDesign, retimed(5))
        val loop = controls(listOf(module(modules, "spaced_fold"))).filterIsInstance<ValidDelayFunction>().single { it.accumulator }
        assertEquals(2, loop.depth)
        val withLast = controls(listOf(module(modules, "spaced_fold_last"))).filterIsInstance<ValidDelayFunction>().single { it.accumulator }
        assertEquals(2, withLast.depth)
        assertTrue(equivalent(validSpacedDesign, retimed(5), varied = true) >= 2)
        assertEquals(listOf("test is @valid(4): its inputs must be at least 4 cycles apart"), Compiler.topLevelSpacings(modules).filter { it.startsWith("test") })
    }

    @Test
    fun `simengine rejects items closer than a top-level @valid(k) allows`() {
        val modules = PassEquivalence.transformed(validSpacedDesign, PassEquivalence.options())
        val top = modules.single { it.invocation.gaplFunctionName == "test" }.invocation
        assertTrue(run(modules, top, items = 10, seed = 3, spacing = 4).rejection == null)
        val rejection = run(modules, top, items = 10, seed = 3, spacing = 1).rejection
        assertTrue(rejection != null && "@valid(4)" in rejection, "expected a spacing violation, got $rejection")
    }

    @Test
    fun `@valid(*) takes the smallest spacing that meets the clock, and coercion C spaces items by it`() {
        val modules = PassEquivalence.transformed(readyValidSpacedDesign, retimed(5))
        assertEquals(Spacing.Chosen(4), module(modules, "free_scan").spacing)
        assertEquals(Spacing.Chosen(4), module(modules, "outer").spacing)
        assertEquals(Spacing.Chosen(3), module(modules, "per_packet").spacing)
        val c = controls(listOf(module(modules, "test"))).filterIsInstance<IslandControlFunction>().filter { it.pipelinedCallee }
        assertEquals(listOf(3, 4), c.map { it.spacing }.sorted())
        assertTrue(equivalent(readyValidSpacedDesign, retimed(5), varied = true) >= 1)
        // Unretimed, nothing is pipelined: every @valid(*) is 1.
        val unretimed = PassEquivalence.transformed(readyValidSpacedDesign, PassEquivalence.options())
        assertTrue(controls(unretimed).filterIsInstance<IslandControlFunction>().all { it.spacing == 1 })
    }

    @Test
    fun `a @valid loop too slow for its spacing is an error naming the loop and the ways out`() {
        val tooTight = spacedFunctions.replace("@valid(4) function spaced_fold", "@valid(2) function spaced_fold") + """

            @valid(4) function test() i: stream(word) => o: word {
                i => spaced_fold() => o;
            }
        """.trimIndent()
        val loop = assertFailsWith<SpacingException> { PassEquivalence.transformed(tooTight, retimed(5)) }
        assertTrue("the loop over deep_mix_valid in spaced_fold takes 3 cycles per item" in loop.message!!, loop.message)
        assertTrue("@ready_valid" in loop.message!! && "@valid(3)" in loop.message!!, loop.message)

        val callee = validSpacedDesign.replace("@valid(4) function test() i: stream(word) => o: word, p: word {\n    i => spaced_fold() => o;\n    i => spaced_fold_last() => p;",
            "@valid(2) function test() i: stream(word) => o: stream(word) {\n    i => outer() => o;")
        val chosen = assertFailsWith<SpacingException> { PassEquivalence.transformed(callee, retimed(5)) }
        assertTrue("test is @valid(2) but calls outer, which is @valid(*) and chose 4" in chosen.message!!, chosen.message)

        // A clock slow enough needs no pipelining, so no spacing; with no target clock nothing is too slow, and a step
        // the minimum period would stretch past its spacing stays combinational.
        PassEquivalence.transformed(tooTight, retimed(40))
        val noTarget = PassEquivalence.transformed(tooTight, retimed(5).copy(retimingClockPeriod = null))
        assertTrue(!pipelined(module(noTarget, "deep_mix_valid")))
        assertTrue(pipelined(module(noTarget, "deep_sum")), "a @valid(*) loop still pipelines")
    }

    // Logic only latency can observe (todo.md, "Waiting on 2d"): map_lifecycles routes the outer `last` around its
    // function, and a stage call's `ready` is gated by its stage being active. Both functions hold pipelined islands.
    private val latencyFunctions = """
        interface beat { data: wire[16]; }
        view hdr of beat { kind: .data[0:7]; len: .data[8:15]; }
        datatype packet of beat seq { h: hdr; body: stream(beat); }

        // Deep: three dependent adds.
        function chain() i: beat => o: beat {
            i.data, i.data => add(16) => declare a: wire[16];
            a, i.data => add(16) => declare b: wire[16];
            b, a => add(16) => o.data;
        }

        // Deeper still, on the header stage.
        function deep_kind() i: hdr => o: hdr {
            i.kind, i.len => add(8) => declare a: wire[8];
            a, i.kind => add(8) => declare b: wire[8];
            b, a => add(8) => declare c: wire[8];
            c, b => add(8) => declare d: wire[8];
            d, i.len => add(8) => o.kind;
            i.len => o.len;
        }

        // Shallow: stays combinational.
        function flip() i: beat => o: beat {
            i.data, literal(16, 21845) => bitwise_xor(16) => o.data;
        }

        function mix() b: beat, a: beat => o: beat {
            b.data, a.data => add(16) => declare t: wire[16];
            t, b.data => add(16) => o.data;
        }

        function zero() null => o: beat {
            literal(16, 0) => o.data;
        }
    """.trimIndent()

    // Under @valid the input forks implicitly, and the fold over a pipelined step takes several cycles an item, so
    // everything is @valid(*); under @ready_valid the fork is explicit.
    private fun liftedDesign(mark: String): String {
        val protocol = if (mark == "@valid") "@valid(*)" else mark
        val (a, b) = if (mark == "@valid") "i" to "i" else "copy[0]" to "copy[1]"
        val fork = if (mark == "@valid") "" else "i => fork_eager(stream(stream(beat)), 2) => declare copy[2]: stream(stream(beat));"
        return latencyFunctions + """

            $protocol function per_packet() i: stream(beat) => o: stream(beat) {
                i => map(stream(beat), beat, chain()) => o;
            }

            $protocol function total() i: stream(beat) => o: beat {
                i => map(stream(beat), beat, chain()) => declare c: stream(beat);
                c, zero()$mark => fold(beat, beat, mix()) => o;
            }

            $protocol function test() i: stream(stream(beat)) => o: stream(stream(beat)), s: stream(beat) {
                $fork
                $a => map_lifecycles(stream(stream(beat)), per_packet()) => o;
                $b => map_lifecycles(stream(stream(beat)), total()) => s;
            }
        """.trimIndent()
    }

    private fun stagesDesign(protocol: String) = latencyFunctions + """

        $protocol function rewrite(I: datatype stage of packet, O: datatype stage of packet) i: I => o: O {
            if (I == hdr) { i => deep_kind()$protocol => o; }
            else { i => map(stream(beat), beat, flip()) => o; }
        }

        $protocol function test() i: infinite(packet) => o: infinite(packet) {
            i => map_stages(infinite(packet), infinite(packet), { I, O -> rewrite(I, O) }) => o;
        }
    """.trimIndent()

    @Test
    fun `map_lifecycles keeps the outer last in step with a pipelined function, @ready_valid`() {
        val design = liftedDesign("@ready_valid")
        // Enough flags for every lifecycle in flight, so the queue never slows the function.
        assertTrue(queues(PassEquivalence.transformed(design, retimed(5))).all { it > 1 })
        assertEquals(listOf(1, 1), queues(PassEquivalence.transformed(design, PassEquivalence.options())))
        assertTrue(equivalent(design, retimed(5), items = 60, varied = true) >= 1)
    }

    @Test
    fun `map_lifecycles keeps the outer last in step with a pipelined function, @valid`() {
        val design = liftedDesign("@valid")
        // Under @valid the queue must hold every lifecycle in flight; unretimed there is none, and it is a wire.
        assertTrue(queues(PassEquivalence.transformed(design, retimed(5))).all { it > 1 })
        assertEquals(listOf(0, 0), queues(PassEquivalence.transformed(design, PassEquivalence.options())))
        assertTrue(equivalent(design, retimed(5), items = 60, varied = true) >= 1)
    }

    @Test
    fun `map_lifecycles' queue holds with its @valid function under coercion C`() {
        val design = underCoercionC(liftedDesign("@valid"), "i: stream(stream(beat)) => o: stream(stream(beat)), s: stream(beat)", "o, s")
        assertTrue(equivalent(design, retimed(5), items = 60, varied = true) >= 1)
    }

    // A buffer inside the lifted function delays its output with no retiming at all: the old wire gave the outer last
    // of whatever was at the input then.
    @Test
    fun `map_lifecycles keeps the outer last in step with a buffered function`() {
        fun design(buffered: Boolean) = latencyFunctions + """

            @ready_valid function per_packet() i: stream(beat) => o: stream(beat) {
                i => ${if (buffered) "buffer(stream(beat), 3) => " else ""}map(stream(beat), beat, flip()) => o;
            }

            @ready_valid function test() i: stream(stream(beat)) => o: stream(stream(beat)) {
                i => map_lifecycles(stream(stream(beat)), per_packet()) => o;
            }
        """.trimIndent()
        equivalent(design(true), PassEquivalence.options(), items = 60, varied = true, referenceGapl = design(false))
    }

    // A stage whose `ready` does not wait for its `valid` - a buffer with room - says ready while another stage is
    // active, so map_stages gates each call's ready by its stage. Islands never need it (an island is ready only when
    // offered an item); a buffer did before retiming too. The buffer changes no items, so the design must match the
    // same one without it, whose stages keep step.
    private fun bufferedStagesDesign(buffered: Boolean) = latencyFunctions + """

        @ready_valid function rewrite(I: datatype stage of packet, O: datatype stage of packet) i: I => o: O {
            if (I == hdr) { i => ${if (buffered) "buffer(hdr, 2) => " else ""}o; }
            else { i => map(stream(beat), beat, flip()) => o; }
        }

        @ready_valid function test() i: infinite(packet) => o: infinite(packet) {
            i => map_stages(infinite(packet), infinite(packet), { I, O -> rewrite(I, O) }) => o;
        }
    """.trimIndent()

    @Test
    fun `map_stages keeps an inactive stage's ready from taking the active stage's beat`() {
        equivalent(bufferedStagesDesign(true), PassEquivalence.options(), items = 120, varied = true, minBeats = 2,
            referenceGapl = bufferedStagesDesign(false))
    }

    @Test
    fun `map_stages over stages of unequal latency, @ready_valid`() {
        assertTrue(equivalent(stagesDesign("@ready_valid"), retimed(5), items = 120, varied = true, minBeats = 2) >= 1)
    }

    @Test
    fun `map_stages over stages of unequal latency, @valid`() {
        val design = stagesDesign("@valid")
        // The header stage is pipelined four deep and the body not at all: the body waits four cycles to match.
        val delays = PassEquivalence.transformed(design, retimed(5)).flatMap { it.getBodyNodes() }.filterIsInstance<PredefinedFunctionNode>()
            .mapNotNull { it.predefinedFunction as? StageDelayFunction }
        assertEquals(listOf(0, 4), delays.map { it.depth }.sorted())
        assertTrue(equivalent(design, retimed(5), items = 120, varied = true, minBeats = 2) >= 1)
    }

    @Test
    fun `map_stages' stage delays hold with their @valid function under coercion C`() {
        val design = underCoercionC(stagesDesign("@valid"), "i: infinite(packet) => o: infinite(packet)", "o")
        assertTrue(equivalent(design, retimed(5), items = 120, varied = true, minBeats = 2) >= 1)
    }

    private fun queues(modules: List<Module>) = modules.flatMap { it.getBodyNodes() }.filterIsInstance<PredefinedFunctionNode>()
        .mapNotNull { (it.predefinedFunction as? LifecycleFlagQueueFunction)?.capacity }

    // A @valid design's top renamed `inner` and called through coercion C, which freezes it while its output waits.
    private fun underCoercionC(design: String, ports: String, outputs: String): String {
        check(design.contains("function test()"))
        return design.replace("function test()", "function inner()") + """

            @ready_valid function test() $ports {
                i => inner()@ready_valid => $outputs;
            }
        """.trimIndent().let { "\n" + it }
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
     * With [minBeats] each innermost lifecycle is at least that many beats (a `seq` needs one per stage), and neither
     * design may reject its input: a runt would end the comparison before anything interesting happened.
     * [referenceGapl], if given, is a different design expected to behave the same, run unretimed.
     */
    private fun equivalent(gapl: String, options: Compiler.Options, items: Int = 30, seed: Int = 7, varied: Boolean = false, minBeats: Int = 1, referenceGapl: String = gapl): Int {
        val reference = PassEquivalence.transformed(referenceGapl, PassEquivalence.options())
        val candidate = PassEquivalence.transformed(gapl, options)
        val depth = controls(candidate).maxOfOrNull {
            when (it) { is ValidDelayFunction -> it.depth; is IslandControlFunction -> it.depth; else -> 0 }
        } ?: 0

        val top = reference.single { it.invocation.gaplFunctionName == "test" }.invocation
        // A @valid top's items keep the spacing it requires, chosen or declared, in both runs.
        val spacing = when (val s = candidate.single { it.invocation == top }.spacing) {
            is Spacing.Fixed -> s.cycles
            is Spacing.Chosen -> s.cycles
            else -> 1
        }
        val expected = run(reference, top, items, seed, spacing, minBeats = minBeats)
        val actual = run(candidate, top, items, seed, spacing, minBeats = minBeats)
        assertEquals(expected.rejection, actual.rejection, "only one design rejected its input")
        if (minBeats > 1) assertEquals(null, expected.rejection, "the input was rejected")
        assertTrue(expected.beats.values.any { it.isNotEmpty() }, "no output ever carried an item - the test drives nothing")
        // A dedicated design's every output must vary, or a broken pipeline could match a constant (a fold whose step
        // maps a zero seed to zero once hid every fold here).
        if (varied) expected.beats.forEach { (output, want) -> assertTrue(want.toSet().size > 1, "$output carried only ${want.toSet()}; all: ${expected.beats.mapValues { it.value.size }}") }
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

    private fun run(modules: List<Module>, top: Module.Invocation, items: Int, seed: Int, spacing: Int = 1, maxCycles: Int = 600, drain: Int = 60, minBeats: Int = 1): Run {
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
        val position = inChannels.associateWith { 0 }.toMutableMap()    // beats into the innermost lifecycle
        fun nextItem(channel: String): List<Boolean> {
            val random = generators.getValue(channel)
            val data = input(channel).map { random.nextBoolean() }
            // Flags outermost first; an outer one implies every inner one.
            val early = position.getValue(channel) + 1 < minBeats
            val flags = lasts(channel, inputNames).map { random.nextInt(4) == 0 && !early }.toMutableList()
            for (k in flags.indices.reversed().drop(1)) flags[k] = flags[k] && flags[k + 1]
            position[channel] = if (flags.lastOrNull() == true) 0 else position.getValue(channel) + 1
            return data + flags
        }
        val presented = mutableMapOf<String, List<Boolean>>()
        val timing = Random(seed + 1)
        val beats = outChannels.associateWith { mutableListOf<List<Boolean>>() }
        val validCycles = outChannels.associateWith { 0 }.toMutableMap()
        var cycles = 0
        var idle = 0
        val lastTaken = mutableMapOf<String, Int>()

        while (cycles < maxCycles && idle < drain) {
            cycles++
            inChannels.forEach { channel ->
                val spaced = cycles - (lastTaken[channel] ?: -spacing) >= spacing
                if (channel !in presented && remaining.getValue(channel) > 0 && spaced && timing.nextInt(4) != 0) {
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
                if (taken) { presented.remove(channel); lastTaken[channel] = cycles; moved = true }
            }
            runCatching { engine.tick() }.exceptionOrNull()?.let { return Run(beats, validCycles.mapValues { false }, it.message) }
            val sourcesDone = inChannels.all { it !in presented && remaining.getValue(it) == 0 }
            idle = if (sourcesDone && !moved) idle + 1 else 0
        }
        // A channel valid on every cycle is a constant island's: it never runs dry, so its count is the run's length.
        return Run(beats, validCycles.mapValues { (_, n) -> n == cycles }, null)
    }
}
