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

    /** Bounded variable-length levels: each needs a transmitted `last`. */
    val streamLevels: Int get() = when (this) {
        is Stream -> 1 + inner.streamLevels
        is Infinite -> inner.streamLevels
        is Repeat -> inner.streamLevels
        is Seq -> stages.maxOfOrNull { it.second.streamLevels } ?: 0
        is Beat, Null -> 0
    }

    /**
     * How many `last` flags a channel of this datatype carries: one per `stream` level, numbered by depth from
     * the top (`i$$last` is depth 0, the outermost; see HandshakePorts).
     */
    val lastCount: Int get() = streamLevels

    val containsSeq: Boolean get() = when (this) {
        is Seq -> true
        is Stream -> inner.containsSeq
        is Infinite -> inner.containsSeq
        is Repeat -> inner.containsSeq
        is Beat, Null -> false
    }

    /** The same lifecycle over a different beat - `map`'s output. Only defined without a `seq`. */
    fun withBeat(beat: Beat): Datatype = when (this) {
        is Beat -> beat
        is Stream -> Stream(inner.withBeat(beat))
        is Infinite -> Infinite(inner.withBeat(beat))
        is Repeat -> Repeat(inner.withBeat(beat), count)
        is Seq, Null -> throw IllegalStateException("withBeat on $this - callers rule out seq and null")
    }

    data object Null : Datatype {
        override val base: InterfaceStructure? get() = null
        override val isBoundedVariable get() = false
        override fun describe() = "null"
    }

    /**
     * One beat of an interface. `viewOf` is the view's base when the interface is a view, for anchoring, and
     * `baseBits` its bit mapping (ViewLayout's), where known: a `seq` stage's beats arrive as the base's wires and
     * `map_stages` projects them through it. Neither takes part in equality.
     */
    class Beat(
        val structure: InterfaceStructure,
        val viewOf: InterfaceStructure?,
        private val name: String,
        val baseBits: List<Int>? = null,
    ) : Datatype {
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
