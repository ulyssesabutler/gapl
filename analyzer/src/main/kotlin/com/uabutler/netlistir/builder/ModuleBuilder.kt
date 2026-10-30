package com.uabutler.netlistir.builder

import com.uabutler.ast.node.ProgramNode
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.Diagnostic
import com.uabutler.diagnostics.DiagnosticsCollector
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.netlistir.builder.util.BuilderDiagnosticException
import com.uabutler.netlistir.builder.util.Datatype
import com.uabutler.netlistir.builder.util.ModuleInstantiationTracker
import com.uabutler.netlistir.builder.util.ProgramContext
import com.uabutler.netlistir.builder.util.findCombinationalLoops
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.IntegerRegisterFunction
import com.uabutler.netlistir.util.InvocationGraph
import com.uabutler.netlistir.util.RegisterFunction
import com.uabutler.util.Logger
import com.uabutler.util.PredefinedFunctionNames

class ModuleBuilder(
    val program: ProgramNode,
    // Used only to prefer a combinational-loop diagnostic's anchor span in the user's own source
    // over one inside the invisible prepended stdlib text - see validateNoCombinationalLoops.
    // Defaults to 0 ("nothing is stdlib") so existing callers/tests that don't care don't need to
    // pass it.
    private val stdLibLineOffset: Int = 0,
) {

    val programContext = ProgramContext(program)
    private val functionNodes = program.functions
        .associateBy { it.identifier.value }

    private val moduleInstantiationTracker = ModuleInstantiationTracker(
        programContext = programContext,
        functionNodes = functionNodes,
    )

    private val diagnosticsCollector = DiagnosticsCollector()

    // Spans are recorded per-function inside NodeBuilder, but the combinational-loop check runs
    // across every built module at once (a loop can span a function call), after every individual
    // NodeBuilder has already finished - so spans are pulled out and merged here as each module
    // finishes building, rather than looked up from any single NodeBuilder instance.
    private val nodeSpans = mutableMapOf<Node, SourceSpan>()

    // Every island any function creates, with its call site - see NodeBuilder.islands.
    private val islands = mutableListOf<Pair<Module.Invocation, SourceSpan>>()

    // Each built function's first port with a datatype not yet compiled - see refuseUncompiledDatatypes.
    private val uncompiledPorts = linkedMapOf<String, Triple<String, Datatype, SourceSpan>>()

    data class Result(
        val modules: List<MutableModule>,
        val diagnostics: List<Diagnostic>,
    )

    fun buildAllModules(): Result {
        // Datatype definitions are checked where they are used, so check the non-generic ones here too.
        programContext.concreteDatatypeDefinitions.forEach {
            try {
                programContext.buildDefinedDatatype(it, emptyList(), emptyList(), it.span)
            } catch (e: BuilderDiagnosticException) {
                diagnosticsCollector.report(e.diagnostic)
            }
        }

        /* First, add all concrete modules to the set of modules. These are modules that don't have any
         * generic parameters. These modules can be built without any additional information or context. To build
         * any other module, we need to know the actual parameter values.
         */
        program.functions
            .filter { it.genericInterfaces.isEmpty() && it.genericParameters.isEmpty() }
            .forEach {
                try {
                    moduleInstantiationTracker.visitModule(
                        Module.Invocation(
                            gaplFunctionName = it.identifier.value,
                            interfaces = emptyList(),
                            parameters = emptyList(),
                        ),
                        it.span,
                    )
                } catch (e: BuilderDiagnosticException) {
                    diagnosticsCollector.report(e.diagnostic)
                }
            }

        /* This loop just builds any unbuilt modules. While building those modules, we might add additional module
         * instantiations. Those that haven't been encountered yet will be built on the next run.
         */
        // Split out from the previously-monolithic "Netlist Builder" timer so the module-build
        // loop and the two whole-program loop checks below show up as separate phases - see the
        // TODO below on why this granularity matters.
        Logger.run("Building Modules", Logger.Level.INFO) {
            do {
                val preLoopIncompleteModules = moduleInstantiationTracker.getUnbuiltModules()

                preLoopIncompleteModules.forEach {
                    try {
                        val module = buildModule(it)

                        moduleInstantiationTracker.addBuiltModule(
                            instantiation = it.moduleInvocation,
                            module = module
                        )
                    } catch (e: BuilderDiagnosticException) {
                        diagnosticsCollector.report(e.diagnostic)
                        moduleInstantiationTracker.markFailed(it.moduleInvocation)
                    }
                }

                val postLoopIncompleteModules = moduleInstantiationTracker.getUnbuiltModules()
            } while (postLoopIncompleteModules.isNotEmpty())
        }

        val modules = moduleInstantiationTracker.getModules()
        Logger.info { "Built module count: ${modules.size}" }

        validateIslandsRegisterFree(modules)

        // Profiled (see netfpga-perf-analysis investigation) - the module-build loop above is
        // never the bottleneck (sub-second even on large designs). The Combinational Loop Check
        // below used to be: an earlier version of findCombinationalLoops recursively flattened the
        // whole call tree, which re-flattened a shared child graph once per call site instead of
        // once per distinct module, so work scaled with the number of root-to-leaf paths through
        // the invocation DAG - 696s compiling netfpga's aes processor. See
        // CombinationalLoopDetector.kt's own doc comment for the bottom-up port-reachability-summary
        // approach that replaced it (~0.05s on the same design, byte-identical Verilog output).
        // The recursive-invocation check must run, and must be clean, before the combinational-loop
        // check below: that check builds a whole-program graph via the same converter compiler's
        // retiming pass uses, which requires the invocation graph to be a DAG (it topologically sorts
        // it to inline calls bottom-up) and throws an uncaught exception otherwise - exactly what an
        // unchanged-parameter recursive call produces. It also resolves wire connections eagerly
        // (throws on an unconnected input wire, and NPEs on a ModuleInvocationNode referencing a
        // module that failed to build), so any earlier diagnostic already means the netlist may be
        // structurally incomplete - skip rather than risk those crashes analyzing something already
        // known to be broken.
        if (diagnosticsCollector.diagnostics().isEmpty()) {
            val foundRecursiveInvocation = Logger.run("Recursive Invocation Check", Logger.Level.INFO) {
                validateNoRecursiveInvocation(modules)
            }
            if (!foundRecursiveInvocation) {
                Logger.run("Combinational Loop Check", Logger.Level.INFO) {
                    validateNoCombinationalLoops(modules)
                }
            }
        }

        refuseUncompiledDatatypes()

        return Result(
            modules = modules,
            diagnostics = diagnosticsCollector.diagnostics(),
        )
    }

    private fun buildModule(
        instantiation: ModuleInstantiationTracker.ModuleInstantiation,
    ) = MutableModule(
        invocation = instantiation.moduleInvocation,
    ).also { module ->
        val nodeBuilder = NodeBuilder(
            programContext = programContext,
            moduleInstantiationTracker = moduleInstantiationTracker,
            module = module,
            functionDefinitionAstNode = instantiation.astNode,
            interfaceValuesContext = instantiation.genericInterfaceValues,
            parameterValuesContext = instantiation.genericParameterValues,
            diagnosticsCollector = diagnosticsCollector,
        )
        nodeBuilder.buildNodesIntoModule()
        nodeSpans.putAll(nodeBuilder.nodeSpans)
        islands.addAll(nodeBuilder.islands)
        nodeBuilder.uncompiledPorts.firstOrNull()?.let { uncompiledPorts.putIfAbsent(instantiation.astNode.identifier.value, it) }
    }

    /*
     * Every datatype is checked, but not all are compiled yet: a channel is built as its base's wires plus
     * valid / ready / one `last`, with no stage tracking - so a `seq` (stage 3d) or a second stream level
     * would compile to the wrong circuit. Refused once everything else is clean, so a checked design's only
     * error is this one.
     */
    private fun refuseUncompiledDatatypes() {
        if (diagnosticsCollector.diagnostics().isNotEmpty()) return
        uncompiledPorts.forEach { (functionName, port) ->
            val (portName, datatype, span) = port
            diagnosticsCollector.reportError(BuilderDiagnosticKind.DatatypeNotYetCompiled(functionName, portName, datatype.describe()), span)
        }
    }

    /*
     * An island must be combinational: @pure is combinational (type-system.md §6), and before layer 2
     * that is enforced only where it matters, on islands. So an island's callee may not contain a register,
     * directly or anywhere in what it calls. A callee that failed to build is skipped - it already has a
     * diagnostic of its own.
     */
    private fun validateIslandsRegisterFree(modules: List<MutableModule>) {
        val modulesByInvocation = modules.associateBy { it.invocation }
        val registerOwners = mutableMapOf<Module.Invocation, String?>()

        // The name of the function holding a register somewhere under this invocation, or null if none does.
        fun registerOwner(invocation: Module.Invocation): String? {
            if (invocation in registerOwners) return registerOwners[invocation]
            registerOwners[invocation] = null // a recursive call is reported separately; don't loop on it

            val owner = when (PredefinedFunctionNames.from(invocation.gaplFunctionName)) {
                PredefinedFunctionNames.REGISTER, PredefinedFunctionNames.INTEGER_REGISTER -> invocation.gaplFunctionName
                else -> modulesByInvocation[invocation]?.getBodyNodes()?.firstNotNullOfOrNull { node ->
                    when (node) {
                        is PredefinedFunctionNode -> when (node.predefinedFunction) {
                            is RegisterFunction, is IntegerRegisterFunction -> invocation.gaplFunctionName
                            else -> null
                        }
                        is ModuleInvocationNode -> registerOwner(node.invocation)
                        else -> null
                    }
                }
            }

            registerOwners[invocation] = owner
            return owner
        }

        islands.forEach { (invocation, span) ->
            registerOwner(invocation)?.let { owner ->
                diagnosticsCollector.reportError(BuilderDiagnosticKind.IslandContainsRegister(invocation.gaplFunctionName, owner), span)
            }
        }
    }

    // Returns true if at least one cycle was found (and reported) - the caller uses this to decide
    // whether it's safe to run the combinational-loop check afterward (see buildAllModules).
    private fun validateNoRecursiveInvocation(modules: List<MutableModule>): Boolean {
        val cycles = InvocationGraph(modules).findCycles()

        cycles.forEach { cycle ->
            // Same anchor-selection reasoning as validateNoCombinationalLoops: prefer a call site the
            // user can actually see over one inside the invisible prepended stdlib text, among an
            // otherwise-arbitrary choice of which call site in the cycle to point at.
            val rankedCallSites = cycle.callSites.sortedWith(compareBy(
                { node -> node.name().startsWith("anonymous_") },
                { node -> node.name() },
                { node -> node.parentModule.invocation.gaplFunctionName },
            ))
            val anchorNode = rankedCallSites.firstOrNull { nodeSpans.getValue(it).startLine > stdLibLineOffset }
                ?: rankedCallSites.first()
            val span = nodeSpans.getValue(anchorNode)

            val involvedFunctions = cycle.modules.map { it.invocation.gaplFunctionName }.distinct().sorted()

            diagnosticsCollector.reportError(BuilderDiagnosticKind.RecursiveInvocation(involvedFunctions), span)
        }

        return cycles.isNotEmpty()
    }

    private fun validateNoCombinationalLoops(modules: List<MutableModule>) {
        findCombinationalLoops(modules).forEach { loop ->
            // loop is already ranked most-to-least relevant (see findCombinationalLoops); the only
            // thing it can't judge for itself is visibility - a node inside the prepended stdlib
            // text is invisible/unclickable to the user, so among equally-ranked candidates prefer
            // whichever one the user can actually see in their own file.
            val anchorNode = loop.firstOrNull { nodeSpans.getValue(it).startLine > stdLibLineOffset } ?: loop.first()
            val span = nodeSpans.getValue(anchorNode)

            val involvedNodes = loop.map {
                BuilderDiagnosticKind.CombinationalLoop.NodeInLoop(
                    nodeName = it.name(),
                    functionName = it.parentModule.invocation.gaplFunctionName,
                )
            }.distinct() // the same (name, function) pair can repeat many times across call sites of one generic helper

            diagnosticsCollector.reportError(BuilderDiagnosticKind.CombinationalLoop(involvedNodes), span)
        }
    }

}
