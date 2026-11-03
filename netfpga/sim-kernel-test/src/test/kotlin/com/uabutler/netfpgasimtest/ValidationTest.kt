package com.uabutler.netfpgasimtest

import com.uabutler.util.Logger
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Layer 2's exit test (type-system.md §1, "3c's validation"): CMS and regex, rewritten with scan and fold, must
 * reproduce their originals' test.properties vectors - on a fresh Engine per packet (the hardware wrapper's
 * reset) and with every packet back to back through one Engine, which only a kernel that resets its own
 * per-packet state can pass. The originals are run per packet too, so a harness change cannot pass the
 * rewrites by breaking the comparison.
 */
class ValidationTest {

    @BeforeEach
    fun `setup logger`() {
        Logger.setLevel(Logger.Level.WARN)
    }

    private val srcRoot = File(System.getProperty("netfpgaSrcRoot") ?: error("netfpgaSrcRoot system property not set"))

    private fun run(application: String, oneEngine: Boolean): Boolean {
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
        )
    }

    @Test
    fun `the rewrites match their originals' vectors, per packet and back to back`() {
        for (application in listOf("cms-scan", "regex-fold")) {
            assertTrue(run(application, oneEngine = false), "$application, fresh engine per packet")
            assertTrue(run(application, oneEngine = true), "$application, one engine")
        }
    }

    @Test
    fun `the originals still match their vectors per packet`() {
        for (application in listOf("cms", "regex")) {
            assertTrue(run(application, oneEngine = false), application)
        }
    }

    @Test
    fun `the originals depend on the wrapper's reset, which one engine removes`() {
        // The control experiment: this is what the rewrites fix, and it shows the one-engine mode can tell.
        for (application in listOf("cms", "regex")) {
            assertTrue(!run(application, oneEngine = true), application)
        }
    }
}
