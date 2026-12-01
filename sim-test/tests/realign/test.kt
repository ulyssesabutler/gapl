package com.uabutler.simtest.tests.realign

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.realign.RealignSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3e.2 (type-system.md §1, 3e design): zip, take_front and drop_front, keep-agnostic. Frames of 3 to
 * 6 beats - 32 random bytes each, the last with a random number of them marked in `keep` - are decapsulated at
 * byte 14 (data and keep realigned separately and zipped back) and cut to their first 14 bytes; independently,
 * lifecycles of 4-byte vectors are shifted by one element. The model works on lanes, as the combinators do: every
 * output beat is the shifted lanes, zero-filled past the end, so a frame whose last beat holds 14 bytes or fewer
 * ends in a beat with no `keep` bits - that is trim_last's to remove (3e.3). Random gaps and backpressure throughout.
 */
class RealignTest {

    private fun List<Boolean>.toBig(): BigInteger = bitsToUnsignedBigInteger(this)

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/realign/test.gapl").readText()
    }

    // A beat as lanes: data bytes and keep bits, 32 of each.
    private data class Beat(val bytes: List<Int>, val keep: List<Boolean>, val last: Boolean)
    private data class Vec(val bytes: List<Int>, val last: Boolean)

    private fun dataBits(bytes: List<Int>) = bytes.flatMap { b -> (0 until 8).map { (b shr it) and 1 == 1 } }
    private fun bytesOf(bits: List<Boolean>) = bits.chunked(8).map { it.toBig().toInt() }

    // The lanes of a frame, shifted down by `drop` and cut to `beats` beats, zero-filled past the end.
    private fun <T> realigned(lanes: List<T>, zero: T, width: Int, drop: Int, beats: Int): List<List<T>> {
        val shifted = lanes.drop(drop) + List(beats * width) { zero }
        return (0 until beats).map { shifted.subList(it * width, it * width + width) }
    }

    /** A source that may only withdraw valid once its item has been taken. */
    private class Source<T>(val items: List<T>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < items.size && random.nextDouble() < 0.7
            return holding
        }
        fun current(): T? = items.getOrNull(index)
        fun taken() { index++; holding = false }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val frames = List(12) {
            val length = 3 + random.nextInt(4)
            val valid = 1 + random.nextInt(32)                                  // bytes in the last beat
            List(length) { k -> Beat(List(32) { random.nextInt(256) }, List(32) { k < length - 1 || it < valid }, k == length - 1) }
        }
        val vectors = List(15) { List(1 + random.nextInt(4)) { List(4) { random.nextInt(256) } } }

        val payloads = frames.flatMap { f ->
            val data = realigned(f.flatMap { it.bytes }, 0, 32, 14, f.size)
            val keep = realigned(f.flatMap { it.keep }, false, 32, 14, f.size)
            data.indices.map { Beat(data[it], keep[it], it == f.lastIndex) }
        }
        val headers = frames.map { f -> Beat(f[0].bytes.take(14) + List(18) { 0 }, f[0].keep.take(14) + List(18) { false }, true) }
        val shiftedVectors = vectors.flatMap { lifecycle ->
            realigned(lifecycle.flatten(), 0, 4, 1, lifecycle.size).mapIndexed { k, v -> Vec(v, k == lifecycle.lastIndex) }
        }

        val sim = RealignSimulator(gaplSource())
        val i = Source(frames.flatten(), random)
        val v = Source(vectors.flatMap { l -> l.mapIndexed { k, b -> Vec(b, k == l.lastIndex) } }, random)
        val gotPayloads = mutableListOf<Beat>()
        val gotHeaders = mutableListOf<Beat>()
        val gotVectors = mutableListOf<Vec>()
        var cycles = 0
        while ((gotPayloads.size < payloads.size || gotHeaders.size < headers.size || gotVectors.size < shiftedVectors.size) && cycles < 20000) {
            val iValid = i.offer()
            val vValid = v.offer()
            val beat = i.current() ?: Beat(List(32) { 0 }, List(32) { false }, false)
            sim.i = RealignSimulator.I(data = dataBits(beat.bytes), keep = beat.keep)
            sim.iValid = listOf(iValid); sim.iLast = listOf(beat.last)
            val vec = v.current() ?: Vec(List(4) { 0 }, false)
            sim.v = dataBits(vec.bytes)                                   // a byte[4] port is 32 bits, lane 0 first
            sim.vValid = listOf(vValid); sim.vLast = listOf(vec.last)
            val ready = List(3) { random.nextDouble() < 0.6 }
            sim.payloadReady = listOf(ready[0]); sim.headerReady = listOf(ready[1]); sim.wReady = listOf(ready[2])
            sim.settle()

            if (sim.payloadValid.single() && ready[0]) gotPayloads += Beat(bytesOf(sim.payload.data), sim.payload.keep, sim.payloadLast.single())
            if (sim.headerValid.single() && ready[1]) gotHeaders += Beat(bytesOf(sim.header.data), sim.header.keep, sim.headerLast.single())
            if (sim.wValid.single() && ready[2]) gotVectors += Vec(bytesOf(sim.w), sim.wLast.single())
            val iTaken = iValid && sim.iReady.single()
            val vTaken = vValid && sim.vReady.single()

            sim.tick()
            if (iTaken) i.taken()
            if (vTaken) v.taken()
            cycles++
        }

        assertEquals(payloads, gotPayloads, "payloads (seed $seed)")
        assertEquals(headers, gotHeaders, "headers (seed $seed)")
        assertEquals(shiftedVectors, gotVectors, "byte vectors (seed $seed)")
    }

    @Test
    fun `drop_front, take_front and zip realign lane by lane under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
