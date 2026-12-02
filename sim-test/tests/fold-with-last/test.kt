package com.uabutler.simtest.tests.fold_with_last

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.fold_with_last.FoldWithLastSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * fold_with_last: a fold whose step also sees each beat's `last`. Packets of 1 to 8 beats on `i` and one seed per
 * packet on `t`, both with random gaps, and random `ready` on `check`. Each packet's result must equal the model's
 * fold, in which the last beat is inverted before it is mixed in - so a step that never saw `last` would differ on
 * every packet.
 */
class FoldWithLastTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/fold-with-last/test.gapl").readText()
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
        val seeds = packets.map { random.nextInt(65536) }
        val iBeats = packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }
        val checks = packets.mapIndexed { n, p ->
            p.foldIndexed(seeds[n]) { k, a, v -> rotl1(a) xor (if (k == p.lastIndex) v xor 0xFFFF else v) }
        }

        val sim = FoldWithLastSimulator(gaplSource())
        val i = Source(iBeats, random)
        val t = Source(seeds.map { Beat(it, false) }, random)
        val got = mutableListOf<Int>()

        var cycles = 0
        while (got.size < checks.size && cycles < 20000) {
            val iValid = i.offer(); val tValid = t.offer()
            sim.i = bits(i.current().value, 16); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.t = bits(t.current().value, 16); sim.tValid = listOf(tValid)
            val checkReady = random.nextDouble() < 0.6
            sim.checkReady = listOf(checkReady)
            sim.settle()

            if (sim.checkValid.single() && checkReady) got += sim.check.toIntValue()
            val iTaken = iValid && sim.iReady.single()
            val tTaken = tValid && sim.tReady.single()

            sim.tick()
            if (iTaken) i.taken()
            if (tTaken) t.taken()
            cycles++
        }

        assertEquals(checks, got, "check (seed $seed)")
        assertEquals(seeds.size, t.index, "every seed consumed exactly once per packet (seed $seed)")
    }

    @Test
    fun `fold_with_last matches the model under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
