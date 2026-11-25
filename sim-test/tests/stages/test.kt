package com.uabutler.simtest.tests.stages

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.stages.StagesSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3d.4 (type-system.md §1, 3d design): map_stages under @ready_valid. Packets of two header beats
 * and a body of 1 to 6 beats arrive with random gaps, forked to two map_stages - one rewriting each stage in kind
 * (a bumped field, swapped bytes, a running sum over the body, the body's `last` kept), one keeping the headers
 * and folding the body into a single beat - with random `ready` on both outputs. Both must equal the model's.
 */
class StagesTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/stages/test.gapl").readText()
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

        val sim = StagesSimulator(gaplSource())
        val gotRewritten = mutableListOf<Beat>()
        val gotSummaries = mutableListOf<Int>()
        var next = 0
        var holding = false
        var cycles = 0
        while ((gotRewritten.size < rewritten.size || gotSummaries.size < summaries.size) && cycles < 20000) {
            if (!holding) holding = next < beats.size && random.nextDouble() < 0.7
            val beat = beats.getOrElse(next) { Beat(0, false) }
            sim.i = StagesSimulator.I(data = bits(beat.value, 16)); sim.iValid = listOf(holding); sim.iLast = listOf(beat.last)
            val oReady = random.nextDouble() < 0.6
            val sReady = random.nextDouble() < 0.6
            sim.oReady = listOf(oReady); sim.sReady = listOf(sReady)
            sim.settle()

            if (sim.oValid.single() && oReady) gotRewritten += Beat(sim.o.data.toIntValue(), sim.oLast.single())
            if (sim.sValid.single() && sReady) gotSummaries += sim.s.data.toIntValue()
            val taken = holding && sim.iReady.single()

            sim.tick()
            if (taken) { next++; holding = false }
            cycles++
        }

        assertEquals(rewritten, gotRewritten, "rewritten (seed $seed)")
        assertEquals(summaries, gotSummaries, "summaries (seed $seed)")
    }

    @Test
    fun `map_stages rewrites each stage and folds one, under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
