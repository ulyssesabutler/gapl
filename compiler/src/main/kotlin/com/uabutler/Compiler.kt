package com.uabutler

import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.util.Spacing
import com.uabutler.diagnostics.DiagnosticsException
import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.analysis.TimingReport
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.transformer.ConstantSimplifier
import com.uabutler.netlistir.transformer.Flattener
import com.uabutler.netlistir.transformer.IslandRetimer
import com.uabutler.netlistir.transformer.isProtocolModule
import com.uabutler.netlistir.transformer.LiteralSimplifier
import com.uabutler.netlistir.transformer.MultiOperandAdder
import com.uabutler.netlistir.transformer.PartialConstantPropagator
import com.uabutler.netlistir.transformer.Reassociator
import com.uabutler.netlistir.transformer.XorCollapser
import com.uabutler.netlistir.transformer.PassThroughRemover
import com.uabutler.netlistir.transformer.Renamer
import com.uabutler.netlistir.transformer.Retimer
import com.uabutler.netlistir.transformer.RetimingSolverId
import com.uabutler.netlistir.transformer.RetimingSolverKind
import com.uabutler.netlistir.transformer.StandardLibraryFilter
import com.uabutler.netlistir.transformer.Transformer
import com.uabutler.netlistir.util.HandshakeLowering
import com.uabutler.util.PropagationDelay
import com.uabutler.util.Logger
import com.uabutler.verilogir.builder.VerilogBuilder
import com.uabutler.verilogir.builder.creator.util.Identifier

/**
 * Thrown for a self-consistent but invalid combination of [Compiler.Options] (e.g. an explicit
 * --flatten value incompatible with the chosen --retiming-solver) — a mistake in how the compiler
 * was invoked, not a bug in the compiler itself or an error in the GAPL source. Callers should
 * report this the same way as a CLI usage error, not as an internal compiler error.
 */
class InvalidCompilerOptionsException(message: String) : Exception(message)

/**
 * Thrown when a solver could not find any retiming of the circuit that meets the requested clock
 * period — the target is genuinely unreachable given the circuit's own critical path/register
 * structure, not a bug in the compiler or a self-inconsistent set of options. Callers should
 * report this the same way as a CLI usage error, not as an internal compiler error.
 */
class RetimingInfeasibleException(message: String) : Exception(message)

object Compiler {

    data class Options(
        val flattenMode: Flattener.Mode?,
        val literalSimplification: Boolean,
        val constantSimplification: Boolean,
        val includeStdLib: Boolean,
        val retime: PropagationDelay?,
        /** In picoseconds, like the delay model's delays ([PropagationDelay]). */
        val retimingClockPeriod: Int?,
        val retimingSolverId: RetimingSolverId?,
        val retimingMinClockPeriodSolverId: RetimingSolverId?,
        val retimingMaintainTiming: Boolean,
        /** The delay model for the timing passes and report (timing-optimizations.md); `--retime`'s if not given. */
        val delayModel: PropagationDelay? = null,
        /** Produce a timing report (pass 1) - see [compileWithReport]. */
        val timingReport: Boolean = false,
        /** Partial constant propagation (pass 2). */
        val propagateConstants: Boolean = false,
        /** Collapsing linear (XOR) logic into balanced trees per bit (todo.md); needs a delay model. */
        val collapseXor: Boolean = false,
        /** Reassociation by arrival time (pass 3); needs a delay model. */
        val reassociate: Boolean = false,
        /** Multi-operand addition (pass 4); needs a delay model. */
        val multiOperandAdd: Boolean = false,
        /** Mark the widest control nets `(* max_fanout = N *)` (pass 10). */
        val maxFanout: Int? = null,
    ) {
        val effectiveDelayModel get() = delayModel ?: retime
        val analyzerOptions get() = Analyzer.Options(includeStdLib)
    }

    // --retiming-solver is optional. Given one, it decides everything, including which --flatten
    // mode is required. Without one, the choice follows whatever --flatten asks for: `all` is
    // monolithic territory, and anything else needs a hierarchical solver - where per-port is the
    // default, because it handles every case the whole-module solver does *plus* designs whose
    // caller holds a feedback loop through a submodule, which a whole-module boundary summary
    // cannot express at any clock period. `hierarchical-minimal-register` remains selectable
    // explicitly.
    private fun resolveRetimingSolverId(options: Options): RetimingSolverId {
        options.retimingSolverId?.let { return it }
        return when (options.flattenMode) {
            null, Flattener.Mode.ALL -> RetimingSolverId.FAST
            Flattener.Mode.NONE, Flattener.Mode.RECURSIVE -> RetimingSolverId.PER_PORT_HIERARCHICAL_MINIMAL_REGISTER
        }
    }

    // -flatten is optional: when the user doesn't pass it, the required mode is derived from the
    // chosen retiming solver's kind (monolithic solvers need everything flattened; hierarchical
    // solvers need the native module hierarchy intact). When retiming isn't requested at all,
    // there's no solver kind to derive from, so this just preserves the old always-"all" default.
    // An explicit -flatten value that conflicts with the solver's requirement is a hard error,
    // never silently overridden.
    private fun resolveFlattenMode(options: Options, solverId: RetimingSolverId): Flattener.Mode {
        if (options.retime == null) return options.flattenMode ?: Flattener.Mode.ALL

        val requiredKind = solverId.kind
        val requiredFlattenMode = when (requiredKind) {
            RetimingSolverKind.MONOLITHIC -> Flattener.Mode.ALL
            RetimingSolverKind.HIERARCHICAL -> Flattener.Mode.NONE
        }

        val explicit = options.flattenMode ?: return requiredFlattenMode
        val explicitKind = if (explicit == Flattener.Mode.ALL) RetimingSolverKind.MONOLITHIC else RetimingSolverKind.HIERARCHICAL
        if (explicitKind != requiredKind) {
            throw InvalidCompilerOptionsException(
                "--flatten $explicit is incompatible with --retiming-solver ${solverId.id} (requires a $requiredKind flatten mode)"
            )
        }
        return explicit
    }

    private fun resolveMinClockPeriodSolverId(options: Options, solverId: RetimingSolverId): RetimingSolverId {
        val solverKind = solverId.kind
        val default = when (solverKind) {
            RetimingSolverKind.MONOLITHIC -> RetimingSolverId.FAST
            // Hierarchical retimers search with their own solver rather than a cheaper oracle, so
            // the only coherent default is the solver actually selected - defaulting to a *different*
            // hierarchical solver would search against a different feasibility notion than the one
            // used for the final retiming.
            RetimingSolverKind.HIERARCHICAL -> solverId
        }

        val explicit = options.retimingMinClockPeriodSolverId ?: return default
        if (explicit.kind != solverKind) {
            throw InvalidCompilerOptionsException(
                "--retiming-min-clock-period-solver ${explicit.id} is a ${explicit.kind} solver, but --retiming-solver ${solverId.id} is $solverKind"
            )
        }
        return explicit
    }

    /**
     * Whether retiming must go island by island (stage 2d): the design uses a protocol. Retiming a protocol'd
     * function itself would add latency at its boundary - delaying i$$ready relative to i$$valid, say - which breaks
     * the handshake, so only islands are retimed, monolithically, with their latency fed back into the control
     * ([IslandRetimer]), stalling a `@ready_valid` island as a whole.
     */
    private fun checkIslandRetiming(modules: List<Module>, solverId: RetimingSolverId): Boolean {
        if (modules.none(::isProtocolModule)) return false
        if (solverId.kind != RetimingSolverKind.MONOLITHIC) {
            throw InvalidCompilerOptionsException(
                "--retime on a design using @valid or @ready_valid retimes each island on its own, so it needs a monolithic solver " +
                    "(--flatten all), not ${solverId.id}"
            )
        }
        return true
    }

    /**
     * What [compileWithReport] produces: the Verilog, the timing report if one was asked for, and what a top-level
     * `@valid(k)` or `@valid(*)` requires of its environment (printed on every compile: type-system.md).
     */
    data class Output(val verilog: String, val timingReport: String?, val spacings: List<String> = emptyList())

    /**
     * [beforeRename] sees the netlist after every transformer but [Renamer], while node names still say
     * where each node came from.
     */
    fun runNetlistTransformers(
        inputNetlist: List<Module>,
        options: Options,
        beforeRename: ((List<Module>) -> Unit)? = null,
    ): List<Module> {
        val effectiveRetimingSolverId = resolveRetimingSolverId(options)
        val effectiveFlattenMode = resolveFlattenMode(options, effectiveRetimingSolverId)
        val islandRetiming = options.retime != null && checkIslandRetiming(inputNetlist, effectiveRetimingSolverId)

        val transformers = Logger.run("Building Transformer List") {
            buildList {
                if (effectiveFlattenMode != Flattener.Mode.NONE) {
                    Logger.debug { "Flattener" }
                    add(Flattener(effectiveFlattenMode, keepProtocolBoundaries = islandRetiming))
                }

                if (options.includeStdLib) {
                    Logger.debug { "Standard Library Filter" }
                    add(StandardLibraryFilter)
                }

                if (options.constantSimplification) {
                    Logger.debug { "Constant Simplifier" }
                    add(ConstantSimplifier)
                    TODO()
                }

                if (options.literalSimplification) {
                    Logger.debug { "Literal Simplifier" }
                    add(LiteralSimplifier)
                }

                Logger.debug { "PassThrough Remover" }
                add(PassThroughRemover)

                if (options.propagateConstants) {
                    Logger.debug { "Partial Constant Propagator" }
                    add(PartialConstantPropagator)
                }

                if (options.collapseXor) {
                    Logger.debug { "XOR Collapser" }
                    add(XorCollapser(options.effectiveDelayModel!!))
                }

                if (options.reassociate) {
                    Logger.debug { "Reassociator" }
                    add(Reassociator(options.effectiveDelayModel!!))
                }

                if (options.multiOperandAdd) {
                    Logger.debug { "Multi-Operand Adder" }
                    add(MultiOperandAdder(options.effectiveDelayModel!!))
                }

                if (options.retime != null) {
                    val retimeMode = when (effectiveRetimingSolverId.kind) {
                        RetimingSolverKind.MONOLITHIC -> Retimer.Mode.MONOLITH
                        RetimingSolverKind.HIERARCHICAL -> Retimer.Mode.HIERARCHICAL
                    }

                    val retimer = Retimer(
                        mode = retimeMode,
                        delay = options.retime,
                        targetClockPeriod = options.retimingClockPeriod,
                        retimingSolverId = effectiveRetimingSolverId,
                        minClockPeriodSolverId = resolveMinClockPeriodSolverId(options, effectiveRetimingSolverId),
                        maintainTiming = options.retimingMaintainTiming,
                    )
                    add(if (islandRetiming) IslandRetimer(retimer) else retimer)
                }

                if (beforeRename != null) {
                    add(object : Transformer {
                        override fun transform(original: List<Module>) = original.also(beforeRename)
                    })
                }

                Logger.debug { "Renamer" }
                add(Renamer)
            }
        }

        return Logger.run("Running Transformers") {
            transformers.fold(inputNetlist) { intermediate, transformer ->
                Logger.run("Running ${transformer::class.simpleName}", Logger.Level.INFO) {
                    transformer.transform(intermediate).also {
                        Logger.run("Original Module List", Logger.Level.TRACE) {
                            Logger.trace { "${intermediate.size} modules" }
                            intermediate.forEach { Logger.trace { Identifier.module(it.invocation) } }
                        }
                        Logger.run("Transformed Module List", Logger.Level.TRACE) {
                            Logger.trace { "${it.size} modules" }
                            it.forEach { Logger.trace { Identifier.module(it.invocation) } }
                        }
                    }
                }
            }
        }
    }

    fun compile(gapl: String, options: Options): String = compileWithReport(gapl, options).verilog

    /**
     * Each top-level `@valid` function with a written spacing, and what it requires: items at least k cycles apart.
     * `@valid(*)` is 1 unless island retiming chose more. Plain `@valid` (k = 1) needs no line.
     */
    fun topLevelSpacings(modules: List<Module>): List<String> {
        val called = modules.flatMap { it.getBodyNodes() }.filterIsInstance<ModuleInvocationNode>().map { it.invocation }.toSet()
        return modules.filter { it.invocation !in called }.mapNotNull { module ->
            val name = module.invocation.gaplFunctionName
            val k = when (val spacing = module.spacing) {
                is Spacing.Fixed -> spacing.cycles.takeIf { it > 1 } ?: return@mapNotNull null
                is Spacing.Chosen -> spacing.cycles
                Spacing.Free -> 1
                null -> return@mapNotNull null
            }
            "$name is ${module.spacing}: its inputs must be at least $k cycle${if (k == 1) "" else "s"} apart"
        }
    }

    fun compileWithReport(gapl: String, options: Options): Output {
        val delayModel = options.effectiveDelayModel
        if (options.timingReport && delayModel == null) {
            throw InvalidCompilerOptionsException("--timing-report needs a delay model (--delay-model or --retime)")
        }
        if (options.collapseXor && delayModel == null) {
            throw InvalidCompilerOptionsException("--collapse-xor needs a delay model (--delay-model or --retime)")
        }
        if (options.reassociate && delayModel == null) {
            throw InvalidCompilerOptionsException("--reassociate needs a delay model (--delay-model or --retime)")
        }
        if (options.multiOperandAdd && delayModel == null) {
            throw InvalidCompilerOptionsException("--multi-operand-add needs a delay model (--delay-model or --retime)")
        }
        val analysis = Logger.run("Analyzer", Logger.Level.INFO) { Analyzer.analyzeFull(gapl, options.analyzerOptions) }

        if (analysis.diagnostics.isNotEmpty()) {
            throw DiagnosticsException(analysis.diagnostics)
        }

        val initialNetlistModules = analysis.modules!!

        // Timed on a lowered copy, so the handshake control is gates and registers like everything else.
        var timingReport: String? = null
        val reportHook: ((List<Module>) -> Unit)? = if (options.timingReport) { modules ->
            timingReport = Logger.run("Timing Report", Logger.Level.INFO) {
                TimingReport(delayModel!!, analysis.nodeSpans, gapl).render(HandshakeLowering.lower(modules))
            }
        } else null

        val transformedModules = Logger.run("Transformers", Logger.Level.INFO) { runNetlistTransformers(initialNetlistModules, options, reportHook) }

        // Last, so handshake primitives stay first-class through every transformer, retiming included.
        val loweredModules = Logger.run("Handshake Lowering", Logger.Level.INFO) { HandshakeLowering.lower(transformedModules) }

        val verilogIrModules = Logger.run("Verilog IR Builder", Logger.Level.INFO) {
            loweredModules.map { VerilogBuilder.verilogModuleFromGAPLModule(it, options.maxFanout) }
        }
        val verilog = Logger.run("Verilog Serializer", Logger.Level.INFO) { verilogIrModules.joinToString("\n") { it.verilogSerialize() } }
        return Output(verilog, timingReport, topLevelSpacings(transformedModules))
    }

}
