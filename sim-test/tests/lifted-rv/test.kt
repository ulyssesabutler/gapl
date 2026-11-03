package com.uabutler.simtest.tests.lifted_rv

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.lifted_rv.LiftedRvSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3c.3: a @valid per-packet function lifted over a @ready_valid channel (coercion C, marked on
 * map_lifecycles' argument). A source of packets with random gaps that holds each beat until accepted, and an
 * output whose ready drops at random: one value per packet, in order, nothing lost while the island is frozen.
 */
class LiftedRvTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/lifted-rv/test.gapl").readText()
    }

    private fun rotl1(x: Int) = ((x shl 1) or (x ushr 15)) and 0xFFFF

    @Test
    fun `one value per packet, in order, under random gaps and backpressure`() {
        for (seed in 1..5) {
            val random = Random(seed)
            val packets = List(25) { List(1 + random.nextInt(8)) { random.nextInt(65536) } }
            val beats = packets.flatMap { p -> p.mapIndexed { k, v -> v to (k == p.lastIndex) } }
            val expected = packets.map { p -> p.fold(0) { a, v -> rotl1(a) xor v } }

            val sim = LiftedRvSimulator(gaplSource())
            val got = mutableListOf<Int>()
            var index = 0
            var holding = false
            var cycles = 0
            while (got.size < expected.size && cycles < 10000) {
                if (!holding) holding = index < beats.size && random.nextDouble() < 0.7
                val (value, last) = beats.getOrElse(index) { 0 to false }
                sim.i = bits(value, 16); sim.iValid = listOf(holding); sim.iLast = listOf(last)
                val ready = random.nextDouble() < 0.5
                sim.oReady = listOf(ready)
                sim.settle()
                if (sim.oValid.single() && ready) got += sim.o.toIntValue()
                val taken = holding && sim.iReady.single()
                sim.tick()
                if (taken) { index++; holding = false }
                cycles++
            }
            assertEquals(expected, got, "seed $seed")
        }
    }
}
