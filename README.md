# Gate Array Programming Language [WIP]

## Installing

Currently, Debian and RedHat based distributions are supported.
You can install gapl using the `.deb` or `.rpm` files made available in the latest release.

For example, on debian, after downloading, say, `gapl_0.0.2_all.deb`, you can use apt to install it:
```
# sudo apt install ./gapl*.deb
```

## Running

Once you've built the application, you can invoke the execution script.

```text
gapl [ARGUMENTS]
```

To compile a list of files (into a single verilog file), use

```text
gapl INPUT_FILE [...] -o OUTPUT_FILE
```

`gapl --help` lists every option. The timing options (see `brainstorming/claude/timing-optimizations.md`) are all
off by default; those that need delays read a YAML delay model (`--delay-model FILE`, e.g. `netfpga/delay.yaml`):

| option | effect |
|---|---|
| `--timing-report FILE` | write the critical path and every loop's iteration bound (the clock period no retiming can go below), with source lines |
| `--propagate-constants` | remove operators that constants reduce to a constant or a copy (`x & 0`, `x + 0`, a mux with a constant selector, ...) |
| `--collapse-xor` | rebuild linear logic (XORs, constant shifts, muxes like `s ? (x ^ K) : x`) as a shallow tree of one-bit XORs per bit, where that is earlier and no bigger |
| `--reassociate` | regroup chains of one associative operator so late operands, and a loop's own values, are combined last |
| `--multi-operand-add` | fuse `(a + b) + c` into one three-operand add where the delay model says it is faster |
| `--max-fanout N` | mark `enable`, `ready` and wide handshake-control nets `(* max_fanout = N *)` |
## Building

If you just want to build the executable gapl compiler (which, is the main output of this project)

```text
./gradlew :compiler:install
```

This task will create an installable distribution of this application in the `compiler/build/install` directory.
Since this is a JVM application, that installation will consist of a set of JAR files, as well as an execution script.

You can then run that build using the `gapl` script in the `compiler/build/install/gapl/bin` directory.

## Standard Library

The standard library is GAPL source prepended to every program, plus the built-in functions further down.
Its names are reserved: a definition that reuses a standard-library or built-in name is an error, not an override.

### Predefined Interfaces
```
interface boolean wire
```

```
interface byte wire[8]
```

```
interface character wire[8]
```

```
interface pair(T: interface, U: interface) {
    first: T;
    second: U;
}
```

```
interface valid(T: interface) {
    value: T;
    valid: boolean;
}
```

```
interface last(T: interface) {
    value: T;
    last: boolean;
}
```

```
interface conditional(T: interface) {
    condition: boolean;
    value: T;
}
```

### Utility Functions
```
function vector_to_wire() i: wire[1] => o: wire { i[0] => o; }
```

```
function wire_to_vector() i: wire => o: wire[1] { i => o[0]; }
```

```
function left_pad(
    original: integer,
    padding: integer,
) i: wire[original] => o: wire[original + padding] {
    i => o[0:original - 1];
    literal(padding, 0) => o[original:original + padding - 1];
}
```

```
function boolean_to_int(size: integer) i: wire => o: wire[size] {
    i => wire_to_vector() => left_pad(1, size - 1) => o;
}
```

```
function index_list(list_size: integer, index_size: integer) null => o: wire[index_size][list_size] {
    literal(index_size, list_size - 1) => o[list_size - 1];

    if (list_size > 1) {
        declare recursivefun: index_list(index_size, list_size - 1) => o[0:list_size - 2];
    }
}
```

```
function replicate(I: interface, factor: integer) i: I => o: I[factor] {
    i => o[0];
    if (factor > 1) {
        i => replicate(I, factor - 1) => o[1:factor - 1];
    }
}
```

```
function iterate(I: interface, factor: integer, operation: I => I) i: I => o: I {
    if (factor > 1) {
        i => operation => iterate(I, factor - 1, operation) => o;
    } else {
        i => operation => o;
    }
}
```

```
function reverse(I: interface, size: integer) i: I[size] => o: I[size] {
    i[size - 1] => o[0];
    i[0]        => o[size - 1];
    
    if (size > 2) {
        i[1:size - 2] => reverse(I, size - 2) => o[1:size - 2];
    }
}
```

```
function unpair(
    T: interface,
    U: interface,
    V: interface,
    operation: T, U => V
) i: pair(T, U) => o: V {
    i.first, i.second => operation => o;
}
```

```
// Called as a @ready_valid island (`a, b => make_pair(T, U)@ready_valid`), it waits for one item on each input
// and emits them as a pair.
function make_pair(T: interface, U: interface) a: T, b: U => o: pair(T, U) {
    a => o.first;
    b => o.second;
}
```

### Collection Operations

```
function vector_map(I: interface, O: interface, size: integer, operation: I => O) i: I[size] => o: O[size]
{
    if (size > 0) {
        i[size - 1] => operation => o[size - 1];

        if (size > 1) {
            i[0:size - 2] => vector_map(I, O, size - 1, operation) => o[0:size - 2];
        }
    }
}
```

```
function vector_zip(
    I: interface,
    J: interface,
    vector_size: integer,
) i1: I[vector_size], i2: J[vector_size] => o: pair(I, J)[vector_size] {
    i1[0] => o[0].first;
    i2[0] => o[0].second;

    if (vector_size > 1) {
        i1[1:vector_size - 1], i2[1:vector_size - 1]
            => vector_zip(I, J, vector_size - 1)
            => o[1:vector_size - 1];
    }
}
```

```
function combinational_vector_fold(
    T: interface,
    U: interface,
    size: integer,
    operation: T, U => U,
) i: T[size], init: U => o: U {
    if (size == 1) {
        i[0], init => operation => o;
    } else {
        i[0], init => operation => declare updated_state: U;
        i[1:size - 1], updated_state => combinational_vector_fold(T, U, size - 1, operation) => o;
    }
}
```

```
function replicated_fold(
    T: interface,
    U: interface,
    replication_factor: integer,
    operation: T, U => U,
) i: last(T[replication_factor]) => o: valid(U) {
    declare state: register(U);
    
    i.value, state
        => replicated_fold(T, U, replication_factor, operation)
        => state
        => o.value;

    i.last => register(boolean) => o.valid;
}
```

```
function vector_any(size: integer) i: boolean[size] => o: boolean {
    declare false_v: literal(1, 0);
    i, false_v[0] => combinational_vector_fold(boolean, boolean, size, or()) => o;
}
```

```
function vector_chunk(I: interface, size: integer, count: integer) i: I[size * count] => o: I[size][count] {
    i[0:size - 1] => o[0];

    if (count > 1) {
        i[size:size * count - 1] => vector_chunk(I, size, count - 1) => o[1:count - 1];
    }
}
```

```
function vector_flatten(I: interface, size: integer, count: integer) i: I[size][count] => o: I[size * count] {
    i[0] => o[0:size - 1];
    
    if (count > 1) {
        i[1:count - 1] => vector_flatten(I, size, count - 1) => o[size:size * count - 1];
    }
}

```

```
function stream_any() i: boolean() => o: boolean() {
    declare current: register(boolean);
    i, current => or() => current => o;
}
```

### Built-in Combinators

These are compiler built-ins, not GAPL source. Type arguments come first, then constants, then functions; a
datatype argument names the input's datatype. See `brainstorming/claude/type-system.md` for the full design.

```
// Views: convert between a base interface and a view of it
project(T, V)                      i: T => o: V
overlay(T, V)                      base: T, v: V => o: T
zeros(T)                           null => o: T

// Explicit forks of a channel into n copies (required in @ready_valid bodies)
fork_eager(D, n)                   i: D => o[n]: D
fork_lazy(D, n)                    i: D => o[n]: D

// Per-beat and per-lifecycle transforms
map(D, U, op: T => U)              i: D => o: D, with every T beat replaced by a U
scan(T, S, U, step: last(T), S => U, S)
                                   i: stream(T), seed: S => o: stream(U), final: S
fold(T, A, step: T, A => A)        i: stream(T), seed: A => o: A
fold_with_last(T, A, step: last(T), A => A)
                                   i: stream(T), seed: A => o: A, the step also seeing each beat's last
standing_scan(T, S, U, step: T, S => U, S)
                                   i: infinite(T), seed: S => o: infinite(U)
map_lifecycles(D, F)               lifts a one-input F over each inner lifecycle of D
discard(D)                         i: D => (nothing; accepts and drops every item)

// Stage-generic functions over a seq
map_stages(D, E, { I, O -> f(I, O) })        i: D => o: E
scan_stages(D, E, S, { I, O -> f(I, O) })    i: D, seed: S => o: E, final: S   (@ready_valid only)

// Output structure
split(D)                           a seq into one channel per stage
concat(D)                          one channel per stage back into a seq
to_stream(T)                       single(T) => stream(T)
buffer(D, n)                       an n-item FIFO, in registers
buffer_ram(D, n)                   the same, in a RAM (block or LUT RAM, as synthesis picks)

// Lane-level realignment of vector streams (keep-agnostic, zero-filling)
zip(A, B)                          two channels of the same lifecycle structure => one of pair(A, B)
take_front(V, n)                   stream(V) => stream(V), the first n lanes
drop_front(V, n)                   stream(V) => stream(V), all but the first n lanes
splice(D, n)                       the first n lanes of a, then all of b
trim_last(stream(T), is_empty)     drops an empty last beat
regroup(Vin, Vout)                 stream(T[a]) => stream(T[b]), whole-number ratio
```

### Operators

```
funciton less_than          (size: integer) lhs: wire[size], rhs: wire[size] => result: wire
funciton greater_than       (size: integer) lhs: wire[size], rhs: wire[size] => result: wire
funciton less_than_equals   (size: integer) lhs: wire[size], rhs: wire[size] => result: wire
funciton greater_than_equals(size: integer) lhs: wire[size], rhs: wire[size] => result: wire
funciton equals             (size: integer) lhs: wire[size], rhs: wire[size] => result: wire
funciton not_equals         (size: integer) lhs: wire[size], rhs: wire[size] => result: wire

funciton and() lhs: wire, rhs: wire => result: wire
funciton or () lhs: wire, rhs: wire => result: wire
funciton not() input: wire => result: wire

funciton bitwise_and(size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton bitwise_or (size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton bitwise_xor(size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton bitwise_not(size: integer) input: wire[size] => result: wire[size]
funciton add        (size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton subtract   (size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton multiply   (size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton left_shift (size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]
funciton right_shift(size: integer) lhs: wire[size], rhs: wire[size] => result: wire[size]

funciton register(T: interface)                            next: T => current: T
funciton integer_register(size: integer, default: integer) next: wire[size] => current: wire[size]

funciton literal(size: integer, value: integer) => result: wire[size]

funciton mux  (T: interface, inputCount: integer, selectorSize: integer)  selector: wire[selectorSize], inputs: T[inputCount] => output: T
funciton demux(T: interface, outputCount: integer, selectorSize: integer) selector: wire[selectorSize], input: T => outputs: T[outputCount]

funciton priority(T: interface, conditionalCount: integer) conditionals: conditional(T)[conditionalCount], default: T => output: T
```