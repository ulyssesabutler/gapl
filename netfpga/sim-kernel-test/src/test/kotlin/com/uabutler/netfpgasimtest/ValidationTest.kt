package com.uabutler.netfpgasimtest

import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The corpus migration (type-system.md §1, "3c's validation" and "Corpus applications in simulation"): each
 * application rewritten with layer 2 - under the common prefix `layer2-` - must reproduce its original's
 * test.properties vectors, on a fresh Engine per packet (the hardware wrapper's reset) and with every packet back to
 * back through one Engine, which only a kernel that resets its own per-packet state can pass. The originals are run
 * per packet too, so a harness change cannot pass the rewrites by breaking the comparison. The NetFPGA pipeline is
 * AXI-Stream, ready/valid both ways, so every layer-2 application is also run with random input gaps and random
 * output back-pressure, which only a @ready_valid kernel can take.
 */
class ValidationTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val srcRoot = File(System.getProperty("netfpgaSrcRoot") ?: error("netfpgaSrcRoot system property not set"))

    // Each layer-2 rewrite and the original whose vectors it must reproduce.
    private val rewrites = mapOf(
        "layer2-cms" to "cms",
        "layer2-regex" to "regex",
        "layer2-crc32" to "crc32",
        "layer2-aes" to "aes",
        "layer2-bloom-filter" to "bloom-filter",
        "layer2-md5" to "md5",
        "layer2-md5-stream-simple" to "md5-stream-simple",
        "layer2-md5-stream" to "md5-stream",
    )

    // Applications written with layer 2 from the start, checked against reference vectors computed outside GAPL.
    private val newApplications = listOf("layer2-aes-ctr")

    private val backpressureSeeds = listOf(1, 2, 3)

    private fun run(application: String, oneEngine: Boolean, backpressureSeed: Int? = null): Boolean {
        val directory = File(srcRoot, application)
        val vectors = Properties().apply { File(directory, "test.properties").reader().use(::load) }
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
        for ((rewrite, original) in rewrites) {
            assertTrue(
                File(srcRoot, "$rewrite/test.properties").readText() == File(srcRoot, "$original/test.properties").readText(),
                "$rewrite's test.properties differs from $original's",
            )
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
        for (application in listOf("cms", "regex", "bloom-filter", "md5-stream-simple", "md5-stream")) {
            assertTrue(!runCatching { run(application, oneEngine = true) }.getOrDefault(false), application)
        }
    }
}
