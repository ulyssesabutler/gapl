package com.uabutler.netlistir.builder.util

import com.uabutler.util.InterfaceType

data class InterfaceDescription(
    val name: String,
    val interfaceStructure: InterfaceStructure,
    val interfaceType: InterfaceType,
    // The port's layer-2 datatype; null for the handshake ports a protocol adds.
    val datatype: Datatype? = null,
    // Which channel array this port is an element of (ChannelArrays), or null for a port of its own.
    val element: ArrayElement? = null,
) {
    data class ArrayElement(val array: String, val index: Int, val size: Int)

    companion object {
        /** One entry per group position: null for one channel, n for a whole array of n (`NodeBuilder.IOGroups`). */
        fun shapeOf(ports: List<InterfaceDescription>): List<Int?> =
            ports.filter { it.element == null || it.element.index == 0 }.map { it.element?.size }
    }
}
