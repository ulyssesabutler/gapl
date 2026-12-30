package com.uabutler.netfpgasimtest

/**
 * Whole frames for the kernels that take them (2e, stage 2; brainstorming/claude/netfpga-integration.md): a
 * test.properties payload inside the Ethernet, IPv4 and UDP headers, padded so the payload starts at beat 2 (byte
 * 64), the framing hw-test (network/packet.cpp's create_padded_udp_packet) and the Vivado simulation (run.py's
 * make_padded_UDP_pkt) send. netfpga/kernel-test/stream_test.cpp builds the same frames; [UdpFrameTest] pins the
 * layout.
 *
 * On the board the operating system writes the Ethernet header and the IPv4 header's identification and checksum,
 * so only the layout and the lengths are certain to match; a kernel must not depend on the rest.
 */
object UdpFrame {
    const val HEADER_BYTES = 14 + 20 + 8
    const val PADDING_BYTES = 22
    const val PAYLOAD_OFFSET = HEADER_BYTES + PADDING_BYTES

    private val destinationMac = listOf(0x00, 0x18, 0x3E, 0x02, 0x0E, 0x74) // hw-test's generator.properties
    private val sourceMac = listOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x01) // locally administered
    private val sourceIp = listOf(172, 24, 71, 241)
    private val destinationIp = listOf(172, 24, 71, 238)
    private const val UDP_PORT = 1

    // tuser's ports, one-hot: the frame comes in on nf0 and is sent to nf1.
    const val SOURCE_PORT = 0x01
    const val DESTINATION_PORT = 0x04

    private fun u16(value: Int) = listOf((value shr 8) and 0xFF, value and 0xFF)

    /** The ones' complement of the ones' complement sum of the header's 16-bit big-endian words. */
    fun ipv4Checksum(header: List<Int>): Int {
        var sum = header.chunked(2).sumOf { (it[0] shl 8) or it.getOrElse(1) { 0 } }
        while (sum > 0xFFFF) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    fun bytes(payload: List<Int>): List<Int> {
        val udpLength = 8 + PADDING_BYTES + payload.size
        val ipv4 = listOf(0x45, 0x00) + u16(20 + udpLength) + u16(0) + u16(0) + listOf(0xFF, 0x11) + u16(0) +
            sourceIp + destinationIp
        val checksummed = ipv4.take(10) + u16(ipv4Checksum(ipv4)) + ipv4.drop(12)
        val udp = u16(UDP_PORT) + u16(UDP_PORT) + u16(udpLength) + u16(0)
        return destinationMac + sourceMac + u16(0x0800) + checksummed + udp + List(PADDING_BYTES) { 0 } + payload
    }

    fun hex(payloadHex: String): String =
        bytes(payloadHex.chunked(2).map { it.toInt(16) }).joinToString("") { it.toString(16).padStart(2, '0') }

    /** tuser on a frame's first beat: its length in bytes, where it came in, where it goes. */
    fun tuser(frameBytes: Int): List<Boolean> {
        val value = frameBytes.toLong() or (SOURCE_PORT.toLong() shl 16) or (DESTINATION_PORT.toLong() shl 24)
        return List(TUSER_BITS) { bit -> bit < 64 && (value shr bit) and 1L == 1L }
    }

    const val TUSER_BITS = 128
}
