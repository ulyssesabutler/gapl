package com.uabutler.util

enum class PredefinedFunctionNames(val gaplName: String) {
    LESS_THAN("less_than"),
    GREATER_THAN("greater_than"),
    LESS_THAN_EQUALS("less_than_equals"),
    GREATER_THAN_EQUALS("greater_than_equals"),
    EQUALS("equals"),
    NOT_EQUALS("not_equals"),
    AND("and"),
    OR("or"),
    NOT("not"),
    BITWISE_AND("bitwise_and"),
    BITWISE_OR("bitwise_or"),
    BITWISE_XOR("bitwise_xor"),
    BITWISE_NOT("bitwise_not"),
    ADD("add"),
    SUBTRACT("subtract"),
    MULTIPLY("multiply"),
    LEFT_SHIFT("left_shift"),
    RIGHT_SHIFT("right_shift"),
    REGISTER("register"),
    INTEGER_REGISTER("integer_register"),
    LITERAL("literal"),
    MUX("mux"),
    DEMUX("demux"),
    PRIORITY("priority"),

    // View conversions. Unlike the primitives above these never become netlist nodes of their own:
    // NodeBuilder lowers each one to plain wiring between pass-through nodes.
    PROJECT("project"),
    OVERLAY("overlay"),
    ZEROS("zeros"),

    // Explicit forks for @ready_valid bodies, where an implicit fork is an error (type-system.md §5).
    // Also lowered to wiring by NodeBuilder; the handshake each one implies is stage 2c's work.
    FORK_EAGER("fork_eager"),
    FORK_LAZY("fork_lazy"),

    // Layer-2 combinators (type-system.md §6). Lowered by NodeBuilder to an island over the step function -
    // with an accumulator (AccumulatorFunction) for the stateful three.
    MAP("map"),
    SCAN("scan"),
    FOLD("fold"),
    FOLD_WITH_LAST("fold_with_last"),   // fold whose step also sees the beat's `last`, as scan's does
    STANDING_SCAN("standing_scan"),
    MAP_LIFECYCLES("map_lifecycles"),
    MAP_CHANNELS("map_channels"),       // F over each channel of an array: c independent copies (step 4)
    MAP_STAGES("map_stages"),
    SCAN_STAGES("scan_stages"),

    // A sink that accepts and drops a channel of any datatype, under its caller's protocol (type-system.md §1,
    // 3d design). Lowered by NodeBuilder to a pass-through whose input is consumed and whose `ready` is 1.
    DISCARD("discard"),

    // Output structure (type-system.md §1, 3e design): a seq into one channel per stage and back, a single as a
    // one-beat stream, and an n-item FIFO.
    SPLIT("split"),
    CONCAT("concat"),
    TO_STREAM("to_stream"),
    BUFFER("buffer"),

    // Lane-level realignment (type-system.md §1, 3e design): keep-agnostic, zero-filling, and a beat-wise zip to
    // rejoin a beat's fields after realigning each.
    ZIP("zip"),
    TAKE_FRONT("take_front"),
    DROP_FRONT("drop_front"),
    SPLICE("splice"),
    TRIM_LAST("trim_last"),
    REGROUP("regroup"),
    ;

    companion object {
        fun from(name: String): PredefinedFunctionNames? =
            entries.firstOrNull { it.gaplName == name }
    }
}