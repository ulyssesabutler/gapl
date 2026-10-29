package com.uabutler.netlistir.builder.util

import com.uabutler.util.InterfaceType

data class InterfaceDescription(
    val name: String,
    val interfaceStructure: InterfaceStructure,
    val interfaceType: InterfaceType,
    // The port's layer-2 datatype; null for the handshake ports a protocol adds.
    val datatype: Datatype? = null,
)
