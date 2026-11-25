package com.uabutler.netlistir.builder.util

import com.uabutler.ast.node.DatatypeGenericParameterTypeNode
import com.uabutler.ast.node.functions.FunctionDefinitionNode
import com.uabutler.diagnostics.BuilderDiagnosticKind
import com.uabutler.diagnostics.SourceSpan
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.util.InterfaceType

class ModuleInstantiationTracker(
    private val functionNodes: Map<String, FunctionDefinitionNode>,
    private val programContext: ProgramContext,
) {

    /* This stores the values that were used to instantiate a module, along with the input and output structures of
     * that module instantiation. The "module" itself isn't processed initially. Once it is, this field is updated.
     *
     * (We leave it null first so we can process just the module signature before it's body. This should make it simpler
     * to process recursive functions).
     */
    data class ModuleInstantiation(
        val moduleInvocation: Module.Invocation,

        val input: List<InterfaceDescription>,
        val output: List<InterfaceDescription>,

        val astNode: FunctionDefinitionNode,

        val genericInterfaceValues: Map<String, InterfaceStructure>,
        val genericParameterValues: Map<String, ParameterValue<*>>,

        var module: MutableModule?,
        var failed: Boolean = false,
    )

    // This is the main map we use to store all the modules while they're being built
    private val modules = mutableMapOf<Module.Invocation, ModuleInstantiation>()

    // Given a module instantiation, add that module to the set of modules
    fun visitModule(instantiationData: Module.Invocation, callSiteSpan: SourceSpan): ModuleInstantiation {
        modules[instantiationData]?.let { return it }

        val astNode = try {
            functionNodes[instantiationData.gaplFunctionName]!!
        } catch (e: NullPointerException) {
            throw BuilderDiagnosticException(
                BuilderDiagnosticKind.UnableToLocateFunction(instantiationData.gaplFunctionName),
                callSiteSpan,
            )
        }

        // Match the provided values with the local identifier
        val interfaceValues = try {
            GenericValueMatcher.getInterfaceValues(astNode.genericInterfaces, instantiationData.interfaces)
        } catch (e: GenericArityMismatchException) {
            throw BuilderDiagnosticException(
                BuilderDiagnosticKind.GenericInterfaceArityMismatch(instantiationData.gaplFunctionName, e.expected, e.actual),
                callSiteSpan,
            )
        }
        val parameterValues = try {
            GenericValueMatcher.getParameterValues(astNode.genericParameters, instantiationData.parameters)
        } catch (e: GenericArityMismatchException) {
            throw BuilderDiagnosticException(
                BuilderDiagnosticKind.GenericParameterArityMismatch(instantiationData.gaplFunctionName, e.expected, e.actual),
                callSiteSpan,
            )
        }

        // A `stage of` bound: the datatype must be one of the seq's stages (type-system.md §6).
        astNode.genericParameters.forEach { definition ->
            val bound = (definition.type as? DatatypeGenericParameterTypeNode)?.stageOf ?: return@forEach
            val value = (parameterValues[definition.identifier.value] as? DatatypeParameterValue)?.value ?: return@forEach
            if (value !in programContext.stagesOf(bound.value, bound.span)) {
                throw BuilderDiagnosticException(
                    BuilderDiagnosticKind.NotAStageOf(instantiationData.gaplFunctionName, definition.identifier.value, value.describe(), bound.value),
                    callSiteSpan,
                )
            }
        }

        val input = astNode.inputFunctionIO.map {
            val datatype = programContext.buildDatatypeWithContext(it.datatype, interfaceValues, parameterValues)
            InterfaceDescription(
                name = it.identifier.value,
                interfaceStructure = programContext.channelStructure(datatype, it.identifier.value, it.span),
                interfaceType = InterfaceType.fromInterfaceTypeNode(it.interfaceType),
                datatype = datatype,
            )
        }

        val output = astNode.outputFunctionIO.map {
            val datatype = programContext.buildDatatypeWithContext(it.datatype, interfaceValues, parameterValues)
            InterfaceDescription(
                name = it.identifier.value,
                interfaceStructure = programContext.channelStructure(datatype, it.identifier.value, it.span),
                interfaceType = InterfaceType.fromInterfaceTypeNode(it.interfaceType),
                datatype = datatype,
            )
        }

        val signature = HandshakePorts.withHandshake(input, output, astNode.protocol, programContext.needsEnable(astNode.identifier.value))

        val moduleInstantiation = ModuleInstantiation(
            moduleInvocation = instantiationData,
            input = signature.inputs,
            output = signature.outputs,
            astNode = astNode,
            genericInterfaceValues = interfaceValues,
            genericParameterValues = parameterValues,
            module = null,
        )

        modules[instantiationData] = moduleInstantiation

        return moduleInstantiation
    }

    fun getUnbuiltModules() = modules.filter { it.value.module == null && !it.value.failed }.values

    fun addBuiltModule(instantiation: Module.Invocation, module: MutableModule) {
        modules[instantiation]!!.module = module
    }

    fun markFailed(instantiation: Module.Invocation) {
        modules[instantiation]!!.failed = true
    }

    fun getModules() = modules.values.mapNotNull { it.module }.toList()
}