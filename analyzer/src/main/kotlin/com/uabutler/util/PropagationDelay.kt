package com.uabutler.util

import com.uabutler.netlistir.netlist.Node
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * A delay model, in picoseconds. [forNode] is a node's combinational delay alone; a register-to-register path also
 * pays one [registerOverhead] (clock-to-out plus setup), and its summed delay is scaled once by [margin]. So a clock
 * period P fits a path of delay D when D × margin + overhead ≤ P (timing-optimizations.md, "the delay model,
 * remeasured and composed per path").
 */
interface PropagationDelay {

    fun forNode(node: Node): Int

    val registerOverhead: Int get() = 0

    val margin: Double get() = 1.0

    /** The longest combinational delay a clock period of [period] picoseconds allows. */
    fun logicBudget(period: Int): Int =
        BigDecimal(period - registerOverhead).divide(BigDecimal.valueOf(margin), 0, RoundingMode.FLOOR).intValueExact()

    /** The shortest clock period a path of [logic] picoseconds of combinational delay needs. */
    fun periodFor(logic: Int): Int =
        BigDecimal(logic).multiply(BigDecimal.valueOf(margin)).setScale(0, RoundingMode.CEILING).intValueExact() +
            registerOverhead

    companion object {
        /** [picoseconds] as nanoseconds, with no trailing zeros: 5000 is "5", 1250 is "1.25". */
        fun nanoseconds(picoseconds: Number): String =
            BigDecimal(picoseconds.toString()).movePointLeft(3).stripTrailingZeros().toPlainString()
    }
}
