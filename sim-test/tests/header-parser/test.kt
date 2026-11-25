package com.uabutler.simtest.tests.header_parser

import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.generated.header_parser.HeaderParserSimulator
import java.io.File
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Layer 2's 3d exit test (type-system.md §1, 3d sub-steps): the fixed Ethernet + IPv4 header parser. Frames of 3
 * to 8 random 256-bit beats arrive with random gaps; `o` and `keys` see random `ready`. Every frame must come out
 * unchanged - data, keep and `last` - and every frame must yield its five-tuple, read from the bit offsets the views
 * name.
 */
class HeaderParserTest {

    private fun List<Boolean>.toBig(): BigInteger = bitsToUnsignedBigInteger(this)

    private fun gaplSource(): String {
        val root = System.getProperty("simTestRoot") ?: error("simTestRoot system property not set")
        return File(root, "tests/header-parser/test.gapl").readText()
    }

    private data class Beat(val data: BigInteger, val keep: BigInteger, val last: Boolean)
    private data class Key(val srcIp: Long, val dstIp: Long, val srcPort: Long, val dstPort: Long, val protocol: Long)

    private fun BigInteger.bits(from: Int, width: Int): Long = shiftRight(from).and(BigInteger.ONE.shiftLeft(width) - BigInteger.ONE).toLong()

    private fun keyOf(beat0: BigInteger, beat1: BigInteger) = Key(
        srcIp = beat0.bits(208, 32),
        dstIp = (beat0.bits(240, 16) shl 16) or beat1.bits(0, 16),
        srcPort = beat1.bits(16, 16),
        dstPort = beat1.bits(32, 16),
        protocol = beat0.bits(184, 8),
    )

    private fun run(seed: Int) {
        val random = Random(seed)
        fun word(bits: Int) = BigInteger(bits, java.util.Random(random.nextLong()))
        val frames = List(12) { List(3 + random.nextInt(6)) { word(256) } }
        val beats = frames.flatMap { f -> f.mapIndexed { k, d -> Beat(d, word(32), k == f.lastIndex) } }
        val keys = frames.map { keyOf(it[0], it[1]) }

        val sim = HeaderParserSimulator(gaplSource())
        val gotBeats = mutableListOf<Beat>()
        val gotKeys = mutableListOf<Key>()
        var next = 0
        var holding = false
        var cycles = 0
        while ((gotBeats.size < beats.size || gotKeys.size < keys.size) && cycles < 20000) {
            if (!holding) holding = next < beats.size && random.nextDouble() < 0.7
            val beat = beats.getOrElse(next) { Beat(BigInteger.ZERO, BigInteger.ZERO, false) }
            sim.i = HeaderParserSimulator.I(data = unsignedBigIntegerToBits(beat.data, 256), keep = unsignedBigIntegerToBits(beat.keep, 32))
            sim.iValid = listOf(holding); sim.iLast = listOf(beat.last)
            val oReady = random.nextDouble() < 0.6
            val keysReady = random.nextDouble() < 0.6
            sim.oReady = listOf(oReady); sim.keysReady = listOf(keysReady)
            sim.settle()

            if (sim.oValid.single() && oReady) gotBeats += Beat(sim.o.data.toBig(), sim.o.keep.toBig(), sim.oLast.single())
            if (sim.keysValid.single() && keysReady) {
                val k = sim.keys
                gotKeys += Key(k.src_ip.toBig().toLong(), k.dst_ip.toBig().toLong(), k.src_port.toBig().toLong(), k.dst_port.toBig().toLong(), k.protocol.toBig().toLong())
            }
            val taken = holding && sim.iReady.single()

            sim.tick()
            if (taken) { next++; holding = false }
            cycles++
        }

        assertEquals(beats, gotBeats, "frames (seed $seed)")
        assertEquals(keys, gotKeys, "keys (seed $seed)")
    }

    @Test
    fun `frames pass through unchanged and each yields its five-tuple, under random gaps and backpressure`() {
        listOf(1, 2, 3).forEach(::run)
    }
}
