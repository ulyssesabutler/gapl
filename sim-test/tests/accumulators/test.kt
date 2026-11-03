package com.uabutler.simtest.tests.accumulators

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.accumulators.AccumulatorsSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3c.2 (type-system.md §1, 3c design): scan, fold and standing_scan under @ready_valid. Two
 * independent sources with random gaps — packets of 1 to 8 beats on `i`, single beats on `j` — and random
 * `ready` on every output. Each output's received sequence must equal the model's: per-packet running sums
 * (reset at every packet, last beat inverted, `last` on the right beat), one order-sensitive fold per packet,
 * and a sum over `j` that never resets.
 */
class AccumulatorsTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/accumulators/test.gapl").readText()
    }

    private data class Beat(val value: Int, val last: Boolean)

    /** A source that may only withdraw valid once its beat has been taken. */
    private class Source(val beats: List<Beat>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < beats.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = beats.getOrElse(index) { Beat(0, false) }
        fun taken() { index++; holding = false }
    }

    private fun rotl1(x: Int) = ((x shl 1) or (x ushr 15)) and 0xFFFF

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(20) { List(1 + random.nextInt(8)) { random.nextInt(65536) } }
        val iBeats = packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }
        val jBeats = List(60) { Beat(random.nextInt(65536), false) }

        val sums = packets.flatMap { p ->
            var s = 0
            p.mapIndexed { k, v ->
                s = (s + v) and 0xFFFF
                Beat(if (k == p.lastIndex) s xor 0xFFFF else s, k == p.lastIndex)
            }
        }
        val checks = packets.map { p -> p.fold(0) { a, v -> rotl1(a) xor v } }
        var total = 0
        val totals = jBeats.map { total = (total + it.value) and 0xFFFF; total }

        val sim = AccumulatorsSimulator(gaplSource())
        val i = Source(iBeats, random)
        val j = Source(jBeats, random)
        val gotSums = mutableListOf<Beat>()
        val gotChecks = mutableListOf<Int>()
        val gotTotals = mutableListOf<Int>()

        var cycles = 0
        while ((gotSums.size < sums.size || gotChecks.size < checks.size || gotTotals.size < totals.size) && cycles < 20000) {
            val iValid = i.offer()
            val jValid = j.offer()
            sim.i = bits(i.current().value, 16); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.j = bits(j.current().value, 16); sim.jValid = listOf(jValid)
            val sumsReady = random.nextDouble() < 0.6
            val checkReady = random.nextDouble() < 0.6
            val totalsReady = random.nextDouble() < 0.6
            sim.sumsReady = listOf(sumsReady); sim.checkReady = listOf(checkReady); sim.totalsReady = listOf(totalsReady)
            sim.settle()

            if (sim.sumsValid.single() && sumsReady) gotSums += Beat(sim.sums.toIntValue(), sim.sumsLast.single())
            if (sim.checkValid.single() && checkReady) gotChecks += sim.check.toIntValue()
            if (sim.totalsValid.single() && totalsReady) gotTotals += sim.totals.toIntValue()
            val iTaken = iValid && sim.iReady.single()
            val jTaken = jValid && sim.jReady.single()

            sim.tick()
            if (iTaken) i.taken()
            if (jTaken) j.taken()
            cycles++
        }

        assertEquals(sums, gotSums, "sums (seed $seed)")
        assertEquals(checks, gotChecks, "check (seed $seed)")
        assertEquals(totals, gotTotals, "totals (seed $seed)")
    }

    @Test
    fun `scan, fold and standing_scan match the model under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
