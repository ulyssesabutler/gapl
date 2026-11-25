package com.uabutler.simtest.tests.scan_stages

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.scan_stages.ScanStagesSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3d.5 (type-system.md §1, 3d design): scan_stages. Packets of two header beats and a body of 1 to
 * 6 beats, and one seed per packet on `t`, arrive independently with random gaps; `o` and `finals` see random
 * `ready`. The state starts at the packet's seed, h0 xors itself in, h1 adds itself, and the body's own scan -
 * seeded with what the headers left - runs a sum over it, handing its final state back as the packet's. Every
 * output must equal the model's, and every seed must be consumed exactly once per packet.
 */
class ScanStagesTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/scan-stages/test.gapl").readText()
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

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(20) { List(2 + 1 + random.nextInt(6)) { random.nextInt(65536) } }
        val seeds = packets.map { random.nextInt(65536) }

        val outs = mutableListOf<Beat>()
        val finals = mutableListOf<Int>()
        packets.forEachIndexed { n, p ->
            var state = seeds[n] xor p[0]
            state = (state + p[1]) and 0xFFFF
            outs += Beat(p[0], false)
            outs += Beat(p[1], false)
            p.drop(2).forEachIndexed { k, v ->
                state = (state + v) and 0xFFFF
                outs += Beat(state, k == p.size - 3)
            }
            finals += state
        }

        val sim = ScanStagesSimulator(gaplSource())
        val i = Source(packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }, random)
        val t = Source(seeds.map { Beat(it, false) }, random)
        val gotOuts = mutableListOf<Beat>()
        val gotFinals = mutableListOf<Int>()
        var cycles = 0
        while ((gotOuts.size < outs.size || gotFinals.size < finals.size) && cycles < 20000) {
            val iValid = i.offer()
            val tValid = t.offer()
            sim.i = ScanStagesSimulator.I(data = bits(i.current().value, 16)); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.t = ScanStagesSimulator.T(data = bits(t.current().value, 16)); sim.tValid = listOf(tValid)
            val oReady = random.nextDouble() < 0.6
            val finalsReady = random.nextDouble() < 0.6
            sim.oReady = listOf(oReady); sim.finalsReady = listOf(finalsReady)
            sim.settle()

            if (sim.oValid.single() && oReady) gotOuts += Beat(sim.o.data.toIntValue(), sim.oLast.single())
            if (sim.finalsValid.single() && finalsReady) gotFinals += sim.finals.data.toIntValue()
            val iTaken = iValid && sim.iReady.single()
            val tTaken = tValid && sim.tReady.single()

            sim.tick()
            if (iTaken) i.taken()
            if (tTaken) t.taken()
            cycles++
        }

        assertEquals(outs, gotOuts, "o (seed $seed)")
        assertEquals(finals, gotFinals, "finals (seed $seed)")
        assertEquals(seeds.size, t.index, "every seed consumed exactly once per packet (seed $seed)")
    }

    @Test
    fun `scan_stages carries state through every stage, under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
