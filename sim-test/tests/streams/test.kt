package com.uabutler.simtest.tests.streams

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.streams.StreamsSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3b (type-system.md, "3b design"): stream channels end to end. The input is a source of
 * packets of random length (1 to 8 beats) that offers beats with random gaps and, once it asserts valid,
 * holds the beat and its `last` until accepted; each output is a sink whose ready drops at random. Every
 * output's received (value, last) sequence must equal the model's, so beats are neither lost, duplicated nor
 * reordered, and `last` lands on exactly the final beat of each packet.
 *
 * The wrapper exposes i$$last as iLast, beside iValid / iReady.
 */
class StreamsTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/streams/test.gapl").readText()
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
        val beats = List(20) { List(1 + random.nextInt(8)) { random.nextInt(256) } }
            .flatMap { packet -> packet.mapIndexed { k, value -> Beat(value, k == packet.lastIndex) } }
        val m = beats.map { it.copy(value = (it.value + 1) and 0xFF) }
        val expected = mapOf(
            "a" to m.map { it.copy(value = (it.value + 1) and 0xFF) },
            "b" to m.map { it.copy(value = it.value xor 0xFF) },
            "c" to m,
            "d" to m,
        )

        val sim = StreamsSimulator(gaplSource())
        val source = Source(beats, random)
        val received = expected.keys.associateWith { mutableListOf<Beat>() }

        var cycles = 0
        while (received.values.any { it.size < beats.size } && cycles < 10000) {
            val valid = source.offer()
            sim.i = bits(source.current().value, 8)
            sim.iValid = listOf(valid)
            sim.iLast = listOf(source.current().last)
            val ready = expected.keys.associateWith { random.nextDouble() < 0.6 }
            sim.aReady = listOf(ready.getValue("a"))
            sim.bReady = listOf(ready.getValue("b"))
            sim.cReady = listOf(ready.getValue("c"))
            sim.dReady = listOf(ready.getValue("d"))
            sim.settle()

            // Transfers happen where valid and ready are both high at this clock edge.
            val outputs = mapOf(
                "a" to Triple(sim.aValid.single(), sim.a, sim.aLast.single()),
                "b" to Triple(sim.bValid.single(), sim.b, sim.bLast.single()),
                "c" to Triple(sim.cValid.single(), sim.c, sim.cLast.single()),
                "d" to Triple(sim.dValid.single(), sim.d, sim.dLast.single()),
            )
            outputs.forEach { (name, output) ->
                val (outValid, data, last) = output
                if (outValid && ready.getValue(name)) received.getValue(name) += Beat(data.toIntValue(), last)
            }
            val taken = valid && sim.iReady.single()

            sim.tick()
            if (taken) source.taken()
            cycles++
        }

        expected.forEach { (name, items) -> assertEquals(items, received.getValue(name), "output $name (seed $seed)") }
    }

    @Test
    fun `every output receives the model's beats, with last on each packet's final beat`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
