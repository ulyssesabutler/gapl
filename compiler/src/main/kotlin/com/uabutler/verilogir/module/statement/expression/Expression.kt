package com.uabutler.verilogir.module.statement.expression

import com.uabutler.verilogir.VerilogSerialize
import com.uabutler.verilogir.module.statement.util.BinaryOperator
import com.uabutler.verilogir.module.statement.util.UnaryOperator
import java.math.BigInteger


sealed class Expression: VerilogSerialize

data class Reference(
    val variableName: String,
    val startIndex: Int? = null,
    val endIndex: Int? = null,
): Expression() {
    init {
        if (startIndex != null && endIndex != null && startIndex < endIndex) {
            throw IllegalArgumentException("Failed to create reference for $variableName: start index ($startIndex) must be greater than or equal to end index ($endIndex).")
        }
    }
    override fun verilogSerialize() = buildString {
        append(variableName)
        if (startIndex != null && endIndex != null) {
            append("[$startIndex:$endIndex]")
        }
    }
}

/**
 * A number. Verilog reads a bare decimal as a signed 32-bit integer: one of 2^31 or more going into a wire wider
 * than 32 bits would be cut to 32 bits or sign-extended, so with its [width] such a value is written sized
 * (`128'h2b7e...`). Every other stays a bare decimal, as always: in 32 bits or fewer its bit pattern is right.
 */
data class IntLiteral(
    val value: BigInteger,
    val width: Int? = null,
): Expression() {
    init {
        require(width != null || value < BARE_LIMIT) { "literal $value needs a width" }
    }

    override fun verilogSerialize() =
        if (value < BARE_LIMIT || width!! <= 32) value.toString() else "$width'h${value.toString(16)}"

    private companion object {
        val BARE_LIMIT: BigInteger = BigInteger.ONE.shiftLeft(31)
    }
}

data class BinaryOperation(
    val lhs: Expression,
    val rhs: Expression,
    val operator: BinaryOperator,
): Expression() {
    override fun verilogSerialize() = buildString {
        // TODO: How many parentheses should we add? YES!
        append("(")
        append(lhs.verilogSerialize())
        append(" ${operator.verilog} ")
        append(rhs.verilogSerialize())
        append(")")
    }
}

data class UnaryOperation(
    val operand: Expression,
    val operator: UnaryOperator,
): Expression() {
    override fun verilogSerialize() = buildString {
        // TODO: How many parentheses should we add? YES!
        append("(")
        append(operator.verilog)
        append(operand.verilogSerialize())
        append(")")
    }
}