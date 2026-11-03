package com.uabutler.simtest.tests.nested_streams

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.nested_streams.NestedStreamsSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3c.3 (type-system.md §1, 3c design): map_lifecycles over a nested stream under @valid. Packets
 * of 1 to 4 groups of 1 to 4 words, with random gaps and junk on idle cycles. `iLast` is the packet's flag
 * (depth 0) and `iLast1` the group's (depth 1). The lifted scan must reset per group and carry both flags; the
 * lifted fold must emit once per group with the packet flag on the packet's final group.
 */
class NestedStreamsTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/nested-streams/test.gapl").readText()
    }

    private data class Beat(val value: Int, val packetLast: Boolean, val groupLast: Boolean)
    private data class Check(val value: Int, val packetLast: Boolean)

    private fun rotl1(x: Int) = ((x shl 1) or (x ushr 15)) and 0xFFFF

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(15) { List(1 + random.nextInt(4)) { List(1 + random.nextInt(4)) { random.nextInt(65536) } } }

        val beats = mutableListOf<Beat>()
        val sums = mutableListOf<Beat>()
        val checks = mutableListOf<Check>()
        packets.forEach { groups ->
            groups.forEachIndexed { g, group ->
                var s = 0
                group.forEachIndexed { k, v ->
                    val groupLast = k == group.lastIndex
                    val packetLast = groupLast && g == groups.lastIndex
                    beats += Beat(v, packetLast, groupLast)
                    s = (s + v) and 0xFFFF
                    sums += Beat(if (groupLast) s xor 0xFFFF else s, packetLast, groupLast)
                }
                checks += Check(group.fold(0) { a, v -> rotl1(a) xor v }, g == groups.lastIndex)
            }
        }

        val sim = NestedStreamsSimulator(gaplSource())
        sim.islandEnable = listOf(true)                          // the top level is never frozen
        val gotSums = mutableListOf<Beat>()
        val gotChecks = mutableListOf<Check>()
        var index = 0
        while (index < beats.size) {
            val valid = random.nextDouble() < 0.6
            val b = if (valid) beats[index] else Beat(random.nextInt(65536), random.nextBoolean(), random.nextBoolean())
            sim.i = bits(b.value, 16); sim.iValid = listOf(valid); sim.iLast = listOf(b.packetLast); sim.iLast1 = listOf(b.groupLast)
            sim.settle()
            if (sim.sumsValid.single()) gotSums += Beat(sim.sums.toIntValue(), sim.sumsLast.single(), sim.sumsLast1.single())
            if (sim.checksValid.single()) gotChecks += Check(sim.checks.toIntValue(), sim.checksLast.single())
            sim.tick()
            if (valid) index++
        }

        assertEquals(sums, gotSums, "sums (seed $seed)")
        assertEquals(checks, gotChecks, "checks (seed $seed)")
    }

    @Test
    fun `lifted scan and fold reset per group and carry the packet flag`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
