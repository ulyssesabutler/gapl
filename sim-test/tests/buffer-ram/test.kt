package com.uabutler.simtest.tests.buffer_ram

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.buffer_ram.BufferRamSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * buffer_ram(D, n): an n-item FIFO in a RAM. A 64-item one carrying packets (`last` included), a one-item one before a
 * map, and a 5-item one feeding a 3-item one. Inputs have random gaps and outputs random back-pressure, often long
 * enough to fill the buffers; every output must be exactly its input's items, in order, nothing lost or duplicated.
 * With no gaps and no back-pressure, a buffer of three or more items passes one item a cycle.
 */
class BufferRamTest {

    private data class Beat(val value: Int, val last: Boolean)

    private fun bits(value: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), 8)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/buffer-ram/test.gapl").readText()
    }

    private class Source(val items: List<Beat>, val random: Random, val rate: Double) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < items.size && random.nextDouble() < rate
            return holding
        }
        fun current() = items.getOrElse(index) { Beat(0, false) }
        fun taken() { index++; holding = false }
    }

    /** Runs every input to the end; returns each output's items and the cycles taken. */
    private fun run(random: Random, count: Int, offerRate: Double, readyRate: () -> Double): Pair<Map<String, List<Beat>>, Int> {
        var left = 0
        val i = List(count) { k ->
            if (left == 0) left = random.nextInt(1, 7)
            left--
            Beat(random.nextInt(256), left == 0 || k == count - 1)
        }
        val j = List(count) { Beat(random.nextInt(256), false) }
        val k = List(count) { Beat(random.nextInt(256), false) }
        val expected = mapOf("o" to i, "p" to j.map { Beat((it.value + 1) and 0xFF, false) }, "q" to k)

        val sim = BufferRamSimulator(gaplSource())
        val sources = listOf(i, j, k).map { Source(it, random, offerRate) }
        val received = expected.keys.associateWith { mutableListOf<Beat>() }

        var cycles = 0
        while (received.values.any { it.size < count } && cycles < 20000) {
            val valid = sources.map { it.offer() }
            val (iSource, jSource, kSource) = sources
            sim.i = bits(iSource.current().value); sim.iValid = listOf(valid[0]); sim.iLast = listOf(iSource.current().last)
            sim.j = bits(jSource.current().value); sim.jValid = listOf(valid[1])
            sim.k = bits(kSource.current().value); sim.kValid = listOf(valid[2])
            val rate = readyRate()
            val ready = expected.keys.associateWith { random.nextDouble() < rate }
            sim.oReady = listOf(ready.getValue("o")); sim.pReady = listOf(ready.getValue("p")); sim.qReady = listOf(ready.getValue("q"))
            sim.settle()

            val outputs = mapOf(
                "o" to Triple(sim.oValid.single(), sim.o.toIntValue(), sim.oLast.single()),
                "p" to Triple(sim.pValid.single(), sim.p.toIntValue(), false),
                "q" to Triple(sim.qValid.single(), sim.q.toIntValue(), false),
            )
            outputs.forEach { (name, output) ->
                val (outValid, value, last) = output
                if (outValid && ready.getValue(name)) received.getValue(name) += Beat(value, last)
            }
            val taken = listOf(sim.iReady, sim.jReady, sim.kReady).mapIndexed { n, r -> valid[n] && r.single() }

            sim.tick()
            taken.forEachIndexed { n, t -> if (t) sources[n].taken() }
            cycles++
        }

        expected.forEach { (name, model) -> assertEquals(model, received.getValue(name), "output $name") }
        return received to cycles
    }

    @Test
    fun `items come out whole and in order under gaps and back-pressure`() {
        listOf(1, 2, 3, 4, 5).forEach { seed ->
            val random = Random(seed)
            // Back-pressure in long spells, so the deep buffer fills and drains.
            var cycle = 0
            run(random, 300, 0.7) { (cycle++ / 80).let { if (it % 2 == 0) 0.15 else 0.9 } }
        }
    }

    @Test
    fun `a buffer of n items takes n items while nothing leaves`() {
        val sim = BufferRamSimulator(gaplSource())
        sim.oReady = listOf(false); sim.pReady = listOf(false); sim.qReady = listOf(false)
        sim.iValid = listOf(true); sim.jValid = listOf(true); sim.kValid = listOf(true)
        sim.i = bits(1); sim.iLast = listOf(true); sim.j = bits(2); sim.k = bits(3)
        var takenI = 0; var takenJ = 0; var takenK = 0
        repeat(200) {
            sim.settle()
            if (sim.iReady.single()) takenI++
            if (sim.jReady.single()) takenJ++
            if (sim.kReady.single()) takenK++
            sim.tick()
        }
        assertEquals(listOf(64, 1, 5 + 3), listOf(takenI, takenJ, takenK))
    }

    @Test
    fun `a buffer of three or more items passes one item a cycle`() {
        val random = Random(9)
        val count = 400
        val sim = BufferRamSimulator(gaplSource())
        sim.oReady = listOf(true); sim.qReady = listOf(true); sim.pReady = listOf(true)
        sim.iValid = listOf(true); sim.kValid = listOf(true); sim.jValid = listOf(false)
        var takenI = 0; var takenK = 0; var gotO = 0; var gotQ = 0
        var cycles = 0
        while ((gotO < count || gotQ < count) && cycles < 4 * count) {
            sim.i = bits(random.nextInt(256)); sim.iLast = listOf(true)
            sim.k = bits(random.nextInt(256))
            sim.settle()
            if (sim.iReady.single()) takenI++
            if (sim.kReady.single()) takenK++
            if (sim.oValid.single()) gotO++
            if (sim.qValid.single()) gotQ++
            sim.tick()
            cycles++
        }
        // Two cycles through each buffer, then one item a cycle.
        assertTrue(cycles <= count + 6, "took $cycles cycles for $count items")
    }
}
