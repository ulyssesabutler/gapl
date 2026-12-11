package com.uabutler.netlistir.util

import com.uabutler.netlistir.netlist.BodyNode
import com.uabutler.netlistir.netlist.InputNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.InputWireVectorGroup
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputNode
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.OutputWireVectorGroup
import com.uabutler.netlistir.netlist.PassThroughNode
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import com.uabutler.netlistir.netlist.Wire

object NodeCopier {

    data class WirePair<T: Wire>(
        val current: T,
        val inlining: T,
    )

    data class WirePairs(
        val input: List<WirePair<InputWire>>,
        val output: List<WirePair<OutputWire>>,
    ) {
        operator fun plus(other: WirePairs): WirePairs {
            return WirePairs(input + other.input, output + other.output)
        }
    }

    data class CreatedNode<T: Node>(
        val node: T,
        val wirePairs: WirePairs,
    )

    private fun copiedIdentifier(invocationIdentifier: String, nodeName: String) = "COPY$$invocationIdentifier$$nodeName"

    private fun createWirePairs(current: Node, inlining: Node): WirePairs {
        current.origin = inlining.origin ?: inlining

        val inputWirePairs = current.inputWires().zip(inlining.inputWires()).map { (currentWire, inliningWire) ->
            WirePair(current = currentWire, inlining = inliningWire)
        }
        val outputWirePairs = current.outputWires().zip(inlining.outputWires()).map { (currentWire, inliningWire) ->
            WirePair(current = currentWire, inlining = inliningWire)
        }

        return WirePairs(
            input = inputWirePairs,
            output = outputWirePairs,
        )
    }

    fun copyInputNode(inputNode: InputNode, newParent: MutableModule): CreatedNode<InputNode> {
        val node = InputNode(
            identifier = inputNode.name(), // Unlike body nodes, IO nodes must keep the same name.
            parentModule = newParent,
            outputWireVectorGroupsBuilder = { parentNode ->
                inputNode.outputWireVectorGroups.map {
                    OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
        ).also { newParent.addInputNode(it) }

        val wirePairs = createWirePairs(node, inputNode)

        return CreatedNode(node, wirePairs)
    }

    fun copyOutputNode(
        outputNode: OutputNode,
        newParent: MutableModule,
    ): CreatedNode<OutputNode> {
        val node = OutputNode(
            identifier = outputNode.name(), // Unlike body nodes, IO nodes must keep the same name.
            parentModule = newParent,
            inputWireVectorGroupsBuilder = { parentNode ->
                outputNode.inputWireVectorGroups.map {
                    InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
        ).also { newParent.addOutputNode(it) }

        val wirePairs = createWirePairs(node, outputNode)

        return CreatedNode(node, wirePairs)
    }

    fun copyInputNodeToPassThroughNode(
        inputNode: InputNode,
        invocationIdentifier: String,
        newParent: MutableModule,
        identifier: (i: String, n: String) -> String = { i, n -> copiedIdentifier(i, n) },
    ): CreatedNode<PassThroughNode> {
        val node = PassThroughNode(
            identifier = identifier(invocationIdentifier, inputNode.name()),
            parentModule = newParent,
            inputWireVectorGroupsBuilder = { parentNode ->
                inputNode.outputWireVectorGroups.map {
                    InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
            outputWireVectorGroupsBuilder = { parentNode ->
                inputNode.outputWireVectorGroups.map {
                    OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
        ).also { newParent.addBodyNode(it) }

        val wirePairs = createWirePairs(node, inputNode)

        return CreatedNode(node, wirePairs)
    }

    fun copyOutputNodeToPassThroughNode(
        outputNode: OutputNode,
        invocationIdentifier: String,
        newParent: MutableModule,
        identifier: (i: String, n: String) -> String = { i, n -> copiedIdentifier(i, n) },
    ): CreatedNode<PassThroughNode> {
        val node = PassThroughNode(
            identifier = identifier(invocationIdentifier, outputNode.name()),
            parentModule = newParent,
            inputWireVectorGroupsBuilder = { parentNode ->
                outputNode.inputWireVectorGroups.map {
                    InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
            outputWireVectorGroupsBuilder = { parentNode ->
                outputNode.inputWireVectorGroups.map {
                    OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                }
            },
        ).also { newParent.addBodyNode(it) }

        val wirePairs = createWirePairs(node, outputNode)

        return CreatedNode(node, wirePairs)
    }


    fun copyBodyNode(
        bodyNode: BodyNode,
        invocationIdentifier: String,
        newParent: MutableModule,
        identifier: (i: String, n: String) -> String = { i, n -> copiedIdentifier(i, n) },
    ): CreatedNode<BodyNode> {
        return when (bodyNode) {
            is ModuleInvocationNode -> {
                // This shouldn't be a bug with breadth-first
                // throw Exception("This is a bug in the compiler. Module invocation nodes should have been inlined")
                val node = ModuleInvocationNode(
                    identifier = identifier(invocationIdentifier, bodyNode.name()),
                    parentModule = newParent,
                    inputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.inputWireVectorGroups.map {
                            InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    },
                    outputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.outputWireVectorGroups.map {
                            OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    },
                    invocation = bodyNode.invocation,
                ).also { newParent.addBodyNode(it) }

                val wirePairs = createWirePairs(node, bodyNode)

                CreatedNode(node, wirePairs)
            }
            is PassThroughNode -> {
                val node = PassThroughNode(
                    identifier = identifier(invocationIdentifier, bodyNode.name()),
                    parentModule = newParent,
                    inputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.inputWireVectorGroups.map {
                            InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    },
                    outputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.outputWireVectorGroups.map {
                            OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    }
                ).also { newParent.addBodyNode(it) }

                val wirePairs = createWirePairs(node, bodyNode)

                CreatedNode(node, wirePairs)
            }
            is PredefinedFunctionNode -> {
                val node = PredefinedFunctionNode(
                    identifier = identifier(invocationIdentifier, bodyNode.name()),
                    parentModule = newParent,
                    inputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.inputWireVectorGroups.map {
                            InputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    },
                    outputWireVectorGroupsBuilder = { parentNode ->
                        bodyNode.outputWireVectorGroups.map {
                            OutputWireVectorGroup(it.identifier, parentNode, it.gaplStructure)
                        }
                    },
                    predefinedFunction = bodyNode.predefinedFunction,
                ).also { newParent.addBodyNode(it) }

                val wirePairs = createWirePairs(node, bodyNode)

                CreatedNode(node, wirePairs)
            }
        }
    }

}