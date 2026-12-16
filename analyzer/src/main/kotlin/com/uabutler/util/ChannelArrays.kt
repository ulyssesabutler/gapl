package com.uabutler.util

/**
 * Channel arrays (type-system.md §1, "channel arrays"): a port or `declare` written `i[c]: D` is c channels, each
 * with its own handshake. The builder expands one into c ordinary ports or nodes named `i$0` … `i$(c-1)`, so nothing
 * past it - transformers, simengine, Verilog, simgen - knows arrays exist. `$` already joins record fields (`i$x`),
 * and a field name cannot start with a digit, so an element's name never collides with one.
 */
object ChannelArrays {
    const val MAX_SIZE = 1 shl 16

    fun element(name: String, index: Int) = "$name\$$index"

    /** How a diagnostic shows an element: as the user would write it. */
    fun display(name: String, index: Int) = "$name[$index]"

    /** A node or port name as a diagnostic shows it, every element written as indexed: `lanes$1` is `lanes[1]`. */
    fun shown(name: String) = name.replace(Regex("\\$(\\d+)"), "[$1]")
}
