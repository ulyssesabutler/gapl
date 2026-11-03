package com.uabutler.simtest.tests.accumulators_valid

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.accumulators_valid.AccumulatorsValidSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3c.2 (type-system.md §1, 3c design): scan and fold under @valid. Packets of 1 to 8 beats
 * with random gaps between beats; with no `ready`, every output beat is taken the cycle it is valid. The scan
 * must reset at every packet and carry `last`; the fold must emit exactly once per packet.
 */
class AccumulatorsValidTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/accumulators-valid/test.gapl").readText()
    }

    private data class Beat(val value: Int, val last: Boolean)

    private fun rotl1(x: Int) = ((x shl 1) or (x ushr 15)) and 0xFFFF

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(20) { List(1 + random.nextInt(8)) { random.nextInt(65536) } }
        val beats = packets.flatMap { p -> p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) } }

        val sums = packets.flatMap { p ->
            var s = 0
            p.mapIndexed { k, v ->
                s = (s + v) and 0xFFFF
                Beat(if (k == p.lastIndex) s xor 0xFFFF else s, k == p.lastIndex)
            }
        }
        val checks = packets.map { p -> p.fold(0) { a, v -> rotl1(a) xor v } }

        val sim = AccumulatorsValidSimulator(gaplSource())
        sim.islandEnable = listOf(true)                          // the top level is never frozen
        val gotSums = mutableListOf<Beat>()
        val gotChecks = mutableListOf<Int>()

        var index = 0
        while (index < beats.size) {
            val valid = random.nextDouble() < 0.6
            val beat = if (valid) beats[index] else Beat(random.nextInt(65536), random.nextBoolean())   // junk when idle
            sim.i = bits(beat.value, 16); sim.iValid = listOf(valid); sim.iLast = listOf(beat.last)
            sim.settle()
            if (sim.sumsValid.single()) gotSums += Beat(sim.sums.toIntValue(), sim.sumsLast.single())
            if (sim.checkValid.single()) gotChecks += sim.check.toIntValue()
            sim.tick()
            if (valid) index++
        }

        assertEquals(sums, gotSums, "sums (seed $seed)")
        assertEquals(checks, gotChecks, "check (seed $seed)")
    }

    @Test
    fun `scan and fold match the model under random gaps, ignoring idle-cycle junk`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
