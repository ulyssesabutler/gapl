package com.uabutler.verilogir.module.statement

import com.uabutler.verilogir.VerilogSerialize
import com.uabutler.verilogir.module.statement.always.AlwaysStatement
import com.uabutler.verilogir.module.statement.always.Sensitivity
import com.uabutler.verilogir.module.statement.expression.Expression
import com.uabutler.verilogir.module.statement.expression.Reference
import com.uabutler.verilogir.module.statement.invocation.InvocationPort
import com.uabutler.verilogir.util.DataType

sealed class Statement: VerilogSerialize

data class Declaration(
    val name: String,
    val type: DataType,
    val startIndex: Int,
    val endIndex: Int,
    /** A Verilog attribute, like `max_fanout = 64`, emitted as `(* ... *)` before the declaration. */
    val attribute: String? = null,
): Statement() {
    override fun verilogSerialize() = buildString {
        attribute?.let { append("(* $it *) ") }
        append(type.verilog)
        append(" [$startIndex:$endIndex] ")
        append(name)
        append(";")
    }
}

data class Assignment(
    val destReference: Reference,
    val expression: Expression,
): Statement() {
    override fun verilogSerialize() = buildString {
        append("assign ")
        append(destReference.verilogSerialize())
        append(" = ")
        append(expression.verilogSerialize())
        append(";")
    }
}

data class Invocation(
    val invocationName: String,
    val moduleName: String,
    // TODO: Parameters
    val ports: List<InvocationPort>,
): Statement() {
    override fun verilogSerialize() = buildString {
        appendLine("$moduleName $invocationName")
        appendLine("(")

        val clock = InvocationPort(
            modulePortName = "clock",
            variablePortName = "clock",
        )

        val reset = InvocationPort(
            modulePortName = "reset",
            variablePortName = "reset",
        )

        val enable = InvocationPort(
            modulePortName = "enable",
            variablePortName = "enable",
        )

        val ports = (listOf(clock, reset, enable) + ports).joinToString(",\n") { it.verilogSerialize() }
        appendLine(ports.prependIndent())

        appendLine(");")
    }
}

data class Always(
    val sensitivity: Sensitivity,
    val statements: List<AlwaysStatement>,
): Statement() {
    override fun verilogSerialize() = buildString {
        appendLine("always @(${sensitivity.verilogSerialize()}) begin")

        val statements = statements.joinToString("\n") { it.verilogSerialize() }
        appendLine(statements.prependIndent())

        append("end")
    }
}

/**
 * A RAM ([com.uabutler.netlistir.util.MemoryFunction]): [depth] words of [width] bits, written and read on the clock
 * edge while `enable` is high, the read loaded into a register that drives [readData]. Written as an array with one
 * synchronous read so synthesis infers block or LUT RAM; neither the array nor the read register is reset.
 */
data class Memory(
    val name: String,
    val width: Int,
    val depth: Int,
    val writeEnable: String,
    val writeAddress: String,
    val writeData: String,
    val readEnable: String,
    val readAddress: String,
    val readData: String,
): Statement() {
    override fun verilogSerialize() = buildString {
        appendLine("reg [${width - 1}:0] ${name}_memory [0:${depth - 1}];")
        appendLine("reg [${width - 1}:0] ${name}_read;")
        appendLine("assign $readData = ${name}_read;")
        appendLine("always @(posedge clock) begin")
        appendLine("    if (enable) begin")
        appendLine("        if ($writeEnable) ${name}_memory[$writeAddress] <= $writeData;")
        appendLine("        if ($readEnable) ${name}_read <= ${name}_memory[$readAddress];")
        appendLine("    end")
        append("end")
    }
}
