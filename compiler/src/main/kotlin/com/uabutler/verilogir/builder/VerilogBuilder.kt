package com.uabutler.verilogir.builder

import com.uabutler.netlistir.netlist.WireVectorGroup
import com.uabutler.netlistir.netlist.Module as NetlistModule
import com.uabutler.verilogir.builder.creator.util.Identifier
import com.uabutler.verilogir.module.ModuleIO
import com.uabutler.verilogir.module.ModuleIODirection
import com.uabutler.verilogir.module.statement.Declaration
import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.verilogir.util.DataType
import com.uabutler.verilogir.module.Module as VerilogModule

object VerilogBuilder {
    private fun moduleIOsFromInterfaceStructure(
        structure: List<WireVectorGroup<*>>,
        direction: ModuleIODirection,
        attribute: String? = null,
    ): List<ModuleIO> {
        return structure.flatMap { group ->
            group.wireVectors.map { wireVector ->
                ModuleIO(
                    name = Identifier.wire(wireVector),
                    direction = direction,
                    type = DataType.WIRE,
                    startIndex = wireVector.wires.size - 1,
                    endIndex = 0,
                    attribute = attribute,
                )
            }
        }
    }

    /**
     * With [maxFanout] (timing-optimizations.md, pass 10), the control nets that fan out widest are marked
     * `(* max_fanout = N *)`, so synthesis replicates their drivers: the implicit `enable` (every register's
     * clock enable), each `ready` and `island$$enable` port, and each one-bit net the handshake control was
     * lowered to that drives more than [maxFanout] bits.
     */
    fun verilogModuleFromGAPLModule(netlistModule: NetlistModule, maxFanout: Int? = null): VerilogModule {
        try {
            val attribute = maxFanout?.let { "max_fanout = $it" }
            fun portAttribute(name: String) = attribute?.takeIf { name.endsWith(HandshakePorts.ready("")) || name == HandshakePorts.ENABLE }
            val statements = StatementBuilder.verilogStatementsFromNodes(netlistModule.getNodes())
            val wideControl = maxFanout?.let { FanOut.wideControlNets(netlistModule, it) } ?: emptySet()
            return VerilogModule(
                name = Identifier.module(netlistModule.invocation),
                inputs = netlistModule.getInputNodes().flatMap {
                    moduleIOsFromInterfaceStructure(
                        structure = it.outputWireVectorGroups,
                        direction = ModuleIODirection.INPUT,
                        attribute = portAttribute(it.name()),
                    )
                },
                outputs = netlistModule.getOutputNodes().flatMap {
                    moduleIOsFromInterfaceStructure(
                        structure = it.inputWireVectorGroups,
                        direction = ModuleIODirection.OUTPUT,
                        attribute = portAttribute(it.name()),
                    )
                },
                statements = if (wideControl.isEmpty()) statements else statements.map {
                    if (it is Declaration && it.name in wideControl) it.copy(attribute = attribute) else it
                },
                enableAttribute = attribute,
            )
        } catch (e: Exception) {
            throw Exception("Failed to create verilog module ${Identifier.module(netlistModule.invocation)} for netlist module ${netlistModule.invocation.gaplFunctionName}", e)
        }
    }
}