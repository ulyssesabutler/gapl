package com.uabutler

import com.uabutler.netlistir.transformer.SpacingException
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.file
import com.uabutler.diagnostics.DiagnosticFormatter
import com.uabutler.diagnostics.DiagnosticsException
import com.uabutler.netlistir.transformer.Flattener.Mode
import com.uabutler.netlistir.transformer.RetimingSolverId
import com.uabutler.util.Logger
import com.uabutler.util.PropagationDelay
import com.uabutler.util.YamlDelayModel
import java.io.File
import kotlin.system.exitProcess

fun compile(inputFiles: List<File>, outputFile: File, options: Compiler.Options, timingReportFile: File? = null) {
    val gapl = inputFiles.joinToString("\n") { it.readText() }

    val output = try {
        Compiler.compileWithReport(gapl, options)
    } catch (e: DiagnosticsException) {
        e.diagnostics.forEach { println(DiagnosticFormatter.format(it, gapl)) }
        exitProcess(1)
    } catch (e: InvalidCompilerOptionsException) {
        println("Error: ${e.message}")
        exitProcess(1)
    } catch (e: RetimingInfeasibleException) {
        println("Error: ${e.message}")
        exitProcess(1)
    } catch (e: SpacingException) {
        e.message!!.lines().forEach { println("Error: $it") }
        exitProcess(1)
    } catch (e: Throwable) {
        // Anything reaching here escaped the diagnostics pipeline entirely - a bug in the
        // compiler (including unimplemented features, which throw NotImplementedError - a
        // kotlin.Error, not an Exception), not a mistake in the student's source. The stack
        // trace goes to the log (always visible - ERROR is the highest level) rather than
        // the primary message.
        println("Internal compiler error: this is a bug in the compiler, not your code. Please contact a TA.")
        Logger.error { e.stackTraceToString() }
        exitProcess(1)
    }

    output.spacings.forEach(::println)
    outputFile.writeText(output.verilog)
    if (timingReportFile != null) output.timingReport?.let { timingReportFile.writeText(it) }
}

fun createDelayModelFromFile(yaml: File): PropagationDelay {
    return YamlDelayModel(yaml)
}

object BuildInfo {
    val version: String = BuildInfo::class.java.`package`.implementationVersion ?: "dev"
}

/** Sentinel [Gapl.retimingClockPeriod] value meaning "not provided" / "min" - see [Compiler.Options.retimingClockPeriod]. */
private const val MIN_CLOCK_PERIOD = -1

class Gapl : CliktCommand(name = "gapl") {

    override fun help(context: Context) = "Compiles GAPL source files to Verilog."

    init {
        versionOption(BuildInfo.version)
    }

    private val inputFiles: List<File> by argument(
        name = "FILES",
        help = "GAPL source files to compile.",
    ).file(mustExist = true, canBeDir = false, mustBeReadable = true).multiple(required = true)

    private val output: File by option(
        "-o", "--output",
        help = "Output Verilog file.",
    ).file(canBeDir = false).required()

    private val flatten: Mode? by option(
        "--flatten",
        help = "Inlining strategy. If omitted, derived from --retiming-solver when retiming is " +
            "requested (monolithic solvers require all, hierarchical solvers require none); " +
            "defaults to all otherwise.",
    ).choice(Mode.entries.associate { it.name.lowercase() to it })

    private val literalSimplification: Boolean by option(
        "--literal-simplification",
        help = "Dedupe identical literal nodes to one canonical node per (size, value).",
    ).flag("--no-literal-simplification", default = true)

    private val stdLib: Boolean by option(
        "--std-lib",
        help = "Prepend and include the GAPL standard library.",
    ).flag("--no-std-lib", default = true)

    private val constantSimplification: Boolean by option(
        "--constant-simplification",
        hidden = true, // experimental, unconditionally crashes - see compiler/CLAUDE.md gotchas
    ).flag(default = false)

    private val retime: File? by option(
        "--retime",
        help = "YAML delay-model file. Providing this enables retiming.",
    ).file(mustExist = true, canBeDir = false, mustBeReadable = true)

    private val retimingClockPeriod: Int by option(
        "--retiming-clock-period",
        help = "Target clock period for retiming, in nanoseconds (decimals allowed, to the picosecond), or " +
            "\"min\". Defaults to min.",
    ).convert { raw ->
        if (raw.equals("min", ignoreCase = true)) MIN_CLOCK_PERIOD
        else raw.toBigDecimalOrNull()?.movePointRight(3)?.takeIf { it.signum() > 0 && it.stripTrailingZeros().scale() <= 0 }
            ?.intValueExact() ?: fail("must be \"min\" or a positive number of nanoseconds, to the picosecond")
    }.default(MIN_CLOCK_PERIOD)

    private val retimingSolver: RetimingSolverId? by option(
        "--retiming-solver",
        help = "Solver used for the final retiming. fast/minimal-register/scc/dag are monolithic " +
            "(require --flatten all); hierarchical-minimal-register and " +
            "per-port-hierarchical-minimal-register are hierarchical (require --flatten none or " +
            "recursive). The per-port solver summarises a module boundary per port rather than " +
            "per module, which lets a module's ports sit at different pipeline depths - needed " +
            "whenever a caller has a feedback loop through a submodule. dag additionally " +
            "requires the circuit to be fully acyclic (no register-protected loops). Defaults to " +
            "fast with --flatten all, and to per-port-hierarchical-minimal-register otherwise.",
    ).choice(RetimingSolverId.entries.associate { it.id to it })

    private val retimingMinClockPeriodSolver: RetimingSolverId? by option(
        "--retiming-min-clock-period-solver",
        help = "Solver used when searching for the minimum clock period (--retiming-clock-period " +
            "min). Must be the same kind (monolithic/hierarchical) as --retiming-solver. Defaults " +
            "to fast for monolithic solvers, and to the matching hierarchical solver otherwise.",
    ).choice(RetimingSolverId.entries.associate { it.id to it })

    private val retimingMaintainsTiming: Boolean by option(
        "--retiming-maintains-timing",
        help = "Should the retiming algorithm maintain the timing characteristics of the original circuit?",
    ).flag(default = false)

    private val delayModel: File? by option(
        "--delay-model",
        help = "YAML delay-model file for the timing report and the timing passes. Defaults to --retime's.",
    ).file(mustExist = true, canBeDir = false, mustBeReadable = true)

    private val timingReport: File? by option(
        "--timing-report",
        help = "Write a timing report here: the critical path, and every loop's iteration bound (the " +
            "clock period no retiming can go below). Needs a delay model.",
    ).file(canBeDir = false)

    private val propagateConstants: Boolean by option(
        "--propagate-constants",
        help = "Remove operators that constants reduce to a constant or a copy of an input (x & 0, x + 0, " +
            "a mux with a constant selector, ...).",
    ).flag(default = false)

    private val collapseXor: Boolean by option(
        "--collapse-xor",
        help = "Rebuild linear logic - XORs, NOTs, constant shifts, and muxes like s ? (x ^ K) : x - as one balanced " +
            "tree of one-bit XORs per output bit, wherever that finishes earlier without growing the design " +
            "(CRC32's chain of 256 rounds becomes 8 levels). Needs a delay model.",
    ).flag(default = false)

    private val reassociate: Boolean by option(
        "--reassociate",
        help = "Regroup chains of one associative operator (add, multiply, and/or/xor) so the latest-arriving " +
            "operands are combined last, and a loop's own values after everything else. Needs a delay model.",
    ).flag(default = false)

    private val multiOperandAdd: Boolean by option(
        "--multi-operand-add",
        help = "Fuse (a + b) + c into one three-operand add, emitted as a + b + c, wherever the delay model says " +
            "it finishes earlier (its multiAddition entry; without one, nothing is fused). Needs a delay model.",
    ).flag(default = false)

    private val maxFanout: Int? by option(
        "--max-fanout",
        help = "Mark the control nets that fan out widest - the enable every register uses, each ready and " +
            "island enable port, and lowered handshake nets driving more than N bits - (* max_fanout = N *), " +
            "so synthesis replicates their drivers.",
    ).convert { raw -> raw.toIntOrNull()?.takeIf { it > 0 } ?: fail("must be a positive integer") }

    private val logLevel: Logger.Level by option(
        "--log-level",
        help = "Logging verbosity.",
    ).choice(Logger.Level.entries.associate { it.name.lowercase() to it }).default(Logger.Level.ERROR)

    override fun run() {
        Logger.setLevel(logLevel)

        val options = Compiler.Options(
            flattenMode = flatten,
            literalSimplification = literalSimplification,
            constantSimplification = constantSimplification,
            includeStdLib = stdLib,
            retime = retime?.let { createDelayModelFromFile(it) },
            retimingClockPeriod = retimingClockPeriod.takeIf { it != MIN_CLOCK_PERIOD },
            retimingSolverId = retimingSolver,
            retimingMinClockPeriodSolverId = retimingMinClockPeriodSolver,
            retimingMaintainTiming = retimingMaintainsTiming,
            delayModel = delayModel?.let { createDelayModelFromFile(it) },
            timingReport = timingReport != null,
            propagateConstants = propagateConstants,
            collapseXor = collapseXor,
            reassociate = reassociate,
            multiOperandAdd = multiOperandAdd,
            maxFanout = maxFanout,
        )

        compile(inputFiles, output, options, timingReport)
    }
}

fun main(args: Array<String>) = Gapl().main(args)
