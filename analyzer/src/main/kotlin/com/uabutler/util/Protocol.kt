package com.uabutler.util

/**
 * Layer-3 protocols (brainstorming/claude/type-system.md §5), declared in the order of what they
 * tolerate: @pure (no gaps, no stalls) < @valid (gaps) < @ready_valid (gaps and stalls). A call is
 * legal exactly when the callee's protocol is at or below the caller's, so `compareTo` is the coercion
 * matrix.
 */
enum class Protocol(val gaplName: String) {
    PURE("pure"),
    VALID("valid"),
    READY_VALID("ready_valid"),
    ;

    override fun toString() = "@$gaplName"

    companion object {
        fun from(name: String): Protocol? = entries.firstOrNull { it.gaplName == name }
    }
}

/**
 * A `@valid` function's minimum spacing (type-system.md, "`@valid(k)`, `@valid(*)`"): its callers keep items at
 * least k cycles apart, so the compiler may give it up to k cycles per item. Cycles are counted only while the
 * function is enabled (a coercion-C callee frozen by its island does not age).
 */
sealed interface Spacing {
    /** `@valid(k)`; plain `@valid` is `@valid(1)`. */
    data class Fixed(val cycles: Int) : Spacing {
        override fun toString() = "@valid($cycles)"
    }

    /** `@valid(*)`: the smallest k that meets the clock, chosen by the compiler and passed up to callers. */
    data object Free : Spacing {
        override fun toString() = "@valid(*)"
    }

    /** `@valid(*)` once the compiler's island retiming has chosen k; never written. */
    data class Chosen(val cycles: Int) : Spacing {
        override fun toString() = "@valid(*), chosen $cycles"
    }

    companion object {
        val NONE = Fixed(1)
    }
}
