package com.uabutler.netlistir.builder.util

import com.uabutler.util.PredefinedFunctionNames

/**
 * The parts the split / join family takes a combined channel apart into, or puts it together from (type-system.md,
 * "variable port counts live only in a family of splits and joins"): a record's fields or a vector's elements, side
 * by side, each a channel with the combined channel's lifecycle over the part's beat. `bits` are the part's positions
 * among the combined beat's wires, in the part's own flattened order (a vector of records lays its fields out
 * field-major, so an element's bits are not contiguous).
 */
object SplitJoinParts {

    data class Part(val name: String, val structure: InterfaceStructure, val bits: List<Int>)

    /** Whether [name] splits or joins a record's fields (true), a vector's elements (false), or neither (null). */
    fun byFields(name: PredefinedFunctionNames?): Boolean? = when (name) {
        PredefinedFunctionNames.SPLIT_FIELDS_EAGER, PredefinedFunctionNames.SPLIT_FIELDS_LAZY, PredefinedFunctionNames.JOIN_FIELDS -> true
        PredefinedFunctionNames.SPLIT_ELEMENTS_EAGER, PredefinedFunctionNames.SPLIT_ELEMENTS_LAZY, PredefinedFunctionNames.JOIN_ELEMENTS -> false
        else -> null
    }

    /** The parts of [datatype]'s beats, or null if they are not a record (or a vector) to take apart. */
    fun of(datatype: Datatype, fields: Boolean): List<Part>? {
        val base = datatype.base ?: return null
        return if (fields) {
            (base as? RecordInterfaceStructure)?.ports?.map { (name, structure) ->
                Part(name, structure, ViewLayout.selectedBits(base, listOf(name), emptyList(), null))
            }
        } else {
            (base as? VectorInterfaceStructure)?.let { vector ->
                (0 until vector.size).map { k ->
                    Part("[$k]", vector.vectoredInterface, ViewLayout.selectedBits(base, emptyList(), listOf(k), null))
                }
            }
        }
    }

    /** The channel datatype of one part: [combined]'s lifecycle over the part's beat. */
    fun datatype(combined: Datatype, part: Part): Datatype {
        val beat = beatOf(combined).describe()
        // An element of `word[4]` reads as `word`; a field of `pair(a, b)` as `pair(a, b).first`.
        val name = when (val base = combined.base) {
            is VectorInterfaceStructure -> beat.removeSuffix("[${base.size}]")
            else -> "$beat.${part.name}"
        }
        return combined.withBeat(Datatype.Beat(part.structure, null, name))
    }

    private fun beatOf(datatype: Datatype): Datatype = when (datatype) {
        is Datatype.Stream -> beatOf(datatype.inner)
        is Datatype.Infinite -> beatOf(datatype.inner)
        is Datatype.Repeat -> beatOf(datatype.inner)
        else -> datatype
    }
}
