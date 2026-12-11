package com.uabutler.netlistir.analysis

import com.uabutler.diagnostics.SourceSpan
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputNode
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.util.PropagationDelay

/**
 * The text of `--timing-report` (timing-optimizations.md, pass 1): per module, the critical path and every
 * loop's iteration bound, each with the time it spends per operator. Each step is placed by the source line
 * of the node it descends from ([Node.origin], [spans]); inlining loses which call site, so every copy of a
 * function's operation shows that function's line.
 */
class TimingReport(
    private val delay: PropagationDelay,
    private val spans: Map<Node, SourceSpan> = emptyMap(),
    source: String? = null,
) {
    private val sourceLines = source?.lines()

    fun render(modules: List<Module>): String = buildString {
        appendLine("GAPL timing report")
        appendLine("Delays are the delay model's, summed register to register. A loop's iteration bound is its")
        appendLine("combinational delay divided by the registers on it: no retiming can make the clock period")
        appendLine("shorter than the largest bound. Submodule calls are opaque - compile with --flatten all")
        appendLine("(the default) to time through them.")
        modules.forEach { appendLine(); append(renderModule(it)) }
    }

    fun renderModule(module: Module): String = buildString {
        val analysis = TimingAnalysis(module, delay)
        appendLine("module ${module.identifier()}")

        val critical = analysis.criticalPath()
        if (critical == null) {
            appendLine("  no combinational paths")
        } else {
            appendLine("  critical path: ${critical.arrival}, into ${describeNode(critical.endpoint)}")
            appendBreakdown(critical.steps.map { it.pin.node }, analysis)
            appendSteps(critical.steps)
        }

        val loops = analysis.loops()
        if (loops.isEmpty()) {
            appendLine("  loops: none - every path can be pipelined")
        } else {
            appendLine("  loops: ${loops.size}; the clock period cannot go below ${format(loops.first().bound)}")
            loops.forEachIndexed { i, loop ->
                val registers = loop.registers.joinToString(", ") { "${operator(it)} at ${location(it)}" }
                appendLine("  loop ${i + 1}: bound ${format(loop.bound)} = ${loop.delay} / ${loop.registers.size} register(s) ($registers)")
                appendBreakdown(loop.path.map { it.pin.node }, analysis)
                appendSteps(loop.path)
            }
        }
    }

    private fun format(value: Double) = if (value == Math.floor(value)) value.toLong().toString() else "%.2f".format(value)

    private fun StringBuilder.appendBreakdown(nodes: List<Node>, analysis: TimingAnalysis) {
        val byOperator = nodes
            .filter { analysis.nodeDelay(it) > 0 }
            .groupBy { operator(it) }
            .map { (name, group) -> Triple(name, group.size, group.sumOf { analysis.nodeDelay(it) }) }
            .sortedByDescending { it.third }
        if (byOperator.isEmpty()) return
        appendLine("    by operator: " + byOperator.joinToString(", ") { (name, count, total) -> "$name x$count = $total" })
    }

    private fun StringBuilder.appendSteps(steps: List<TimingAnalysis.PathStep>) {
        appendLine("    %8s  %6s  %-20s  %s".format("arrival", "delay", "operator", "source"))
        steps.forEach { step ->
            appendLine("    %8d  %6s  %-20s  %s".format(
                step.arrival,
                if (step.delay > 0) "+${step.delay}" else "",
                operator(step.pin.node),
                location(step.pin.node),
            ).trimEnd())
        }
    }

    /** `line N in function | the line's text`, or just the function for one without a span (the stdlib's). */
    fun location(node: Node): String {
        val root = node.origin ?: node
        val function = root.parentModule.invocation.gaplFunctionName
        val span = spans[root] ?: return "in $function"
        val text = sourceLines?.getOrNull(span.startLine - 1)?.trim()?.let { if (it.length > 72) it.take(69) + "..." else it }
        return "line ${span.startLine} in $function" + (text?.let { " | $it" } ?: "")
    }

    private fun describeNode(node: Node) = "${operator(node)} at ${location(node)}"

    companion object {
        fun operator(node: Node): String = when (node) {
            is PredefinedFunctionNode -> {
                val name = node.predefinedFunction::class.simpleName!!.removeSuffix("Function")
                "$name[${node.outputWires().size}]"
            }
            is InputNode -> "input ${node.name()}"
            is OutputNode -> "output ${node.name()}"
            is ModuleInvocationNode -> "call ${node.invocation.gaplFunctionName}"
            is PassThroughNode -> "wire"
            else -> node.nodeType()
        }
    }
}
