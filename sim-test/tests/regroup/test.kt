package com.uabutler.simtest.tests.regroup

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.regroup.RegroupSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3e.4 (type-system.md §1, 3e design): regroup, gathering and scattering. Lifecycles of 1 to 7
 * two-byte beats are gathered in threes (the last group zero-filled) and, separately, gathered and scattered back
 * (so a lifecycle comes back padded to a multiple of three beats); lifecycles of 1 to 5 random 256-bit beats are
 * gathered in pairs into 512-bit blocks. Random gaps on both inputs, random backpressure on every output.
 */
class RegroupTest {

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/regroup/test.gapl").readText()
    }

    private data class Beat(val value: BigInteger, val last: Boolean)

    private fun bits(value: BigInteger, size: Int) = unsignedBigIntegerToBits(value, size)

    // Lifecycles of beats of `width` bits, gathered `k` to a beat: lane order is bit order, so a group is its beats
    // side by side, the first lowest.
    private fun gathered(lifecycles: List<List<BigInteger>>, width: Int, k: Int) = lifecycles.flatMap { l ->
        val groups = l.chunked(k)
        groups.mapIndexed { g, group ->
            Beat(group.foldIndexed(BigInteger.ZERO) { s, acc, v -> acc.or(v.shiftLeft(s * width)) }, g == groups.lastIndex)
        }
    }

    /** A source that may only withdraw valid once its beat has been taken. */
    private class Source(val beats: List<Beat>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < beats.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = beats.getOrElse(index) { Beat(BigInteger.ZERO, false) }
        fun taken() { index++; holding = false }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        fun word(bits: Int) = BigInteger(bits, java.util.Random(random.nextLong()))
        val small = List(15) { List(1 + random.nextInt(7)) { word(16) } }
        val wide = List(10) { List(1 + random.nextInt(5)) { word(256) } }

        val blocks = gathered(small, 16, 3)
        val back = small.flatMap { l ->
            val padded = l + List((3 - l.size % 3) % 3) { BigInteger.ZERO }
            padded.mapIndexed { k, v -> Beat(v, k == padded.lastIndex) }
        }
        val md5Blocks = gathered(wide, 256, 2)

        val sim = RegroupSimulator(gaplSource())
        val i = Source(small.flatMap { l -> l.mapIndexed { k, v -> Beat(v, k == l.lastIndex) } }, random)
        val j = Source(wide.flatMap { l -> l.mapIndexed { k, v -> Beat(v, k == l.lastIndex) } }, random)
        val got = List(3) { mutableListOf<Beat>() }
        val expected = listOf(blocks, back, md5Blocks)
        var cycles = 0
        while (got.indices.any { got[it].size < expected[it].size } && cycles < 20000) {
            val iValid = i.offer()
            val jValid = j.offer()
            sim.i = bits(i.current().value, 16); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.j = bits(j.current().value, 256); sim.jValid = listOf(jValid); sim.jLast = listOf(j.current().last)
            val ready = List(3) { random.nextDouble() < 0.6 }
            sim.blocksReady = listOf(ready[0]); sim.backReady = listOf(ready[1]); sim.md5_blocksReady = listOf(ready[2])
            sim.settle()

            if (sim.blocksValid.single() && ready[0]) got[0] += Beat(bitsToUnsignedBigInteger(sim.blocks), sim.blocksLast.single())
            if (sim.backValid.single() && ready[1]) got[1] += Beat(bitsToUnsignedBigInteger(sim.back), sim.backLast.single())
            if (sim.md5_blocksValid.single() && ready[2]) got[2] += Beat(bitsToUnsignedBigInteger(sim.md5_blocks), sim.md5_blocksLast.single())
            val iTaken = iValid && sim.iReady.single()
            val jTaken = jValid && sim.jReady.single()

            sim.tick()
            if (iTaken) i.taken()
            if (jTaken) j.taken()
            cycles++
        }

        assertEquals(blocks, got[0], "blocks (seed $seed)")
        assertEquals(back, got[1], "back (seed $seed)")
        assertEquals(md5Blocks, got[2], "md5 blocks (seed $seed)")
    }

    @Test
    fun `regroup gathers and scatters under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
