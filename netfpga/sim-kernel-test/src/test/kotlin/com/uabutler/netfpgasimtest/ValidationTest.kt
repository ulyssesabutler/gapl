package com.uabutler.netfpgasimtest

import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The corpus migration (type-system.md §1, "3c's validation" and "Corpus applications in simulation"): each
 * application rewritten with layer 2 - `kernels/direct/<name>`, its original `kernels/wrapped/<name>` - must reproduce
 * its original's
 * test.properties vectors, on a fresh Engine per packet (the hardware wrapper's reset) and with every packet back to
 * back through one Engine, which only a kernel that resets its own per-packet state can pass. The originals are run
 * per packet too, so a harness change cannot pass the rewrites by breaking the comparison. The NetFPGA pipeline is
 * AXI-Stream, ready/valid both ways, so every layer-2 application is also run with random input gaps and random
 * output back-pressure, which only a @ready_valid kernel can take.
 *
 * A direct kernel is compiled with the prelude (`kernels/prelude/`) and takes its beats as on the bus; a wrapped one
 * takes them as gapl_wrapper.v gives them. The two layouts agree on whole beats, which is all the shared vectors
 * use except md5-stream's five-byte packet.
 */
class ValidationTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val kernelsRoot = File(System.getProperty("netfpgaKernelsRoot") ?: error("netfpgaKernelsRoot system property not set"))

    // Each layer-2 rewrite and the original whose vectors it must reproduce.
    private val rewrites = mapOf(
        "direct/cms" to "wrapped/cms",
        "direct/regex" to "wrapped/regex",
        "direct/crc32" to "wrapped/crc32",
        "direct/aes" to "wrapped/aes",
        "direct/bloom-filter" to "wrapped/bloom-filter",
        "direct/md5" to "wrapped/md5",
        "direct/md5-stream-simple" to "wrapped/md5-stream-simple",
    )

    // Applications written with layer 2 from the start, checked against reference vectors computed outside GAPL; and
    // md5-stream, whose whole-frame output is its digest alone, not the original's 32-byte beat (the same digests).
    private val newApplications = listOf("direct/aes-ctr", "direct/passthrough", "direct/md5-stream", "direct/md5-stream-lanes")

    private val backpressureSeeds = listOf(1, 2, 3)

    private val preludes = File(kernelsRoot, "prelude").listFiles { file -> file.extension == "gapl" }!!.sortedBy { it.name }

    private fun run(application: String, oneEngine: Boolean, backpressureSeed: Int? = null): Boolean {
        val directory = File(kernelsRoot, application)
        val vectors = Properties().apply { File(directory, "test.properties").reader().use(::load) }
        val direct = application.startsWith("direct/")
        fun csv(key: String) = vectors.getProperty(key).split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return runSimKernelTest(
            gaplFile = File(directory, "processor.gapl"),
            inputs = csv("testInputs"),
            expectedOutputs = csv("testExpectedOutputs"),
            waveformPath = null,
            targetModuleName = null,
            maxIdleCycles = 1000,
            oneEngine = oneEngine,
            backpressureSeed = backpressureSeed,
            preludes = if (direct) preludes else emptyList(),
            layout = if (direct) BeatLayout.BUS else BeatLayout.NUMBER,
            wholeFrames = vectors.getProperty("wholeFrames")?.trim()?.toBooleanStrict() ?: false,
        )
    }

    @Test
    fun `the rewrites match their originals' vectors, per packet and back to back`() {
        for (application in rewrites.keys) {
            assertTrue(run(application, oneEngine = false), "$application, fresh engine per packet")
            assertTrue(run(application, oneEngine = true), "$application, one engine")
        }
    }

    @Test
    fun `the new applications match their reference vectors, per packet and back to back`() {
        for (application in newApplications) {
            assertTrue(run(application, oneEngine = false), "$application, fresh engine per packet")
            assertTrue(run(application, oneEngine = true), "$application, one engine")
        }
    }

    @Test
    fun `every layer-2 application takes random gaps and back-pressure`() {
        for (application in rewrites.keys + newApplications) {
            for (seed in backpressureSeeds) {
                assertTrue(run(application, oneEngine = false, backpressureSeed = seed), "$application, per packet, back-pressure seed $seed")
                assertTrue(run(application, oneEngine = true, backpressureSeed = seed), "$application, one engine, back-pressure seed $seed")
            }
        }
    }

    @Test
    fun `the rewrites carry their originals' vectors unchanged`() {
        // The vectors, not the whole file: a rewrite taking whole frames adds wholeFrames=true, and its vectors are
        // still the original's payloads.
        fun vectors(application: String) = Properties().apply { File(kernelsRoot, "$application/test.properties").reader().use(::load) }
            .let { it.getProperty("testInputs") to it.getProperty("testExpectedOutputs") }
        for ((rewrite, original) in rewrites) {
            assertTrue(vectors(rewrite) == vectors(original), "$rewrite's vectors differ from $original's")
        }
    }

    @Test
    fun `the originals still match their vectors per packet`() {
        for (application in rewrites.values) {
            assertTrue(run(application, oneEngine = false), application)
        }
    }

    @Test
    fun `the stateful originals depend on the wrapper's reset, which one engine removes`() {
        // The control experiment: this is what the rewrites fix, and it shows the one-engine mode can tell. An original
        // fails either with wrong outputs or by never finishing (md5-stream's leftover state hangs it), which the
        // harness reports as a timeout.
        for (application in listOf("cms", "regex", "bloom-filter", "md5-stream-simple", "md5-stream").map { "wrapped/$it" }) {
            check(File(kernelsRoot, application).isDirectory) { "$application not found" }
            assertTrue(!runCatching { run(application, oneEngine = true) }.getOrDefault(false), application)
        }
    }
}
