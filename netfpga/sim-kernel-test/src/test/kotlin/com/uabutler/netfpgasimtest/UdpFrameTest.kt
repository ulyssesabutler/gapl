package com.uabutler.netfpgasimtest

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Pins [UdpFrame]'s layout, which netfpga/kernel-test/stream_test.cpp's frame builder must match (its -F mode prints
 * each frame it sends). The expected frame was computed separately, with Python's struct and socket.inet_aton.
 */
class UdpFrameTest {

    @Test
    fun `a three-byte payload's frame`() {
        assertEquals(
            "00183e020e74" + "020000000001" + "0800" +
                "4500003500000000ff11d3a7ac1847f1ac1847ee" +
                "0001000100210000" +
                "00".repeat(22) +
                "abcdef",
            UdpFrame.hex("abcdef"),
        )
    }

    @Test
    fun `the payload starts at beat 2`() {
        assertEquals(64, UdpFrame.PAYLOAD_OFFSET)
        assertEquals(64 + 5, UdpFrame.hex("0102030405").length / 2)
    }

    @Test
    fun `tuser carries the length and the ports`() {
        val bits = UdpFrame.tuser(67)
        val value = bits.withIndex().filter { it.value }.sumOf { 1L shl it.index }
        assertEquals(67L or (0x01L shl 16) or (0x04L shl 24), value)
        assertEquals(128, bits.size)
    }
}
