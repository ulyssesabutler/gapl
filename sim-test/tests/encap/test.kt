package com.uabutler.simtest.tests.encap

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simgen.generated.encap.EncapSimulator
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2, stage 3e.3 (type-system.md §1, 3e design): splice and trim_last. Header frames (1 or 2 beats), payload
 * frames (1 to 4 beats) and frames to decapsulate (1 to 5 beats) arrive on independent channels with random gaps,
 * every last beat holding a random number of bytes. `framed` must be each header's first 14 bytes followed by its
 * payload, `payload` each frame past byte 14 - both worked out on lanes, then with an all-empty last beat removed,
 * `last` moved back a beat. Random backpressure on both outputs.
 */
class EncapTest {

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/encap/test.gapl").readText()
    }

    private data class Beat(val bytes: List<Int>, val keep: List<Boolean>, val last: Boolean)

    private fun dataBits(bytes: List<Int>) = bytes.flatMap { b -> (0 until 8).map { (b shr it) and 1 == 1 } }
    private fun bytesOf(bits: List<Boolean>) = bits.chunked(8).map { bitsToUnsignedBigInteger(it).toInt() }

    private fun frame(random: Random, length: Int): List<Beat> {
        val valid = 1 + random.nextInt(32)
        return List(length) { k -> Beat(List(32) { random.nextInt(256) }, List(32) { k < length - 1 || it < valid }, k == length - 1) }
    }

    // Lanes into beats, zero-filled; then an empty last beat dropped, never a lifecycle's only one.
    private fun beats(bytes: List<Int>, keep: List<Boolean>): List<Beat> {
        val count = (bytes.size + 31) / 32
        val padded = bytes + List(count * 32 - bytes.size) { 0 }
        val paddedKeep = keep + List(count * 32 - keep.size) { false }
        var out = (0 until count).map { Beat(padded.subList(it * 32, it * 32 + 32), paddedKeep.subList(it * 32, it * 32 + 32), it == count - 1) }
        if (out.size > 1 && out.last().keep.none { it }) out = out.dropLast(1).let { it.dropLast(1) + it.last().copy(last = true) }
        return out
    }

    /** A source that may only withdraw valid once its beat has been taken. */
    private class Source(val beats: List<Beat>, val random: Random) {
        var index = 0
        var holding = false
        fun offer(): Boolean {
            if (!holding) holding = index < beats.size && random.nextDouble() < 0.7
            return holding
        }
        fun current() = beats.getOrElse(index) { Beat(List(32) { 0 }, List(32) { false }, false) }
        fun taken() { index++; holding = false }
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val headers = List(15) { frame(random, 1 + random.nextInt(2)) }
        val payloads = List(15) { frame(random, 1 + random.nextInt(4)) }
        val frames = List(15) { frame(random, 1 + random.nextInt(5)) }

        val framed = headers.zip(payloads).flatMap { (h, p) ->
            beats(h.flatMap { it.bytes }.take(14) + p.flatMap { it.bytes }, h.flatMap { it.keep }.take(14) + p.flatMap { it.keep })
        }
        val stripped = frames.flatMap { f ->
            val bytes = f.flatMap { it.bytes }.drop(14)
            val keep = f.flatMap { it.keep }.drop(14)
            beats(bytes + List(f.size * 32 - 14 - bytes.size) { 0 }, keep)
        }

        val sim = EncapSimulator(gaplSource())
        val h = Source(headers.flatten(), random)
        val p = Source(payloads.flatten(), random)
        val i = Source(frames.flatten(), random)
        val gotFramed = mutableListOf<Beat>()
        val gotStripped = mutableListOf<Beat>()
        var cycles = 0
        while ((gotFramed.size < framed.size || gotStripped.size < stripped.size) && cycles < 20000) {
            val offers = listOf(h, p, i).map { it.offer() }
            sim.h = EncapSimulator.H(data = dataBits(h.current().bytes), keep = h.current().keep); sim.hValid = listOf(offers[0]); sim.hLast = listOf(h.current().last)
            sim.p = EncapSimulator.P(data = dataBits(p.current().bytes), keep = p.current().keep); sim.pValid = listOf(offers[1]); sim.pLast = listOf(p.current().last)
            sim.i = EncapSimulator.I(data = dataBits(i.current().bytes), keep = i.current().keep); sim.iValid = listOf(offers[2]); sim.iLast = listOf(i.current().last)
            val framedReady = random.nextDouble() < 0.6
            val payloadReady = random.nextDouble() < 0.6
            sim.framedReady = listOf(framedReady); sim.payloadReady = listOf(payloadReady)
            sim.settle()

            if (sim.framedValid.single() && framedReady) gotFramed += Beat(bytesOf(sim.framed.data), sim.framed.keep, sim.framedLast.single())
            if (sim.payloadValid.single() && payloadReady) gotStripped += Beat(bytesOf(sim.payload.data), sim.payload.keep, sim.payloadLast.single())
            val taken = listOf(h to sim.hReady.single(), p to sim.pReady.single(), i to sim.iReady.single())
                .mapIndexed { k, (source, ready) -> source to (offers[k] && ready) }

            sim.tick()
            taken.forEach { (source, wasTaken) -> if (wasTaken) source.taken() }
            cycles++
        }

        assertEquals(framed, gotFramed, "encapsulated (seed $seed)")
        assertEquals(stripped, gotStripped, "decapsulated (seed $seed)")
    }

    @Test
    fun `splice and trim_last build and strip frames cleanly under random gaps and backpressure`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
