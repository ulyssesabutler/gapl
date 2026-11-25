package com.uabutler.simtest.tests.stages_valid

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simengine.instance.SimulationAssertionError
import com.uabutler.simgen.generated.stages_valid.StagesValidSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Layer 2, stage 3d.4 (type-system.md §1, 3d design): map_stages under @valid. Packets of two header beats and a
 * body of 1 to 6 beats arrive with random gaps; one map_stages rewrites each stage in kind (a bumped field, swapped
 * bytes, a running sum over the body, the body's `last` kept), another keeps the headers and folds the body into a
 * single beat, so its output stages change kind. Both outputs must equal the model's, beat for beat.
 */
class StagesValidTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/stages-valid/test.gapl").readText()
    }

    private data class Beat(val value: Int, val last: Boolean)

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(20) { List(2 + 1 + random.nextInt(6)) { random.nextInt(65536) } }
        val beats = packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }

        val rewritten = packets.flatMap { p ->
            val h0 = p[0]
            val h1 = p[1]
            var sum = 0
            listOf(Beat((h0 and 0xFF00) or ((h0 + 1) and 0xFF), false), Beat(((h1 and 0xFF) shl 8) or (h1 ushr 8), false)) +
                p.drop(2).mapIndexed { k, v -> sum = (sum + v) and 0xFFFF; Beat(sum, k == p.size - 3) }
        }
        val summaries = packets.flatMap { p -> listOf(p[0], p[1], p.drop(2).sum() and 0xFFFF) }

        val sim = StagesValidSimulator(gaplSource())
        sim.islandEnable = listOf(true)                          // the top level is never frozen
        val gotRewritten = mutableListOf<Beat>()
        val gotSummaries = mutableListOf<Int>()
        var next = 0
        var cycles = 0
        while ((next < beats.size || cycles < beats.size * 3) && cycles < 5000) {
            val valid = next < beats.size && random.nextDouble() < 0.7
            val beat = if (valid) beats[next] else Beat(random.nextInt(65536), random.nextBoolean())   // junk when idle
            sim.i = StagesValidSimulator.I(data = bits(beat.value, 16)); sim.iValid = listOf(valid); sim.iLast = listOf(beat.last)
            sim.settle()
            if (sim.oValid.single()) gotRewritten += Beat(sim.o.data.toIntValue(), sim.oLast.single())
            if (sim.sValid.single()) gotSummaries += sim.s.data.toIntValue()
            sim.tick()
            if (valid) next++
            cycles++
        }

        assertEquals(rewritten, gotRewritten, "rewritten (seed $seed)")
        assertEquals(summaries, gotSummaries, "summaries (seed $seed)")
    }

    @Test
    fun `map_stages rewrites each stage and folds one, under random gaps`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }

    @Test
    fun `a packet cut short before its body is a runt, which the simulator asserts`() {
        val sim = StagesValidSimulator(gaplSource())
        sim.islandEnable = listOf(true)
        val runt = listOf(Beat(0x0102, false), Beat(0x0304, true))   // `last` on h1: the body never comes
        val error = assertFailsWith<SimulationAssertionError> {
            runt.forEach { beat ->
                sim.i = StagesValidSimulator.I(data = bits(beat.value, 16)); sim.iValid = listOf(true); sim.iLast = listOf(beat.last)
                sim.tick()
            }
        }
        assertTrue("runt" in error.message!!, error.message)
    }
}
