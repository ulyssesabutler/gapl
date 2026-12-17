package com.uabutler.netlistir.builder.util

/**
 * What split_lifecycles / join_lifecycles hand out (type-system.md, "`dispatch` and `collect`"): D's lifecycles - for
 * `infinite(L)` the L under it, otherwise D's own - each going whole to one lane. A lane's turn ends on the depth-0
 * `last` when L is a stream, or after one beat when L is a single beat, which is a stage tracker over c stages.
 */
object LaneLifecycles {
    /** Whether each lifecycle is a stream (true) or a single beat (false); null if it is neither (a seq, a repeat, null). */
    fun streams(datatype: Datatype): Boolean? = when (val lifecycle = if (datatype is Datatype.Infinite) datatype.inner else datatype) {
        is Datatype.Beat -> false
        is Datatype.Stream -> true
        else -> null
    }
}
