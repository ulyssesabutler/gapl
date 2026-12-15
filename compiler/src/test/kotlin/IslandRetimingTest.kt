import com.uabutler.Compiler
import com.uabutler.InvalidCompilerOptionsException
import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.transformer.IslandRetimer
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
 * Stage 2d, step 1: `--retime` on designs using `@valid` retimes each feed-forward island alone and delays its
 * `valid` and `last` by the latency it gained. Behaviour is checked latency-insensitively: under `@valid` a
 * design's meaning is the sequence of beats on each output, not the cycle each arrives in.
 */
class IslandRetimingTest {

    @BeforeEach
    fun quiet() = Logger.setLevel(Logger.Level.WARN)

    private fun retimed(period: Int) = PassEquivalence.options {
        it.copy(retime = TimingAnalysisTest.delay, retimingClockPeriod = period)
    }

    private val chain = """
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

        @valid function test() i: stream(word) => o: stream(word), p: word {
            i => map(stream(word), word, chain()) => o;
            literal(16, 7)@valid => declare k: word;
            k => twice()@valid => p;
        }
    """.trimIndent()

    private fun depths(modules: List<Module>, name: String) = modules.single { it.invocation.gaplFunctionName == name }
        .getBodyNodes().filterIsInstance<PredefinedFunctionNode>()
        .mapNotNull { it.predefinedFunction as? ValidDelayFunction }

    @Test
    fun `a deep island gains latency and its valid and last are delayed to match`() {
        val modules = PassEquivalence.transformed(chain, retimed(5))
        val island = modules.single { it.invocation.gaplFunctionName == "chain" }
        assertTrue(island.getBodyNodes().any { it is PredefinedFunctionNode && it.predefinedFunction.isRegister }, "chain was not pipelined")
        val latency = IslandRetimer.latency(island.toMutableModule())
        assertEquals(3, latency)    // three adds of 5 at a period of 5

        val delays = depths(modules, "test")
        assertEquals(setOf(3, 0), delays.map { it.depth }.toSet())
        assertEquals(1, delays.single { it.depth == 3 }.lastCount)   // the stream's `last` rides with `valid`
        assertEquals(3, validBeatsEquivalence(chain, retimed(5)).maxLatency)
    }

    @Test
    fun `without a target the minimum period is found per island`() {
        validBeatsEquivalence(chain, retimed(5).copy(retimingClockPeriod = null))
    }

    @Test
    fun `every @valid sim-test design behaves the same retimed`() {
        val validOnly = PassEquivalence.corpus().filter { (_, gapl) -> "@valid" in gapl && "@ready_valid" !in gapl }
        assertTrue(validOnly.size >= 5, "expected the @valid fixtures, found ${validOnly.map { it.first }}")
        val pipelined = validOnly.filter { (name, gapl) ->
            runCatching { validBeatsEquivalence(gapl, retimed(5)).maxLatency > 0 }
                .getOrElse { throw AssertionError("$name: ${it.message}", it) }
        }
        assertTrue(pipelined.isNotEmpty(), "no fixture had an island deep enough to pipeline")
    }

    @Test
    fun `@ready_valid is refused`() {
        val gapl = PassEquivalence.corpus().first { it.first == "ready-valid-channels" }.second
        val error = assertFailsWith<InvalidCompilerOptionsException> { PassEquivalence.transformed(gapl, retimed(5)) }
        assertTrue("@ready_valid" in error.message!!, error.message)
    }

    @Test
    fun `a hierarchical solver is refused for a @valid design`() {
        val options = retimed(5).copy(flattenMode = Flattener.Mode.NONE)
        assertFailsWith<InvalidCompilerOptionsException> { PassEquivalence.transformed(chain, options) }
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

    class Result(val maxLatency: Int)

    /**
     * Drives the unretimed and retimed designs with the same random, well-formed `@valid` inputs, then lets them
     * drain, and compares each output's sequence of valid beats (data and `last` flags). A constant island emits
     * every cycle, so the retimed design may have up to its latency fewer beats; only the common prefix is compared.
     */
    private fun validBeatsEquivalence(gapl: String, options: Compiler.Options, cycles: Int = 60, drain: Int = 40, seed: Int = 7): Result {
        val reference = PassEquivalence.transformed(gapl, PassEquivalence.options())
        val candidate = PassEquivalence.transformed(gapl, options)
        val maxLatency = candidate.filter { it.invocation.gaplFunctionName != "test" }
            .filter { m -> m.getBodyNodes().any { it is PredefinedFunctionNode && it.predefinedFunction.isRegister } }
            .maxOfOrNull { runCatching { IslandRetimer.latency(it.toMutableModule()) }.getOrDefault(0) } ?: 0

        val top = reference.single { it.invocation.gaplFunctionName == "test" }.invocation
        val a = Engine.build(reference, top)
        val b = Engine.build(candidate, top)
        val inputs = a.top.module.getInputNodes().map { it.name() }
        val outputs = a.top.module.getOutputNodes().map { it.name() }.filter { !HandshakePorts.isHandshakePort(it) }

        val random = Random(seed)
        val beats = listOf(a, b).associateWith { outputs.associateWith { mutableListOf<List<Boolean>>() } }
        for (cycle in 0 until cycles + drain) {
            val driving = cycle < cycles
            val values = inputs.associateWith { name -> a.top.module.getInputNode(name).outputWires().map { random.nextBoolean() } }.toMutableMap()
            inputs.filter { it.contains("\$\$last") }.groupBy { it.substringBefore("\$\$") }.forEach { (_, flags) ->
                // Outer flags imply inner ones: depth 0 (`$$last`) is outermost.
                flags.sortedByDescending { it.length }.zipWithNext { inner, outer -> values[outer] = listOf(values[outer]!!.single() && values[inner]!!.single()) }
            }
            inputs.forEach { name ->
                val bits = when {
                    name == HandshakePorts.ENABLE -> listOf(true)
                    name.endsWith("\$\$valid") -> listOf(driving && random.nextInt(4) != 0)
                    else -> values.getValue(name)
                }
                listOf(a, b).forEach { engine -> engine.top.module.getInputNode(name).outputWires().zip(bits).forEach { (w, v) -> engine.top.write(w, v) } }
            }
            // Random flags soon break a `seq`'s contract (a runt), which the simulator rejects: both must reject it
            // alike, and there is nothing more to compare.
            val rejected = listOf(a, b).map { engine -> runCatching { engine.settle() }.exceptionOrNull()?.message }
            if (rejected.any { it != null }) {
                assertEquals(rejected[0], rejected[1], "only one design rejected cycle $cycle's input")
                break
            }
            listOf(a, b).forEach { engine ->
                outputs.forEach { output ->
                    val node = engine.top.module.getOutputNode(HandshakePorts.valid(output))
                    if (engine.top.read(node.inputWires().single())) {
                        val lasts = engine.top.module.getOutputNodes().filter { it.name().startsWith("$output\$\$last") }.sortedBy { it.name() }
                        val bits = (listOf(engine.top.module.getOutputNode(output)) + lasts).flatMap { n -> n.inputWires().map { engine.top.read(it) } }
                        beats.getValue(engine).getValue(output) += bits
                    }
                }
            }
            val rejectedTick = listOf(a, b).map { engine -> runCatching { engine.tick() }.exceptionOrNull()?.message }
            if (rejectedTick.any { it != null }) {
                assertEquals(rejectedTick[0], rejectedTick[1], "only one design rejected cycle $cycle's tick")
                break
            }
        }
        outputs.forEach { output ->
            val expected = beats.getValue(a).getValue(output)
            val actual = beats.getValue(b).getValue(output)
            val stopped = beats.getValue(a).values.sumOf { it.size } < cycles / 4    // rejected early: little to compare
            assertTrue(expected.isNotEmpty() || stopped, "$output never valid - the test drives nothing")
            // Cut short by a rejection, the retimed design's last `maxLatency` beats were still in flight.
            assertTrue(actual.size >= expected.size - maxLatency * (outputs.size + 1), "$output: ${actual.size} beats retimed, ${expected.size} unretimed")
            val common = minOf(expected.size, actual.size)
            assertEquals(expected.take(common), actual.take(common), "$output's beats differ")
        }
        return Result(maxLatency)
    }
}
