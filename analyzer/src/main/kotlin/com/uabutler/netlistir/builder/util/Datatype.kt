package com.uabutler.netlistir.builder.util

/**
 * A layer-2 datatype once its generic values are known (type-system.md §4): a lifecycle over beats of one
 * base interface. Equality is the compatibility rule - constructor applications compare structurally over
 * their arguments, a declared `seq` is nominal (its name and generic values), and an alias definition never
 * appears here at all, since it is replaced by what it names. `single(D)` is D itself.
 *
 * Interfaces inside a datatype compare by structure, like every other layer-1 connection today (nominal
 * interface checking is deferred, §10 item 18).
 */
sealed interface Datatype {

    /** The interface every beat on the channel physically is - its wire budget - or null for `null`. */
    val base: InterfaceStructure?

    /** Exactly one beat: the only datatype a `@pure` port may have, and the only one accessors apply to. */
    val isSingle: Boolean get() = this is Beat

    /** Bounded but of variable length (it carries a `last`) - a candidate invocation boundary. */
    val isBoundedVariable: Boolean

    fun describe(): String

    data object Null : Datatype {
        override val base: InterfaceStructure? get() = null
        override val isBoundedVariable get() = false
        override fun describe() = "null"
    }

    /** One beat of an interface. `viewOf` is the view's base when the interface is a view, for anchoring. */
    class Beat(val structure: InterfaceStructure, val viewOf: InterfaceStructure?, private val name: String) : Datatype {
        override val base get() = structure
        override val isBoundedVariable get() = false
        override fun describe() = name
        override fun equals(other: Any?) = other is Beat && other.structure == structure
        override fun hashCode() = structure.hashCode()
        override fun toString() = "Beat($name)"
    }

    data class Stream(val inner: Datatype) : Datatype {
        override val base get() = inner.base
        override val isBoundedVariable get() = true
        override fun describe() = "stream(${inner.describe()})"
    }

    data class Infinite(val inner: Datatype) : Datatype {
        override val base get() = inner.base
        override val isBoundedVariable get() = false
        override fun describe() = "infinite(${inner.describe()})"
    }

    data class Repeat(val inner: Datatype, val count: Int) : Datatype {
        override val base get() = inner.base
        override val isBoundedVariable get() = inner.isBoundedVariable
        override fun describe() = "repeat(${inner.describe()}, $count)"
    }

    /** A declared `seq`: nominal, so equal only to itself under the same generic values. */
    class Seq(
        val name: String,
        val interfaceValues: List<InterfaceStructure>,
        val parameterValues: List<ParameterValue<*>>,
        override val base: InterfaceStructure,
        val stages: List<Pair<String, Datatype>>,
    ) : Datatype {
        override val isBoundedVariable get() = stages.any { it.second.isBoundedVariable }
        override fun describe() = name
        override fun equals(other: Any?) =
            other is Seq && other.name == name && other.interfaceValues == interfaceValues && other.parameterValues == parameterValues
        override fun hashCode() = listOf(name, interfaceValues, parameterValues).hashCode()
        override fun toString() = "Seq($name)"
    }
}
