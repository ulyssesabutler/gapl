package com.uabutler.simtest.tests.seeded

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.seeded.SeededSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3d.1 (type-system.md §1, 3d design): seeds are channels, and scan emits its final state. Five
 * independent sources with random gaps - packets of 1 to 8 beats on `i`, one seed per packet on each of `s` and
 * `t`, single beats on `j`, and one seed ever on `u` - and random `ready` on every output. Each output's received
 * sequence must equal the model's: per-packet running sums from that packet's seed, the state at each packet's
 * end, a fold from that packet's other seed, and a standing sum from `u`'s one value.
 */
class SeededTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/seeded/test.gapl").readText()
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
        val sSeeds = packets.map { random.nextInt(65536) }
        val tSeeds = packets.map { random.nextInt(65536) }
        val iBeats = packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }
        val jBeats = List(60) { Beat(random.nextInt(65536), false) }
        val uSeed = random.nextInt(65536)

        val sums = mutableListOf<Beat>()
        val finals = mutableListOf<Int>()
        packets.forEachIndexed { n, p ->
            var s = sSeeds[n]
            p.forEachIndexed { k, v ->
                s = (s + v) and 0xFFFF
                sums += Beat(if (k == p.lastIndex) s xor 0xFFFF else s, k == p.lastIndex)
            }
            finals += s
        }
        val checks = packets.mapIndexed { n, p -> p.fold(tSeeds[n]) { a, v -> rotl1(a) xor v } }
        var total = uSeed
        val totals = jBeats.map { total = (total + it.value) and 0xFFFF; total }

        val sim = SeededSimulator(gaplSource())
        val i = Source(iBeats, random)
        val s = Source(sSeeds.map { Beat(it, false) }, random)
        val t = Source(tSeeds.map { Beat(it, false) }, random)
        val j = Source(jBeats, random)
        val u = Source(listOf(Beat(uSeed, false)), random)
        val gotSums = mutableListOf<Beat>()
        val gotFinals = mutableListOf<Int>()
        val gotChecks = mutableListOf<Int>()
        val gotTotals = mutableListOf<Int>()

        fun done() = gotSums.size >= sums.size && gotFinals.size >= finals.size && gotChecks.size >= checks.size && gotTotals.size >= totals.size
        var cycles = 0
        while (!done() && cycles < 20000) {
            val iValid = i.offer(); val sValid = s.offer(); val tValid = t.offer(); val jValid = j.offer(); val uValid = u.offer()
            sim.i = bits(i.current().value, 16); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.s = bits(s.current().value, 16); sim.sValid = listOf(sValid)
            sim.t = bits(t.current().value, 16); sim.tValid = listOf(tValid)
            sim.j = bits(j.current().value, 16); sim.jValid = listOf(jValid)
            sim.u = bits(u.current().value, 16); sim.uValid = listOf(uValid)
            val sumsReady = random.nextDouble() < 0.6
            val finalsReady = random.nextDouble() < 0.6
            val checkReady = random.nextDouble() < 0.6
            val totalsReady = random.nextDouble() < 0.6
            sim.sumsReady = listOf(sumsReady); sim.finalsReady = listOf(finalsReady)
            sim.checkReady = listOf(checkReady); sim.totalsReady = listOf(totalsReady)
            sim.settle()

            if (sim.sumsValid.single() && sumsReady) gotSums += Beat(sim.sums.toIntValue(), sim.sumsLast.single())
            if (sim.finalsValid.single() && finalsReady) gotFinals += sim.finals.toIntValue()
            if (sim.checkValid.single() && checkReady) gotChecks += sim.check.toIntValue()
            if (sim.totalsValid.single() && totalsReady) gotTotals += sim.totals.toIntValue()
            val taken = listOf(
                i to (iValid && sim.iReady.single()),
                s to (sValid && sim.sReady.single()),
                t to (tValid && sim.tReady.single()),
                j to (jValid && sim.jReady.single()),
                u to (uValid && sim.uReady.single()),
            )

            sim.tick()
            taken.forEach { (source, wasTaken) -> if (wasTaken) source.taken() }
            cycles++
        }

        assertEquals(sums, gotSums, "sums (seed $seed)")
        assertEquals(finals, gotFinals, "finals (seed $seed)")
        assertEquals(checks, gotChecks, "check (seed $seed)")
        assertEquals(totals, gotTotals, "totals (seed $seed)")
        assertEquals(sSeeds.size, s.index, "every scan seed consumed exactly once per packet (seed $seed)")
        assertEquals(tSeeds.size, t.index, "every fold seed consumed exactly once per packet (seed $seed)")
    }

    @Test
    fun `seeded scan, fold and standing_scan match the model under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
