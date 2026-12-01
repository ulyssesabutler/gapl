package com.uabutler.simtest.tests.payload_xform

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simgen.generated.payload_xform.PayloadXformSimulator
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2's 3e exit test (type-system.md §1, 3e sub-steps): split -> transform -> recombine. Frames of 3 to 6
 * beats - the target applications' minimum is 3 - each last beat holding a random number of bytes, arrive with
 * random gaps; the output sees random `ready`. Each frame must come back the same shape - same beats, same keep,
 * `last` in the same place - with every lane from byte 42 on XORed with its keystream byte: payload beat j (the
 * payload realigned to start a beat) is XORed with a 32-bit state repeated across it, the state starting at 12345
 * each frame and stepping by 0x9E3779B9.
 */
class PayloadXformTest {

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/payload-xform/test.gapl").readText()
    }

    private data class Beat(val bytes: List<Int>, val keep: List<Boolean>, val last: Boolean)

    private fun dataBits(bytes: List<Int>) = bytes.flatMap { b -> (0 until 8).map { (b shr it) and 1 == 1 } }
    private fun bytesOf(bits: List<Boolean>) = bits.chunked(8).map { bitsToUnsignedBigInteger(it).toInt() }

    private fun keystreamByte(payloadLane: Int): Int {
        val state = (12345L + (payloadLane / 32) * 0x9E3779B9L) and 0xFFFFFFFFL
        return ((state shr (8 * (payloadLane % 4))) and 0xFF).toInt()
    }

    private fun run(seed: Int) {
        val random = Random(seed)
        val frames = List(12) {
            val length = 3 + random.nextInt(4)
            val valid = 1 + random.nextInt(32)
            List(length) { k -> Beat(List(32) { random.nextInt(256) }, List(32) { k < length - 1 || it < valid }, k == length - 1) }
        }
        val expected = frames.flatMap { f ->
            f.mapIndexed { k, beat ->
                beat.copy(bytes = beat.bytes.mapIndexed { l, b -> val lane = 32 * k + l; if (lane < 42) b else b xor keystreamByte(lane - 42) })
            }
        }

        val sim = PayloadXformSimulator(gaplSource())
        val beats = frames.flatten()
        val got = mutableListOf<Beat>()
        var next = 0
        var holding = false
        var cycles = 0
        while (got.size < expected.size && cycles < 20000) {
            if (!holding) holding = next < beats.size && random.nextDouble() < 0.7
            val beat = beats.getOrElse(next) { Beat(List(32) { 0 }, List(32) { false }, false) }
            sim.i = PayloadXformSimulator.I(data = dataBits(beat.bytes), keep = beat.keep)
            sim.iValid = listOf(holding); sim.iLast = listOf(beat.last)
            val ready = random.nextDouble() < 0.6
            sim.oReady = listOf(ready)
            sim.settle()

            if (sim.oValid.single() && ready) got += Beat(bytesOf(sim.o.data), sim.o.keep, sim.oLast.single())
            val taken = holding && sim.iReady.single()

            sim.tick()
            if (taken) { next++; holding = false }
            cycles++
        }

        assertEquals(expected, got, "frames (seed $seed)")
    }

    @Test
    fun `frames round-trip through split, transform and recombine, the same shape out as in`() {
        listOf(1, 2, 3, 4, 5).forEach(::run)
    }
}
