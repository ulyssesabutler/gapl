package com.uabutler.verilogir.builder

import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.util.HandshakeLowering
import com.uabutler.netlistir.util.MuxFunction
import com.uabutler.verilogir.builder.creator.util.Identifier

/** Finds the control nets worth a `max_fanout` attribute (timing-optimizations.md, pass 10). */
object FanOut {

    /** Whether [node] is one of the gates a handshake primitive was lowered to. */
    private fun isLoweredControl(node: Node): Boolean {
        val origin = node.origin as? PredefinedFunctionNode ?: return false
        return HandshakeLowering.isHandshakePrimitive(origin.predefinedFunction)
    }

    /**
     * How many bits one sink wire makes a net reach: a mux's selector steers its whole output - a freeze
     * mux in front of a wide register is exactly the net that needs replicating - while any other input feeds
     * one bit of its node.
     */
    private fun load(sink: InputWire): Int {
        val group = sink.parentWireVector.parentGroup
        val node = group.parentNode as? PredefinedFunctionNode ?: return 1
        return if (node.predefinedFunction is MuxFunction && group.identifier == "selector") node.outputWires().size else 1
    }

    /** The declared names of one-bit nets, driven by lowered handshake control, whose load exceeds [limit]. */
    fun wideControlNets(module: Module, limit: Int): Set<String> = module.getBodyNodes()
        .filter { isLoweredControl(it) }
        .flatMap { it.outputWireVectors() }
        .filter { it.wires.size == 1 }
        .filter { vector -> module.getConnectionsForOutputWire(vector.wires.single()).sumOf { load(it.sink) } > limit }
        .map { Identifier.wire(it) }
        .toSet()
}
