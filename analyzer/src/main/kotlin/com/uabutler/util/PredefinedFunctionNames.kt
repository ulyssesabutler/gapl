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

    // The split / join family (type-system.md, "variable port counts live only in a family of splits and joins"): the
    // only built-ins whose port count follows a parameter, each named by what it splits over, D always the combined
    // side. A seq into one channel per stage and back (3e); a record's fields and a vector's elements, side by side.
    SPLIT_STAGES("split_stages"),
    JOIN_STAGES("join_stages"),
    SPLIT_FIELDS_EAGER("split_fields_eager"),
    SPLIT_FIELDS_LAZY("split_fields_lazy"),
    JOIN_FIELDS("join_fields"),
    SPLIT_ELEMENTS_EAGER("split_elements_eager"),
    SPLIT_ELEMENTS_LAZY("split_elements_lazy"),
    JOIN_ELEMENTS("join_elements"),
    // Lifecycles handed to c lanes in turn and taken back in the same order (step 4's fifth part).
    SPLIT_LIFECYCLES("split_lifecycles"),
    JOIN_LIFECYCLES("join_lifecycles"),

    // Output structure (type-system.md §1, 3e design): a single as a one-beat stream, and an n-item FIFO - in
    // registers, or in a RAM.
    TO_STREAM("to_stream"),
    BUFFER("buffer"),
    BUFFER_RAM("buffer_ram"),

    // Lane-level realignment (type-system.md §1, 3e design): keep-agnostic and zero-filling; a beat's fields, realigned
    // each, are rejoined with join_fields.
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