package diagnostics

import com.uabutler.Analyzer
import com.uabutler.diagnostics.Diagnostic
import com.uabutler.diagnostics.DiagnosticsException

object AnalyzerDiagnosticsTestUtil {

    val defaultOptions = Analyzer.Options(
        includeStdLib = false,
    )

    fun compileExpectingDiagnostics(gapl: String, options: Analyzer.Options = defaultOptions): List<Diagnostic> {
        return try {
            val result = Analyzer.analyze(gapl, options)
            check(result.diagnostics.isNotEmpty()) { "expected diagnostics but got none" }
            result.diagnostics
        } catch (e: DiagnosticsException) {
            e.diagnostics
        }
    }

    // Like compileExpectingDiagnostics, but also runs ModuleBuilder - needed for diagnostics that
    // only surface from netlist-building (BuilderDiagnosticKind), not parsing/resolving alone.
    fun compileFullExpectingDiagnostics(gapl: String, options: Analyzer.Options = defaultOptions): List<Diagnostic> {
        return try {
            val result = Analyzer.analyzeFull(gapl, options)
            check(result.diagnostics.isNotEmpty()) { "expected diagnostics but got none" }
            result.diagnostics
        } catch (e: DiagnosticsException) {
            e.diagnostics
        }
    }
}

/**
 * Island control carries `last` flags beside `valid`: a `@valid` island's delay (output i > 0 from input i) and a
 * `@ready_valid` island's control (its last_out_k from last_in_k, and an accumulator's `last`). Unretimed they are
 * relays for them. Returns the input a relayed output comes from, or null - for tests tracing a flag to its source.
 */
fun lastRelaySource(node: com.uabutler.netlistir.netlist.Node, source: com.uabutler.netlistir.netlist.OutputWire): com.uabutler.netlistir.netlist.InputWire? {
    if (node !is com.uabutler.netlistir.netlist.PredefinedFunctionNode) return null
    val index = node.outputWires().indexOf(source)
    return when (val function = node.predefinedFunction) {
        is com.uabutler.netlistir.util.ValidDelayFunction -> if (index > 0) node.inputWires()[index] else null
        is com.uabutler.netlistir.util.IslandControlFunction ->
            (0 until function.lastCount).firstOrNull { function.lastOut(it) == index }?.let { node.inputWires()[function.lastIn(it)] }
                ?: if (function.accumulator && index == function.accumulatorLastOut) node.inputWires()[function.accumulatorLastIn] else null
        // map_lifecycles' outer last comes out of its queue from the input's flag; a stage delay passes each port on.
        is com.uabutler.netlistir.util.LifecycleFlagQueueFunction -> if (index == function.outerLast) node.inputWires()[function.flag] else null
        is com.uabutler.netlistir.util.StageDelayFunction -> if (index in 1..function.lastCount) node.inputWires()[index] else null
        else -> null
    }
}
