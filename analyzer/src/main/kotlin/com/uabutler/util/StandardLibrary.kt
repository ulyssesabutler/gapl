package com.uabutler.util

enum class StandardLibraryFunctions(val identifier: String) {
    VECTOR_TO_WIRE("vector_to_wire"),
    WIRE_TO_VECTOR("wire_to_vector"),
    LEFT_PAD("left_pad"),
    BOOLEAN_TO_INT("boolean_to_int"),
    INDEX_LIST("index_list"),
    REPLICATE("replicate"),
    ITERATE("iterate"),
    REVERSE("reverse"),
    UNPAIR("unpair"),
    MAKE_PAIR("make_pair"),
    VECTOR_MAP("vector_map"),
    VECTOR_ZIP("vector_zip"),
    COMBINATIONAL_VECTOR_FOLD("combinational_vector_fold"),
    REPLICATED_FOLD("replicated_fold"),
    COMBINATIONAL_VECTOR_REDUCE("combinational_vector_reduce"),
    REPLICATED_REDUCE("replicated_reduce"),
    VECTOR_ANY("vector_any"),
    VECTOR_CHUNK("vector_chunk"),
    VECTOR_FLATTEN("vector_flatten"),
    STREAM_ANY("stream_any"),
    IF_ELSE("if_else"),
    LITERAL_BIT("literal_bit"),
    SINGLE_SHIFT_RIGHT("single_shift_right"),
    SINGLE_SHIFT_LEFT("single_shift_left"),
    CONSTANT_SHIFT_RIGHT("constant_shift_right"),
    CONSTANT_SHIFT_LEFT("constant_shift_left"),
    ;
}

val standardLibary = """

interface pair(T: interface, U: interface) {
    first: T;
    second: U;
}

interface boolean wire

interface byte wire[8]

interface character wire[8]

interface valid(T: interface) {
    value: T;
    valid: boolean;
}

interface last(T: interface) {
    value: T;
    last: boolean;
}

interface conditional(T: interface) {
    condition: boolean;
    value: T;
}

function ${StandardLibraryFunctions.VECTOR_TO_WIRE.identifier}() i: wire[1] => o: wire { i[0] => o; }

function ${StandardLibraryFunctions.WIRE_TO_VECTOR.identifier}() i: wire => o: wire[1] { i => o[0]; }

function ${StandardLibraryFunctions.LEFT_PAD.identifier}(
    original: integer,
    padding: integer,
) i: wire[original] => o: wire[original + padding] {
    i => o[0:original - 1];
    literal(padding, 0) => o[original:original + padding - 1];
}

function ${StandardLibraryFunctions.BOOLEAN_TO_INT.identifier}(size: integer) i: wire => o: wire[size] {
    i => ${StandardLibraryFunctions.WIRE_TO_VECTOR.identifier}() => ${StandardLibraryFunctions.LEFT_PAD.identifier}(1, size - 1) => o;
}

function ${StandardLibraryFunctions.INDEX_LIST.identifier}(list_size: integer, index_size: integer) null => o: wire[index_size][list_size] {
    literal(index_size, list_size - 1) => o[list_size - 1];

    if (list_size > 1) {
        declare recursivefun: ${StandardLibraryFunctions.INDEX_LIST.identifier}(list_size - 1, index_size) => o[0:list_size - 2];
    }
}

function ${StandardLibraryFunctions.REPLICATE.identifier}(I: interface, factor: integer) i: I => o: I[factor] {
    i => o[0];
    if (factor > 1) {
        i => ${StandardLibraryFunctions.REPLICATE.identifier}(I, factor - 1) => o[1:factor - 1];
    }
}

function ${StandardLibraryFunctions.ITERATE.identifier}(I: interface, factor: integer, operation: I => I) i: I => o: I {
    if (factor > 1) {
        i => operation => ${StandardLibraryFunctions.ITERATE.identifier}(I, factor - 1, operation) => o;
    } else {
        i => operation => o;
    }
}

function ${StandardLibraryFunctions.REVERSE.identifier}(I: interface, size: integer) i: I[size] => o: I[size] {
    i[size - 1] => o[0];
    i[0]        => o[size - 1];
    
    if (size > 2) {
        i[1:size - 2] => ${StandardLibraryFunctions.REVERSE.identifier}(I, size - 2) => o[1:size - 2];
    }
}

function ${StandardLibraryFunctions.UNPAIR.identifier}(
    T: interface,
    U: interface,
    V: interface,
    operation: T, U => V
) i: pair(T, U) => o: V {
    i.first, i.second => operation => o;
}

// What join_fields(pair(T, U)) does for single beats: called as a @ready_valid island (`a, b => make_pair(T, U)@ready_valid`),
// it waits for one item on each input and emits them as a pair. The join comes from the coercion; this is
// just the wiring.
function ${StandardLibraryFunctions.MAKE_PAIR.identifier}(T: interface, U: interface) a: T, b: U => o: pair(T, U) {
    a => o.first;
    b => o.second;
}

function ${StandardLibraryFunctions.VECTOR_MAP.identifier}(I: interface, O: interface, size: integer, operation: I => O) i: I[size] => o: O[size]
{
    if (size > 0) {
        i[size - 1] => operation => o[size - 1];

        if (size > 1) {
            i[0:size - 2] => ${StandardLibraryFunctions.VECTOR_MAP.identifier}(I, O, size - 1, operation) => o[0:size - 2];
        }
    }
}

function ${StandardLibraryFunctions.VECTOR_ZIP.identifier}(
    I: interface,
    J: interface,
    vector_size: integer,
) i1: I[vector_size], i2: J[vector_size] => o: pair(I, J)[vector_size] {
    i1[0] => o[0].first;
    i2[0] => o[0].second;

    if (vector_size > 1) {
        i1[1:vector_size - 1], i2[1:vector_size - 1]
            => ${StandardLibraryFunctions.VECTOR_ZIP.identifier}(I, J, vector_size - 1)
            => o[1:vector_size - 1];
    }
}

function ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_FOLD.identifier}(
    T: interface,
    U: interface,
    size: integer,
    operation: T, U => U,
) i: T[size], init: U => o: U {
    if (size == 1) {
        i[0], init => operation => o;
    } else {
        i[0], init => operation => declare updated_state: U;
        i[1:size - 1], updated_state => ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_FOLD.identifier}(T, U, size - 1, operation) => o;
    }
}

function ${StandardLibraryFunctions.REPLICATED_FOLD.identifier}(
    T: interface,
    U: interface,
    replication_factor: integer,
    operation: T, U => U,
) i: last(T[replication_factor]) => o: valid(U) {
    declare state: register(U);
    i.value, state
        => ${StandardLibraryFunctions.REPLICATED_FOLD.identifier}(T, U, replication_factor, operation)
        => state
        => o.value;

    i.last => register(boolean) => o.valid;
}

function ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_REDUCE.identifier}(
    T: interface,
    size: integer,
    operation: T, T => T,
) i: T[size] => o: T {
    if (size == 1) {
        i[0] => o;
    } else {
        i[0:size / 2 - 1] => ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_REDUCE.identifier}(T, size / 2, operation) => declare left: T;
        i[size / 2:size - 1] => ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_REDUCE.identifier}(T, size - size / 2, operation) => declare right: T;
        left, right => operation => o;
    }
}

function ${StandardLibraryFunctions.REPLICATED_REDUCE.identifier}(
    T: interface,
    replication_factor: integer,
    operation: T, T => T,
) i: last(T[replication_factor]) => o: valid(T) {
    declare state: register(T);
    declare input_vector: T[replication_factor + 1];
    
    state => input_vector[0];
    i => input_vector[1:replication_factor];
    
    input_vector
        => ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_REDUCE.identifier}(T, replication_factor + 1, operation)
        => state
        => o.value;

    i.last => register(boolean) => o.valid;
}

function ${StandardLibraryFunctions.VECTOR_ANY.identifier}(size: integer) i: boolean[size] => o: boolean {
    declare false_v: literal(1, 0);
    i, false_v[0] => ${StandardLibraryFunctions.COMBINATIONAL_VECTOR_FOLD.identifier}(boolean, boolean, size, or()) => o;
}

function ${StandardLibraryFunctions.VECTOR_CHUNK.identifier}(I: interface, size: integer, count: integer) i: I[size * count] => o: I[size][count] {
    i[0:size - 1] => o[0];

    if (count > 1) {
        i[size:size * count - 1] => ${StandardLibraryFunctions.VECTOR_CHUNK.identifier}(I, size, count - 1) => o[1:count - 1];
    }
}

function ${StandardLibraryFunctions.VECTOR_FLATTEN.identifier}(I: interface, size: integer, count: integer) i: I[size][count] => o: I[size * count] {
    i[0] => o[0:size - 1];
    
    if (count > 1) {
        i[1:count - 1] => ${StandardLibraryFunctions.VECTOR_FLATTEN.identifier}(I, size, count - 1) => o[size:size * count - 1];
    }
}

function ${StandardLibraryFunctions.STREAM_ANY.identifier}() i: boolean() => o: boolean() {
    declare current: register(boolean);

    i, current => or() => current => o;
}

function ${StandardLibraryFunctions.IF_ELSE.identifier}(T: interface) condition: boolean, if_branch: T, else_branch: T => o: T {
    declare selector: wire[1];
    condition => selector[0];
    
    declare options: T[2];
    
    if_branch => options[1];
    else_branch => options[0];
    
    selector, options => mux(T, 2, 1) => o;
}

function ${StandardLibraryFunctions.LITERAL_BIT.identifier}(value: integer) null => o: wire {
    literal(1, value) => declare vector: wire[1];
    vector[0] => o;
}

function ${StandardLibraryFunctions.SINGLE_SHIFT_RIGHT.identifier}(size: integer) i: wire[size] => o: wire[size] {
    i[1:size - 1] => o[0:size - 2];
    ${StandardLibraryFunctions.LITERAL_BIT.identifier}(0) => o[size - 1];
}

function ${StandardLibraryFunctions.SINGLE_SHIFT_LEFT.identifier}(size: integer) i: wire[size] => o: wire[size] {
    i[0:size - 2] => o[1:size - 1];
    ${StandardLibraryFunctions.LITERAL_BIT.identifier}(0) => o[0];
}

function ${StandardLibraryFunctions.CONSTANT_SHIFT_RIGHT.identifier}(size: integer, shift_amount: integer) i: wire[size] => o: wire[size] {
    i => ${StandardLibraryFunctions.ITERATE.identifier}(wire[size], shift_amount, ${StandardLibraryFunctions.SINGLE_SHIFT_RIGHT.identifier}(size)) => o;
}

function ${StandardLibraryFunctions.CONSTANT_SHIFT_LEFT.identifier}(size: integer, shift_amount: integer) i: wire[size] => o: wire[size] {
    i => ${StandardLibraryFunctions.ITERATE.identifier}(wire[size], shift_amount, ${StandardLibraryFunctions.SINGLE_SHIFT_LEFT.identifier}(size)) => o;
}
"""