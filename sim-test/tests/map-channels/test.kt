package com.uabutler.simtest.tests.map_channels

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.map_channels.MapChannelsSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * map_channels (type-system.md §1, "channel arrays"; step 4) means c independent copies of F. Each lane of `i` is a
 * stream of packets and each lane of `o` must receive exactly its own packets' folds, and each lane of `k` its own
 * items incremented - under random input gaps and output back-pressure, every lane on its own schedule.
 */
class MapChannelsTest {

    private fun bits(value: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), 8)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/map-channels/test.gapl").readText()
    }

    private fun mix(b: Int, a: Int): Int {
        val t = (b + a) and 0xFF
        val u = (t + b) and 0xFF
        return u xor a
    }

    /** A source of beats, each with its `last`, that holds one until it is taken. */
    private class Source(val beats: List<Pair<Int, Boolean>>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < beats.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = beats.getOrElse(index) { 0 to false }
        fun taken() { index++; holding = false }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(3) { List(12) { List(1 + random.nextInt(5)) { random.nextInt(256) } } }
        val words = List(2) { List(30) { random.nextInt(256) } }
        val expected = packets.mapIndexed { lane, lanePackets -> "o$lane" to lanePackets.map { it.fold(0) { a, b -> mix(b, a) } } }.toMap() +
            words.mapIndexed { lane, items -> "k$lane" to items.map { (it + 1) and 0xFF } }.toMap()

        val sim = MapChannelsSimulator(gaplSource())
        val streams = packets.map { lanePackets -> Source(lanePackets.flatMap { p -> p.mapIndexed { n, b -> b to (n == p.size - 1) } }, random) }
        val singles = words.map { items -> Source(items.map { it to false }, random) }
        val received = expected.keys.associateWith { mutableListOf<Int>() }

        var cycles = 0
        while (received.any { (name, got) -> got.size < expected.getValue(name).size } && cycles < 10000) {
            val streamValid = streams.map { it.offer() }
            val singleValid = singles.map { it.offer() }
            sim.i_0 = bits(streams[0].current().first); sim.i_0Valid = listOf(streamValid[0]); sim.i_0Last = listOf(streams[0].current().second)
            sim.i_1 = bits(streams[1].current().first); sim.i_1Valid = listOf(streamValid[1]); sim.i_1Last = listOf(streams[1].current().second)
            sim.i_2 = bits(streams[2].current().first); sim.i_2Valid = listOf(streamValid[2]); sim.i_2Last = listOf(streams[2].current().second)
            sim.j_0 = bits(singles[0].current().first); sim.j_0Valid = listOf(singleValid[0])
            sim.j_1 = bits(singles[1].current().first); sim.j_1Valid = listOf(singleValid[1])
            val ready = expected.keys.associateWith { random.nextDouble() < 0.6 }
            sim.o_0Ready = listOf(ready.getValue("o0")); sim.o_1Ready = listOf(ready.getValue("o1")); sim.o_2Ready = listOf(ready.getValue("o2"))
            sim.k_0Ready = listOf(ready.getValue("k0")); sim.k_1Ready = listOf(ready.getValue("k1"))
            sim.settle()

            val outputs = mapOf(
                "o0" to (sim.o_0Valid.single() to sim.o_0), "o1" to (sim.o_1Valid.single() to sim.o_1),
                "o2" to (sim.o_2Valid.single() to sim.o_2), "k0" to (sim.k_0Valid.single() to sim.k_0),
                "k1" to (sim.k_1Valid.single() to sim.k_1),
            )
            outputs.forEach { (name, output) ->
                val (valid, data) = output
                if (valid && ready.getValue(name)) received.getValue(name) += data.toIntValue()
            }
            val streamTaken = listOf(sim.i_0Ready, sim.i_1Ready, sim.i_2Ready).mapIndexed { n, r -> streamValid[n] && r.single() }
            val singleTaken = listOf(sim.j_0Ready, sim.j_1Ready).mapIndexed { n, r -> singleValid[n] && r.single() }

            sim.tick()
            streamTaken.forEachIndexed { n, t -> if (t) streams[n].taken() }
            singleTaken.forEachIndexed { n, t -> if (t) singles[n].taken() }
            cycles++
        }

        expected.forEach { (name, model) -> assertEquals(model, received.getValue(name), "output $name (seed $seed)") }
    }

    @Test
    fun `each lane is an independent copy of F`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
