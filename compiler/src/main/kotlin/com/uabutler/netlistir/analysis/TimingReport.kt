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
        appendLine("Delays are the delay model's combinational delays in ns, summed register to register. A path")
        appendLine("of delay D needs a clock period of D x margin + register overhead. A loop's iteration bound is")
        appendLine("its combinational delay divided by the registers on it: no retiming can make the clock period")
        appendLine("shorter than the largest bound's. Submodule calls are opaque - compile with --flatten all (the")
        appendLine("default) to time through them.")
        appendLine("This model: margin x${delay.margin}, register overhead ${ns(delay.registerOverhead)} ns.")
        modules.forEach { appendLine(); append(renderModule(it)) }
    }

    fun renderModule(module: Module): String = buildString {
        val analysis = TimingAnalysis(module, delay)
        appendLine("module ${module.identifier()}")

        val critical = analysis.criticalPath()
        if (critical == null) {
            appendLine("  no combinational paths")
        } else {
            appendLine("  critical path: ${ns(critical.arrival)} ns (a clock period of ${ns(delay.periodFor(critical.arrival))} ns), " +
                "into ${describeNode(critical.endpoint)}")
            appendBreakdown(critical.steps.map { it.pin.node }, analysis)
            appendSteps(critical.steps)
        }

        val loops = analysis.loops()
        if (loops.isEmpty()) {
            appendLine("  loops: none - every path can be pipelined")
        } else {
            val bound = loops.first().bound
            appendLine("  loops: ${loops.size}; the clock period cannot go below " +
                "${ns(delay.periodFor(Math.ceil(bound).toInt()))} ns (bound ${format(bound)} ns)")
            loops.forEachIndexed { i, loop ->
                val registers = loop.registers.joinToString(", ") { "${operator(it)} at ${location(it)}" }
                appendLine("  loop ${i + 1}: bound ${format(loop.bound)} ns = ${ns(loop.delay)} / ${loop.registers.size} register(s) ($registers)")
                appendBreakdown(loop.path.map { it.pin.node }, analysis)
                appendSteps(loop.path)
            }
        }
    }

    /** A delay or bound in picoseconds, as nanoseconds to the picosecond. */
    private fun format(picoseconds: Double) = ns(Math.round(picoseconds))

    private fun ns(picoseconds: Number) = PropagationDelay.nanoseconds(picoseconds)

    private fun StringBuilder.appendBreakdown(nodes: List<Node>, analysis: TimingAnalysis) {
        val byOperator = nodes
            .filter { analysis.nodeDelay(it) > 0 }
            .groupBy { operator(it) }
            .map { (name, group) -> Triple(name, group.size, group.sumOf { analysis.nodeDelay(it) }) }
            .sortedByDescending { it.third }
        if (byOperator.isEmpty()) return
        appendLine("    by operator: " + byOperator.joinToString(", ") { (name, count, total) -> "$name x$count = ${ns(total)}" })
    }

    private fun StringBuilder.appendSteps(steps: List<TimingAnalysis.PathStep>) {
        appendLine("    %8s  %7s  %-20s  %s".format("arrival", "delay", "operator", "source"))
        steps.forEach { step ->
            appendLine("    %8s  %7s  %-20s  %s".format(
                ns(step.arrival),
                if (step.delay > 0) "+${ns(step.delay)}" else "",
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
