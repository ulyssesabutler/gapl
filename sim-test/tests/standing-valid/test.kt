package com.uabutler.simtest.tests.standing_valid

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.standing_valid.StandingValidSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3c.2: standing_scan under @valid — a sum over every beat ever, with random gaps and junk on
 * idle cycles. The accumulator must advance only on valid beats and never reset.
 */
class StandingValidTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/standing-valid/test.gapl").readText()
    }

    @Test
    fun `standing_scan sums every valid beat and never resets`() {
        for (seed in 1..5) {
            val random = Random(seed)
            val values = List(80) { random.nextInt(65536) }
            var total = 0
            val expected = values.map { total = (total + it) and 0xFFFF; total }

            val sim = StandingValidSimulator(gaplSource())
            sim.islandEnable = listOf(true)                      // the top level is never frozen
            val got = mutableListOf<Int>()
            var index = 0
            while (index < values.size) {
                val valid = random.nextDouble() < 0.6
                sim.i = bits(if (valid) values[index] else random.nextInt(65536), 16)
                sim.iValid = listOf(valid)
                sim.settle()
                if (sim.totalsValid.single()) got += sim.totals.toIntValue()
                sim.tick()
                if (valid) index++
            }
            assertEquals(expected, got, "seed $seed")
        }
    }
}
