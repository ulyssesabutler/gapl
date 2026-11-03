package com.uabutler.netlistir.builder.util

import com.uabutler.util.InterfaceType
import com.uabutler.util.Protocol

/**
 * The extra ports a protocol'd function gets for its handshake (type-system.md §5): per channel `i`, a
 * `valid` alongside it under @valid, plus a `ready` flowing the other way under @ready_valid. They are
 * ordinary IR ports, so retiming, simengine, Verilog emission and simgen carry them without knowing what
 * they are.
 *
 * Named `i$$valid` / `i$$ready`: record fields are joined with `$` (a port `i: valid(T)` already flattens
 * to `i$valid`), and GAPL identifiers cannot contain `$`, so a doubled separator never collides with
 * anything a user writes.
 */
object HandshakePorts {
    private const val SEPARATOR = "$$"

    fun valid(port: String) = "$port${SEPARATOR}valid"
    fun ready(port: String) = "$port${SEPARATOR}ready"
    // Depth 0 (the outermost stream level) keeps 3b's name, so single-level designs are unchanged.
    fun last(port: String, depth: Int = 0) = if (depth == 0) "$port${SEPARATOR}last" else "$port${SEPARATOR}last$depth"

    /*
     * A stateful @valid function's freeze input (type-system.md §1, 3c.3): its accumulators advance only on
     * beats where it is high. A @valid caller passes its own down; a coercion-C island drives it with the
     * island's fire, so a callee re-evaluating a beat its island refused does not advance its state. Not
     * `$$enable`: a Verilog identifier cannot start with `$`.
     */
    const val ENABLE = "island${SEPARATOR}enable"

    fun isHandshakePort(name: String) = SEPARATOR in name

    data class Signature(val inputs: List<InterfaceDescription>, val outputs: List<InterfaceDescription>)

    /**
     * A function's full port list given its data ports: under @valid, a valid beside each data port;
     * under @ready_valid, also a ready per port, in the opposite direction - an input channel's ready is
     * an output, and an output channel's ready is an input. A port whose datatype has `stream` levels also
     * gets one `last` per level, flowing with its valid (type-system.md §5, "Realization": transmitted, not
     * derived), numbered by depth from the top.
     */
    fun withHandshake(inputs: List<InterfaceDescription>, outputs: List<InterfaceDescription>, protocol: Protocol, enable: Boolean = false): Signature {
        fun bit(name: String) = InterfaceDescription(name, WireInterfaceStructure, InterfaceType.SIGNAL)
        fun lasts(ports: List<InterfaceDescription>) = ports.flatMap { port ->
            (0 until (port.datatype?.lastCount ?: 0)).map { depth -> bit(last(port.name, depth)) }
        }
        return when (protocol) {
            Protocol.PURE -> Signature(inputs, outputs)
            Protocol.VALID -> Signature(
                inputs = inputs + inputs.map { bit(valid(it.name)) } + lasts(inputs) + (if (enable) listOf(bit(ENABLE)) else emptyList()),
                outputs = outputs + outputs.map { bit(valid(it.name)) } + lasts(outputs),
            )
            Protocol.READY_VALID -> Signature(
                inputs = inputs + inputs.map { bit(valid(it.name)) } + lasts(inputs) + outputs.map { bit(ready(it.name)) },
                outputs = outputs + outputs.map { bit(valid(it.name)) } + lasts(outputs) + inputs.map { bit(ready(it.name)) },
            )
        }
    }
}
