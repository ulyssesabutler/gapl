package com.uabutler.netfpgasimtest

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.file
import com.github.ajalt.clikt.parameters.types.int
import com.uabutler.Analyzer
import com.uabutler.netlistir.builder.util.RecordInterfaceStructure
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.util.InvocationGraph
import com.uabutler.simengine.Engine
import com.uabutler.simengine.PortValue
import com.uabutler.simengine.eval.bitsToUnsignedBigInteger
import com.uabutler.simengine.eval.unsignedBigIntegerToBits
import com.uabutler.simgen.RootModuleResolver
import com.uabutler.simtrace.VcdTracer
import com.uabutler.util.StandardLibraryFunctions
import com.uabutler.vcd.VcdWriter
import java.io.File
import java.io.FileWriter
import java.math.BigInteger
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * A single beat on the netfpga_packet_body interface (data/keep/valid/last) - "valid" is implicit
 * (true for every beat that's actually driven/captured; idle cycles never produce a Beat at all). user is tuser, which
 * only a direct kernel's bus_beat has, and which only a frame's first beat carries.
 */
data class Beat(val data: List<Boolean>, val keep: List<Boolean>, val last: Boolean, val user: List<Boolean> = NO_USER)

private val NO_USER = List(UdpFrame.TUSER_BITS) { false }

private const val BEAT_BYTES = 32 // 256-bit data bus = 32 bytes/beat, mirroring netfpga/kernel-test
private const val BEAT_HEX_CHARS = BEAT_BYTES * 2

/**
 * Splits a packet's hex string into wire beats. Equivalent to (and cross-checked against)
 * netfpga/kernel-test/test.cpp's string_to_nf_stream + the reverse() that follows it in
 * make_messages(): treat the whole hex string as one big-endian number, and chunk it into 256-bit
 * (64 hex char) beats aligned to the LSB end - so if the total length isn't a multiple of 64 hex
 * chars, the short/partial beat is the FIRST one sent (the leftover at the string's own start),
 * not the last. The final beat sent is always the one nearest the end of the hex string, and that's
 * the one marked `last`.
 */
fun hexToBeats(hex: String): List<Beat> {
    if (hex.isEmpty()) return emptyList()

    val chunks = mutableListOf<String>()
    val remainder = hex.length % BEAT_HEX_CHARS
    var pos = 0
    if (remainder != 0) {
        chunks += hex.substring(0, remainder)
        pos = remainder
    }
    while (pos < hex.length) {
        chunks += hex.substring(pos, pos + BEAT_HEX_CHARS)
        pos += BEAT_HEX_CHARS
    }

    return chunks.mapIndexed { index, chunkHex ->
        val byteCount = chunkHex.length / 2
        val data = unsignedBigIntegerToBits(BigInteger(chunkHex, 16), BEAT_BYTES * 8)
        val keepValue = if (byteCount == BEAT_BYTES) {
            BigInteger.TWO.pow(32) - BigInteger.ONE
        } else {
            BigInteger.TWO.pow(byteCount) - BigInteger.ONE
        }
        val keep = unsignedBigIntegerToBits(keepValue, 32)
        Beat(data, keep, last = index == chunks.size - 1)
    }
}

fun beatDataToHex(bits: List<Boolean>): String =
    bitsToUnsignedBigInteger(bits).toString(16).padStart(BEAT_HEX_CHARS, '0')

/**
 * Splits a packet's hex string into beats as they are on the NetFPGA's AXI-Stream bus: 32 bytes a beat from the
 * front, byte k of a beat in data bits 8k to 8k + 7 (byte 0 is tdata[7:0], first on the wire), keep[k] set for each
 * byte present. A short beat, if any, is the last one, its bytes at the front. The direct kernels
 * (`netfpga/kernels/direct/`, whose top takes the prelude's `bus_beat`) see their packets this way.
 */
fun hexToBusBeats(hex: String): List<Beat> {
    val chunks = hex.chunked(2).map { it.toInt(16) }.chunked(BEAT_BYTES)
    return chunks.mapIndexed { index, chunk ->
        val data = chunk.flatMap { byte -> List(8) { bit -> (byte shr bit) and 1 == 1 } } +
            List((BEAT_BYTES - chunk.size) * 8) { false }
        val keep = List(BEAT_BYTES) { it < chunk.size }
        Beat(data, keep, last = index == chunks.lastIndex)
    }
}

/** A bus beat's 32 bytes in wire order, byte 0 first. */
fun busBeatDataToHex(bits: List<Boolean>): String =
    bits.chunked(8).joinToString("") { byte ->
        byte.foldIndexed(0) { bit, value, set -> if (set) value or (1 shl bit) else value }.toString(16).padStart(2, '0')
    }

/** How a packet's bytes sit in a kernel's beats. */
enum class BeatLayout {
    /** The wrapped kernels': [hexToBeats], each beat a 256-bit number whose first byte is most significant. */
    NUMBER,

    /** The direct kernels': [hexToBusBeats], as on the bus. */
    BUS;

    fun beats(hex: String): List<Beat> = when (this) {
        NUMBER -> hexToBeats(hex)
        BUS -> hexToBusBeats(hex)
    }

    fun dataToHex(bits: List<Boolean>): String = when (this) {
        NUMBER -> beatDataToHex(bits)
        BUS -> busBeatDataToHex(bits)
    }
}

fun beatKeepToHex(bits: List<Boolean>): String =
    bitsToUnsignedBigInteger(bits).toString(16)

/**
 * How the harness talks to a kernel. Today's kernels are @pure with one record port each way, carrying
 * data/keep/valid/last as fields (`netfpga_packet_body`). A protocol'd kernel (type-system.md §1, 3c.4) has
 * `i`/`o` carrying data/keep only, with `valid` and `last` on handshake ports (`i$$valid`, `i$$last`, ...): it
 * may also have `island$$enable` (a stateful @valid top, never frozen here: tied high), `o$$ready` (high, unless
 * the run applies back-pressure) and `i$$ready` (an input beat is taken only when it is high). An output with no
 * `o$$last` is a single beat per lifecycle, which this harness treats as a one-beat packet. The NetFPGA pipeline is
 * AXI-Stream, ready/valid both ways: only a kernel with `o$$ready` can sit in it without the wrapper's
 * whole-kernel freeze (`processor_controller`).
 */
private class KernelPorts(top: Module) {
    private val inputs = top.getInputNodes().map { it.name() }.toSet()
    private val outputs = top.getOutputNodes().map { it.name() }.toSet()
    val protocol = VALID_IN in inputs
    val acceptsBackpressure = READY_OUT in inputs

    /** Whether the beat has tuser: the prelude's bus_beat does. */
    val hasUser = (top.getInputNode("i").outputWireVectorGroups.single().gaplStructure as? RecordInterfaceStructure)
        ?.ports?.containsKey("user") == true

    fun drive(engine: Engine, beat: Beat?, outputReady: Boolean = true) {
        val data = PortValue.Bits(beat?.data ?: List(BEAT_BYTES * 8) { false })
        val keep = PortValue.Bits(beat?.keep ?: List(32) { false })
        val valid = PortValue.Bits(listOf(beat != null))
        val last = PortValue.Bits(listOf(beat?.last ?: false))
        if (!protocol) {
            engine.writeInputPort("i", PortValue.Fields(mapOf("data" to data, "keep" to keep, "valid" to valid, "last" to last)))
            return
        }
        val user = PortValue.Bits(beat?.user ?: NO_USER)
        engine.writeInputPort("i", PortValue.Fields(mapOf("data" to data, "keep" to keep) + if (hasUser) mapOf("user" to user) else emptyMap()))
        engine.writeInputPort(VALID_IN, valid)
        if (LAST_IN in inputs) engine.writeInputPort(LAST_IN, last)
        if (ENABLE in inputs) engine.writeInputPort(ENABLE, listOf(true))
        if (READY_OUT in inputs) engine.writeInputPort(READY_OUT, listOf(outputReady))
    }

    /** Whether the beat driven this cycle is taken: always, unless the kernel has a ready to say otherwise. */
    fun accepted(engine: Engine): Boolean = READY_IN !in outputs || engine.readOutputPort(READY_IN).single()

    fun read(engine: Engine): Beat? {
        val fields = (engine.readOutputPortValue("o") as PortValue.Fields).fields
        val data = (fields.getValue("data") as PortValue.Bits).bits
        val keep = (fields.getValue("keep") as PortValue.Bits).bits
        if (!protocol) {
            val valid = (fields.getValue("valid") as PortValue.Bits).bits.single()
            if (!valid) return null
            return Beat(data, keep, (fields.getValue("last") as PortValue.Bits).bits.single())
        }
        if (!engine.readOutputPort(VALID_OUT).single()) return null
        val user = if (hasUser) (fields.getValue("user") as PortValue.Bits).bits else NO_USER
        return Beat(data, keep, if (LAST_OUT in outputs) engine.readOutputPort(LAST_OUT).single() else true, user)
    }

    private companion object {
        const val VALID_IN = "i\$\$valid"
        const val LAST_IN = "i\$\$last"
        const val READY_IN = "i\$\$ready"
        const val VALID_OUT = "o\$\$valid"
        const val LAST_OUT = "o\$\$last"
        const val READY_OUT = "o\$\$ready"
        const val ENABLE = "island\$\$enable"
    }
}

/**
 * Drives the given packets' input beats in back to back, one per tick (or per accepted tick, for a kernel with
 * a ready), then idles until one output packet per input packet has ended with `last` or the idle budget runs
 * out. Output beats are split into packets at each `last`. The same drain loop as kernel-test/test.cpp's
 * simulate(), against Engine.tick() instead of a Verilator clock toggle.
 *
 * Called with one packet on a fresh Engine per packet - the untimed equivalent of the hardware wrapper's
 * reset between packets, since the untransformed netlist has no reset port - or, with --one-engine, with every
 * packet on a single Engine. The second is what shows a kernel's state resets per lifecycle by itself, as
 * scan/fold do (3c); a kernel that relies on the wrapper's reset (every @pure kernel with registers) fails it.
 *
 * With `traffic`, the run is AXI-Stream-like instead: the input offers its next beat only some cycles (and, once
 * offered, holds it until taken, as AXI requires), and the output's ready is random, a beat being captured only
 * when valid and ready are both high.
 */
private fun simulate(
    engine: Engine,
    tick: () -> Unit,
    ports: KernelPorts,
    layout: BeatLayout,
    packets: List<List<Beat>>,
    firstPacketIndex: Int,
    maxIdleCycles: Int,
    traffic: Random? = null,
): List<List<Beat>> {
    val inputBeats = packets.flatMapIndexed { p, beats -> beats.mapIndexed { k, beat -> Triple(firstPacketIndex + p, k, beat) } }
    val outputs = mutableListOf<MutableList<Beat>>(mutableListOf())
    var inputIndex = 0
    var idleLeft = maxIdleCycles
    var cycle = 0
    var offering = false

    while (outputs.size <= packets.size && idleLeft > 0) {
        if (!offering) offering = traffic == null || traffic.nextDouble() < 0.7
        val driven = inputBeats.getOrNull(inputIndex)?.takeIf { offering }
        val outputReady = traffic == null || traffic.nextDouble() < 0.6
        ports.drive(engine, driven?.third, outputReady)

        // Read this cycle's output via settle() *before* tick()'s edge, not after: tick() latches
        // registers for next cycle, and a combinational output computed from a register (e.g. a
        // membership check against a filter state also being updated by this same beat) must see
        // that register's value as of the start of this cycle, not the value it's about to latch to.
        engine.settle()
        val outBeat = ports.read(engine)?.takeIf { outputReady }
        val taken = driven != null && ports.accepted(engine)

        tick()
        cycle++

        if (taken) {
            val (packetIndex, beatIndex, beat) = driven!!
            println(
                "Packet $packetIndex Input beat $beatIndex:\n" +
                    "  Cycle: $cycle\n" +
                    "  Data:  ${layout.dataToHex(beat.data)}\n" +
                    "  Keep:  ${beatKeepToHex(beat.keep)}\n" +
                    "  Last:  ${beat.last}" + userLine(beat)
            )
            inputIndex++
            offering = false
        }
        if (outBeat != null) {
            val packetIndex = firstPacketIndex + outputs.size - 1
            println(
                "Packet $packetIndex Output beat ${outputs.last().size}:\n" +
                    "  Cycle: $cycle\n" +
                    "  Data:  ${layout.dataToHex(outBeat.data)}\n" +
                    "  Keep:  ${beatKeepToHex(outBeat.keep)}\n" +
                    "  Last:  ${outBeat.last}" + userLine(outBeat)
            )
            outputs.last() += outBeat
            if (outBeat.last) outputs += mutableListOf<Beat>()
            idleLeft = maxIdleCycles
        } else if (inputIndex >= inputBeats.size) {
            idleLeft--
        }
    }

    val finished = outputs.dropLast(1)
    if (finished.size < packets.size) {
        error(
            "timeout waiting for the last output beat of packet ${firstPacketIndex + finished.size} after " +
                "$maxIdleCycles idle cycles (cycle=$cycle)"
        )
    }
    return finished
}

/**
 * Pads a short actual-beat list up to expectedCount with filler beats (data=0, keep=all-1s),
 * moving `last` onto the final padded beat - mirrors kernel-test/test.cpp's
 * check_simulation_success() padding exactly. Needed because some existing test.properties
 * expected-output vectors are framed as more beats than packet_body_processor actually emits per
 * packet (e.g. regex's design only ever registers one real result beat per packet, however many
 * input beats it took): the Verilator harness silently pads to match, and this harness needs to
 * accept the same vectors the same way rather than flagging a false beat-count mismatch.
 */
private fun padOutputs(actual: List<Beat>, expectedCount: Int): List<Beat> {
    if (actual.size >= expectedCount) return actual
    val cleared = actual.map { it.copy(last = false) }
    val pad = Beat(data = List(BEAT_BYTES * 8) { false }, keep = List(32) { true }, last = false)
    val padded = cleared + List(expectedCount - cleared.size) { pad }
    return padded.mapIndexed { i, beat -> if (i == padded.size - 1) beat.copy(last = true) else beat }
}

private fun userLine(beat: Beat): String = if (beat.user.any { it }) "\n  User:  ${beatKeepToHex(beat.user)}" else ""

/** With [checkUser], the first beat's tuser is checked too (the rest carry none). */
private fun checkPacket(layout: BeatLayout, packetIndex: Int, expected: List<Beat>, rawActual: List<Beat>, checkUser: Boolean): Boolean {
    val actual = padOutputs(rawActual, expected.size)

    if (expected.size != actual.size) {
        System.err.println(
            "Test Error: packet $packetIndex beat-count mismatch\n" +
                "  Expected beats: ${expected.size}\n" +
                "  Actual beats:   ${actual.size} (${rawActual.size} produced)"
        )
        return false
    }

    var success = true
    for (i in expected.indices) {
        val exp = expected[i]
        val act = actual[i]
        val userMatches = !checkUser || i != 0 || exp.user == act.user
        val matches = exp.data == act.data && exp.keep == act.keep && exp.last == act.last && userMatches

        println("Packet $packetIndex Output $i")

        if (!matches) {
            System.err.println(
                "Test Error: mismatch at packet $packetIndex, output $i\n" +
                    "  Expected data: ${layout.dataToHex(exp.data)}\n" +
                    "  Actual data:   ${layout.dataToHex(act.data)}\n" +
                    "  Expected keep: ${beatKeepToHex(exp.keep)}\n" +
                    "  Actual keep:   ${beatKeepToHex(act.keep)}\n" +
                    "  Expected last: ${exp.last}\n" +
                    "  Actual last:   ${act.last}" +
                    (if (userMatches) "" else "\n  Expected user: ${beatKeepToHex(exp.user)}\n  Actual user:   ${beatKeepToHex(act.user)}")
            )
            success = false
        } else {
            System.err.println(
                "Test Success: match at packet $packetIndex, output $i\n" +
                    "  Data: ${layout.dataToHex(act.data)}\n" +
                    "  Keep: ${beatKeepToHex(act.keep)}\n" +
                    "  Last: ${act.last}"
            )
        }
    }
    return success
}

private fun waveformPathForPacket(base: File, packetIndex: Int, packetCount: Int): File {
    if (packetCount <= 1) return base
    val name = base.name
    val dot = name.lastIndexOf('.')
    val newName = if (dot >= 0) {
        "${name.substring(0, dot)}.pkt$packetIndex${name.substring(dot)}"
    } else {
        "$name.pkt$packetIndex"
    }
    return File(base.parentFile, newName)
}

/** A setup problem (bad arguments, a design that does not compile), as opposed to a failing vector. */
class SimKernelTestException(message: String) : Exception(message)

/** Runs every vector; returns whether all passed. */
fun runSimKernelTest(
    gaplFile: File,
    inputs: List<String>,
    expectedOutputs: List<String>,
    waveformPath: File?,
    targetModuleName: String?,
    maxIdleCycles: Int,
    oneEngine: Boolean = false,
    backpressureSeed: Int? = null,
    preludes: List<File> = emptyList(),
    layout: BeatLayout = BeatLayout.NUMBER,
    wholeFrames: Boolean = false,
    expectedFrames: List<Pair<String, List<Boolean>>>? = null,
): Boolean {
    if (inputs.size != expectedOutputs.size) {
        throw SimKernelTestException(
            "got ${inputs.size} -i input(s) but ${expectedOutputs.size} -o expected-output(s) " +
                "- every input packet needs exactly one expected-output packet."
        )
    }

    // The kernel first, so its diagnostics keep its own line numbers; GAPL does not mind a later declaration.
    val analysis = Analyzer.analyzeFull((listOf(gaplFile) + preludes).joinToString("\n") { it.readText() })
    if (analysis.modules == null) {
        throw SimKernelTestException("failed to compile ${gaplFile.path}:\n" + analysis.diagnostics.joinToString("\n"))
    }
    val modules = analysis.modules!!

    // Same stdlib-root-filtering as interpreter/Main.kt's buildEngine(): an unused stdlib helper
    // function has no incoming invocation edges either, and would otherwise falsely look like a
    // second root module.
    val stdlibNames = StandardLibraryFunctions.entries.map { it.identifier }.toSet()
    val candidateRoots = InvocationGraph(modules).rootModules()
        .filterNot { it.invocation.gaplFunctionName in stdlibNames }
    val target: Module = try {
        // A prelude function the kernel does not call (regex takes bus beats as they are, so never calls from_bus) is
        // a root too, so with a prelude the kernel's top is named rather than inferred.
        RootModuleResolver.resolve(candidateRoots, targetModuleName ?: "packet_body_processor".takeIf { preludes.isNotEmpty() })
    } catch (e: IllegalStateException) {
        throw SimKernelTestException(e.message ?: "cannot resolve the root module")
    }

    println("Using parameters...")
    println("  GAPL file: ${gaplFile.path}")
    preludes.forEach { println("  Prelude:   ${it.path}") }
    println("  Beats:     ${if (layout == BeatLayout.BUS) "as on the bus" else "256-bit numbers, first byte most significant"}")
    println("  Module:    ${target.invocation.gaplFunctionName}")
    println("  Packets:   ${inputs.size}")
    println("  Engine:    ${if (oneEngine) "one, packets back to back" else "fresh per packet"}")
    if (wholeFrames) println("  Frames:    whole, each payload inside Ethernet, IPv4 and UDP headers padded to beat 2, tuser on beat 0")
    if (backpressureSeed != null) println("  Traffic:   random input gaps and output back-pressure, seed $backpressureSeed")
    if (waveformPath != null) println("  Waveform:  ${waveformPath.path}")

    val ports = KernelPorts(target)
    if (wholeFrames && (layout != BeatLayout.BUS || !ports.hasUser)) {
        throw SimKernelTestException("whole frames are for a direct kernel, whose beat (the prelude's bus_beat) has user")
    }

    // With whole frames each vector is a payload, sent inside its headers with tuser on the first beat.
    fun packet(hex: String): List<Beat> {
        if (!wholeFrames) return layout.beats(hex)
        val frame = UdpFrame.hex(hex)
        val beats = layout.beats(frame)
        return listOf(beats.first().copy(user = UdpFrame.tuser(frame.length / 2))) + beats.drop(1)
    }
    val inputPackets = inputs.map(::packet)
    // A test that changes the headers gives each expected frame whole (hex, and the first beat's tuser) instead.
    val expectedPackets = expectedFrames?.map { (frame, user) ->
        val beats = layout.beats(frame)
        listOf(beats.first().copy(user = user)) + beats.drop(1)
    } ?: expectedOutputs.map(::packet)
    if (expectedFrames != null && (!wholeFrames || expectedFrames.size != inputs.size)) {
        throw SimKernelTestException("expected frames are for whole frames, one per input")
    }

    var allPassed = true
    if (backpressureSeed != null && !ports.acceptsBackpressure) {
        throw SimKernelTestException(
            "${target.invocation.gaplFunctionName} has no o\$\$ready, so it cannot take back-pressure - a kernel for the " +
                "NetFPGA pipeline (AXI-Stream, ready/valid) must be @ready_valid"
        )
    }
    val traffic = backpressureSeed?.let(::Random)

    fun engineWithTick(waveform: File?): Pair<Engine, () -> Unit> {
        val engine = Engine.build(modules, target.invocation)
        val tracer = waveform?.let {
            it.parentFile?.mkdirs()
            VcdTracer(engine, VcdWriter(FileWriter(it))).also { t -> t.dumpInitial() }
        }
        return engine to (tracer?.let { { it.tick() } } ?: { engine.tick() })
    }

    val outputPackets = if (oneEngine) {
        val (engine, tick) = engineWithTick(waveformPath)
        simulate(engine, tick, ports, layout, inputPackets, firstPacketIndex = 0, maxIdleCycles, traffic)
    } else {
        inputPackets.mapIndexed { packetIndex, packetInputs ->
            val (engine, tick) = engineWithTick(waveformPath?.let { waveformPathForPacket(it, packetIndex, inputPackets.size) })
            simulate(engine, tick, ports, layout, listOf(packetInputs), firstPacketIndex = packetIndex, maxIdleCycles, traffic).single()
        }
    }

    outputPackets.forEachIndexed { packetIndex, outputs ->
        println("Finished packet $packetIndex after ${outputs.size} output beat(s)")
        if (!checkPacket(layout, packetIndex, expectedPackets[packetIndex], outputs, checkUser = wholeFrames)) {
            allPassed = false
        }
    }

    return allPassed
}

class SimKernelTest : CliktCommand(name = "sim-kernel-test") {

    override fun help(context: Context) =
        "Runs netfpga's packet_body_processor GAPL design against packet-in/packet-out test " +
            "vectors, directly through simengine (no Verilog/Verilator). The simengine counterpart " +
            "to netfpga/kernel-test's Verilator harness - same -i/-o hex packet convention, one " +
            "packet per pair, so the same test.properties vectors work against either."

    private val gaplFile: File by option("-f", "--file", help = "GAPL source file to compile (processor.gapl).")
        .file(mustExist = true, canBeDir = false, mustBeReadable = true).required()

    private val inputs: List<String> by option(
        "-i", "--input",
        help = "One packet's hex payload. Repeatable; pairs positionally with -o.",
    ).multiple()

    private val expectedOutputs: List<String> by option(
        "-o", "--expected-output",
        help = "One packet's expected hex payload. Repeatable; pairs positionally with -i.",
    ).multiple()

    private val waveformPath: File? by option(
        "-w", "--waveform",
        help = "VCD output path. With more than one packet, each gets its own file " +
            "(name.pktN.vcd) since each packet runs against a fresh Engine.",
    ).file(canBeDir = false)

    private val targetModule: String? by option(
        "--module",
        help = "Root module to run. Required if the source has more than one root module; " +
            "defaults to packet_body_processor's sole root.",
    )

    private val maxIdleCycles: Int by option(
        "--max-idle-cycles",
        help = "Idle cycles to wait for a packet's final output beat before giving up.",
    ).int().default(1000)

    private val oneEngine: Boolean by option(
        "--one-engine",
        help = "Run every packet back to back through one Engine instead of a fresh Engine per packet - " +
            "checks that the kernel resets its own per-packet state, rather than relying on the wrapper's reset.",
    ).flag()

    private val backpressureSeed: Int? by option(
        "--backpressure",
        help = "Random input gaps and random output ready, from this seed. Needs a @ready_valid kernel (an o\$\$ready port).",
    ).int()

    private val preludes: List<File> by option(
        "--prelude",
        help = "GAPL source compiled after the kernel (a direct kernel's netfpga/kernels/prelude/*.gapl). Repeatable.",
    ).file(mustExist = true, canBeDir = false, mustBeReadable = true).multiple()

    private val busOrder: Boolean by option(
        "--bus-order",
        help = "Lay packets out in beats as on the NetFPGA's bus (byte 0 in data[7:0], a short beat last), as the direct " +
            "kernels take them, instead of as 256-bit numbers whose first byte is most significant.",
    ).flag()

    private val wholeFrames: Boolean by option(
        "--whole-frames",
        help = "Treat each -i / -o as a UDP payload and send the whole frame, headers and tuser included, as hw-test " +
            "does (the payload padded to start at beat 2). Needs --bus-order and a kernel whose beat has user.",
    ).flag()

    override fun run() {
        val passed = try {
            runSimKernelTest(
                gaplFile, inputs, expectedOutputs, waveformPath, targetModule, maxIdleCycles, oneEngine, backpressureSeed,
                preludes, if (busOrder) BeatLayout.BUS else BeatLayout.NUMBER, wholeFrames,
            )
        } catch (e: SimKernelTestException) {
            println("Error: ${e.message}")
            exitProcess(1)
        }
        exitProcess(if (passed) 0 else 1)
    }
}

fun main(args: Array<String>) = SimKernelTest().main(args)
