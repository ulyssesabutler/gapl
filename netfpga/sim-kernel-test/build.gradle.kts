plugins {
    kotlin("jvm") version "2.0.21"
    application
}

application {
    mainClass.set("com.uabutler.netfpgasimtest.MainKt")
    applicationName = "sim-kernel-test"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":analyzer"))
    implementation(project(":simengine"))
    // PortInspector/PortShape/RootModuleResolver - see interpreter/build.gradle.kts for why these
    // live in simgen despite having no KotlinPoet/codegen dependency of their own.
    implementation(project(":simgen"))
    implementation(project(":simtrace"))
    implementation(project(":vcd"))
    implementation("com.github.ajalt.clikt:clikt:5.0.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // The applications' sources and test.properties vectors, which ValidationTest runs - read at run time, so they
    // are inputs of the task: an edit to one must rerun the tests, not report the last run's results.
    systemProperty("netfpgaKernelsRoot", rootProject.file("netfpga/kernels").absolutePath)
    inputs.files(fileTree(rootProject.file("netfpga/kernels")) { include("*/*/processor.gapl", "*/*/test.properties", "prelude/*.gapl") }).withPropertyName("applications")

    testLogging {
        showStandardStreams = true
        events("passed", "skipped", "failed")
    }
}

kotlin {
    jvmToolchain(17)
}
