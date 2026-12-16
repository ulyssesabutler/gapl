package com.uabutler.simtest.tests.channel_arrays

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.channel_arrays.ChannelArraysSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Channel arrays (type-system.md §1, "channel arrays"): each element of `a[3]` is its own channel, with its own
 * handshake (`a_0` / `a_0Valid` / `a_0Ready` in the wrapper; `a$0`, `a$0$$valid` in the IR). Each input is a
 * source with random gaps that holds an item until it is taken, each output a sink whose ready drops at random,
 * and every output must receive exactly the model's sequence - the elements independent, nothing lost or
 * reordered.
 */
class ChannelArraysTest {

    private fun bits(value: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), 8)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/channel-arrays/test.gapl").readText()
    }

    private class Source(val items: List<Int>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < items.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = items.getOrElse(index) { 0 }
        fun taken() { index++; holding = false }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val count = 40
        val items = List(3) { List(count) { random.nextInt(256) } }
        val expected = mapOf(
            "x0" to items[0].map { (it + 1) and 0xFF },
            "x1" to items[1].map { it xor 0xFF },
            "s" to items[2].map { (it + 1) and 0xFF },
        )

        val sim = ChannelArraysSimulator(gaplSource())
        val sources = items.map { Source(it, random) }
        val received = expected.keys.associateWith { mutableListOf<Int>() }

        var cycles = 0
        while (received.values.any { it.size < count } && cycles < 5000) {
            val valid = sources.map { it.offer() }
            sim.a_0 = bits(sources[0].current()); sim.a_0Valid = listOf(valid[0])
            sim.a_1 = bits(sources[1].current()); sim.a_1Valid = listOf(valid[1])
            sim.a_2 = bits(sources[2].current()); sim.a_2Valid = listOf(valid[2])
            val ready = expected.keys.associateWith { random.nextDouble() < 0.6 }
            sim.x_0Ready = listOf(ready.getValue("x0"))
            sim.x_1Ready = listOf(ready.getValue("x1"))
            sim.sReady = listOf(ready.getValue("s"))
            sim.settle()

            val outputs = mapOf(
                "x0" to (sim.x_0Valid.single() to sim.x_0),
                "x1" to (sim.x_1Valid.single() to sim.x_1),
                "s" to (sim.sValid.single() to sim.s),
            )
            outputs.forEach { (name, output) ->
                val (outValid, data) = output
                if (outValid && ready.getValue(name)) received.getValue(name) += data.toIntValue()
            }
            val taken = listOf(sim.a_0Ready, sim.a_1Ready, sim.a_2Ready).mapIndexed { k, r -> valid[k] && r.single() }

            sim.tick()
            taken.forEachIndexed { k, t -> if (t) sources[k].taken() }
            cycles++
        }

        expected.forEach { (name, model) -> assertEquals(model, received.getValue(name), "output $name (seed $seed)") }
    }

    @Test
    fun `each element of a channel array is its own channel`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
