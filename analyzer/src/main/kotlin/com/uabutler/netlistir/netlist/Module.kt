package com.uabutler.netlistir.netlist

import com.uabutler.netlistir.builder.util.InterfaceStructure
import com.uabutler.netlistir.builder.util.ParameterValue
import com.uabutler.netlistir.util.ObjectUtils
import com.uabutler.verilogir.builder.creator.util.Identifier
import com.uabutler.netlistir.util.NodeCopier
import com.uabutler.util.Spacing

open class Module(
    val invocation: Invocation,
) {

    /**
     * A `@valid` function's declared spacing (`@valid(k)`, `@valid(*)`; plain `@valid` is `@valid(1)`), null for any
     * other protocol. Metadata only, like the handshake ports' names: `simengine` asserts a top-level `@valid(k)`'s
     * input spacing, and the compiler's retiming checks and chooses spacings. Every copy of a module carries it.
     */
    var spacing: Spacing? = null

    /**
     * Each `map_channels` call's lanes, by call node name (`m$0`, `m$1`, ...): which calls of one function are lanes of
     * one array, so the compiler's island retiming may share a loop step among them (2d step 4). Metadata only, carried
     * by every copy of a module, like [spacing].
     */
    var channelLanes: List<List<String>> = emptyList()

    /** Copies [other]'s metadata - [spacing] and [channelLanes] - onto this module. */
    fun copyMetadataFrom(other: Module) {
        spacing = other.spacing
        channelLanes = other.channelLanes
    }

    data class Invocation(
        val gaplFunctionName: String,
        val interfaces: List<InterfaceStructure>,
        val parameters: List<ParameterValue<*>>,
    )

    data class Connection(
        val source: OutputWire,
        val sink: InputWire,
    ) {
        override fun toString() = buildString {
            fun component(wire: Wire, index: Int) = buildString {
                append(Identifier.wire(wire.parentWireVector).padEnd(25, ' '))
                append("[")
                append(index.toString().padStart(3, ' '))
                append("]")
            }

            append(component(source, source.index))
            append(" -> ")
            append(component(sink, sink.index))
        }
    }

    fun identifier() = Identifier.module(invocation)

    // Nodes and Connections
    protected val inputNodes = mutableMapOf<String, InputNode>()
    protected val outputNodes = mutableMapOf<String, OutputNode>()
    protected val bodyNodes = mutableMapOf<String, BodyNode>()

    protected val connectionSet = mutableSetOf<Connection>()
    protected val connectionByInput = mutableMapOf<InputWire, Connection>()
    protected val connectionsByOutput = mutableMapOf<OutputWire, MutableList<Connection>>()

    // Single Getters
    fun getInputNode(identifier: String) = inputNodes[identifier]!!
    fun getOutputNode(identifier: String) = outputNodes[identifier]!!
    fun getBodyNode(identifier: String) = bodyNodes[identifier]!!

    fun getConnectionForInputWireOrNull(inputWire: InputWire) = connectionByInput[inputWire]
    fun getConnectionForInputWire(inputWire: InputWire) = getConnectionForInputWireOrNull(inputWire) ?: throw Exception("Input wire $inputWire of ${Identifier.wire(inputWire.parentWireVector)} at ${inputWire.index} in ${inputWire.parentWireVector.parentGroup.parentNode.parentModule.invocation.gaplFunctionName}:${inputWire.parentWireVector.parentGroup.parentNode.nodeType()} not connected")

    // Multi Getters
    fun getInputNodes() = inputNodes.values.toList()
    fun getOutputNodes() = outputNodes.values.toList()
    fun getBodyNodes() = bodyNodes.values.toList()
    fun getNodes() = getInputNodes() + getOutputNodes() + getBodyNodes()

    fun getConnections() = connectionSet.toSet()
    fun getConnectionsForOutputWire(outputWire: OutputWire) = connectionsByOutput[outputWire]?.toSet() ?: emptySet()
    fun getConnectionsForNodeInput(node: Node) = node.inputWires().mapNotNull { getConnectionForInputWireOrNull(it) }
    fun getConnectionsForNodeOutput(node: Node) = node.outputWires().flatMap { getConnectionsForOutputWire(it) }
    fun getConnectionsForNode(node: Node) = getConnectionsForNodeInput(node) + getConnectionsForNodeOutput(node)

    fun validateModule() {
        getNodes()
            .flatMap { it.inputWires() }
            .forEach { wire -> getConnectionForInputWire(wire) }
    }

    fun toMutableModule(): MutableModule {
        val newModule = MutableModule(invocation).also { it.copyMetadataFrom(this) }

        // Accumulate into mutable lists rather than reassigning via `wirePairs += WirePairs(...)`
        // each iteration - WirePairs.plus concatenates immutable lists, so that pattern was
        // O(n^2) in the module's total node/wire count (rebuilding everything accumulated so far
        // on every node). Measured as the dominant cost of every transformer stage that calls
        // toMutableModule() on a large flattened design - e.g. ~840s of LiteralSimplifier's total
        // time compiling netfpga's aes processor, collapsing to ~6s once fixed.
        val inputWirePairs = mutableListOf<NodeCopier.WirePair<InputWire>>()
        val outputWirePairs = mutableListOf<NodeCopier.WirePair<OutputWire>>()

        for (node in getInputNodes()) {
            val pairs = NodeCopier.copyInputNode(node, newModule).wirePairs
            inputWirePairs.addAll(pairs.input)
            outputWirePairs.addAll(pairs.output)
        }

        for (node in getOutputNodes()) {
            val pairs = NodeCopier.copyOutputNode(node, newModule).wirePairs
            inputWirePairs.addAll(pairs.input)
            outputWirePairs.addAll(pairs.output)
        }

        for (node in getBodyNodes()) {
            val pairs = NodeCopier.copyBodyNode(node, invocation.gaplFunctionName, newModule, { _, n -> n }).wirePairs
            inputWirePairs.addAll(pairs.input)
            outputWirePairs.addAll(pairs.output)
        }

        val newToOldInput = inputWirePairs.associate { it.current to it.inlining }
        val oldToNewOutput = outputWirePairs.associate { it.inlining to it.current }

        (newModule.getOutputNodes() + newModule.getBodyNodes()).forEach { node ->
            node.inputWires().forEach { inputWire ->
                val oldInputWire = newToOldInput[inputWire]!!
                val oldConnection = getConnectionForInputWireOrNull(oldInputWire) ?: return@forEach
                val newSourceWire = oldToNewOutput[oldConnection.source]!!
                newModule.connect(inputWire, newSourceWire)
            }
        }

        newModule.validateModule()

        return newModule
    }

    override fun toString(): String {
        return ObjectUtils.toStringBuilder(
            obj = this,
            normalProps = mapOf(
                "invocation" to invocation,
                "inputNodes" to inputNodes,
                "outputNodes" to outputNodes,
                "bodyNodes" to bodyNodes,
                "connections" to connectionSet,
            )
        )
    }
}
