import java.util.Properties

plugins {
    base
}

val executableName = "generator"

val sources = listOf(
    "main.cpp",
    "network/packet.cpp",
    "network/socket.cpp",
    "util/hex.cpp",
    "util/options.cpp",
    "util/string_utils.cpp",
)

val generatorBinary = layout.buildDirectory.file("bin/$executableName")

val generatorConfigFile = project.file("generator.properties")

val programName = findProperty("programName")!! as String

// Test vectors are per-application (shared by every variation of the app's processor.gapl),
// not per-variation.
val gaplSrcRoot = layout.projectDirectory.dir("../kernels/$programName").asFile

val testPropsFile = gaplSrcRoot.resolve("test.properties")
val testProps = Properties().apply {
    testPropsFile.inputStream().use { load(it) }
}

val testInputs = testProps.getProperty("testInputs")
val testExpectedOutputs = testProps.getProperty("testExpectedOutputs")

tasks.register<Exec>("buildTest") {
    group = "build"
    description = "Compile C++ traffic generator"

    inputs.files(sources.map { file(it) })
    outputs.file(generatorBinary)

    doFirst {
        val outFile = generatorBinary.get().asFile
        outFile.parentFile.mkdirs()

        val cmd = mutableListOf(
            "g++",
            "-pthread",
            "-o",
            outFile.absolutePath
        ).apply {
            addAll(sources)
        }

        commandLine(cmd)
    }
}

tasks.named("build") {
    dependsOn("buildTest")
}

fun loadGeneratorArgsFromConfig(): List<String> {
    if (!generatorConfigFile.exists()) {
        throw GradleException(
            "Config file not found: ${generatorConfigFile.path}. " +
                    "Create it with keys: txInterface, rxInterface, srcIp, dstIp, port."
        )
    }

    val props = Properties().apply {
        generatorConfigFile.inputStream().use { load(it) }
    }

    fun prop(name: String): String =
        props.getProperty(name)
            ?: throw GradleException("Missing '$name' in ${generatorConfigFile.path}")

    val args = listOf(
        "-t", prop("transmittingInterface"),
        "-r", prop("receivingInterface"),
        "-s", prop("sourceIP"),
        "-d", prop("destinationIP"),
        "-p", prop("port"),
    )

    // Optional: if present, the generator installs a static ARP entry for destinationIP itself
    // (requires cap_net_admin, granted to the binary by grantCapabilities), so no manual `arp -s`
    // step or live ARP reply is needed.
    val destinationMac = (props.getProperty("destinationMac")?.let { listOf("-m", it) } ?: emptyList())

    val inputs = (testInputs?.split(",") ?: emptyList()).flatMap { listOf("-i", it) }
    val expectedOutputs = (testExpectedOutputs?.split(",") ?: emptyList()).flatMap { listOf("-o", it) }

    return args + destinationMac + inputs + expectedOutputs
}

val requiredCapabilities = "cap_net_raw,cap_net_admin=eip"

fun hasRequiredCapabilities(binary: java.io.File): Boolean {
    if (!binary.exists()) return false
    return try {
        val process = ProcessBuilder("getcap", binary.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor()
        output.contains(requiredCapabilities)
    } catch (e: java.io.IOException) {
        false
    }
}

tasks.register<Exec>("grantCapabilities") {
    group = "application"
    description = "Grant the generator binary raw-socket capabilities via setcap, so it can run without sudo"
    dependsOn("buildTest")

    val binary = generatorBinary.get().asFile

    // Re-running buildTest produces a new binary file, which loses any previously granted
    // capabilities, so this can't just track buildTest's up-to-date-ness - it has to check
    // the binary itself.
    outputs.upToDateWhen { hasRequiredCapabilities(binary) }

    doFirst {
        commandLine("sudo", "setcap", requiredCapabilities, binary.absolutePath)
    }
}

tasks.register<Exec>("runTest") {
    group = "application"
    description = "Run the traffic generator using generator.properties"
    dependsOn("grantCapabilities")
    // Real hardware needs the current build actually flashed before traffic can exercise it -
    // :netfpga:programFPGA itself dependsOn :netfpga:build, so this alone pulls in the full
    // build-then-program chain.
    dependsOn(":netfpga:programFPGA")

    // Changing the config should make Gradle rerun this
    inputs.file(generatorConfigFile)

    workingDir = projectDir

    doFirst {
        val argsFromConfig = loadGeneratorArgsFromConfig()
        val exe = generatorBinary.get().asFile.absolutePath

        val cmd = buildList {
            add(exe)
            addAll(argsFromConfig)
        }

        println("Running: ${cmd.joinToString(" ")}")
        commandLine(cmd)
    }
}
