import com.uabutler.Analyzer
import com.uabutler.Compiler
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.simengine.Engine
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks that a timing pass preserves behaviour (timing-optimizations.md, "cross-cutting"): compiles a design
 * with and without it, and drives both netlists through simengine with the same random inputs, comparing every
 * output bit after every cycle. Every module of the flattened design is simulated as a top.
 */
object PassEquivalence {

    fun options(transform: (Compiler.Options) -> Compiler.Options = { it }) = transform(Compiler.Options(
        flattenMode = null,
        literalSimplification = true,
        constantSimplification = false,
        includeStdLib = true,
        retime = null,
        retimingClockPeriod = null,
        retimingSolverId = null,
        retimingMinClockPeriodSolverId = null,
        retimingMaintainTiming = false,
        delayModel = TimingAnalysisTest.delay,
    ))

    fun transformed(gapl: String, options: Compiler.Options): List<Module> {
        val analysis = Analyzer.analyzeFull(gapl, options.analyzerOptions)
        assertTrue(analysis.diagnostics.isEmpty(), analysis.diagnostics.joinToString())
        return Compiler.runNetlistTransformers(analysis.modules!!, options)
    }

    /**
     * Asserts [after] behaves as [before] on random inputs, simulating each module with at most [maxNodes] nodes
     * as a top. Returns how many modules were compared.
     */
    fun check(
        gapl: String,
        after: Compiler.Options,
        before: Compiler.Options = options(),
        cycles: Int = 40,
        seed: Int = 1,
        maxNodes: Int = 20_000,
    ): Int {
        val reference = transformed(gapl, before)
        val candidate = transformed(gapl, after)
        assertEquals(reference.map { it.invocation }.toSet(), candidate.map { it.invocation }.toSet())

        // Unflattened, only the roots of the call graph: every other module is simulated inside one.
        val called = reference.flatMap { m -> m.getBodyNodes().filterIsInstance<ModuleInvocationNode>().map { it.invocation } }.toSet()
        val tops = reference.filter { it.invocation !in called && it.getNodes().size <= maxNodes }
        tops.forEach { module ->
            val a = Engine.build(reference, module.invocation)
            val b = Engine.build(candidate, module.invocation)
            val random = Random(seed)
            for (cycle in 0 until cycles) {
                a.top.module.getInputNodes().forEach { input ->
                    val bits = input.outputWires().map { random.nextBoolean() }
                    a.top.module.getInputNode(input.name()).outputWires().zip(bits).forEach { (w, v) -> a.top.write(w, v) }
                    b.top.module.getInputNode(input.name()).outputWires().zip(bits).forEach { (w, v) -> b.top.write(w, v) }
                }
                // Random inputs soon break a stream's contract (a runt seq, say), which the simulator's checks
                // reject: from there on there is nothing to compare, but both must reject it alike.
                val rejected = runCatching { a.settle() }.exceptionOrNull()
                if (rejected != null) {
                    val also = runCatching { b.settle() }.exceptionOrNull()
                    assertEquals(rejected.message, also?.message, "${module.identifier()}: only the reference rejected cycle $cycle")
                    break
                }
                b.settle()
                a.top.module.getOutputNodes().forEach { output ->
                    val expected = output.inputWires().map { a.top.read(it) }
                    val actual = b.top.module.getOutputNode(output.name()).inputWires().map { b.top.read(it) }
                    assertEquals(expected, actual, "${module.identifier()}: output ${output.name()} differs at cycle $cycle")
                }
                val rejectedTick = runCatching { a.tick() }.exceptionOrNull()
                val alsoTick = runCatching { b.tick() }.exceptionOrNull()
                assertEquals(rejectedTick?.message, alsoTick?.message, "${module.identifier()}: cycle $cycle's tick")
                if (rejectedTick != null) break
            }
        }
        return tops.size
    }

    /** Every sim-test fixture's design: a corpus that exercises every combinator and handshake. */
    fun corpus(): List<Pair<String, String>> = File("../sim-test/tests").listFiles()!!
        .filter { File(it, "test.gapl").exists() }
        .sortedBy { it.name }
        .map { it.name to File(it, "test.gapl").readText() }
}
