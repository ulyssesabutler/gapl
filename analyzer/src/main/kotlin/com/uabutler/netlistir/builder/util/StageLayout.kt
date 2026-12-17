package com.uabutler.netlistir.builder.util

/**
 * Where a stage combinator's `seq` sits in its channel's datatype (type-system.md §1, 3d design). The `seq` may be
 * wrapped in `stream`s and `infinite`s - a channel of frames is `infinite(frame)` - and the `stream`s among them set
 * its depth: the `seq`'s own flags (those of its `stream` stages) are at that depth, and shallower ones belong to
 * the enclosing lifecycles.
 */
object StageLayout {

    /** The `seq` inside [datatype], and its wrapping from the outside in (`true` for `stream`); null if none. */
    fun unwrap(datatype: Datatype): Pair<Datatype.Seq, List<Boolean>>? = when (datatype) {
        is Datatype.Seq -> datatype to emptyList()
        is Datatype.Stream -> unwrap(datatype.inner)?.let { (seq, wrapping) -> seq to listOf(true) + wrapping }
        is Datatype.Infinite -> unwrap(datatype.inner)?.let { (seq, wrapping) -> seq to listOf(false) + wrapping }
        else -> null
    }

    /** [datatype] inside the same wrappers [unwrap] found around a `seq`, outermost first. */
    fun rewrap(datatype: Datatype, wrapping: List<Boolean>): Datatype =
        wrapping.foldRight(datatype) { stream, inner -> if (stream) Datatype.Stream(inner) else Datatype.Infinite(inner) }

    /** The depth of the `seq`'s own flags: how many `stream`s enclose it. */
    fun depth(wrapping: List<Boolean>) = wrapping.count { it }

    /**
     * Whether each stage is a `stream` (true) or a `single` (false), or a failure naming the first stage a tracker
     * cannot follow yet - anything but a beat or a `stream` without a `seq` inside (`repeat`, a nested `seq`, `null`).
     */
    fun streamStages(seq: Datatype.Seq): Result<List<Boolean>> = runCatching {
        seq.stages.map { (name, datatype) ->
            when {
                datatype is Datatype.Beat -> false
                datatype is Datatype.Stream && !datatype.containsSeq -> true
                else -> throw IllegalArgumentException("stage '$name' of ${seq.name} is ${datatype.describe()}; only single and stream stages are tracked yet")
            }
        }
    }
}
