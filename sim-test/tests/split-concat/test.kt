package com.uabutler.simtest.tests.split_concat

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.split_concat.SplitConcatSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3e.1 (type-system.md §1, 3e design): split, concat, to_stream and buffer under @ready_valid.
 * Packets of two header beats and a body of 1 to 6 beats arrive with random gaps and are forked three ways:
 * decapsulated (the bodies alone, `last` kept), round-tripped (split, h1's bytes swapped, concatenated again), and
 * keyed (h0 and h1 split apart, then joined, h0 waiting in a one-item buffer, each key a one-beat stream through
 * to_stream). Separately, headers and bodies arriving on three independent channels, each with its own random gaps,
 * are concatenated into packets. Every output sees random `ready` and must equal the model's.
 */
class SplitConcatTest {

    private fun bits(value: Int, size: Int): List<Boolean> = unsignedBigIntegerToBits(BigInteger.valueOf(value.toLong()), size)

    private fun List<Boolean>.toIntValue(): Int = bitsToUnsignedBigInteger(this).toInt()

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/split-concat/test.gapl").readText()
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

    private fun packetBeats(p: List<Int>) = p.mapIndexed { k, v -> Beat(v, k == p.lastIndex) }
    private fun bodyBeats(p: List<Int>) = p.drop(2).mapIndexed { k, v -> Beat(v, k == p.size - 3) }

    private fun run(seed: Int) {
        val random = Random(seed)
        val packets = List(20) { List(2 + 1 + random.nextInt(6)) { random.nextInt(65536) } }
        val wrapped = List(20) { List(2 + 1 + random.nextInt(6)) { random.nextInt(65536) } }

        val outs = packets.flatMap { p -> listOf(Beat(p[0], false), Beat(((p[1] and 0xFF) shl 8) or (p[1] ushr 8), false)) + bodyBeats(p) }
        val bodies = packets.flatMap(::bodyBeats)
        val keys = packets.map { p -> Beat((p[0] and 0xFF) or ((p[1] and 0xFF) shl 8), true) }   // to_stream: `last` on every key
        val ws = wrapped.flatMap(::packetBeats)

        val sim = SplitConcatSimulator(gaplSource())
        val i = Source(packets.flatMap(::packetBeats), random)
        val x = Source(wrapped.map { Beat(it[0], false) }, random)
        val y = Source(wrapped.map { Beat(it[1], false) }, random)
        val z = Source(wrapped.flatMap(::bodyBeats), random)
        val got = List(4) { mutableListOf<Beat>() }
        val expected = listOf(outs, bodies, keys, ws)
        var cycles = 0
        while (got.indices.any { got[it].size < expected[it].size } && cycles < 20000) {
            val iValid = i.offer(); val xValid = x.offer(); val yValid = y.offer(); val zValid = z.offer()
            sim.i = SplitConcatSimulator.I(data = bits(i.current().value, 16)); sim.iValid = listOf(iValid); sim.iLast = listOf(i.current().last)
            sim.x = SplitConcatSimulator.X(kind = bits(x.current().value and 0xFF, 8), len = bits(x.current().value ushr 8, 8)); sim.xValid = listOf(xValid)
            sim.y = SplitConcatSimulator.Y(a = bits(y.current().value and 0xFF, 8), b = bits(y.current().value ushr 8, 8)); sim.yValid = listOf(yValid)
            sim.z = SplitConcatSimulator.Z(data = bits(z.current().value, 16)); sim.zValid = listOf(zValid); sim.zLast = listOf(z.current().last)
            val ready = List(4) { random.nextDouble() < 0.6 }
            sim.oReady = listOf(ready[0]); sim.bodiesReady = listOf(ready[1]); sim.keysReady = listOf(ready[2]); sim.wReady = listOf(ready[3])
            sim.settle()

            if (sim.oValid.single() && ready[0]) got[0] += Beat(sim.o.data.toIntValue(), sim.oLast.single())
            if (sim.bodiesValid.single() && ready[1]) got[1] += Beat(sim.bodies.data.toIntValue(), sim.bodiesLast.single())
            if (sim.keysValid.single() && ready[2]) got[2] += Beat(sim.keys.data.toIntValue(), sim.keysLast.single())
            if (sim.wValid.single() && ready[3]) got[3] += Beat(sim.w.data.toIntValue(), sim.wLast.single())
            val taken = listOf(
                i to (iValid && sim.iReady.single()),
                x to (xValid && sim.xReady.single()),
                y to (yValid && sim.yReady.single()),
                z to (zValid && sim.zReady.single()),
            )

            sim.tick()
            taken.forEach { (source, wasTaken) -> if (wasTaken) source.taken() }
            cycles++
        }

        assertEquals(outs, got[0], "round trip (seed $seed)")
        assertEquals(bodies, got[1], "bodies (seed $seed)")
        assertEquals(keys, got[2], "keys (seed $seed)")
        assertEquals(ws, got[3], "encapsulated from independent channels (seed $seed)")
    }

    @Test
    fun `split, concat, to_stream and buffer match the model under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
