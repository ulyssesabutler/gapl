package com.uabutler.simtest.tests.split_join

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.split_join.SplitJoinSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The split / join family's side-by-side members (type-system.md, "variable port counts live only in a family of
 * splits and joins"): `split_fields_eager` / `_lazy` and `join_fields` over a record of two bytes, `split_elements_eager`
 * / `_lazy` and `join_elements` over four bytes, each split taken apart onto paths of different latencies and joined
 * back. Every input is a source with random gaps that holds an item until it is taken, every output a sink whose
 * ready drops at random; every output must receive exactly the model's sequence, `last` included - nothing lost,
 * duplicated or reordered, the parts of one item never mixed with another's.
 */
class SplitJoinTest {

    private data class Beat(val value: Long, val last: Boolean)

    private fun bits(value: Long, width: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value), width)

    private fun List<Boolean>.toLongValue(): Long = bitsToUnsignedBigInteger(this).toLong()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/split-join/test.gapl").readText()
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

    // Packets of one to four beats, the last flagged; or single beats, never flagged.
    private fun beats(random: Random, count: Int, width: Int, packets: Boolean): List<Beat> {
        var left = 0
        return List(count) { k ->
            if (left == 0) left = random.nextInt(1, 5)
            left--
            Beat(random.nextLong(1L shl width), packets && (left == 0 || k == count - 1))
        }
    }

    private fun bytes(value: Long) = List(4) { k -> (value ushr (8 * k)) and 0xFF }
    private fun word(bytes: List<Long>) = bytes.foldIndexed(0L) { k, acc, b -> acc or ((b and 0xFF) shl (8 * k)) }

    private fun run(seed: Int) {
        val random = Random(seed)
        val count = 60
        val f = beats(random, count, 16, packets = true)
        val g = beats(random, count, 16, packets = false)
        val e = beats(random, count, 32, packets = true)
        val h = beats(random, count, 32, packets = false)
        // a is the record's low byte, b its high byte.
        val expected = mapOf(
            "fo" to f.map { Beat((((it.value and 0xFF) + 1) and 0xFF) or (((it.value ushr 8) xor 0xFF) shl 8), it.last) },
            "go" to g.map { Beat((((it.value and 0xFF) + 1) and 0xFF) or ((it.value ushr 8) shl 8), it.last) },
            "eo" to e.map { Beat(word(bytes(it.value).map { b -> (b + 1) and 0xFF }), it.last) },
            "ho" to h.map { beat -> Beat(word(bytes(beat.value).mapIndexed { k, b -> if (k == 3) ((b + 1) and 0xFF) xor 0xFF else b }), beat.last) },
        )

        val sim = SplitJoinSimulator(gaplSource())
        val sources = listOf(f, g, e, h).map { Source(it, random) }
        val received = expected.keys.associateWith { mutableListOf<Beat>() }

        var cycles = 0
        while (received.values.any { it.size < count } && cycles < 10000) {
            val valid = sources.map { it.offer() }
            val (fs, gs, es, hs) = sources
            sim.f = SplitJoinSimulator.F(a = bits(fs.current().value and 0xFF, 8), b = bits(fs.current().value ushr 8, 8))
            sim.fValid = listOf(valid[0]); sim.fLast = listOf(fs.current().last)
            sim.g = SplitJoinSimulator.G(a = bits(gs.current().value and 0xFF, 8), b = bits(gs.current().value ushr 8, 8))
            sim.gValid = listOf(valid[1])
            sim.e = bits(es.current().value, 32); sim.eValid = listOf(valid[2]); sim.eLast = listOf(es.current().last)
            sim.h = bits(hs.current().value, 32); sim.hValid = listOf(valid[3])
            val ready = expected.keys.associateWith { random.nextDouble() < 0.6 }
            sim.foReady = listOf(ready.getValue("fo")); sim.goReady = listOf(ready.getValue("go"))
            sim.eoReady = listOf(ready.getValue("eo")); sim.hoReady = listOf(ready.getValue("ho"))
            sim.settle()

            fun record(a: List<Boolean>, b: List<Boolean>) = a.toLongValue() or (b.toLongValue() shl 8)
            val outputs = mapOf(
                "fo" to Triple(sim.foValid.single(), record(sim.fo.a, sim.fo.b), sim.foLast.single()),
                "go" to Triple(sim.goValid.single(), record(sim.go.a, sim.go.b), false),
                "eo" to Triple(sim.eoValid.single(), sim.eo.toLongValue(), sim.eoLast.single()),
                "ho" to Triple(sim.hoValid.single(), sim.ho.toLongValue(), false),
            )
            outputs.forEach { (name, output) ->
                val (outValid, value, last) = output
                if (outValid && ready.getValue(name)) received.getValue(name) += Beat(value, last)
            }
            val taken = listOf(sim.fReady, sim.gReady, sim.eReady, sim.hReady).mapIndexed { k, r -> valid[k] && r.single() }

            sim.tick()
            taken.forEachIndexed { k, t -> if (t) sources[k].taken() }
            cycles++
        }

        expected.forEach { (name, model) -> assertEquals(model, received.getValue(name), "output $name (seed $seed)") }
    }

    @Test
    fun `splitting a record or a vector and joining it back loses, duplicates and mixes nothing`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
