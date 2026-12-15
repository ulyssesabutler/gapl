package com.uabutler.netlistir.transformer

import com.uabutler.netlistir.builder.util.HandshakePorts
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.ModuleInvocationNode
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.util.NodeCopier
import com.uabutler.netlistir.util.NodeCopier.copyBodyNode
import com.uabutler.netlistir.util.NodeCopier.copyInputNodeToPassThroughNode
import com.uabutler.netlistir.util.NodeCopier.copyOutputNodeToPassThroughNode
import com.uabutler.netlistir.util.InvocationGraph
import com.uabutler.util.Logger
import com.uabutler.util.Timer

/**
 * [keepProtocolBoundaries] (with [Mode.ALL]; stage 2d's island retiming): a protocol'd module - one with handshake
 * ports - keeps its calls, so islands survive as calls to their own modules, while every `@pure` module is flattened
 * as [Mode.ALL] would. Returns every module reachable from the roots through protocol'd modules' calls.
 */
class Flattener(val mode: Mode, val keepProtocolBoundaries: Boolean = false): Transformer {

    enum class Mode(val mode: String) {
        NONE("none"),
        ALL("all"),
        RECURSIVE("recursive"),
    }

    private class Helper(val originalModuleList: List<MutableModule>) {
        val modules = originalModuleList.associateBy { it.invocation }
        val flattenedModules = mutableMapOf<Module.Invocation, MutableModule>()

        fun inline(currentModule: MutableModule, inliningModule: MutableModule, node: ModuleInvocationNode) {
            val invocationIdentifier = node.name()

            // Accumulate into mutable lists rather than reassigning via `wirePairs +=
            // WirePairs(...)` each iteration - WirePairs.plus concatenates immutable lists, making
            // that pattern O(n^2) in the inlined module's node/wire count (same bug fixed in
            // Module.toMutableModule() - see netfpga-perf-analysis investigation). Scoped to one
            // callee's own size per inlining call here rather than the whole flattened module, so
            // less severe in practice, but the same fix.
            val inputWirePairs = mutableListOf<NodeCopier.WirePair<InputWire>>()
            val outputWirePairs = mutableListOf<NodeCopier.WirePair<OutputWire>>()
            fun accumulate(pairs: NodeCopier.WirePairs) {
                inputWirePairs.addAll(pairs.input)
                outputWirePairs.addAll(pairs.output)
            }

            // STEP 1a: Create the IO Nodes. We create a PassThrough node for each IO Node in the inlining module
            Timer.start("Step 1a")
            val inputNodes = inliningModule.getInputNodes().associate { inputNode ->
                val createdNode = copyInputNodeToPassThroughNode(inputNode, invocationIdentifier, currentModule)
                accumulate(createdNode.wirePairs)
                inputNode.name() to createdNode.node
            }

            val outputNodes = inliningModule.getOutputNodes().associate { outputNode ->
                val createdNode = copyOutputNodeToPassThroughNode(outputNode, invocationIdentifier, currentModule)
                accumulate(createdNode.wirePairs)
                outputNode.name() to createdNode.node
            }
            Timer.stop("Step 1a")

            // STEP 1b: Disconnect the ModuleInvocationNode and connect the new PassThroughNodes for each IO Node
            //  Note: These will have no equivalent in the "wire pairs" list
            Timer.start("Step 1b")
            val inputGroupLookup = node.inputWireVectorGroups.associateBy { it.identifier }
            inputNodes.keys.forEach { variableName ->
                val currentGroup = inputGroupLookup[variableName]!!
                val newNodeGroup = inputNodes[variableName]!!.inputWireVectorGroups.first()

                currentGroup.wires().zip(newNodeGroup.wires()).forEach { (currentWire, newWire) ->
                    val currentWireSource = currentModule.getConnectionForInputWire(currentWire).source
                    currentModule.disconnect(currentWire)
                    currentModule.connect(newWire, currentWireSource)
                }
            }

            val outputGroupLookup = node.outputWireVectorGroups.associateBy { it.identifier }
            outputNodes.keys.forEach { variableName ->
                val currentGroup = outputGroupLookup[variableName]!!
                val newNodeGroup = outputNodes[variableName]!!.outputWireVectorGroups.first()

                currentGroup.wires().zip(newNodeGroup.wires()).forEach { (currentWire, newWire) ->
                    val currentWireConnections = currentModule.getConnectionsForOutputWire(currentWire)

                    currentWireConnections.forEach { connection ->
                        currentModule.disconnect(connection.sink)
                        currentModule.connect(connection.sink, newWire)
                    }
                }
            }
            Timer.stop("Step 1b")

            // Step 2a: Create an identical body node in the current module for each node in the inlining module
            Timer.start("Step 2a")
            val bodyNodes = inliningModule.getBodyNodes().map {
                val createdNode = copyBodyNode(it, invocationIdentifier, currentModule)
                accumulate(createdNode.wirePairs)
                createdNode.node
            }

            val inliningInput = inputWirePairs.associate { it.current to it.inlining }
            val currentOutput = outputWirePairs.associate { it.inlining to it.current }
            Timer.stop("Step 2a")

            // Step 2b: Connect each new node in the new module based on the connections in the inlining module
            Timer.start("Step 2b")
            (bodyNodes + outputNodes.values).forEach { node ->
                node.inputWires().forEach { inputWire ->
                    val correspondingOfCurrentInput = inliningInput[inputWire]!!
                    val sourceOfCorresponding = inliningModule.getConnectionForInputWire(correspondingOfCurrentInput).source
                    val correspondingOfSource = currentOutput[sourceOfCorresponding]!!
                    currentModule.connect(inputWire, correspondingOfSource)
                }
            }
            Timer.stop("Step 2b")

            currentModule.removeNode(node)
        }

        fun depthFirstInlineModuleInvocation(node: ModuleInvocationNode) {
            val currentModule = modules[node.parentModule.invocation]!!
            val inliningModule = depthFirstFlattenModule(modules[node.invocation]!!)

            inline(currentModule, inliningModule, node)
        }

        fun depthFirstFlattenModule(module: MutableModule): MutableModule {
            if (module.invocation in flattenedModules) return module

            module.getBodyNodes()
                .filterIsInstance<ModuleInvocationNode>()
                .forEach { depthFirstInlineModuleInvocation(it) }

            flattenedModules[module.invocation] = module

            return module
        }

        fun breadthFirstInlineModuleInvocation(node: ModuleInvocationNode) {
            val currentModule = modules[node.parentModule.invocation]!!
            val inliningModule = modules[node.invocation]!!

            inline(currentModule, inliningModule, node)
        }

        fun breadthFirstFlattenModule(module: MutableModule): MutableModule {
            var nodesToInline = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>()
            var iterations = 1

            while (nodesToInline.isNotEmpty()) {
                nodesToInline.forEach { breadthFirstInlineModuleInvocation(it) }
                nodesToInline = module.getBodyNodes().filterIsInstance<ModuleInvocationNode>()
                iterations++
            }

            Logger.debug { "Flattened module ${module.invocation.gaplFunctionName} in $iterations iterations" }

            return module
        }

        fun flatten(): List<MutableModule> {
            Timer.create("Step 1a")
            Timer.create("Step 1b")
            Timer.create("Step 2a")
            Timer.create("Step 2b")

            return InvocationGraph(originalModuleList).rootModules().onEach { breadthFirstFlattenModule(it) }.also {
                Logger.run("Flattening component times") {
                    Logger.debug { "Step 1a: ${Timer.getTimes("Step 1a")}" }
                    Logger.debug { "Step 1b: ${Timer.getTimes("Step 1b")}" }
                    Logger.debug { "Step 2a: ${Timer.getTimes("Step 2a")}" }
                    Logger.debug { "Step 2b: ${Timer.getTimes("Step 2b")}" }
                }
            }
        }

        fun flattenKeepingProtocolBoundaries(): List<MutableModule> {
            val reached = linkedSetOf<MutableModule>()
            val pending = ArrayDeque(InvocationGraph(originalModuleList).rootModules().map { modules[it.invocation]!! })
            while (pending.isNotEmpty()) {
                val module = pending.removeFirst()
                if (!reached.add(module)) continue
                if (isProtocolModule(module)) {
                    module.getBodyNodes().filterIsInstance<ModuleInvocationNode>().forEach { pending += modules[it.invocation]!! }
                } else {
                    breadthFirstFlattenModule(module)
                }
            }
            return reached.toList()
        }

        private fun flattenRecursive(module: MutableModule): List<MutableModule> {
            val currentModuleIdentifier = module.invocation.gaplFunctionName

            fun nodesToInline() = module.getBodyNodes()
                .filterIsInstance<ModuleInvocationNode>()
                .filter { it.invocation.gaplFunctionName == currentModuleIdentifier }

            do {
                val nodesToInline = nodesToInline()
                nodesToInline.forEach { inline(module, modules[it.invocation]!!, it) }
            } while (nodesToInline().isNotEmpty())

            val remainingInvocations = module.getBodyNodes()
                .filterIsInstance<ModuleInvocationNode>()

            val otherModules = remainingInvocations.asSequence()
                .flatMap { flattenRecursive(modules[it.invocation]!!) }
                .distinct()
                .toList()

            return listOf(module) + otherModules
        }

        fun flattenRecursive(): List<Module> {
            Timer.create("Step 1a")
            Timer.create("Step 1b")
            Timer.create("Step 2a")
            Timer.create("Step 2b")

            return InvocationGraph(originalModuleList).rootModules().asSequence()
                .map { modules[it.invocation]!! }
                .flatMap { flattenRecursive(it) }
                .distinct()
                .toList()
                .also {
                    Logger.run("Flattening component times") {
                        Logger.debug { "Step 1a: ${Timer.getTimes("Step 1a")}" }
                        Logger.debug { "Step 1b: ${Timer.getTimes("Step 1b")}" }
                        Logger.debug { "Step 2a: ${Timer.getTimes("Step 2a")}" }
                        Logger.debug { "Step 2b: ${Timer.getTimes("Step 2b")}" }
                    }
                }
        }
    }

    override fun transform(original: List<Module>): List<Module> {
        val original = original.map { it.toMutableModule() }

        return when (mode) {
            Mode.NONE -> {
                Logger.debug { "Flattening is disabled" }
                original
            }
            Mode.ALL -> if (keepProtocolBoundaries) {
                Logger.debug { "Flattening @pure modules, keeping protocol'd modules' calls" }
                Helper(original).flattenKeepingProtocolBoundaries()
            } else {
                Logger.debug { "Flattening all modules" }
                Helper(original).flatten()
            }
            Mode.RECURSIVE -> {
                Logger.debug { "Flattening recursive modules" }
                Helper(original).flattenRecursive()
            }
        }
    }
}

/** Whether [module] has a protocol (`@valid` or `@ready_valid`): handshake ports. */
fun isProtocolModule(module: Module) =
    (module.getInputNodes() + module.getOutputNodes()).any { HandshakePorts.isHandshakePort(it.name()) }
