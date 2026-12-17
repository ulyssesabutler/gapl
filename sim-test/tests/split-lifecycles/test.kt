package com.uabutler.simtest.tests.split_lifecycles

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.split_lifecycles.SplitLifecyclesSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * split_lifecycles / join_lifecycles (type-system.md, "`dispatch` and `collect`"): lifecycles handed to lanes in turn,
 * each lane doing its own chained work, and taken back in the order they arrived. Packets of one to six beats over a
 * never-ending run (three lanes, each lane's function over the whole run), over a top-level stream (two lanes, each
 * lane the per-packet function), and single beats (two lanes of different latencies). Inputs have random gaps,
 * outputs random back-pressure; every output must be exactly the model's sequence, `last` included - each packet's
 * running mix, in input order, nothing lost, duplicated or reordered.
 */
class SplitLifecyclesTest {

    private data class Beat(val value: Int, val last: Boolean)

    private fun bits(value: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), 8)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/split-lifecycles/test.gapl").readText()
    }

    private class Source(val items: List<Beat>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < items.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = items.getOrElse(index) { Beat(0, false) }
        fun taken() { index++; holding = false }
    }

    private fun packets(random: Random, count: Int): List<Beat> {
        var left = 0
        return List(count) { k ->
            if (left == 0) left = random.nextInt(1, 7)
            left--
            Beat(random.nextInt(256), left == 0 || k == count - 1)
        }
    }

    private fun mix(b: Int, a: Int) = ((((b + a) and 0xFF) + b) and 0xFF) xor a

    // Each packet's running mix, from zero.
    private fun running(beats: List<Beat>): List<Beat> {
        var state = 0
        return beats.map { beat ->
            state = mix(beat.value, state)
            Beat(state, beat.last).also { if (beat.last) state = 0 }
        }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val count = 120
        val i = packets(random, count)
        val s = packets(random, count)
        val j = List(count) { Beat(random.nextInt(256), false) }
        val expected = mapOf(
            "o" to running(i),
            "so" to running(s),
            "k" to j.map { Beat((it.value + 1) and 0xFF, false) },
        )

        val sim = SplitLifecyclesSimulator(gaplSource())
        val sources = listOf(i, s, j).map { Source(it, random) }
        val received = expected.keys.associateWith { mutableListOf<Beat>() }

        var cycles = 0
        while (received.values.any { it.size < count } && cycles < 20000) {
            val valid = sources.map { it.offer() }
            val (iSource, sSource, jSource) = sources
            sim.i = bits(iSource.current().value); sim.iValid = listOf(valid[0]); sim.iLast = listOf(iSource.current().last)
            sim.s = bits(sSource.current().value); sim.sValid = listOf(valid[1]); sim.sLast = listOf(sSource.current().last)
            sim.j = bits(jSource.current().value); sim.jValid = listOf(valid[2])
            val ready = expected.keys.associateWith { random.nextDouble() < 0.6 }
            sim.oReady = listOf(ready.getValue("o")); sim.soReady = listOf(ready.getValue("so")); sim.kReady = listOf(ready.getValue("k"))
            sim.settle()

            val outputs = mapOf(
                "o" to Triple(sim.oValid.single(), sim.o.toIntValue(), sim.oLast.single()),
                "so" to Triple(sim.soValid.single(), sim.so.toIntValue(), sim.soLast.single()),
                "k" to Triple(sim.kValid.single(), sim.k.toIntValue(), false),
            )
            outputs.forEach { (name, output) ->
                val (outValid, value, last) = output
                if (outValid && ready.getValue(name)) received.getValue(name) += Beat(value, last)
            }
            val taken = listOf(sim.iReady, sim.sReady, sim.jReady).mapIndexed { k, r -> valid[k] && r.single() }

            sim.tick()
            taken.forEachIndexed { k, t -> if (t) sources[k].taken() }
            cycles++
        }

        expected.forEach { (name, model) -> assertEquals(model, received.getValue(name), "output $name (seed $seed)") }
    }

    @Test
    fun `lifecycles handed to lanes in turn come back whole and in order`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
