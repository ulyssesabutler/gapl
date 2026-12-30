package com.uabutler.netfpgasimtest

import com.uabutler.util.Logger
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The prelude's whole-frame views (netfpga/kernels/prelude/frame.gapl): `frame-fields.gapl` rewrites every header
 * field it can name, and the expected frames are built here byte by byte, the IPv4 checksum recomputed from scratch,
 * so a field at the wrong offset or a wrong incremental checksum update shows up as a mismatch.
 */
class FrameTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val kernelsRoot = File(System.getProperty("netfpgaKernelsRoot") ?: error("netfpgaKernelsRoot system property not set"))
    private val preludes = File(kernelsRoot, "prelude").listFiles { file -> file.extension == "gapl" }!!.sortedBy { it.name }
    private val kernel = File(javaClass.getResource("/frame-fields.gapl")!!.toURI())

    // Payloads of 1 to 100 bytes, so frames of 3 to 6 beats and a range of checksums (the total length differs).
    private val payloads = listOf(1, 5, 31, 32, 33, 64, 100).map { n -> (0 until n).joinToString("") { "%02x".format((3 * n + 5 * it) and 0xFF) } }

    private fun expected(payload: String): Pair<String, List<Boolean>> {
        val frame = UdpFrame.bytes(payload.chunked(2).map { it.toInt(16) }).toMutableList()
        fun swap(a: Int, b: Int, length: Int) = repeat(length) { k ->
            frame[a + k] = frame[b + k].also { frame[b + k] = frame[a + k] }
        }
        swap(0, 6, 6) // MAC addresses
        frame[22] -= 1 // TTL
        frame[18] = 0xBE // identification
        frame[19] = 0xEF
        frame[24] = 0 // checksum, from scratch
        frame[25] = 0
        val checksum = UdpFrame.ipv4Checksum(frame.subList(14, 34))
        frame[24] = checksum shr 8
        frame[25] = checksum and 0xFF
        swap(34, 36, 2) // UDP ports

        val value = frame.size.toLong() or (UdpFrame.DESTINATION_PORT.toLong() shl 16) or (UdpFrame.SOURCE_PORT.toLong() shl 24)
        val user = List(UdpFrame.TUSER_BITS) { bit -> bit < 64 && (value shr bit) and 1L == 1L }
        return frame.joinToString("") { "%02x".format(it) } to user
    }

    private fun run(oneEngine: Boolean, backpressureSeed: Int? = null) = runSimKernelTest(
        gaplFile = kernel,
        inputs = payloads,
        expectedOutputs = payloads,
        waveformPath = null,
        targetModuleName = null,
        maxIdleCycles = 1000,
        oneEngine = oneEngine,
        backpressureSeed = backpressureSeed,
        preludes = preludes,
        layout = BeatLayout.BUS,
        wholeFrames = true,
        expectedFrames = payloads.map(::expected),
    )

    @Test
    fun `the header views name the right bytes, and the checksum updates match a recomputed checksum`() {
        assertTrue(run(oneEngine = false), "fresh engine per packet")
        assertTrue(run(oneEngine = true), "one engine")
        for (seed in listOf(1, 2, 3)) assertTrue(run(oneEngine = true, backpressureSeed = seed), "back-pressure seed $seed")
    }
}
