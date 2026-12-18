# GAPL Type System — Design Notes

**Status:** design in progress, nothing implemented. Written to carry the reasoning across sessions.

This is the "why" behind `md5-lifecycle-sketch.md` (the worked example) and `applications.md` (the
roadmap). Read this one first.

> **Layer-2 session (2026-09).** A working session took layer 2 on its own, with layer 3 deliberately
> set aside. It settled: the `interface`/`datatype` keyword split; **views** (§3); one base interface
> per datatype; cross-stage access forbidden in favour of `scan` state (§4); the spatial-vs-temporal
> alternation distinction (§4); the top-level type and the external-boundary rule (§4); nominal
> compatibility (§4); `map`/`oneach`, scan state scoping and seeding, and rate contracts (§6); and the
> line between what belongs in the language and what belongs in the stdlib (§6). Those sections carry
> the detail.
>
> **Layer 3 was un-parked at the end of that session**, on the grounds that six things had queued
> behind it: intermittent outputs from rate-reducing combinators, the v1 non-stalling restriction on
> combinator parameters, `map`'s combinational-`op` restriction, enforcement of the rate contracts,
> three of the nineteen surveyed FSMs (§8), and removing `processor_controller` from the wrapper. Note
> the *largest* single win — the roughly 5× from packet-level pipelining — is **not** among them: it
> comes from deleting `axis_mutual_exclusion`, which needs only per-lifecycle `scan` reset from layer 2.
>
> **Correction (2026-10):** "needs only layer 2" predates the rule that `@pure` means every port is
> `single` (§5). A function with a `stream` port must be `@valid` or `@ready_valid`, so layer 2's streams
> need layer 3 underneath them. That is why layer 3 is built first — see "Build order" in §1.

> **Syntax warning.** `brainstorming/archive/interfaces.md` and several `gapl-example/wip/*.gapl` files
> use `<T>` generics and a `parameter` keyword that **do not match the actual grammar**. Real syntax, per
> `antlr/src/main/antlr/CST.g4`: generic parameters are ordinary parameters —
> `interface pair(T: interface, U: interface)`, `function repeat(I: interface, factor: integer, operation: I => I)`.
> No `<>`, no `parameter` keyword. Check `CST.g4` before trusting any GAPL syntax in a markdown file.

---

## 1. Why this exists

### Structure vs. behavior

From "A Typing Discipline for Hardware Interfaces" (de Muijnck-Hughes & Vanderbauwhede, ECOOP 2021):
HDLs realize both the *structure* and the *behavior* of hardware. Taking those as separate concerns
positions GAPL against its neighbours:

| | structure | behavior |
|---|---|---|
| Verilog / GAPL today | explicit | implicit (in the designer's head, and in hand-written FSMs) |
| HLS | inferred | explicit |
| Timeline types (Filament) | explicit | explicit, as annotations |
| **GAPL, aspirationally** | **explicit** | **explicit, as types** |

**The non-goal follows directly: do not become HLS.** The value of GAPL is that the designer decides
the structure. The type system's job is *not* to infer behavior or schedule on the user's behalf — it
is to make behavior that is currently implicit into something written down and checked. Test every
later decision against this.

### The problem: implicit behavior

Three motivating instances, and they are not all the same kind of problem:

- **The meaning of bits changes over time.** On an AXI-Stream, `wire[32]` is true for all time and
  therefore says almost nothing — the first beats are a header, the rest are a body. A *specification*
  problem.
- **Client/IP interaction spans many cycles.** Ordering and obligation between two endpoints. Also a
  *specification* problem, but about sequencing rather than about one endpoint's current contents.
- **Handshake boilerplate is replicated in every module.** An *abstraction* problem, not a
  specification one. An AXI-Stream Verilog module contains two interleaved programs — the datapath
  (what to compute) and the flow-control FSM (when it is legal to compute and emit). The second is
  almost entirely determined by the protocol, yet it is re-derived by hand in every module.

The third is why the first two are worth solving: **if the protocol is precise enough to check, it is
usually precise enough to generate the control logic from.** The specification work pays for the
abstraction work.

### The organizing spine: input/output semantics

Today a GAPL function denotes a netlist — a graph you poke cycle by cycle. It should denote a
*function from input values to output values*. The bridge is:

> **A protocol type is a (de)serialization scheme between an abstract value and a timed sequence of
> wire states.**

Take that seriously and much else follows rather than needing separate justification: testing (drive =
encode a value into a waveform, observe = decode), the "meaning changes over time" problem (a stream
*is* a serialization of a structured value across time), compatibility checking, adapter generation
between protocols carrying the same value, and the ability to state a correctness criterion at all.

It also gives a falsifiable acceptance test: **can the interpreter drive and observe a design knowing
only its interface types?** If yes, the semantics are right. If no, the types are under-specified.

### Goals

1. **Behavior explicit, structure still the user's.** Never infer structure or schedule. *(Non-goal: HLS.)*
2. **Every interface has a denotation** — a defined mapping between abstract values and timed wire behavior.
3. **Designs are testable from types alone.** The acceptance test for goal 2.
4. **Temporal compatibility is checked, not assumed.** Today only connection *shape* is checked.
5. **Flow control specified once, not per module.**
6. **Protocols are user-definable**, not a fixed builtin menu. (Standing item in `future-work.md`.)
   **Deferred 2026-09** — the set is closed at `@pure` and `@ready_valid` for now; see §5.
7. **No silent hardware.** Whatever the compiler generates from a type should be predictable and its
   cost reportable. This is a *constraint on* goal 5, and the goal most in tension with the rest.

### Three levels of ambition

Independently deliverable; each has standalone value.

- **L1 — Describe & check.** Types document protocols; the compiler checks compatibility. No codegen
  change. Delivers goals 1, 4, 6.
- **L2 — Drive & observe.** Interpreter/testbench derived from types. Delivers goals 2, 3.
- **L3 — Synthesize.** Compiler generates flow control; user writes datapath only. Delivers goal 5,
  and is where goal 7 bites.

L2 is the highest-value near-term target — it validates the semantics before committing to generating
hardware from them, and L3's hard problems mostly evaporate if you have not yet promised to generate
anything.

### Build order (decided 2026-10)

The design was worked out with all three layers in view; the *build* is staged so each stage is a
bounded piece of work. (Stages are layers; the levels above are a separate axis, and "L1 first" applies
within each stage.)

1. **Views** — finishes layer 1 (§3). Views become types with projection, `fill` and `overlay`; no
   control wires. The stricter nominal
   connection check stays deferred (§10 item 18); views do not need it, and it is the only breaking
   change in this effort.
2. **Layer 3, `single` ports only** — protocol annotations, `valid`/`ready`, `fire`, call-site coercion
   (join and delay as stdlib functions; `enable` threading already exists), the no-join check, and the
   post-retiming delay pass (§5). Independent of views; they share only the grammar. Useful on its own
   for block-at-a-time kernels such as AES-CTR, though not yet for packet kernels.
3. **Layer 2** — datatypes, lifecycles, `last` and the branch tag, combinators (§4, §6). Must follow
   layer 3: `@pure` means every port is `single`, so a `stream` port needs `@valid` or
   `@ready_valid` underneath it. Nothing built in stage 2 should need redoing, since a `single` port
   is the one-beat case of a datatype. This is the stage that delivers the ~5× from deleting
   `axis_mutual_exclusion`, and lifts the six restrictions listed at the top of this document.
4. **FSM sugar** (`fsm-sugar.md`) — after layer 2, so that `match` is designed once and covers both
   value-level enums and `choice` tags rather than being retrofitted.

Stages 1 and 2 are independent and could run in either order; this is the chosen one.

**Stage 2 is itself staged** (decided 2026-10), so each part is testable on its own:

| substage | scope | tested by |
|---|---|---|
| **2a — describe & check** | annotation grammar (unannotated = `@pure`); the coercion matrix, mandatory coercion, no join in `@valid`, `@valid` ≤ 1 input port, no implicit fork in `@ready_valid`, islands register-free (transitively). **No codegen change.** | analyzer diagnostics tests; byte-identical regression output |
| **2b — `@valid` end to end, unretimed** | `valid` wires on ports; coercion A at latency 0 (`valid` passes through); implicit forks; `valid` ports in Verilog and `simgen` | `sim-test` fixtures with gapped input; Verilator on unretimed output |
| **2c — `@ready_valid` end to end, unretimed** | `ready` wires; coercions B and C (joins; freezing via a per-instance `enable`); multi-output islands with done bits; `fork_eager`/`fork_lazy`; `make_pair` | `sim-test` with randomised backpressure, checking nothing is lost or duplicated; Verilator |
| **2d — retiming** | islands survive flattening as boundaries; post-retiming `valid` delay lines shifting on the island enable | Verilator on retimed variants of the 2b/2c fixtures |
| **2e — NetFPGA integration** | a real kernel (AES-CTR or single-block MD5) as `@ready_valid` (corrected 2026-12-10 from `@valid`: the pipeline is AXI-Stream, see "Correction: the NetFPGA pipeline is ready/valid"); `processor_controller` removed from the wrapper | `netfpga:sim-kernel-test` and `kernel-test` vectors |

2a first because it changes no hardware and settles syntax before anything depends on it; 2b before 2c
because `@valid` has no `ready` and no freezing, so it exercises the wire representation and port
conventions alone; retiming late because islands have latency 0 before it (§6, "`@pure` is
combinational"), so 2b and 2c are complete without it. 2e needs only 2b and may move ahead of 2c.

**Today `enable` is wired straight through** — every instance receives its parent's `enable`
(`compiler/.../verilogir/module/statement/Statement.kt:60`) and `simengine` does not model `enable` at
all. Freezing an island therefore needs an IR notion of a per-instance `enable` source, its Verilog
emission, and `simengine` support; that is 2c's largest piece.

**2a implemented (2026-10, branch `layer3`).** Grammar: an `@` token and an optional
`protocolAnnotation` leading a `functionDefinition` and trailing a call (lone or declared). The resolver
validates protocol names and that a call-site annotation sits on a call; every other check runs in the
netlist builder, because it needs instantiation-time facts (a callee's port count, what it transitively
contains):

- per call (`NodeBuilder.validateCallProtocol`) — the coercion matrix; a missing, mismatched or
  unnecessary island marker; and, in a `@valid` body, a call taking more than one input channel;
- per function — a `@valid` function with more than one input port; an implicit fork in a
  `@ready_valid` body (a channel reaching more than one call or output port, looking through declared
  nodes);
- per program, after the build loop (`ModuleBuilder.validateIslandsRegisterFree`) — a `@pure` island
  containing a register anywhere beneath it;
- per argument (`ProgramContext`) — a protocol'd function passed as a function-typed argument.

`fork_eager(T, n)` and `fork_lazy(T, n)` exist as primitives so the implicit-fork check has its escape;
for now they lower to plain wiring (n copies), and the handshake that distinguishes them arrives in 2c.
Protocol'd functions otherwise compile exactly as before. One consequence of checking in the builder:
these diagnostics surface from `Analyzer.analyzeFull` (the compiler, tests) but not from the LSP's live
`analyze`, the same as every other builder diagnostic today.

**2b implemented (2026-10, branch `layer3`).** A `@valid` function gets a one-bit `valid` port per data
port (`i$$valid`, `o$$valid`; `HandshakePorts`), part of its signature, so every call to it carries them
too. Users only ever wire data: `NodeBuilder` splits a callee's handshake ports off, and once the body is
built `wireValidChannels` wires each **sink** (an output port, a `@valid` callee's input, an island's
input) from the `valid` of the one **channel** feeding it, found by tracing back through declared nodes.
Each island gets a `ValidDelayFunction(depth = 0)`, fed by a constant 1 if it has no inputs. Two findings
from building it:

- **Implicit joins through shared sinks** — a sink built from two channels by plain wiring (`x => o.a;
  y => o.b`) — were missed by 2a, which checked joins only at calls. The sink trace reports them
  (`ImplicitJoin`). Assembling a declared node from two channels is only a join once something consumes
  both parts; one island's several outputs share one `valid`, so recombining them is not a join.
- **Coercion C (a `@valid` callee inside `@ready_valid`) is reported as not yet supported** until 2c,
  rather than half-wired.

`HandshakeLowering` expands `ValidDelayFunction` (depth 0: a wire; depth *k*: *k* registers, ready for
2d) after the compiler's transformer pipeline and in `Engine.build`, so Verilog emission and
`simengine` never see one. `simgen` exposes `i$$valid` as `iValid`, and Verilator renders it
`i__024__024valid`. Tested by a `sim-test` and a `verilator-test` fixture, both `valid-channels`; every
pre-existing output is byte-identical.

**2c design (decided 2026-10, before implementation).**

- **The per-instance `enable` moves to 2d.** Nothing in 2c needs freezing: islands are register-free
  (2a), `@valid` callees only route channels and call islands so are combinational too, and the only
  state is the done bits, which the handshake drives rather than freezes. Freezing is first needed when
  retiming puts pipeline registers inside islands.
- **Handshake primitives declare their combinational paths.** The loop check (and, in 2d, retiming's
  graph converter) assumed every primitive connects all inputs to all outputs combinationally — true of
  every pure operator, false of handshake control, which carries `valid` forward and `ready` back
  through one node and holds state. Treated as all-to-all, two connected islands form a *false* loop
  (island 1 `valid` → island 2 `ready` → island 1 `valid`), since `valid` never depends on `ready` except
  through a done bit. So `PredefinedFunction` gains declared paths, defaulting to all-to-all. Rejected:
  splitting control into direction-pure nodes with done bits as ordinary `register`s — retiming would
  then move the done bits, which reset to 0, so moving one across logic changes behaviour; keeping them
  inside an opaque primitive is the pinning topic 6 chose this design for.
- **Two new primitives** (one-bit control only; data still flows through wiring and the callee):
  - `IslandControlFunction(n inputs, m outputs)` — a `@ready_valid` island's control, for coercion B
    (`@pure` callee), coercion C (`@valid` callee, whose own output `valid`s arrive as `produced`) and,
    as the identity island with one input, `fork_eager`. `all_valid = ∧ in_valid` (1 if none);
    `produced_o` = `all_valid` (B) or the callee's `valid` (C); `out_valid_o = produced_o && !done_o`;
    `taken_o = out_valid_o && out_ready_o`; `fire = all_valid && ∧_o(done_o || taken_o || !produced_o)`;
    every `in_ready_i = fire` (the join); `done_o ← fire ? 0 : done_o || taken_o`. Declared paths:
    `in_valid → out_valid`, `in_valid → in_ready`, `out_ready → in_ready`, `produced → out_valid`,
    `produced → in_ready` — **not** `out_ready → out_valid`, which only goes through `done`. With one
    output the done bit is never set and lowering drops it.
  - `LazyForkFunction(n)` — `out_valid_k = in_valid && ∧_{j≠k} out_ready_j`, `in_ready = ∧ out_ready`; no
    state. Its declared paths include `out_ready → out_valid`, which is what a lazy fork is — so one whose
    branches rejoin at a join is a genuine combinational `valid`/`ready` loop, and the existing loop check
    reports the deadlock hazard for free.
- **An unconsumed channel is an error in `@ready_valid`**, following the undriven-wire precedent: its
  `ready` would have nothing to drive it. In `@valid` there is no `ready`, so an unused result (one output
  of a two-output island, say) dangles nothing and stays legal. Considered and not taken: tying the
  `ready` to 1, consuming and dropping the item.

**2c implemented (2026-10, branch `layer3`).** A `@ready_valid` function's signature carries `i$$valid` in
and `i$$ready` out per input, `o$$valid` out and `o$$ready` in per output. 2b's `valid`-only bookkeeping in
`NodeBuilder` became one channel model in which each source and sink also carries an optional `ready`;
`wireChannels` inserts an `IslandControlFunction` per island (B, C and `fork_eager`) or a
`LazyForkFunction`, then wires each sink from its one source. Under `@ready_valid` it also checks each
channel reaches exactly one sink, which **replaces 2a's node-level implicit-fork check** — that one counted
consumer *nodes*, so `i, i => sum()@ready_valid` (one channel into two inputs of one island) slipped past,
and wiring its `ready` twice would have crashed. Coercion C is supported; `make_pair` is in the stdlib.
`CombinationalLoopDetector` honours `PredefinedFunction.combinationalPaths`, and `HandshakeLowering`
expands both new primitives into `and`/`or`/`not` gates plus done-bit registers.

Verified by analyzer tests (including: an eager fork that rejoins compiles with no false loop; a lazy fork
that rejoins is reported as a combinational loop) and by a `ready-valid-channels` scoreboard in both
`sim-test` and `verilator-test` — sources with random gaps that hold `valid` until accepted, sinks with
random `ready`, five seeds of 40 items, every output's sequence checked against a model. A mutant whose
done bits never set was caught (items delivered twice). Regression: byte-identical except
`aes/register-minimization`, the known retiming variation (same 488 registers).

**Reordered (2026-10): 2d and 2e wait until after layer 2 and some real applications.** Retiming is
designed to be invisible to source, so deferring it costs applications no rework, while building them
tests what matters most now — whether these constructs are pleasant and expressive — and tells 2d what it
actually needs (is pipelining each island independently enough?). Layers 1 and 3 alone only express
block-at-a-time kernels; every NetFPGA application in the roadmap processes packets, which are streams, so
"applications first" means **layer 2 (stage 3) next, then applications in simulation** (`sim-test`,
unretimed Verilator, `netfpga:sim-kernel-test`), **then 2d**, with real applications as its test cases and
layer 2's state already in view. The cost: nothing runs on hardware until 2d, since real kernels (MD5's 64
rounds are one combinational block) cannot meet the NetFPGA clock unretimed — and 2e's hardware half waits
with it.

Meanwhile **`--retime` is refused on any design using `@valid` or `@ready_valid`**
(`Compiler.compile`, `RetimeGuardTest`). Without the guard it silently miscompiled: `--flatten all`
inlined islands into the protocol'd root and the retimer then retimed handshake control along with
datapath, free to add latency at the boundary and so delay `i$$ready` relative to `i$$valid`.

**Layer 2 is staged too** (decided 2026-10), each sub-stage testable on its own:

| sub-stage | scope | tested by |
|---|---|---|
| **3a — describe & check** | all the settled grammar (`datatype` definitions, constructor keywords, the `iterate` rename, datatype expressions in ports / `declare` / generic arguments, the `datatype` parameter kind with `stage of`, generic function types, lambdas, static `if` on types); all the type checks (anchoring to the `of` base, nominal-name / structural-constructor compatibility, `@pure` ports all `single`, multi-beat ports need `@valid`/`@ready_valid`, multi-beat channels connect whole, no two bounded `stream` inputs). **No codegen**: multi-beat designs are checked, then refused | analyzer tests; byte-identical regression |
| **3b — streams end to end** | `last` as a transmitted handshake port (`i$$last`) wired beside `valid`/`ready`; `map`, the simplest combinator (per beat, stateless, `last` riding along); its rate-contract assertion | `sim-test` stream scoreboards (random lengths, gaps, backpressure, `last` on the right beat); Verilator |
| **3c — state** | the per-channel stage tracker and the accumulator as compiler-built components; `scan` (seed port, `last(T)` step), `fold`, `standing_scan`, `scan_with_tail`, `oneach`; rate assertions; **then `@pure` becomes combinational** — `register` leaves user code, and CMS, regex, `count-min`, `email-with-opt` are rewritten with `scan` | checksum, running sum, MD5-style padding, a standing counter; the four migrated applications must match their old behaviour |
| **3d — `seq` and stage-generic functions** | multi-stage tracking; `map_stages` / `scan_stages` instantiating once per stage, binding `I`/`O` pairwise; the coverage check from the `stage of` bound | the Ethernet + IPv4 header parser in simulation |
| **3e — output structure** | concatenation, splitting, probably `regroup` (MD5 over packets needs two 256-bit beats per 512-bit block); their call syntax is settled here | encapsulation, decapsulation, split → transform → recombine round-trips |

3a first for 2a's reason (no hardware, every type rule fixed before codegen depends on it); 3b before 3c
because `map` needs no position tracking, so `last` wiring is tested alone; 3c is the core, where stage 2's
lessons apply (first-class, never retimed, lowered late); 3d generalizes 3c's tracker to several stages;
3e is driven by the applications that need it. `register` retirement sits inside 3c, honouring "in the same
change as `scan`" (§6) — the alternative, a separate sub-stage after 3c, would leave a window with both.
After 3e: corpus applications in simulation, then 2d, then 2e on hardware.

**3a implemented (2026-10, branch `layer3`).** Grammar, AST and resolver cover the table's row except static
`if` on types (below). The builder resolves every datatype expression to a canonical `Datatype`
(`netlistir/builder/util/Datatype.kt`) whose equality *is* the compatibility rule: constructor applications
compare structurally, a declared `seq` by name and generic values, an alias is replaced by what it names,
and `single(D)` is `D`. A beat compares by interface structure, matching layer 1 as it stands (§10 item
18). A multi-beat channel is built as its base's wires alone — no `last`, no stage tracking — so the
checks run on an ordinary netlist; once a design passes them, `ModuleBuilder` reports
`MultiBeatNotYetCompiled` per function with a multi-beat port. `Analyzer.analyzeFull` now withholds its
modules whenever any error is reported — before, only resolver errors did, so `simgen`, the interpreter and
`netfpga:sim-kernel-test` (which check only for missing modules) would have simulated a design the builder
had rejected. Details settled along the way:

- *A bare interface passed to a `datatype` parameter is `single` of it.* The grammar cannot tell it from
  an interface argument, so the resolver consults the callee's declared parameter kinds.
- *Rejected:* a `null` port or channel (no beats to carry), `repeat` counts below 1, a datatype containing
  itself, and a stage or alias body whose beats are neither the `of` base nor a view of it.
- *"Bounded" in the two-inputs rule* means bounded and variable-length: a `stream`, a `seq` with such a
  stage, or a `repeat` of one. A fixed-size `seq` or `repeat` delimits nothing, so it does not count.
- *Datatypes are compared only where a multi-beat channel is involved.* Two single beats stay under
  layer 1's wire-count check. A group with no recorded datatype (a primitive's port, a lowered call, an
  interface-typed `declare`) counts as a single beat, so it cannot carry a multi-beat channel.
- *Non-generic datatype definitions are checked even if unused*; generic ones, like generic functions,
  only when instantiated.
- *`stage` is a keyword too* (for `stage of`), and it was in use: the `@valid` helper in the 2b/2c
  `valid-channels` / `ready-valid-channels` fixtures (sim-test and verilator-test copies), now `step`.

Deferred from 3a: **static `if` on types moves to 3d**, its only consumer, because its grammar (a type test
in a predicate) is easier to settle against real stage-generic code. Lambdas and generic function types
parse and resolve, but every lambda is rejected (`LambdaNotAccepted`) until `map_stages` exists, and a
generic function parameter is rejected anywhere but a built-in. **Not checked yet, because no rule exists:**
`infinite` nested inside a bounded constructor (`stream(infinite(T))`, or a `seq` stage after an infinite
one) is accepted although it can never end.

Verified by `DatatypeDiagnosticsTest` (22 cases: accepted designs, each rejection, nominal versus
structural compatibility, alias transparency; a refused design yields no modules). Regression against the
pre-3a commit (with the fixture rename applied to both): `gapl-example`, every `verilator-test` fixture and
all eight NetFPGA applications byte-identical, except `aes/register-minimization`, the known retiming
variation (same 488 registers).

**3b design (decided 2026-10, before implementation).**

- **`map` is an island that carries `last`.** A `@pure` call coerced into a protocol'd body already runs
  once per beat with its control carrying `valid` (and `ready`); `map` adds `last`, riding beside `valid`
  (a wire today; in 2d delayed by the island's latency like `valid`), and keeps the lifecycle type. It is
  built on the island machinery, so `op` gets the register-free check and 2d's island retiming for free.
  `map` takes its caller's protocol, so the call carries no coercion mark.
- **Call syntax `map(D, U, op)`**: `D` the input datatype, `U` the output beat interface; `op` must be
  `T => U` for `D`'s beat interface `T`, and the output datatype is `D` with `T` replaced by `U` — always
  nameable, since constructor applications compare structurally. Explicit like `vector_map(T, U, n, op)`
  because GAPL has no type inference yet, not as a position against it: inference is a long-term goal (low
  priority), and with it this shortens to `map(op)`. Rejected: `map(D, E, op)` with both datatypes, which
  repeats the lifecycle and admits a mismatch needing its own check. `D` may not be a `seq` in 3b —
  replacing beats inside a named `seq` yields a type with no name; that is `map_stages` (3d).
- **`last` is one `i$$last` port per channel whose datatype has a `stream` level**, wired along exactly the
  path `valid` takes. A datatype with more than one `stream` level (`stream(stream(T))`) stays refused until
  something needs it.
- **After 3b everything compiles except `seq` (3d) and `choice`**: `single`, `stream`, `infinite`, `repeat`,
  and nestings with at most one `stream` level. Forks take a datatype as well as an interface, so a stream
  can be forked explicitly under `@ready_valid`.
- **No rate assertion in 3b.** Nothing in 3b can violate a rate contract: `map` is combinational, so
  `|o| = |i|` holds by construction, and no two stream channels can meet (islands take single beats; `map`
  has one input). The first assertion arrives with the first contract that can fail — 3c's `scan`, whose
  seed is `single` per lifecycle.

**3b implemented (2026-10, branch `layer3`).** A port whose datatype has a `stream` level gets `i$$last`
beside its `valid` (signature order: data, valids, lasts, readys). `NodeBuilder`'s channel model carries an
optional `last` on every source and sink, so `last` follows exactly the trace `valid` does — through
declared nodes, into and out of calls, through `@valid` implicit forks. An island that carries `last` (`map`,
or an explicit fork of a stream) routes it through a one-bit pass-through relay, a plain wire until 2d
delays it alongside `valid`; a `@valid` stream function coerced into `@ready_valid` (coercion C) takes and
gives its own `last`. No new primitive, so `HandshakeLowering`, `simengine` and Verilog emission are
unchanged. Details settled along the way:

- *`map` is lowered in `NodeBuilder`* to an island over `op`'s ordinary call node. `op` must have one input
  and one output matching the beats on each side; `map` is rejected in a `@pure` function and with a
  coercion mark. A bare interface as `D` is accepted — an island by another name.
- *Forks take `fork(D, n)`* as well as `fork(T, n)`; the datatype rides after the count in the invocation,
  so the existing lowering is unchanged.
- *The refusal narrowed* to `DatatypeNotYetCompiled`, per function, for a port whose datatype contains a
  `seq` or has more than one `stream` level.

Verified by `StreamDiagnosticsTest` (15 cases: ports, where each `last` comes from, every rejection) and a
`streams` scoreboard in `sim-test` and `verilator-test` — a `@ready_valid` top that maps, eager-forks,
calls a `@ready_valid` stream function, calls a `@valid` one as an island, and lazy-forks; packets of 1–8
beats with random gaps, random `ready` per output, five seeds of 20 packets, every output's (value, `last`)
sequence checked against a model. A mutant wiring every `last` from `valid` was caught. Regression:
`gapl-example`, every existing `verilator-test` fixture and all eight NetFPGA applications byte-identical.

**3c's validation, revised (decided 2026-10).** "The four migrated applications must match their old
behaviour" is replaced. Read with their wrapper, all four are per-packet — the mutex resets the kernel after
each packet's output (§8, "The wrapper is a list of missing features") — so they are `oneach` over packets
with a `scan` (CMS) or `fold` (regex, `count-min`, `email-with-opt`) inside; no beat-granular standing scan
or standing fold is needed (§10 item 17 stays deferred). `netfpga:sim-kernel-test` already builds a fresh
engine per packet, so the existing `test.properties` vectors are a per-packet oracle. **3c's exit test is its
own fixtures plus CMS and regex rewritten in simulation against those vectors** — CMS exercises `scan`, regex
`fold` with a constant seed. That needs `sim-kernel-test` to drive `i$$valid` / `i$$last` instead of record
fields; the hardware wrapper stays until 2d/2e. `count-min` and `email-with-opt` follow regex's pattern and
can come later, and **`register` retirement waits until all four are rewritten** — a window with both
`register` and `scan`, recorded as pending rather than avoided, since the rewrites are lower priority.
`scan_with_tail` waits for MD5.

**3c design (decided 2026-10, before implementation).**

- **Signatures.** The type arguments name the beat interfaces and the state; the lifecycle is fixed by the
  combinator, so — unlike `map`, which works over any lifecycle — there is no datatype argument. The initial
  state is a constant, `init: null => S` (see "Seeds" below):

  | combinator | call | ports | step |
  |---|---|---|---|
  | `scan` | `scan(T, S, U, step, init)` | `i: stream(T) => o: stream(U)` | `last(T), S => U, S` |
  | `fold` | `fold(T, A, step, init)` | `i: stream(T) => o: single(A)` | `T, A => A` |
  | `standing_scan` | `standing_scan(T, S, U, step, init)` | `i: infinite(T) => o: infinite(U)` | `T, S => U, S` |

  `repeat(T, n)` as a scan's input would need a derived counter and waits for a use. *Since 2026-11-25 `init`
  may be a channel (see "Seeds are channels again" below) and `scan` also emits `final: single(S)`, dropped
  with `discard(S)` when unwanted (§1, "3d design").*
- **The step holds no state between executions — permanently.** All of a combinator's state is `S`, held
  in its accumulator, which is what makes the scope right (reload on a lifecycle's first beat, advance only
  on beats that transfer). A register inside the step would get neither. Costs no expressiveness: whatever
  the step must remember goes in `S`.
- **The step is combinational — a v1 restriction, to lift.** A scan's state is a feedback loop, so a step
  of latency L makes the next beat wait L cycles: possible under `@ready_valid` (drop `ready`), not under
  `@valid`. The planned lift: a `@ready_valid` scan or fold may take a protocol'd step, fed one beat at a
  time; with it, a time-multiplexed `iterate` (a `loop(S, n, round)` combinator owning a round counter) so
  that MD5's 64 rounds can run one per cycle. That is MD5's route to timing other than C-slow; it is not
  scheduled — the stage order stands, and MD5 comes after 3e with a combinational step, as today's
  `md5-stream` has. `map`'s `op` has the same restrictions, but its combinational one lifts with 2d for
  free: no feedback loop, so a slow `op` is simply pipelined, like any island.
- **Per-lifecycle lifting takes the outer lifecycle explicitly, mirroring `map`.** `map(D, U, op)` replaces
  each beat of `D`; the lifting combinator `(D, F)` replaces each inner lifecycle of `D` with `F`'s output —
  `stream(stream(byte))` through `parse(): stream(byte) => stream(field)` gives `stream(stream(field))`. `F`'s
  other ports (a seed) take the same outer lifecycle: one per inner lifecycle. It builds no hardware of its
  own. **It is to become an overload of `map`**, resolving by whether the function works on beats or on
  lifecycles; §6's objection — a reader cannot tell whether a `map` builds a datapath or nothing — stands
  against that and is to be answered when the overload lands. The name `oneach` is dropped: in Kotlin
  `onEach` runs a side effect and returns the container unchanged, the opposite of this. **Until the overload,
  it is `map_lifecycles(D, F)`** — visibly in the `map` family (so the merge is a rename) and parallel to 3d's
  `map_stages`.
- **Nested streams are in 3c** — a channel may carry more than one `last` — so the lifting combinator works
  over a bounded outer `stream` from the start, not only over `infinite`.
- **One `last` flag per `stream` depth, numbered from the top.** A flag's index is its depth counted from the
  outermost bounded level, counting only `stream` constructors (`infinite`, `single`, `repeat` and `seq` add
  none): `i$$last` is depth 0, then `i$$last1`, `i$$last2` inward — so `stream(stream(T))` has `i$$last` for
  the outer level and `i$$last1` for the inner, and single-level designs keep 3b's `i$$last`. Numbering from
  the inside was the first proposal and is ill-defined once a `seq`'s stages sit at different depths; the
  datatype has one root, so depth from the top always exists. Depth 0 is also the level AXI's one `tlast`
  carries — the packet — matching §4's boundary rule. **Lifecycles at the same depth share a wire** (two
  `stream` stages of a `seq`, two branches of a `choice`): only one is live at a time, and the position —
  derived for a `seq`, the transmitted tag for a `choice` — says which. That is §4's "tagged union over a
  shared wire budget" applied to delimiters; a channel needs as many flags as its deepest point, and 3d's
  stage tracker interprets them.
- **Every flag rides `valid`'s path**, as 3b's single `last` does. Beat-level `map` and forks pass all of
  them through. **`map_lifecycles(D, F)` strips one level**: `F` receives depths 1 and deeper renumbered from
  0, so a `scan` inside always sees its own `last` as `last`; depth 0 is routed around `F` and attached to the
  output beat that ends `F`'s corresponding lifecycle. In 3c that is a wire — nothing in a protocol'd body
  has latency before 2d, and `scan` and `fold` emit in the cycle they consume an inner lifecycle's last
  beat. `scan_with_tail` (its extra beat follows the input's end) and 2d break that alignment; both will
  need the outer flags held from `F`'s input end to its output end, in a small queue.
- **Combinators stay at one level**: `scan`, `fold` and `standing_scan` take exactly their one-level types,
  and nested use always goes through `map_lifecycles` — no implicit lifting.
- **Seeds are constants: no seed port** (decided 2026-11, reversing §10 item 16's 2026-09 resolution). A
  survey of every application on the roadmap, plus real MD5 / SHA / AES modes, found three kinds of initial
  state and none that needs a seed arriving on its own channel:

  | kind | examples | what it needs |
  |---|---|---|
  | **constant** | CRC32 / FCS (`0xFFFFFFFF`), IPv4 / TCP checksums (0), MD5 / SHA-1 / SHA-256 (the standard IV — block chaining and the length count are the fold's own state), CMS, regex, `count-min`, `email-with-opt`, HyperLogLog, token bucket | a compile-time value: `init: null => S` |
  | **configuration** | keys (AES, HMAC's key-derived state), the L4 load balancer's backend table, a token bucket's rate, a fixed needle | a standing value set by a control plane before traffic — often an *operand* on every beat, not a seed at all. A separate, later feature: configuration inputs, §4's sticky latch, first used by the load balancer |
  | **data from earlier in the same packet** | AES-CTR / CBC / GCM's IV in the header; the load balancer's header hash used to rewrite a later field | no seed: one scan over the whole packet, starting from a constant, whose header stage writes the value into the state — 3d's `scan_stages`. Same channel, earlier beats, so causality holds by construction. *(2026-11-25: `scan_stages` binds whole stages, so the handoff is a seed after all — inside the combinator; see "3d design".)* |

  Item 16's three motivating cases dissolve accordingly: AES-CTR's nonce and "a scan seeded from a parsed
  header field" are header-stage state (3d), and the round-level fold of a time-multiplexed core takes the
  block as its *input* (`loop(S, n, round)`'s one input), not as a seed. A real per-lifecycle value on an
  **independent** channel — a needle per haystack on a separate input, sideband metadata from another
  pipeline stage, and above all **the result of a memory lookup keyed by the header**, which returns with
  latency — is the case that needs a join; it arrives with the memory primitive (`applications.md` tier 3).
  So every 3c combinator has exactly one input channel, and joins, seed timing and the seed's rate
  assertion all leave 3c. **The join design worked out first is kept for that return** — §10 item 25.
- **Seeds are channels again — reopened (2026-11-25), narrowly.** The survey above holds only if no frame is
  ever split and every configuration value is compile-time. Aspirational ISSUE 25 broke the first: realigning
  a payload is a fork, so any split → transform → concat design (AES-CTR's IV, GCM's J0, the load balancer's
  rewrite) needs a header-derived seed on another channel. And the decision was really buying deadlock freedom,
  which GAPL does not otherwise promise under `@ready_valid` (lazy-fork diamonds, ISSUE 26's unbuffered
  split → join, two `infinite` ports at an island). So:
  - **`init` is a channel, `seed: single(S)`, consumed once per lifecycle**: the scan waits for it at a
    lifecycle's first beat and holds it to the end — §4's sticky latch, per lifecycle. A constant is the
    special case (a zero-input callee is always valid), so existing code is unchanged.
  - **A data seed needs `@ready_valid`**, or an island when called from `@valid` code — the existing join rule.
    `@valid`'s no-join rule stays: it is about silent data loss, not deadlock.
  - **No deadlock or rate guarantee.** One seed per lifecycle is the user's contract; the cheap help is a
    simulation-time assertion (a seed with no lifecycle to start, a lifecycle stuck waiting). Item 25's clock
    analysis stays future work, as a checker rather than a prerequisite.
  - **Standing configuration values** (aspirational ISSUES 18/21/22: HMAC's and AES's keys) stay a separate,
    later feature on an `always` clock; a per-lifecycle seed covers them only crudely.
  - *Cost:* small. The accumulator already takes `init` as a port; `fire` gains the seed's `valid` on a
    lifecycle's first beat, the seed's `ready` is `fire && !in_lifecycle`, and the one-input-channel check
    exempts the seed. Not yet scheduled.
- **Flag well-formedness is checked in 3d, not 3c.** "An outer flag implies the inner ones" holds only for
  chains of streams: in `stream(seq { a: stream(X); b: single(Y) })` the outer flag lands on `b`'s beat,
  with `a`'s long clear. The real rule — a flag is set only where the datatype lets a lifecycle at that
  depth end — needs the position, i.e. 3d's stage tracker, which is also where §4's early `last` (a
  truncated lifecycle) is handled.
- **What the compiler builds: one new primitive, the accumulator.** `AccumulatorFunction(S)` holds the state
  register and a one-bit `in_lifecycle` flag; inputs `init`, `next`, `fire`, `last`, output `current =
  in_lifecycle ? state : init`; on `fire` it stores `next` and sets `in_lifecycle` to `!last`. First-class
  like 2c's handshake primitives — never retimed, expanded by `HandshakeLowering` into a register, a mux and
  the flag, so `simengine` and Verilog emission see only gates. The reset is **on the read side** (select
  `init` at the mux) rather than writing `init` back at a lifecycle's end, so every register resets to zero:
  writing it back would need a register whose reset value is the `init` function, evaluated at compile time.
  Its only combinational path is `init → current`, declared through `PredefinedFunction.combinationalPaths`;
  all-to-all would invent the loop current → step → next → accumulator → current.
- **The combinators are islands with an accumulator attached.** `scan` is an island over the step, as 3b's
  `map` is; `fire` is the island's (`valid` under `@valid`, `valid && ready` under `@ready_valid`), and the
  step receives `last(T)` built from the data and the channel's own `last`. `fold` is the same with output
  only on the last beat: `valid_out = fire && last` under `@valid`; under `@ready_valid` it reuses coercion C's
  "did the callee produce an output" input of `IslandControlFunction`, wired to `last`, so a non-last beat is
  consumed with no output and the last waits for the output's `ready` — no new control primitive.
  `standing_scan` is `scan` with `last` tied low: `init` is used once, on the first beat after reset.
- **No per-channel "first beat" tracker in 3c.** Each accumulator's `in_lifecycle` is its own; a shared
  per-channel tracker starts paying for itself with 3d's `seq` stages.
- **`map_lifecycles(D, F)` rules.**
  - *A coercion is marked on the argument* when `F`'s protocol is below the caller's —
    `map_lifecycles(frames, cms_frame()@ready_valid)` — exactly as at any call site (aspirational ISSUE 29).
    Implicit was the alternative, on `map`'s precedent; rejected because `map`'s `op` is always `@pure`, so
    `map` is always an island and the name says so, whereas whether lifting forms an island depends on `F`'s
    declared protocol, invisible at the call. Marking also shows where a callee gets frozen, which matters for
    callees with time-based state (aspirational ISSUE 49). Needs a small grammar extension: a coercion mark on
    a function instantiation in generic-argument position. Under the eventual `map` overload this stays
    coherent: `map(op)` never takes a mark, `map(f()@ready_valid)` shows the freeze exactly when there is one.
  - *`F` takes exactly one input channel* in 3c; several would be per-lifecycle channels joining inside `F`,
    which waits for §10 item 25. Any number of outputs, each given the outer flags.
  - *The outer flags are a wire because nothing in a protocol'd body has latency in 3c* — a direct
    `register` there is a `@pure` call, hence an island, which 2b's check requires to be register-free, and
    every 3c combinator emits in the cycle it consumes. So the output beat ending `F`'s lifecycle appears
    while the input beat ending it is still presented. 2d and `scan_with_tail` break the invariant; each then
    needs the small queue recorded above.
  - *`D` is `stream(X)` or `infinite(X)`* with `X` exactly `F`'s input datatype; the output wraps `F`'s output
    datatype in the same constructor.
- **3c adds no new `register` enforcement.** Protocol'd code is already register-free: a `register` written in a
  `@valid` / `@ready_valid` body is a `@pure` call, hence an island, which 2b requires to be register-free. So
  registers survive only in all-`@pure` designs — the legacy corpus — and "`@pure` is combinational" (§6) is
  already true wherever new code lives. **Retirement follows a corpus migration, not 3c**, and "the four" was an
  undercount. The full list of `register` users (2026-11): `netfpga/src/{cms, regex, md5-stream,
  md5-stream-simple, bloom-filter}`, `gapl-example/src/{count-min, email-regex, example}`, `email-with-opt`
  (sim-test and verilator-test), and the **retiming fixtures** `simple-register`, `dag-retiming`,
  `cyclic-retiming`, `cyclic-with-tail-retiming` (both test trees where present); `brainstorming/claude/
  fsm-sugar-examples/` stays as historical evidence. **Open for retirement time:** the retiming fixtures need
  user-placed registers by design — `cyclic-retiming` deliberately puts one inside a combinational loop, which
  "`@pure` is combinational" makes illegal. Either `register` survives behind the explicitly marked escape hatch
  §6 already requires for stdlib primitives and foreign IP (the lean), or those tests take their registers from
  accumulators, which loses their point, since accumulators are never retimed.

**3c implementation sub-steps** (decided 2026-11), each committed and tested on its own:

| step | scope | tested by |
|---|---|---|
| **3c.1 — nested `last` flags** | `HandshakePorts` names `i$$last`, `i$$last1`, … by depth from the top; channel sources and sinks carry one flag per depth; `map`, forks and islands relay all of them; the refusal narrows to datatypes containing a `seq` | analyzer tests on `stream(stream(T))` ports and flag drivers; 3b's `streams` fixtures unchanged |
| **3c.2 — the accumulator, `scan`, `fold`, `standing_scan`** | `AccumulatorFunction` with declared combinational paths and its `HandshakeLowering` expansion; the three combinators as islands with an accumulator (explicit signatures, no inference); checks on input datatypes, step and `init` signatures; `init` a zero-input `@pure` function; the step register-free via the island rule | analyzer tests; a `sim-test` + `verilator-test` scoreboard — per-packet running sum (`scan`), checksum (`fold`), standing counter (`standing_scan`) — under `@valid` and `@ready_valid` with random gaps and backpressure; a mutant that never clears `in_lifecycle` |
| **3c.3 — `map_lifecycles`** | the grammar for a coercion mark on a function in generic-argument position; lifting `F`'s port datatypes; the marked-coercion rules (mark exactly where protocols differ); one input channel; outer flags relayed to every output | analyzer tests; a nested-stream fixture — `stream(stream(byte))` with a `scan` per inner group, outer flags checked on every beat |
| **3c.4 — validation** | `netfpga:sim-kernel-test` drives protocol'd tops (`i$$valid` / `i$$last` in, `o$$valid` / `o$$last` out), plus a mode that runs all of a test's packets back to back through **one** engine; CMS and regex rewritten as new sibling applications (kept out of hardware builds until 2e) | the existing `test.properties` vectors, in both modes — the second is what proves the per-lifecycle reset replaces the wrapper's |
| **3c.5 — wrap-up** | byte-identical regression of every existing output; "3c implemented" here | — |

3c.1 first because it is 3b's plumbing generalized and `map_lifecycles` depends on it; 3c.2 is the core; 3c.3
needs both; 3c.4 is the exit test. The validation apps keep today's kernel byte order (the harness supplies
data as now), so aspirational ISSUE 32's byte-position remapping does not arise until the wrapper itself goes.

**3c.1 implemented (2026-11, branch `layer3`).** `Datatype.lastCount` (one per `stream` level) replaces 3b's
`hasLast`; `HandshakePorts.last(port, depth)` names them, depth 0 keeping 3b's `i$$last`. In `NodeBuilder` a
channel source carries its flags as a list by depth and a sink a list of wires per depth; islands and both
forks relay every depth through one-bit pass-throughs, calls and coercion-C islands take their callee's flags
by depth, and the refusal now covers only datatypes containing a `seq`. Tests: `StreamDiagnosticsTest` (nested
ports, per-depth drivers through `map`, calls, both forks and coercion C; a level mismatch rejected).
Regression: byte-identical except `aes/register-minimization`, the known retiming variation (488 registers).

**3c.2 implemented (2026-11, branch `layer3`).** `AccumulatorFunction(width)` works on the state's flat bits
(the state's record structure is just a wire order, the same on both sides of the register), and
`HandshakeLowering` expands it into a one-bit `in_lifecycle` register, a `width`-bit state register and per-bit
`MuxFunction`s. `ProgramContext` normalizes the three calls to `(input datatype, output datatype, step, init)`
with the state as the invocation's interface. `NodeBuilder.lowerAccumulating` builds the island: a pass-through
of the beat type is its input (a scan's step sees `last(T)`, which no channel carries as data, so its `value`
and `last` are wired separately), the step and `init` are ordinary calls (both register-free via the island
check), and `AccumulatorHooks` tell the island wiring where `fire`, `last` and — for `fold` — the input `valid`
go. Under `@ready_valid` `fire` is the control's `in_ready`, which already includes `valid`; fold's "produced"
is `valid && last`. `InvalidMapCall` became `InvalidCombinatorCall`. Tests: `CombinatorDiagnosticsTest` (8);
`accumulators` (`@ready_valid`: scan, fold and standing_scan on two independent inputs, three back-pressured
outputs) and `accumulators-valid` (`@valid`, with junk on idle cycles) in `sim-test` and `verilator-test`, plus
`standing-valid` in `sim-test`; five seeds each. A mutant whose `in_lifecycle` never clears was caught by both
packet fixtures. Regression: byte-identical.

**3c.3 implemented (2026-11, branch `layer3`).** The grammar accepts a coercion mark on a generic argument; the
resolver attaches it to a function instantiation (anything else is `ProtocolAnnotationOnNonCall`), and
`ProgramContext` rejects it on any argument but `map_lifecycles`' (`MisplacedCoercion`) and exempts that argument
from the `@pure`-argument rule. `NodeBuilder.lowerMapLifecycles` invokes `F` exactly as any call — a user function,
a combinator, an island — then records a *lift*, applied in `wireChannels` once islands exist, that prepends the
outer `last` flags to `F`'s input sink and output sources through one-bit relays.

**Coercion C now freezes for real (decided 2026-11, implemented in 3c.3).** 3c gave `@valid` callees state, which
exposed that 2c never built C's freeze: it hadn't needed to, since `@valid` callees were stateless, so
re-evaluating one on a beat its island refused was harmless. With an accumulator inside, a refused beat was
folded in again. Options weighed: (A) build the freeze now as an explicit port, (B) forbid stateful C callees until
2d's per-instance enable, (C) buffer instead of freezing; **A chosen.**
- A `@valid` function that holds state — a `scan`/`fold`/`standing_scan` in its body (`map_lifecycles` arguments
  included) or a call to a `@valid` function that does, decided from the AST (`ProgramContext.needsEnable`) so a
  callee's port list is known before its body is built — gets one extra input, `island$$enable`
  (`HandshakePorts.ENABLE`; not `$$enable`, since a Verilog identifier cannot start with `$`). Its accumulators
  fire on `valid && enable`; a `@valid` caller passes its own enable down; a C island drives it with its `fire`
  (the control's `in_ready`). The callee still evaluates every cycle — only its state is frozen — which is §5's
  meaning of "freeze". The analysis is exact because function-typed parameters are `@pure`, hence stateless.
  Stateless `@valid` functions get no port, so every existing design is unchanged. A top-level stateful `@valid`
  function exposes the port, and its environment ties it high.
- **`simengine` had to learn about cycles that aren't real.** A C island's control and its callee depend on each
  other at node granularity (fire feeds the callee's enable; the callee's output valid feeds fire), though at the
  bit level the enable reaches only registers — the combinational-loop check, which works per port, accepts it,
  and Verilog is fine. `PlanBuilder` evaluated a child instance as one node, so it saw a cycle. Now a module whose
  node graph is not a DAG gets its strongly connected groups, each iterated to a fixpoint by `ModuleInstance.settle`
  (at least two passes, so every member — child instances included — is finally evaluated with settled inputs;
  failing loudly if it does not converge). Only groups containing a child instance are accepted; a cycle among
  gates is still a real loop and still throws. Acyclic modules keep the single pass.

Tests: `MapLifecyclesDiagnosticsTest` (10: flags at every depth, nested lifts, all four coercion-mark rules, the
freeze input's presence and drivers, shapes); `nested-streams` (`@valid`: lifted `scan` and `fold` over packets of
groups, both flags checked) and `lifted-rv` (`@ready_valid`: a `@valid` per-packet fold lifted under backpressure)
in `sim-test` and `verilator-test`. A mutant whose callee ignores its enable reproduces the original bug and is
caught. Regression: byte-identical except `aes/register-minimization` (488 registers).

**3c.4 implemented (2026-11, branch `layer3`) — layer 2's exit test passes.** `netfpga:sim-kernel-test` now
drives protocol'd kernels as well as today's record-port ones: `i` carries data/keep, `valid`/`last` go on
`i$$valid`/`i$$last`, `island$$enable` and `o$$ready` are tied high where present, an input beat is taken only
on `i$$ready` where present, and an output with no `o$$last` is a one-beat packet per lifecycle. A new
`--one-engine` mode (`-PsimKernelOneEngine=true` on `:netfpga:runSimKernelTest`) runs every packet back to back
through one Engine instead of a fresh Engine per packet — the untimed stand-in for the wrapper's reset — so only
a kernel that resets its own per-packet state can pass it. The rewrites are new sibling applications,
`netfpga/src/cms-scan` (a `map_lifecycles` of a `scan` whose step is the original's update, verbatim) and
`netfpga/src/regex-fold` (a `map_lifecycles` of a `fold` over the original NFA, then a `map` to the original's
result beat), each with its original's `test.properties` unchanged; they are simulation-only until 2e, since the
hardware wrapper drives a `@pure` kernel's record ports. **Both reproduce every vector in both modes; the
originals pass per packet and fail back to back** (CMS's sketch carries into packets 1 and 2; regex's result bit,
never cleared, marks packet 3 as an email) — the control that shows the mode can tell. `ValidationTest` runs all
of it under `./gradlew test`. Found along the way: `zeros(S)` is lowered to wiring rather than being a node, so
`scan`/`fold` now accept it as an `init` specially. Regression: byte-identical except `aes/register-minimization`
(488 registers); the two new applications also compile to Verilog.

**3c complete (2026-11).** Every sub-step ran the full suite, every Verilator simulation and the byte-identical
regression, so 3c.5 is this note. What 3c deliberately left for later, each recorded where it was decided:
`scan_with_tail` (with MD5, and with it aspirational ISSUE 10's rule that rate-increasing combinators need
`@ready_valid`); `repeat(T, n)` as a scan input; multi-cycle steps and `loop` (the planned lift, after 2d or when
MD5 needs it); data seeds and joins (§10 item 25); and `register` retirement, which waits on migrating the full
corpus listed above (CMS and regex now have scan/fold versions beside their originals). Next on the plan: 3d,
`seq` and stage-generic functions — with aspirational ISSUES 4 (`scan_stages`' binding) and 44 (are `seq` stages
headers, or is a parser a chain of realignments?) to settle first.

**3d design (2026-11).**

- **`scan_stages` binds whole stages, like `map_stages` (aspirational ISSUE 4, decided 2026-11-25).** One
  binding rule for both: `I` is the stage's whole datatype, so a `stream` stage's instantiation receives the
  whole sub-stream and may run its own combinators. `scan_stages` is `map_stages` plus a state channel threaded
  between consecutive instantiations, each of the shape

  ```text
  @ready_valid function f(I: stage of D, O: stage of E) i: I, s: single(S) => o: O, s_end: single(S)
  ```

  The combinator wires its seed to stage 0's `s` and stage k's `s_end` to stage k+1's `s`. *Corrected
  (2026-11-25, before 3d.5):* the original said "it holds no state of its own", but a direct handoff deadlocks
  — stage k's last beat fires an island producing `o` and `s_end` together, which consumes the beat only once
  both are taken; `s_end` is taken only when stage k+1 starts; stage k+1 cannot start until that beat is consumed.
  So each handoff between stages goes through a one-entry buffer (a register slice with its own valid / ready,
  `ChannelBufferFunction`) — the handoff copy already counted under the costs below. The seed into stage 0 and
  `final` out of the last stage stay direct. A stream stage seeds an inner `scan` from `s` and takes `s_end` from that scan's `final`; a
  `single` stage fires `i`, `s`, `o` and `s_end` together, so it behaves per beat. The handoff is causal
  (stage k emits `s_end` at its last beat; stage k+1 waits on it) but, like every data seed, unchecked: one
  `s_end` per stage is the user's contract (§1, "Seeds are channels again").
  - *Why not per-beat binding* (every instantiation a step `last(beat), S => U, S`, one accumulator for the
    packet), which was the recommendation: it would have kept `scan_stages` usable from `@valid` and used one
    state bank, but it gives "stage-generic instantiation" two meanings and denies a stream stage its own
    combinators. Chosen against it deliberately.
  - *Costs accepted.* **`scan_stages` is `@ready_valid` only** — a stream stage's instantiation joins its
    sub-stream with its seed, and `@valid` cannot join or host a higher protocol, so `@valid` code cannot call
    it at all. **State is held more than once**: an accumulator per stream stage plus the handoff channels'
    copies, about one `S`-wide bank each; fusing them is a possible later optimisation.
- **`scan` and `scan_stages` emit their final state.** `scan(T, S, U, step, init)` gains a second output,
  `final: single(S)`: the accumulator's `next` on the lifecycle's last beat, emitted in the same fire as `o`'s
  last beat, so no new hardware. `scan_stages(D, E, S, f, init)` likewise ends `o: E, final: single(S)`, the
  last stage's `s_end`. `fold` already emits only its final state, and `standing_scan` never ends; both are
  unchanged. Under `@ready_valid`, taking both outputs makes them an eager fork, as for any multi-output
  island. (Aspirational ISSUE 28's "state at the end of stage X" is not this, and stays open.)
- **Unwanted outputs go to `discard(T)`, not to a new omission rule.** `discard` is `i: T => null`: it
  accepts everything (no wire under `@valid`, `ready` tied to 1 under `@ready_valid`), takes any datatype —
  `discard(stream(eth_header))` drains whole lifecycles, which is aspirational ISSUE 27's decapsulation sink —
  and is a built-in that takes on its caller's protocol, so it needs no coercion mark. Every output stays
  connected and every channel consumed, under the existing rules: `i => scan(…) => o, discard(S);`. Every
  existing `scan` call gains `, discard(S)` (and `map_lifecycles(D, scan(…))`, which lifts both outputs,
  `discard(infinite(S))`); with type inference it becomes `discard()`. *(2026-12-17: `map_lifecycles` is to lift one
  output only, so a lifted `scan` is wrapped with `final` discarded inside.)*
- **Frames that end early or run long are contract violations in 3d, not handled cases (2026-11-25).** The
  target applications guarantee at least three beats per packet, so `ipv4_frame`'s `body` always arrives.
  The stage tracker advances when the current stage ends (its own depth's flag, or its one beat for a
  `single`) and returns to the first stage when the `seq`'s lifecycle ends: normally, when the final stage
  ends; early, when a flag arrives at a depth the current stage cannot end at — a flag on a `single` stage's
  beat, or one at an enclosing lifecycle's depth (§4's resync rule, made precise: not "any `last`"). Where
  stages share their depth with the enclosing lifecycle (`seq { a: stream(X); b: stream(Y) }` at depth 0), an
  early end is indistinguishable from a stage end and cannot be detected or resynchronised from the flags
  alone. Beyond that, a detectable early end — or a lifecycle running past a `seq` whose stages are all
  `single` — trips a simulation-time assertion, and the
  hardware does whatever falls out: for `scan_stages`, a stranded seed, so later packets see stale state
  until reset. The fixes, for when an application needs runts, are recorded with §10 item 19.

**3d implementation sub-steps (agreed 2026-11-25).** The grammar and resolution of `I: stage of D` and of
`{ I, O -> … }` lambdas went in with 3a. Two checkpoints with the author: before 3d.3 (how the tracker drives
a `@valid` channel versus a `@ready_valid` one) and before 3d.4 (what "the stages correspond" means for
`map_stages` — the same count and kinds, or may a `stream` stage map to a `single`).

| step | what | done when |
|---|---|---|
| **3d.1** | seeds as channels (the accumulator's `fire` waits on the seed's `valid` at a lifecycle's first beat); `scan`'s `final` output; `discard(T)`; migrate existing `scan` calls | a seeded-scan fixture under `@ready_valid` in sim-test and Verilator; `cms-scan` passes in both modes; regression byte-identical apart from migrated files |
| **3d.2** | static `if` on types: `if (I == eth_beat)` compares canonical `Datatype`s at elaboration | analyzer tests; untaken branches are never elaborated |
| **3d.3** | the stage tracker: position in a `seq` channel, the reset rule above, per-stage flag decoding, flag well-formedness, the runt/over-long assertion in simengine | tracker tests; a fixture reading per-stage views |
| **3d.4** | `map_stages` and the coverage check: one instantiation per stage, `I`/`O` bound pairwise, stage correspondence checked, the tracker routing beats and merging outputs | diagnostics tests; a header-rewrite fixture |
| **3d.5** | `scan_stages`: state channels between instantiations, `final`, `@ready_valid` only | a fixture whose stream stage runs an inner `scan` seeded from the header stage |
| **3d.6** | exit test: the fixed Ethernet + IPv4 parser in simulation, emitting a key per frame | sim-test and Verilator vectors; full regression |

**Stage trackers are per combinator, not per channel (decided 2026-11-25, the 3d.3 checkpoint).** A channel-wide
tracker is wrong after `fork_eager`, whose branches advance independently, so each `map_stages` / `scan_stages`
holds its own, as each accumulating combinator holds its accumulator — a handshake primitive attached to its
island. It holds two: an **input-side** tracker routing each beat to the active stage's instantiation, and an
**output-side** tracker merging the instantiations' outputs in stage order — separate because a stage may change
rate (a `stream` stage mapped to a `single`), so input and output stage boundaries need not coincide. Under
`@valid` the input side advances on the input's `valid && island$$enable` (frozen under coercion C, like the
accumulator) and the output side on each output beat's `valid`; under `@ready_valid` each advances on its own
handshake (`valid && ready`). *Constraint for 2d:* under `@valid` the merge assumes at most one instantiation emits
per cycle, which holds while everything is combinational (all of 3d); instantiations of unequal latency would
collide, so 2d must equalise them. *(Done 2026-12-17: "Logic that needed latency, tested".)*

**The seed is an input port (decided 2026-11-25, before 3d.1).** `init` is gone from the parameters: the seed is
the combinators' second input, `i, md5_iv() => scan(T, S, U, step()) => o, discard(S);` for a constant and
`i, iv => scan(…)` for data, and `fold` and `standing_scan` take theirs the same way. One spelling for both; a
constant is a zero-input island (always valid), so it stays legal under `@valid`. The alternative — keep `init`
for constants and add a four-argument form taking a port — was two spellings of one concept.

**3d.1 implemented (2026-11-25).**

- *Surface.* `scan(T, S, U, step)`, `fold(T, A, step)`, `standing_scan(T, S, U, step)`, each with inputs
  `i, seed`; `scan`'s outputs are `o, final`. A constant seed is written like any constant in a protocol'd body,
  with its coercion mark: `i, zero()@valid => …`, `i, zeros(S)@ready_valid => …`. `discard(D)` (or `discard(T)`
  for a single beat) is a built-in sink in the caller's protocol; marking it is an error.
- *The seed's handshake.* `AccumulatorFunction` gained a second output, `in_lifecycle` (a register, so no new
  combinational path). Under `@ready_valid` the seed is the island control's second input: its valid counts as
  `seed_valid || in_lifecycle`, and its `ready` is `fire && !in_lifecycle`, so it is taken exactly once per
  lifecycle, by the fire that starts one; each output's `produced` is qualified by the beat's valid and that
  seed term (and by `last` for `final` and `fold`'s result). Under `@valid` the seed must come from a constant
  island — anything else is reported as `JoinInValidFunction` — so there is nothing to wait for.
- *`map_lifecycles` and seeds.* A seeded combinator has two input channels, and `map_lifecycles`' F still takes
  exactly one, so lifting one means wrapping it in a function (`per_packet()` around `i, zeros(S)@valid =>
  scan(…)`); CMS, regex, the `nested-streams` fixtures and the tests now do. Lifting an F whose extra inputs are
  per-lifecycle seeds is not built: it needs the extra inputs' datatypes lifted (`infinite(S)`) and decided
  against the outer flags, and it is aspirational ISSUE 21's question (which ports a lift leaves alone) in another
  form.
- *A hazard found while migrating.* Positional wiring makes `i, s => scan(…) => fold(…)` legal and wrong: scan's
  two outputs (`o`, `final`) land on fold's two inputs (beat, seed), so each lifecycle's fold waits at its first
  beat for a seed that arrives at that lifecycle's end — the deadlock §10 item 25 opens with, now writable by
  accident. Chains through a seeded combinator need a `declare` and an explicit seed. Not checked; item 25's
  clocks would catch it.
- *Verified.* A new `seeded` fixture (sim-test and Verilator): per-packet data seeds for a scan and a fold on two
  independent channels, scan's `final`, and a standing scan seeded once, under random gaps and backpressure, also
  checking each seed is consumed exactly once per packet. A mutant that takes the seed on every beat fails it.
  Every 3c fixture, CMS and regex were migrated to the new form and pass (the netfpga rewrites in both modes).
  Regression against the pre-3a baseline: `gapl-example`, all 14 baseline Verilator fixture outputs and the 8
  original netfpga applications byte-identical.

**3d.2 implemented (2026-11-25).** A static `if` may compare datatypes: `if (I == eth_beat)`, `if (D ==
stream(word))`, `if (word != D)`, `if (T == wire[16])`. Grammar: the predicate is a new rule,
`conditionalPredicate`, whose first alternative is `datatypeExpression (== | !=) datatypeExpression` and second a
plain expression. A bare `a == b` matches the first either way, so the resolver decides: it is a datatype
comparison if either side is a constructor or a name for a datatype, interface, lambda binder, or datatype- or
interface-kind parameter (or `wire`, possibly indexed), and an integer comparison otherwise — exactly what every
`if` meant before. A datatype comparison becomes `DatatypeComparisonStaticExpressionNode`, only ever a whole
predicate; `NodeBuilder` builds both sides and compares them with `Datatype` equality, the compatibility rule, so
two same-shaped views compare equal (interfaces are structural until §10 item 18). Only the taken branch is
elaborated, as for integer `if`s; `ProgramContext.holdsState` still looks at both, so a function whose only state
is in an untaken branch gets an `island$$enable` it does not need — harmless. Not supported: datatype comparisons
combined with `&&`/`||` (static `&&`/`||` are unsupported anyway). Verified by `StaticTypeIfDiagnosticsTest`
(branch selection with constructors, bare interfaces, `!=`, a branch that would not compile for the instantiation
that skips it, and integer predicates unchanged); a mutant making every datatype comparison true fails it.
Regression: byte-identical, `aes/register-minimization` aside (its known retiming variation, still 488 registers).

**`map_stages`' stages correspond pairwise, of any kinds (decided 2026-11-25, the 3d.4 checkpoint).** D and E
need the same number of stages and the same outer wrapping (`infinite(seq)` to `infinite(seq)`); stage k of D is
bound with stage k of E and the pair may be of any kinds — `stream` to `single` (folding a stage) and `single`
to `stream` (unrolling one) included. Whether an instantiation may emit more beats than it takes is not
`map_stages`' business: the combinator producing the extra beats carries the rule (aspirational ISSUE 10:
rate-increasing combinators need `@ready_valid`), so a `@valid` `single`→`stream` instantiation cannot be written
in the first place. Under `@ready_valid` it works: the output-side tracker takes stage k+1's output only once
stage k's has ended, and backpressure holds stage k+1 meanwhile — which is what separate input and output
trackers are for. A first version allowing only `stream`→`single` was rejected as restricting the wrong thing.
Still deferred: a `null` output stage (dropping a stage, i.e. decapsulation — a `null` port has no channel), and
coercing a lower-protocol `f` (a lambda's body has nowhere to put a mark), so `f` has the caller's protocol.
Nothing produces a `single`→`stream` stage yet: that is §10 item 22's unfold, or a narrow `range` built-in, when an
application wants one.

**3d.3 implemented (2026-11-25): the tracker primitive, and `seq` channels.**

- *`seq` channels compile.* A `seq` port, `declare`, fork or `discard` is its base's wires plus its flags
  (`Datatype.lastCount` already counted a `seq`'s deepest stage), so the 3a refusal (`DatatypeNotYetCompiled`,
  `ModuleBuilder.refuseUncompiledDatatypes`) is gone. What still refuses a `seq` is everything that would read
  one: accessors, `map` (which points at `map_stages`), and the 3c combinators' single-level types.
- *`StageTrackerFunction(streamStages, depth, lastCount)`*, a handshake primitive: inputs `fire` and the
  channel's flags, outputs one `active_k` per stage, registered (no combinational path). Lowered by
  `HandshakeLowering` to one register per stage after the first — one-hot over the rest, so the all-zero reset is
  stage 0 — advancing on `fire` by the 3d design's rule: a `single` stage ends after its beat, a `stream` stage
  on the `seq`'s own depth's flag; the `seq` returns to stage 0 after its final stage, or early on a flag the
  current stage cannot produce. Only `single` and `stream` stages are tracked; `repeat` and nested `seq` stages
  wait for a use.
- *Simulation-time assertions.* `HandshakeLowering.lower(modules, assertions = true)` — only `simengine`'s
  `Engine.build` passes it — adds a `SimulationAssertFunction` per check, which `ModuleInstance.latchRegisters`
  evaluates at each clock edge, throwing `SimulationAssertionError`. The compiler never sees one. The tracker
  checks two things: a `seq` cut short (a runt), and an enclosing flag on a `stream` stage's beat without the
  stage's own flag (ill-formed flags). The over-long case agreed earlier turns out to be inexpressible: a `seq`
  of only `single` stages has no flag at its own depth, so a channel carrying it cannot mark a lifecycle running
  past it.
- *Not yet verified end to end:* nothing instantiates a tracker until `map_stages` (3d.4), which carries the
  fixtures the sub-steps table put here. Regression unchanged (byte-identical, the AES variation aside).

**3d.4 implemented (2026-11-25): `map_stages`, the `stage of` bound, and coverage.**

- *Surface.* `i => map_stages(D, E, { I, O -> f(I, O) }) => o;`, in the caller's protocol (no mark), with `f`
  declared `function f(I: datatype stage of packet, O: datatype stage of out) i: I => o: O` and branching with
  3d.2's static `if`. Lambdas are now accepted, by `map_stages` only.
- *Normalization.* `ProgramContext` resolves the lambda away: the invocation becomes D, E, then one ordinary
  function instantiation per stage pair, built by binding the lambda's two names to the stages' datatypes. The
  checks of the 3d.4 checkpoint live there: D and E are `seq`s under the same wrapping (`StageLayout.unwrap`)
  with as many stages.
- *Lowering* (`NodeBuilder.lowerMapStages`). Each stage's instantiation is a call with its own handshake ports,
  wired by hand rather than through the body's channel bookkeeping; the combinator presents one sink and one
  source to the body, like any lowered call. The input side: the base's wires are projected onto each stage's beat
  (`Datatype.Beat` now carries its view's `baseBits`), each call's `valid` is the input's AND its stage's
  `active`, its `last` flags are the channel's from the `seq`'s depth down, and under `@ready_valid` the input's
  `ready` is the OR of each call's `ready` AND its `active`. The output side: each call's output is laid back onto
  E's base (bits its view leaves out are zero), selected by a one-hot AND/OR over the flattened bits, with `valid`
  and the `seq`'s own flags selected the same way; flags shallower than the `seq` come straight from the input, as
  in `map_lifecycles`. Each tracker fires on its own side's handshake, or `valid && island$$enable` under `@valid`.
  `map_stages` holds state (its trackers), so a `@valid` caller gets `island$$enable`.
- *`stage of` bound.* Instantiating a function whose `I: datatype stage of S` with a datatype that is not one of
  `S`'s stages is `NotAStageOf`; a bound naming something other than a `seq` is `InvalidStageBound`.
- *Coverage* falls out as the 2026-10 design said: a stage no branch drives leaves that instantiation's output
  undriven (`UndrivenOutputPort`). The diagnostic names the function, not the stage — worth improving.
- *Verified.* Fixtures `stages-valid` and `stages` (sim-test and Verilator): packets of two header views and a body
  stream, through one `map_stages` keeping every stage's kind (a bumped field, swapped bytes, a running sum over the
  body with its `last`) and one folding the body into a single beat (output stages change kind), under random gaps
  and, for `@ready_valid`, a fork and random backpressure on both outputs; plus a runt (a packet ending on `h1`),
  which the simulator asserts. Mutants caught: a tracker whose stages never end; an input tracker advancing on
  `valid` without `ready`. Gating each call's `ready` by its stage's `active` is not observable while every call
  is combinational — inactive calls see `valid` low — but is kept for 2d. `MapStagesDiagnosticsTest` covers the
  structure, the bound, coverage and the rejections. Regression byte-identical (the AES variation aside).

**3d.5 implemented (2026-11-25): `scan_stages`.**

- *Surface.* `i, seed => scan_stages(D, E, S, { I, O -> f(I, O) }) => o, final;`, `@ready_valid` only, with
  `f(I: datatype stage of …, O: datatype stage of …) i: I, s: S => o: O, s_end: S` — the stage and the state in,
  the stage and the state out. A stream stage's instantiation runs its own combinators, typically
  `i, s => scan(…) => o, s_end`, its seed being what the earlier stages left.
- *Lowering.* `NodeBuilder.lowerStages` is `map_stages`' lowering with the state added: the combinator's seed goes
  to stage 0's `s`, each stage's `s_end` to the next stage's `s` through a `ChannelBufferFunction` (a one-entry
  register slice: takes an item when empty or when the one it holds leaves that cycle; the only combinational path
  is `out_ready` to `in_ready`), and the last stage's `s_end` is `final`. The buffer is the correction recorded in
  the 3d design above; it is also the primitive aspirational ISSUE 26 (split → join) needs.
- *Verified.* A `scan-stages` fixture (sim-test and Verilator): a per-packet seed on its own channel, h0 xoring
  itself into the state, h1 adding itself, and the body running its own scan from the result, handing back its final
  state — under random gaps on both inputs and random backpressure on both outputs, also checking each seed is
  consumed exactly once per packet. Wiring the handoffs directly, without the buffer, makes it fail, as the
  deadlock argument predicts. `MapStagesDiagnosticsTest` covers the buffers' count and the rejections (`@valid`
  callers; an `f` without the state ports). Regression byte-identical (the AES variation aside).

**3d.6 — the exit test passes (2026-11-25).** A `header-parser` fixture (sim-test and Verilator): the fixed
Ethernet + IPv4 frame as `seq { h0: eth_ipv4_beat0; h1: ipv4_beat1; body: stream(axi_beat) }` over 256-bit beats
with keep bits, through one `scan_stages` whose state is the five-tuple — h0 contributes the source address, the
protocol and half the destination, h1 the rest and the ports, the body nothing (it hands the key on as soon as it
arrives, so a key can leave before its frame ends) — giving the frames back unchanged and one key per frame, under
random gaps and backpressure. Two things it shows about writing one:

- *Views must cover every bit for a lossless pass-through* (`rest`, `keep` fields), since a stage's beat is laid
  back onto the base through its view and the bits a view leaves out come back zero. A view's own fields being the
  whole base is the cheap answer; a stage combinator that passes the base's unnamed bits through is a possible
  refinement.
- *Field byte order is AXI lane order* (§10 item 20, still deferred): the fixture's fields read with their bytes in
  lane order, which is right for the test and wrong for a real IPv4 parser comparing against network-order
  constants.

**3d complete (2026-11-25).** Every sub-step ran the analyzer, sim-test, compiler, simengine, simgen, simtrace and
lsp suites, every Verilator simulation, the netfpga validation and the byte-identical regression. What 3d left for
later, each recorded where it was decided: a `null` output stage (decapsulation) and `repeat` / nested-`seq` stages
in the trackers; coercing a lower-protocol stage function (a lambda body has nowhere for the mark); `map_lifecycles`
of an F with per-lifecycle seed ports (aspirational ISSUE 21's question); the deadlock a positional
`scan => fold` chain can now express (§10 item 25 would catch it); coverage diagnostics naming the stage rather than
the function; aspirational ISSUE 28's "state at the end of stage X"; §10 item 26 (headers are not beat-aligned) and
item 20 (byte order); and runts handled rather than asserted (§10 item 19). Next on the plan: 3e (`concat` / `split`
and byte-granular realignment, aspirational ISSUE 5), corpus applications in simulation, then 2d and 2e.

**3e design (2026-12).**

- **Scope: stage-level structure plus static byte offsets (decided 2026-12-01).** Stage-level `split` / `concat`
  (whole beats, any interface: `map_stages`' two halves), `to_stream` (aspirational ISSUE 3) and an explicit
  `buffer`; plus byte-granular `take_front(n)`, `drop_front(n)` and a byte-packing `concat`, with `n` a
  compile-time constant, and `regroup`. Byte granularity is what makes 3e usable at all: on the 32-byte bus no
  protocol boundary in the corpus falls on a beat (Ethernet ends at byte 14, Ethernet + IPv4 at 34, a UDP payload
  starts at 42), so stage-level operations alone serve only the "the first beats are the header" approximation
  (aspirational ISSUE 5). A constant shift is wiring plus one beat-wide carry register and `keep` / `last`
  fix-up, never a barrel shifter. Runtime offsets (IHL > 5, VLAN-or-not) stay with §10 items 15 and 24, the
  "temporal choice and dynamic offsets" milestone. Stage-level and byte-packing concatenation stay two
  combinators for now, so the cheap one is never the expensive one by accident.
- **Byte-level combinators know nothing about `keep` (decided 2026-12-01).** `drop_front` and `take_front` work
  on a stream of plain vectors, `stream(T[w])`, shifting or cutting by `n` elements and filling lanes past the end
  with zeros; they read no field and assume no byte-beat convention, so the planned stdlib `beat(n)` interface and
  its packed-`keep` contract are not needed. A beat with several fields is handled by the user: fork, `map` each
  field out, realign each, and rejoin with a **stream `zip`** (`zip(stream(A), stream(B)) => stream(pair(A, B))`,
  beat k with beat k), which joins 3e's list — its 1:1 contract holds by construction, since a keep-agnostic
  realignment gives every field the same beat count. Zero-filling makes `keep` come out right lane by lane, and a
  `wire[256]` data field realigns with `n` counted in bits beside a `boolean[32]` keep counted in bytes, so the
  apps' beat declarations need not change. Considered: one call shifting every equal-length vector field of a
  record together (less plumbing per use, rejected for the smaller primitive); and a `keep`-aware `drop_front`.
- **Beat counts are structural, and an empty trailing beat is the user's to remove (decided 2026-12-01).** A
  keep-agnostic `drop_front(n)` emits the input's beat count less `n / w` (rounded down) whatever the data, so
  when the real data ends within the first `n mod w` lanes of the last beat, the last output beat is all filler
  with `last` set. A separate combinator removes it: **`trim_last(D, empty: T => boolean)`** drops a lifecycle's
  last beat when the user's predicate holds and moves `last` back one beat. It holds one beat back and emits two
  for one when the final beat is kept, so it is `@ready_valid` only, with room for two beats. In 3e, so its exit
  tests produce clean frames.
- **Which protocols each combinator allows (decided 2026-12-01).** The rule, aspirational ISSUE 10 made general:
  *a combinator that can emit more beats than it takes, or that waits on two independent inputs, needs
  `@ready_valid`* — under `@valid` nothing can hold an input while extra beats leave, and nothing can wait.

  | combinator | `@valid` too? | why |
  |---|---|---|
  | `split(D)` (a `seq` into one channel per stage) | yes | a positional fork: each beat to exactly one output |
  | `to_stream` (a `single` as a one-beat `stream`) | yes | one beat in, one out |
  | `take_front(T, w, n)` | yes | at most one output per input: cut, set `last`, swallow the rest |
  | `regroup`, gathering (`w_out` a multiple of `w_in`) | yes | emits on every k-th beat or at `last` |
  | `regroup`, scattering (`w_in` a multiple of `w_out`) | no | several outputs per input |
  | `drop_front(T, w, n)` | no | its last input beat can complete two output beats |
  | `trim_last` | no | can emit two beats for one at the end |
  | stage-level `concat` | no | waits on each input's lifecycle in turn: a join |
  | byte-packing `concat` | no | a join, and can add a beat |
  | `zip` (streams) | no | a per-beat join |
  | `buffer(n)` | no | holds items, so needs backpressure |

  `regroup` takes whole-number ratios only, in either direction; a true gearbox (48 → 32) waits for a use. The
  `@valid` rows are the ones 2e's NetFPGA kernels will lean on most; the realigning ones need a `@ready_valid`
  region, which 2e's wrapper provides. *(Corrected 2026-12-10: 2e's kernels are `@ready_valid` themselves, so every
  row is available to them; see "Correction: the NetFPGA pipeline is ready/valid".)*
- **The user writes the buffer a split → rejoin needs (decided 2026-12-01; aspirational ISSUE 26).** Only a join of
  items `split` emits at different times needs one — `key_of(h0, h1)` joins h0 with h1 at one island, so h0 waits
  for h1 while `split` cannot reach h1 until h0 is taken. A rejoin in the same order as the split (split →
  transform → `concat`, or a header-derived seed taken at the body's first beat) needs none. The earlier channel must
  hold as many items as `split` emits before the later one appears: a constant when only `single` stages lie
  between, unbounded across a `stream` stage (restructure instead, with `scan_stages`). **`buffer(n)`** is an
  n-item FIFO, a chain of 3d.5's one-entry `ChannelBufferFunction`s (a RAM-backed FIFO waits for a deep use); a
  missing or short buffer shows as a stall in simulation, not a compile error — no deadlock guarantee, as for
  seeds. Rejected for now: the compiler inserting buffers, or checking a written buffer's size — both need §10
  item 25's clock analysis; checking a user-written size is the natural follow-up once that exists.
- **Packing is `splice`, with a constant first part (decided 2026-12-01).** Packing `b` behind `a` starts `b` where
  `a`'s real data ends, which a keep-agnostic combinator cannot know — unless `a`'s length is a constant, which is
  the realign-and-recombine case (the header was cut by `take_front(n)`). **`splice(D, n)`**: the first `n` lanes
  of input `a`, then all of input `b` shifted to start at lane `n` — the inverse of `take_front(n)` with
  `drop_front(n)`. Its beat count is structural, so it too can leave an empty last beat for `trim_last`. Gluing two
  variable-length parts needs `keep`, and waits for a use. It replaces the general byte-packing `concat` above.
- *(Restated 2026-12-17, "variable port counts live only in a family of splits and joins": the family and fixed-arity
  joins take the whole datatype; `map_lifecycles` lifts one input and one output.)*
  **Multi-input combinators take the whole channel's datatype (decided 2026-12-01).** `map_lifecycles` lifts a
  function of one input channel only, so the single-input combinators (`take_front`, `drop_front`, `trim_last`,
  `regroup`, `to_stream`) are written per lifecycle and lifted with it, as `scan` is; the two-input ones (`concat`,
  `splice`, `zip`) cannot be, so they take the channel's datatype with its wrapping and work per innermost
  lifecycle themselves, as `map_stages` does. The general answer — `map_lifecycles` over an `F` of several inputs,
  one lifecycle from each per call — would also lift a seeded `scan` (the 3d.1 gap), but needs the join designed
  (whose outer flags the output carries; whether the inputs' outer structure must match): aspirational ISSUE 21's
  question, left for later.
- **Signatures (decided 2026-12-01).** Type arguments first, then constants, then function arguments, as for
  `map(D, U, op)`; a datatype argument names the input, as for `map_stages`; `V` is a vector interface (`byte[32]`)
  whose length the combinator reads.

  | combinator | call | ports |
  |---|---|---|
  | `split` | `i => split(infinite(packet)) => h0, h1, body;` | one output per stage, in order, each its stage's datatype (inside `infinite` for an `infinite` input, since 2026-12-16) |
  | `concat` | `h0, h1, body => concat(infinite(packet)) => o;` | one input per stage, in order |
  | `to_stream` | `x => to_stream(T) => s;` | `single(T)` → `stream(T)` |
  | `take_front` | `s => take_front(byte[32], 42) => h;` | `stream(V)` → `stream(V)` |
  | `drop_front` | `s => drop_front(byte[32], 42) => p;` | `stream(V)` → `stream(V)` |
  | `splice` | `h, p => splice(infinite(stream(byte[32])), 42) => s;` | two channels of D → D |
  | `trim_last` | `s => trim_last(stream(beat), is_empty()) => t;` | `stream(T)` → `stream(T)`, `is_empty: T => boolean` `@pure` |
  | `zip` | `a, b => zip(infinite(stream(byte[32])), infinite(stream(boolean[32]))) => p;` | same lifecycle structure → that structure over `pair(A, B)` |
  | `regroup` | `s => regroup(byte[32], byte[64]) => blocks;` | `stream(T[a])` → `stream(T[b])`, whole-number ratio, filler at the end |
  | `buffer` | `h0 => buffer(hdr0, 1) => held;` | `D` → `D`, n items |

  `split` and `concat` take a `seq`, or a `seq` inside `infinite`, as `map_stages` does.

**3e implementation sub-steps (agreed 2026-12-01).** No design checkpoints remain inside 3e.

| step | what | done when |
|---|---|---|
| **3e.1** | `split`, stage-level `concat`, `to_stream`, `buffer(n)` | fixtures: stage-level decapsulation (`split` + `discard`); split → transform → concat on whole-beat stages; `key_of(h0, h1)` through `split` + `buffer(1)`, stalling without the buffer |
| **3e.2** | `zip`, `take_front`, `drop_front` | fixture: byte-level Ethernet decapsulation — fork, map out `data` and `keep`, `drop_front(14)` each, `zip`, rebuild |
| **3e.3** | `splice`, `trim_last` | fixture: encapsulation, a 14-byte header spliced before a payload, frames clean (no empty last beat) |
| **3e.4** | `regroup`, gathering and scattering | fixture: 32 → 64-lane block assembly (MD5's shape) and back |
| **3e.5** | exit test | split → transform → recombine on Ethernet + IPv4 frames: cut at byte 42, transform the payload (XOR with a running keystream), `splice` it back, `trim_last` |

Each with sim-test and Verilator fixtures, analyzer tests, a mutant or two, and the byte-identical regression.

**3e.1 implemented (2026-12-01): `split`, `concat`, `to_stream`, `buffer`.**

- *`split(D)`* is `map_stages`' input side with no calls: one tracker, each beat projected onto its stage's beat
  and sent to that stage's channel; under `@ready_valid` the input takes the active channel's `ready`. Works under
  both protocols. *`concat(D)`* is the output side: each stage's lifecycle taken from its channel in turn, laid onto
  the base and selected one-hot; the other channels wait, so `@ready_valid` only. Both take D as a `seq` or
  `infinite(seq)` and hold a tracker (so a `@valid` caller of `split` gets `island$$enable`).
- *(Superseded 2026-12-16, "`split` and `concat` keep step": the channels are now `infinite(hdr0)` and so on.)*
  *A stage's channel carries the stage's own datatype* — `split(infinite(packet))` gives `hdr0`, `hdr1` and
  `stream(beat)`, not `infinite(hdr0)` and so on: a port's datatype is one lifecycle, repetition implicit, as for a
  top-level `stream(word)` or `scan`'s `final`. Typed `infinite(…)`, a header channel could not enter an island.
- *`to_stream(T)`*: the same channel with `last` tied high, either protocol. *`buffer(D, n)`*: n
  `ChannelBufferFunction`s in a chain, each item's data and flags together; `@ready_valid` only.
- *Verified.* A `split-concat` fixture (sim-test and Verilator): one channel of packets forked three ways —
  decapsulated (`split`, headers to `discard`), round-tripped (`split`, a header transformed, `concat`), keyed
  (`key_of(h0, h1)`, h0 through `buffer(hdr0, 1)`, each key through `to_stream`) — plus a `concat` of headers and
  bodies from three independent channels, all under random gaps and backpressure. Without the buffer the fixture
  stalls, as the 3e design predicts. A mutant letting `concat` take from every stage's channel at once is invisible
  when its inputs come from a `split` of the same packets (only the active one is ever valid) and is caught by the
  independent-channel case, which is why that case is there. `SplitConcatDiagnosticsTest` covers the shapes and
  rejections.
- *Two fixes along the way.* The `valid-channels` fixtures and `ProtocolDiagnosticsTest` defined their own
  `split()`, now `halves()` (the same rename applied to the baseline). And `sim-test`'s test task now lists the
  fixtures' `.gapl` files as inputs: harnesses read them at run time, so an edit to a `.gapl` that left its
  generated wrapper unchanged used to report the previous run's results — which first made the no-buffer check
  look like a pass. Every earlier mutant changed compiler source, which always reruns the tests.
- Regression byte-identical (the AES variation aside).

**3e.2 implemented (2026-12-01): `zip`, `take_front`, `drop_front`.**

- *Lanes.* `take_front(V, n)` / `drop_front(V, n)` take a vector interface `V = T[w]` and work on its elements
  ("lanes") whatever `T` is: each lane's bits are found with `ViewLayout.selectedBits` (index l in every leading
  dimension), since a vector of records flattens field by field and a lane's bits need not be contiguous. A
  `wire[256]` has 256 one-bit lanes, a `byte[32]` 32 eight-bit ones.
- *Primitives.* Both are handshake primitives lowered late (`TakeFrontFunction`, `DropFrontFunction`), over a
  one-hot per-lifecycle beat counter. `take_front` passes the beats holding the first n lanes, the last of them
  with `last` set and its later lanes zeroed, then takes and drops the rest; it emits at most one beat per beat,
  so it also works under `@valid` (with `island$$enable` freezing its counter). `drop_front` swallows the whole
  beats inside n, then — for a shift s = n mod w — holds each beat in a carry register and emits it joined with the
  head of the next; the last beat's tail leaves on a flush cycle of its own while the input waits, so
  `@ready_valid` only. Output beats: the input's less ⌊n / w⌋, whatever the data. A lifecycle no longer than n
  lanes produces nothing, which breaks the one-lifecycle-out-per-lifecycle-in contract: unchecked, like the other
  rate contracts.
- *`zip(A, B)`*: an island (`IslandControlFunction`, two inputs, one output) over pure wiring into
  `pair(A, B)` = `{ first; second }`, matching the stdlib `pair` structurally; A and B must have the same lifecycle
  structure (any, single beats included), and the output takes A's flags — B's are dropped, the 1:1 contract
  unchecked. `@ready_valid` only.
- *A limit met on the way, since removed:* a function could not take two bounded `stream` inputs (§4's
  invocation-boundary rule), so two independent streams zipped at a top level had to arrive as
  `infinite(stream(…))`. The rule was obsolete and is reversed (2026-12-01, see §4); `zip` now takes two `stream`
  ports directly.
- *Verified.* A `realign` fixture (sim-test and Verilator): byte-level Ethernet decapsulation of 256-bit beats with
  packed keep — fork, map out `data` and `keep`, `drop_front(wire[256], 112)` and `drop_front(boolean[32], 14)`,
  `zip`, rebuild — and the 14-byte header by `take_front` the same way, plus lifecycles of `byte[4]` shifted one
  element through `map_lifecycles` (so lanes wider than a bit, and lifting), under random gaps and backpressure.
  The model works on lanes, so frames whose last beat holds 14 bytes or fewer end in a beat with no keep bits,
  exactly as decided — 3e.3's `trim_last` removes them. Mutants caught: `drop_front` never flushing the last tail;
  `take_front` not zeroing past n. `RealignDiagnosticsTest` covers shapes, protocols and rejections. Regression
  byte-identical (the AES variation aside).

**3e.3 implemented (2026-12-01): `splice` and `trim_last`.**

- *`splice(D, n)`* (`SpliceFunction`, two channels into one): phase A takes a lifecycle of the first input — its
  whole beats inside n pass, the next leaves its first s = n mod w lanes in a carry, the rest are swallowed; phase
  B takes a lifecycle of the second, each beat leaving joined with the carry, its tail becoming the next carry, and
  after its last a flush cycle sends the final carry alone. Output beats: ⌈(n + w × b's beats) / w⌉, structural, so
  it too can leave an empty last beat. D is the channels' whole datatype (a stream of vectors, possibly inside
  `infinite`), as the 3e design's lifting rule says. `@ready_valid` only.
- *`trim_last(stream(T), empty)`* (`TrimLastFunction`): the user's `@pure` predicate `T => boolean` is called on
  every beat (and must be register-free, as an island is); the primitive holds one beat back until the next shows
  whether it is the last kept — a last beat for which the predicate holds is dropped and `last` moves onto the held
  one; a kept last leaves on a cycle of its own. A lifecycle's only beat is never trimmed. `@ready_valid` only.
- *Verified.* An `encap` fixture (sim-test and Verilator): Ethernet encapsulation — a header frame's first 14 bytes
  spliced before a payload frame, data (112 bits) and keep (14 lanes) separately, zipped, rebuilt, trimmed with
  `not(vector_any(32)(keep))` — and decapsulation past byte 14, trimmed the same way, from three independent
  channels with random gaps and backpressure; every last beat holds a random byte count, so roughly half the frames
  end in a beat to trim. Frames come out clean. Mutants caught: `trim_last` never dropping; `splice` never storing
  the header's partial beat. `RealignDiagnosticsTest` covers shapes, protocols and rejections. Regression
  byte-identical (the AES variation aside).

**3e.4 implemented (2026-12-01): `regroup`.** `regroup(V_in, V_out)` takes two vectors of one element type whose
lengths differ by a whole-number ratio, as one handshake primitive (`RegroupFunction`) told each side's lane bits.
Gathering (k narrow beats to one wide) holds k − 1 beats in registers and emits on the k-th or on `last`, the slots
after `last` zero, so never more than one beat per beat: `@valid` too. Scattering holds the wide beat with `ready`
low while its k slices leave, with no data registers: `@ready_valid` only. Beat counts are structural both ways, so
a gather then scatter pads a lifecycle to a multiple of k beats. Verified by a `regroup` fixture (sim-test and
Verilator): two-byte beats gathered in threes and scattered back, and 256-bit beats gathered in pairs into 512-bit
blocks (MD5's shape), under random gaps and backpressure; mutants caught — gathering that ignores `last`,
scattering that always sends the first slice. Regression byte-identical (the AES variation aside). Not exercised in
simulation: gathering under `@valid` (built and checked by the analyzer tests; its logic is the `@ready_valid` one
with `ready` tied high).

**3e.5 — the exit test passes (2026-12-01).** A `payload-xform` fixture (sim-test and Verilator): Ethernet + IPv4 +
UDP frames of 3 to 6 beats, cut at byte 42 — `take_front` for the headers, `drop_front` for the payload, data (336
bits) and keep (42 lanes) apart — the payload's data XORed with a running keystream from a `scan` seeded per frame,
then `splice`d back behind the headers, zipped, rebuilt, and `trim_last`med; under random gaps and backpressure every
frame comes back its own shape, bytes 42 on transformed. With 42 = 32 + 10, the splice always ends a frame in a beat
of filler (its lanes lie past the frame's end by construction), so `trim_last` is load-bearing here: without it the
fixture fails. It uses `fork_eager`, `map`, `take_front`, `drop_front`, a seeded `scan`, `discard`, `splice`, `zip`
and `trim_last` together, and needed no buffer — every rejoin is in the order its split produced.

**3e complete (2026-12-01).** Every sub-step ran every suite, every Verilator simulation and the byte-identical
regression. Along the way: the invocation-boundary rule was reversed (a function may take several bounded inputs,
§4); `split()` helpers in two fixtures were renamed; sim-test now reruns when only a `.gapl` changes. What 3e left
for later, each recorded where it was decided: runtime offsets (§10 items 15 and 24); gluing two variable-length
parts (needs `keep`); a true gearbox `regroup` (non-integer ratios); `map_lifecycles` over a function of several
inputs (the "whichever ends first holds" meaning, aspirational ISSUE 21); checking `buffer` sizes and the rate
contracts (`zip`'s 1:1, a lifecycle at least n lanes long for `drop_front` / `splice`), which want §10 item 25; and
RAM-backed buffers. Next on the plan: the corpus applications in simulation, then 2d (retiming islands), then 2e
(hardware).

**Corpus applications in simulation (2026-12-01).** Every NetFPGA application now has a layer-2 rewrite beside it,
under the common prefix **`layer2-`** (asked for by the author; 3c.4's `cms-scan` and `regex-fold` renamed
`layer2-cms` and `layer2-regex`). Each keeps its original's functions verbatim except the kernel, carries the
original's `test.properties` unchanged (checked), and must reproduce those vectors on a fresh engine per packet and
with every packet back to back through one engine — the second is what only a kernel resetting its own per-packet
state can pass. All are simulation-only until 2e, and all compile to Verilog.

| application | the original | the rewrite |
|---|---|---|
| `layer2-crc32` | per-beat CRC, `@pure` over the wrapper's record | `map` over the packets' beats |
| `layer2-aes` | per-beat ECB, zero key | `map` |
| `layer2-md5` | per-beat MD5 of a 32-byte message | `map` |
| `layer2-cms` (3c.4) | sketch in a raw register, wrapper reset | per-packet `scan`, empty-sketch seed |
| `layer2-regex` (3c.4) | NFA in a raw register | per-packet `fold`, then a `map` to the result beat |
| `layer2-bloom-filter` | filter in a raw register | per-packet `scan`, empty-filter seed, the original's `bloom_filter_process_item` as the step |
| `layer2-md5-stream-simple` | 6 registers, a followup cycle when the last beat fills a block, a "registers must not move on an emitting cycle" invariant | per-packet `fold` (MD5 state, pending half, length) and a pure finish that pads the last block |
| `layer2-md5-stream` | 7 registers, byte-granular padding of a partial last beat, the same followup and invariant | per-packet `scan` that records the last beat, `final` into a pure finish that is the original's terminal path |

`ValidationTest` (`netfpga:sim-kernel-test`) holds the table of rewrites to originals and checks all of it, plus the
control: the five stateful originals fail back to back — four with wrong outputs, `md5-stream` by hanging (its
leftover state never lets the next packet finish; the harness times out, which the test counts as failing) — while
their rewrites pass. The three stateless originals pass both modes, as they should. Its task now takes the
applications' sources and vectors as inputs, as `sim-test`'s did in 3e.1.

Findings:

- *The streaming MD5s are where layer 2 pays.* Both register machines carried a followup cycle (the padding block
  after a block-filling last beat) and an invariant against moving a register on an emitting cycle, written after a
  double-counting bug. As a fold (or scan) plus a pure finish, both are gone: the combinator emits once, at the last
  beat, and the finish computes the final block — or two, chained — combinationally. The price is that chain: two
  MD5 compressions in one finish, on top of one in each step. Nothing for simulation; for 2d it is the per-block
  Fmax floor (aspirational ISSUE 9) twice over, and the planned answer is the same multi-cycle `loop`.
- *`fold`'s step cannot see `last`.* `md5-stream` must treat its last beat differently, so it uses a `scan` whose
  per-beat output is discarded, taking `final`. A `fold` whose step takes `last(T)`, as `scan`'s does, would say
  this directly; worth adding when it next comes up.
- *What the migration does not cover.* The remaining `register` users are not NetFPGA applications:
  `gapl-example/src/{count-min, email-regex, example}` (compile-only examples without vectors; the first two are
  CMS and regex again), the `email-with-opt` fixtures, and the retiming fixtures, which need user-placed registers
  by design. So `register` retirement still waits on those and on the escape-hatch question recorded with 3c.

Next on the plan: 2d (retiming islands), then 2e (hardware) — which is also when the `layer2-` applications reach a
board, since the wrapper drives `@pure` kernels today.

**A stream cipher: `layer2-aes-ctr` (2026-12-01).** The first application written with layer 2 from the start, at
the author's request: AES-128 in counter mode (NIST SP 800-38A) over a stream of packets, each a 16-byte IV in clear
followed by the payload XORed with AES(K, IV), AES(K, IV + 1), … (a 128-bit big-endian counter, wrapping).

- *Why CTR.* The keystream does not depend on the data, so encrypting and decrypting are one circuit, a beat's two
  blocks are independent, and the only state from beat to beat is the counter: the one loop is a 128-bit add, with
  both AES cores outside it — 2d can pipeline them freely. CBC or CFB would put an encryption inside the loop, the
  Fmax cliff aspirational ISSUE 9 records for MD5. With 32-byte beats the IV is exactly beat 0's upper half, so the
  keystream's blocks line up with beat halves and no realignment is needed.
- *Why a scan, not `scan_stages`.* A per-packet `scan` from "no IV yet": the step reads the IV from the first beat
  and counts from it, two AES cores per beat, under `@valid`. `scan_stages` over `seq { iv; body: stream }` would put
  the packet's shape in its type, but it is `@ready_valid` only, gives each stage its own cores (three, not two), and
  cannot take a one-beat packet. *(Revisited 2026-12-10: the first reason was wrong — the kernel is `@ready_valid`
  now — but the other two stand, so it stays a `scan`.)* A first-beat flag in the state is the price — the "position as state" that
  stage-generic functions exist to avoid, accepted here for the protocol and the area.
- *The key* is a compile-time constant (SP 800-38A's example key), written in decimal for want of hex literals
  (aspirational ISSUE 11); a run-time key is a configuration value (ISSUE 18).
- *Verified* against reference vectors from the `cryptography` library, independent of GAPL
  (`netfpga/src/layer2-aes-ctr/make_test_vectors.py` regenerates `test.properties` exactly): nine packets of one to
  four whole beats, including an IV of 2^128 − 1 (the counter wraps) and a carry across the low 64 bits — all 21
  output beats right per packet and back to back, first time; a mutant stepping the counter by one is caught.
  `ValidationTest` checks it beside the rewrites. Whole beats only, because the sim harness splits a packet of
  another length with the short beat *first*; a real partial last beat is XORed whole and its `keep` passed through.

**Small changes from the corpus work (decided 2026-12-01, done 2026-12-02).** The author's pick from the list of
problems the applications turned up; the rest is in `brainstorming/claude/todo.md` under "From the corpus
applications".
- *Hex literals.* `0x…`, with `_` allowed between digits in either base (`0x2b7e_1516`, `1_000`). The AES-CTR key
  above is now written in hex.
- *No definition may reuse a built-in or stdlib name.* Previously a second top-level definition of a name silently
  replaced the first, which also replaced a stdlib definition inside the stdlib's own functions; a local named like a
  built-in could never be referred to, since resolution looks built-ins up first. Now each is an error at the user's
  definition (`BuiltInNameClash`, `StandardLibraryNameClash`, `Redeclaration`). Rejected: letting user definitions
  shadow the stdlib — it would need the stdlib resolved in its own scope, which waits for imports and namespaces.
  The corpus's redefinitions were deleted where identical to the stdlib's and renamed where not.
- *`fold_with_last(T, A, step)`*, whose step is `last(T), A => A` — `fold` with its step given `last`, as Kotlin
  pairs `forEach` with `forEachIndexed`. `layer2-md5-stream` now uses it instead of a `scan` whose per-beat output was
  discarded (the finding above); its vectors still pass per packet and back to back.
- *Coverage errors name the stage.* An undriven output (or node input) in a function with `stage of` parameters
  says which stage(s) the failing instantiation is for — "in its instantiation for I = packet's 'body', O =
  summary's 'total'" — since a static `if` missing a stage is the usual cause and the function name alone did not
  say which. Stages sharing a datatype share an instantiation, so all are named.
- *An integer compared with a datatype in a static `if`* is now one error saying so
  (`IntegerComparedWithDatatype`), either way round; it used to surface as "not an interface-typed generic
  parameter" or "expected an interface expression" on the integer side. `<` and friends between datatypes remain a
  syntax error, as the grammar only parses `==` / `!=` as a datatype comparison.

**Correction: the NetFPGA pipeline is ready/valid (2026-12-10, raised by the author).** §5 said "`@valid` is what
the NetFPGA pipeline actually speaks", and the `layer2-*` applications were all written with `@valid` tops on that
basis. It is wrong: the pipeline is AXI-Stream, `tready` and `tvalid` both ways. `@valid` is only what the kernel
sees *inside* the hand-written wrapper, where `processor_controller` turns back-pressure into one whole-kernel
`enable` (raised only when the output queue can take a beat; input `tready` and output `tvalid` are gated by it).
Removing that controller is 2e's point, and a `@valid` kernel cannot push back without it — under back-pressure it
would drop beats.
- *The applications.* All nine `layer2-*` tops, their `per_packet` wrappers and their seeds' coercion marks are now
  `@ready_valid`. Nothing else changed: none relied on an implicit fork.
- *The validation.* `netfpga:sim-kernel-test` gained `--backpressure <seed>`: the input offers a beat only some
  cycles and holds it until taken, the output's `ready` is random, and a beat counts only on valid and ready; a
  kernel with no `o$$ready` is refused in that mode. `ValidationTest` runs every `layer2-*` application under it, three
  seeds, per packet and back to back: all pass, and a harness mutant capturing output while `ready` is low fails.
- *What it changes.* 2e's kernels are `@ready_valid` (the stage table in §1 is corrected). The realigning 3e
  combinators, which need `@ready_valid`, are available inside a kernel rather than only in a wrapper region. `@valid`
  keeps its place *inside* kernels — a stateless or frozen region, called through coercion — and the no-join rule
  for `@valid` bodies stands. §10 item 11, the pass recovering `@valid`-like cost from `@ready_valid`, matters more,
  since every kernel now pays for `ready`; 2d should look at what the `ready` path costs on real kernels.
- *AES-CTR revisited.* The protocol reason for not using `scan_stages` is gone, but the other two stand: a one-beat
  packet (16 bytes of payload or fewer) cannot be `seq { iv; body: stream(…) }`, since a stream stage has at least
  one beat, and per-stage instantiation needs three AES cores instead of two. It stays a `scan` with a `started`
  flag. `scan_stages` needs either `choice` (deferred since layer 2's first implementation) or an optional stage
  before it suits packets this short.

**The 2d plan, as worked out before deferring it** (2026-10; revisit against layer 2's state first):

- *Facts it rests on.* Monolithic retiming retimes each module on its own, and the zero-weight virtual IO
  edges force all inputs onto one lag and all outputs onto another — so a combinational island retimed
  alone gets exactly one latency *L* on every input→output path, readable afterwards. But `--flatten all`
  inlines everything into one root, islands included, and retiming must never touch a protocol'd module
  itself, since it adds latency at module boundaries.
- *Flattening stops at protocol'd modules.* `@pure` modules flatten as today (existing designs
  unchanged); a protocol'd module keeps its calls, and each island's callee is flattened internally into
  one module. The protocol'd hierarchy survives into Verilog.
- *Retiming skips protocol'd modules* (recognisable by their `$$` ports); each island module is retimed
  alone; a post-retiming pass reads each island's *L* into its control — `ValidDelayFunction(depth = L)`,
  and a new `depth` on `IslandControlFunction`. Instances of one island function share one module, hence
  one *L*. The primitive needs to know its island, e.g. by recording the island node's name at build time.
- *`IslandControlFunction` gains a `valid` pipeline and an `enable` output.* *L* valid registers shifting on
  `enable`; `enable` = the head item is fully delivered, or there is none; inputs are consumed
  (`in_ready = all_valid && enable`) exactly when the pipeline advances. At depth 0 this is exactly 2c's
  behaviour. For coercion C the pipeline lives inside the `@valid` callee, and its instance is what gets
  frozen.
- *The per-instance `enable` exists only after retiming*: the same pass rebuilds each `@ready_valid`
  island's call node with one extra input, wired from its control's `enable`, emitted in Verilog as
  `.enable(enable & …)` on that instance. `@valid` islands run every cycle and keep the inherited `enable`.
- *Scoping proposed at the time:* hierarchical retiming modes (`--flatten none`/`recursive`) rejected for
  protocol'd designs, since they coordinate retiming across exactly the boundaries this keeps fixed;
  `simengine` gets no `enable` support, since it only simulates unretimed IR where islands hold no state
  (**no longer true after 3c.3**: a coercion-C callee can hold accumulators, and its freeze is the explicit
  `island$$enable` port — a netlist-level input, so `simengine` needs nothing more; 2d's per-instance enable
  should build on that port rather than on Verilog's implicit `enable`);
  islands are pipelined independently (retiming cannot trade registers between them — inherent in keeping
  their boundaries). Tests: retimed variants of both `valid-channels` and `ready-valid-channels` in
  Verilator, the `@valid` harness made latency-insensitive.
- *Still to settle:* how retiming's graph converters honour declared combinational paths, if anything
  protocol'd ever does get retimed.

**Decided 2026-12-14: loops slower than the clock, and minimum spacing for `@valid`.**

- *The problem.* Retiming keeps every cycle's register count, so a loop (a `scan`, `fold`, any state) cannot meet
  a period below its iteration bound (`--timing-report` prints it; `timing-optimizations.md`). Meeting the period
  means adding k − 1 registers to the loop and retiming them in, so one item per k cycles, and that changes
  behaviour unless items are at least k cycles apart. Feed-forward islands are unaffected: retiming gives them
  latency and they stay at an item per cycle.
- *`@ready_valid`: no contract.* The island holds `ready` low for k − 1 cycles after each item, so the rate is
  something the compiler produces and reports, as HLS reports an achieved II.
- *`@valid`: minimum spacing, nothing more.* `@valid` cannot refuse an item, so a `@valid` loop with II k needs its
  input to promise **at most one item per k cycles** (Filament's event delay). It is an assumption on a `@valid`
  input, checked against the producer's guarantee at each connection and asserted by `simengine` at the top
  level. Without one, a `@valid` loop whose iteration bound exceeds the target period is a **compile error**,
  naming the loop, its bound and the ways out (make it `@ready_valid`, restructure the step, lower the clock,
  declare a spacing). Syntax not settled.
- *Why spacing is enough.* No combinator allowed under `@valid` emits more items than it takes: `drop_front`,
  `splice`, `trim_last`, `concat` and scattering `regroup` already require `@ready_valid` (`NodeBuilder`), and
  `fold` and gathering `regroup` only widen the spacing. **That stays a rule**: an item-creating combinator is
  `@ready_valid`-only, since under `@valid` it would turn a spaced input into a burst.
- *Rejected for now:* windows, token buckets and general arrival curves (bounds that allow bursts), and separate
  per-beat and per-lifecycle bounds. They earn their keep only with bursts under `@valid`; network calculus would
  then size a buffer that provably never overflows. Not to be confused with "Rate contracts" (§6), which relate
  item *counts* per lifecycle, not time.
- *Build order (decided 2026-12-14, the author deferring to this plan; superseded the "`@ready_valid` first"
  proposal once C-slow was settled, below):*
  1. **Feed-forward islands**: each island retimed alone, its latency L read back, `valid` delayed to match;
     `@valid` first (`ValidDelayFunction` has a depth), then `@ready_valid`. Lets `layer2-aes`, `layer2-md5` and
     AES-CTR's cores pipeline to any clock.
  2. **Loops under `@ready_valid`, built for c contexts from the start** (accumulator state, `valid` delay lines,
     done bits per slot); slowing a loop to one item per k cycles is C-slow with one context used, `ready` held low
     between turns.
  3. **`@valid` spacing**: `@valid(k)` / `@valid(*)`, propagation, the too-slow-loop error, the printed top-level k.
  4. **`map_channels`** on step 2's machinery. *(2026-12-16, in parts: channel arrays (below, "channel arrays");
     `map_channels` built by copying F; F's loop step shared across lanes, which take turns, the rest of F copied
     per lane; `@valid` lanes; in-order `dispatch` / `collect`.)*

  `dispatch` / `collect` and a RAM-backed `buffer` do not depend on 2d and can be built alongside, tested in
  `simengine` around c separate calls.
- *Back-pressure on a retimed `@ready_valid` island: stall the island first* (the 2d plan's per-instance `enable`,
  above), skid buffers later (timing pass 9). Simple and already designed; it brings back a high-fanout enable,
  which `--max-fanout` marks and skid buffers would remove. Reversible.
- *Not a new solver.* 2d reuses the existing solvers unchanged, each island module retimed alone by the monolithic
  one. What is new surrounds them: flattening that stops at protocol'd modules, a protocol-aware `Retimer` mode
  (lifting the `--retime` guard), reading L back into island control, and for loops inserting the extra registers
  before retiming spreads them. Still to settle there: retiming's graph converters honouring declared
  combinational paths. Hierarchical solver modes stay refused for protocol'd designs at first.

**2d step 1, first half built (2026-12-14): `@valid` feed-forward islands.** `--retime` now accepts designs using only `@valid`.
Mechanics in `compiler/CLAUDE.md` (the `--retime` gotcha); in short:

- *What is retimed.* A `@pure` module every one of whose calls is a feed-forward `@valid` island over a call (a
  coerced call, a constant island, `map`'s `op`), retimed alone by the monolithic retimer; its one latency L is
  read back and the island's `ValidDelayFunction` takes depth L. That primitive now carries the island's `last`
  flags beside `valid` (they were pass-through relays), so `valid` and `last` stay with their data; the build
  records which call each delay belongs to. Normal output is byte-identical.
- *What is not, yet.* Accumulator steps (a loop: step 2), stage instantiations (their merge assumes equal
  latencies), `map` over a predefined operator, `fork_eager` (wiring). Protocol'd modules are never retimed and now
  stay separate Verilog modules under `--retime`. `@ready_valid` and hierarchical solvers are refused.
- *Checked* in `simengine` over every `@valid` `sim-test` design (latency-insensitively: each output's sequence of
  valid beats) and in Verilator (`verilator-test/tests/valid-retiming`, unretimed and retimed, one harness); a
  valid delay one cycle short fails both.
- *Loose ends.* Without `--retiming-clock-period` each island gets its own minimum period, so islands are
  pipelined unevenly; a target should be the norm. A stateful `@valid` top's `island$$enable` freezes its
  accumulators but not pipelined islands, which is harmless while that port is tied high at the top (it is
  only ever driven low under coercion C, a `@ready_valid` island: step 1's second half). Nothing has met Vivado.

**2d step 1, second half built (2026-12-14): `@ready_valid` feed-forward islands.** `--retime` now accepts every
design. A coercion-B island's callee is retimed alone as above; its `IslandControlFunction` takes depth L and holds an
L-stage `valid` (and `last`) pipeline whose `enable` - every output has taken the head item, or there is none -
advances it, takes the inputs (`in_ready = all_valid && enable`), and, through an `island$$enable` port added to the
callee, holds every callee register: the stall-first decision. Following the 2d plan, the freeze is an explicit
netlist port (as 3c.3's), so `simengine` needs nothing new. Findings:

- *Multi-output islands needed one retimer fix.* With outputs at different depths the solver may leave registers on
  a virtual output edge, which `toModule` rejected; they are moved onto the shallow output's real edges
  (`Retimer.registersOffVirtualEdges`), delaying it to the island's one latency. A no-op wherever it used to succeed.
- *Coercion C stays combinational.* Its control learns what the `@valid` callee produced in the same cycle and
  stalls nothing inside it, so islands anywhere beneath a coercion-C callee are not retimed (logged). Pipelining
  them means stalling the callee's `valid` delay lines too: with step 2, which freezes state under C anyway.
  (Done in step 2, below.)
- *Cost, as expected:* the `enable` reaches every register of the island (`--max-fanout` marks the port), and
  `ready` crosses each island combinationally, so a chain of islands makes a long `ready` path - skid buffers'
  job later. In the unretimed corpus at a period of 5 (an add costing 5) only four fixtures pipeline at all, one
  cycle each; the dedicated designs cover depths 2 and 3 and a two-output island.
- *Checked* in `simengine` (each design run on its own with random gaps and back-pressure, sources holding items
  until taken, outputs' items compared) over every protocol'd `sim-test` design but `aes`, and in Verilator
  (`verilator-test/tests/ready-valid-retiming`, with a scoreboard and a hold check on every output). Callee
  registers not held, a pipeline one stage short, and inputs taken while stalled each fail the simulation tests;
  an island enable tied high fails the Verilator harness.

**Decided 2026-12-15, 2d step 2's shape** (the author agreeing to the plan as proposed):

- *A loop reuses step 1.* An accumulator's step is retimed alone as a feed-forward island (latency L) and the
  accumulator's own register closes the loop: L + 1 registers in the ring, II = L + 1. Pipelining a block of delay D
  at period P needs about ⌈D/P⌉ − 1 registers, so this is close to the best II. Rejected for now, as a later
  optimisation to measure on MD5/AES: retiming the whole loop (step, mux and state register together, k registers
  on the feedback edge), which can save a cycle but needs a loop-aware retiming path and latencies from solver lags.
- *Coercion C is pipelined in step 2 too*: its control advances the `@valid` callee on `enable`, and everything in the
  callee that holds a pipeline holds on `island$$enable`.
- *A module left combinational that misses a target clock is a warning* (a `@valid` loop's step until step 3 makes
  that an error, a stage, a combinator's predicate). Until now nothing said so.

**2d step 2 built (2026-12-15): loops under `@ready_valid`, and coercion C.**

- *Loops.* `IslandControlFunction`'s accumulator mode (the island names its step call): the builder routes the
  accumulator's `fire` (now `store`) and `last`, and a scan's output `last`, through the control - wires at depth 0,
  so default output is byte-identical. At depth L the control pipelines each item's valid, what it produces and its
  `last`; takes the inputs only into an empty pipeline (one item in flight); and raises `store` as the item leaves
  the head with every produced output taken, so the accumulator stores `next` then. The step's registers hold on the
  same `enable`. The compiler logs each loop's rate ("one item per 4 cycles") at info level; it is not yet in the
  timing report.
- *Contexts.* Built for one. More (`map_channels`, step 4) needs per-lane state - c registers and a mux, or C-slow's
  ring with a bypass carrying an idle slot's state - plus per-lane lifecycle flags and a slot counter. Nothing can
  produce c > 1 yet, so that code would have no test; it is step 4's first piece. *(Built in step 4's third part as
  lanes taking fixed turns at one shared step, each lane keeping its own control and accumulator: "lanes share F's
  loop step", below.)*
- *Coercion C.* `IslandRetimer` finds the `@valid` functions beneath a coercion that hold a pipeline (a delayed
  `valid`, a pipelined callee, or a callee that does), gives each an `island$$enable` if it has none, makes its
  `valid` delay lines `held` (shifting only on it), and wires every pipelined callee's and held callee's enable from
  the caller's. The coercion's control takes depth 1, meaning "the callee is pipelined": it advances the callee on
  `enable` (every produced output taken, or none) instead of on each item taken, and clears its done bits whenever the
  callee's frozen outputs change, which handles outputs arriving at different latencies.
- *Still combinational:* `@valid` loops (step 3), stage instantiations, and combinators' function arguments - the
  corpus's `encap` and `payload-xform` have a `trim_last` predicate of delay 34 at a period of 5, now warned about.
  That predicate sits inside a handshake primitive (`TrimLastFunction`), not an island over a call; pipelining such
  combinators is its own piece of work.
- *Checked* as step 1: the corpus (every protocol'd `sim-test` design but `aes`; at period 5 three loops pipeline,
  in `accumulators`, `seeded` and `payload-xform`, and `ready-valid-channels`' C callee) and a dedicated design (a
  scan, a fold and a standing scan over deep steps, a C callee with a pipelined map and a `@valid` fold), in
  `simengine` and in Verilator (`verilator-test/tests/ready-valid-loops`, every output against a software model).
  Storing at entry, taking items while one is in flight, unheld C delay lines and a C callee advancing only on items
  taken each fail the simulation tests; a C callee's or a loop step's enable tied high fails the Verilator harness.
  (Step 3 found the folds in these designs output 0 throughout - see below - so only the scans really checked them.)

**Decided 2026-12-15, 2d step 3's open points** (the author agreeing to the plan as proposed; the rest follows the
2026-12-14 decisions below):

- *Where a spacing may be written.* `@valid(k)` (k an integer literal from 1) and `@valid(*)` on a definition only. On
  a call-site coercion a spacing is an error: the annotation there only marks an island. A generic parameter as k
  (`@valid(n)`) is left for later.
- *Coercion C spaces by what the callee achieves, not by its declared k.* Since "exactly k" is unobservable, the
  declared k is only a bound; a `@ready_valid` caller holds `ready` low for II − 1 cycles after each item, where II
  is the callee's slowest loop (or `@valid` callee) - counting only cycles the callee is enabled.
- *The top-level k is printed by the CLI* when written (`@valid(k)` with k > 1, or `@valid(*)`), to the console only.
  Without `--retime` nothing is pipelined, so `@valid(*)` is 1.
- *`simengine` asserts only a declared `@valid(k)`*: it runs the unretimed design, where `*` is 1.

**2d step 3 built (2026-12-15): `@valid` spacing.**

- *Syntax and analyzer.* `protocolAnnotation` takes `(k)` or `(*)`; `Spacing` (`util/Protocol.kt`) is `Fixed(k)` or
  `Free`. Resolver errors: k outside 1..65536, a spacing on anything but `@valid`, a spacing on a call. Builder error:
  a `@valid(k′)` function calling a `@valid(k)` one with k′ < k, both written (`SpacingTooClose`). Every netlist
  module carries its declared spacing (`Module.spacing`, copied by every module copy), so the compiler and
  `simengine` can read it.
- *`@valid` loops* reuse steps 1 and 2: a `@valid` accumulator island's `ValidDelayFunction` now names its step and
  delays the entering item's `last` (accumulator mode), so the accumulator stores - and a fold or scan's `final` is
  produced - as the item leaves the step. Wires at depth 0: default output is byte-identical.
- *Spacing in the compiler* (`IslandRetimer.resolveSpacings`). A function's *achieved* II is its slowest loop's
  L + 1 or its `@valid` callees' achieved II; its *requirement* is its slowest loop or its callees' k (declared, or
  chosen for `*`). `@valid(k)` needs requirement ≤ k, else the too-slow-loop error (`SpacingException`, "the loop over
  STEP in F takes 3 cycles per item at clock period 5, but F is @valid(2) - make F @ready_valid, shorten STEP,
  lengthen the clock period, or declare @valid(3) (or @valid(*))"), or a callee's chosen k too large; plain `@valid`
  is k = 1, so step 2's warning is now this error for `@valid` loops. `@valid(*)` takes its requirement
  (`Spacing.Chosen`).
- *No target clock, nothing too slow.* Without `--retiming-clock-period` each island retimes to its own minimum
  period, which would push every `@valid` loop past k = 1 and make the error fire with no period to blame. So a step
  that would exceed its loop's declared spacing stays combinational, as before 2d (logged); `@valid(*)` still
  pipelines.
- *Coercion C over a spaced callee*: its control (`IslandControlFunction.spacing`) keeps a shift register of the last
  II − 1 enabled cycles' takes, takes an item only when it is clear, and drives the callee's valids itself
  (`callee_valid` = the input's valid and clear). Not `in_ready`: that depends on what the callee produces, and a
  callee with a combinational valid path would close a loop.
- *Contract checks.* `simengine` rejects (`SimulationAssertionError`) an item closer than a top-level `@valid(k)`
  allows. The CLI prints e.g. "test is @valid(*), chosen 4: its inputs must be at least 4 cycles apart".
- *Corpus at a period of 5:* `accumulators-valid` and `nested-streams` now fail with the spacing error (a plain
  `@valid` loop needing 2 cycles per item), as intended; they need `@valid(2)` or `@valid(*)` to retime at 5.
- *A finding about the tests themselves.* The step-2 and step-3 fold step, `((b + a) + a) ^ b`, maps a zero seed to
  zero, so every fold over it output 0 forever, and a broken fold matched a working one: an unspaced coercion C
  passed `ready-valid-loops`. The step is now `((b + a) + b) ^ a`, and the dedicated tests require every output to
  carry more than one distinct item.
- *Checked* in `simengine` (`IslandRetimingTest`: a `@valid(4)` design, a `@ready_valid` one over `@valid(*)` callees,
  spaced inputs for a spaced top, the errors, the no-target case, the assertion) and in Verilator
  (`verilator-test/tests/valid-spacing`, a `@valid(4)` top driven 4+ cycles apart; `ready-valid-loops`, now with a
  spaced coercion C). Coercion C unspaced, a callee seeing items the gap holds back, a gap counting frozen cycles,
  a `@valid` loop storing or producing on the entering `last`, and `@valid(*)` ignoring its callees each fail the
  simulation tests; coercion C unspaced fails the Verilator harness.
- *Not built:* spending spare cycles on area, a generic k, stage combinators, `map_channels` (step 4).

**2d measured on the netfpga apps (2026-12-15).** Steps 1-3 on the nine protocol'd `netfpga/src/layer2-*` apps,
`--retime netfpga/delay.yaml` at 10 ns (and 5 ns), before step 4. Model numbers and `simengine` only - no Vivado.

| app | kind | latency / II at 10 ns | register bits, unretimed → retimed |
|---|---|---|---|
| layer2-md5 | feed-forward | latency 168 | 0 → 255,664 |
| layer2-aes | feed-forward | latency 28 | 0 → 83,384 |
| layer2-crc32 | feed-forward | latency 144 | 0 → 67,607 |
| layer2-aes-ctr | loop (scan) | II 30 | 132 → 101,202 |
| layer2-regex | loop | II 52 | 7 → 8,749 |
| layer2-bloom-filter / -cms | loop (scan) | II 165 | 259 → 732,213 / 907,904 |
| layer2-md5-stream-simple | loop (fold) | II 169 | 450 → 534,299 |
| layer2-md5-stream | loop (fold_with_last) | II 169 | not simulated |

- *Behaviour holds.* Every app compiles (no spacing error, no warning). Eight were run retimed against unretimed in
  `simengine` on their `test.properties` packets plus random ones, with random input gaps and output back-pressure:
  identical output beats. `layer2-md5-stream` was stopped after hours; its one new feature, a pipelined
  `fold_with_last`, is now in `IslandRetimingTest`'s step-2 and step-3 designs instead.
- *A bug, fixed.* The pipelined accumulator control tested "pipeline empty" as an OR over all L stage valids, built
  as a chain: 661 model-ns in front of `ready` for bloom's L = 164, around a step pipelined to 10. Coercion C's gap
  (step 3) had the same shape. One item is in flight either way, so each is now one `busy` register (control
  paths 36-40).
- *The delay model dominates everything above.* It sums per-operator register-to-register measurements (`todo.md`);
  on these kernels that over-counts by **7-10×**: AES 243 model-ns against 23 ns on the board, MD5 1541 against a
  213 ns clock (the board's slowest, so the true figure is lower still). Every latency, II and register count in the
  table is that much too large. Fixing the model (a combinational delay per operator plus one register overhead per
  path, which needs the Vivado probe rerun) comes before any of these numbers mean anything absolute. *(Done 2026-12-17:
  timing-optimizations.md, "the delay model, remeasured"; the table above is the old model's.)*
- *Feed-forward kernels gain as intended*: one beat per cycle at the target clock, where unretimed MD5 takes one per
  213 ns. *Loops cannot*: II ≈ the loop's delay / period + 1, so per beat a retimed loop is no faster than the
  unretimed one at its slow clock (MD5-stream: 169 × 10 ns, with an accurate model about 22-25 × 10 ns, against
  213 ns) - what retiming buys a loop is running in the system clock domain, not throughput. Throughput needs more
  chains in flight: `map_channels` (step 4) or the loop transforms.
- *Option (b), retiming the whole loop, is not worth building*: with II = L + 1 and L ≈ D / P it saves at most one
  cycle per item - under 1% for MD5-stream.
- *Cost.* Pipelining wide state deep is expensive (bloom/CMS carry their whole filter or sketch through 164 stages);
  even at the corrected depth that is ~100k bits. Loops do not need a deep pipeline at all to reach their II - one
  item is in flight - so folding the step (step 2's "spend spare cycles on area") would cut this, if it is ever
  needed.
- *What is still over 10 ns in the model:* the `ready` path into a top-level control (24: six 1-bit gates at 4 each,
  a model artefact like the control's 36-40 - in LUTs these are two or three levels); and every stalled pipeline at
  11, the hold mux added after retiming targeted 10. Vivado should map `enable ? next : current` onto the
  flip-flop's clock enable, making that mux free; if it does not, stalled modules should be retimed against the
  period minus the mux.
- *Tooling limits found.* `--timing-report` runs out of memory on retimed `layer2-md5-stream` (`TimingAnalysis`'s loop
  search on 168-stage pipelines). `simengine` is 50-130× slower on the retimed netlists (13-102 minutes an app), so
  this check is not a regular test.

**2d remeasured with the new delay model (2026-12-17).** The same nine apps, `--retime netfpga/delay.yaml` at 10 ns,
the model now remeasured on the SUME and calibrated against Vivado (timing-optimizations.md, "the delay model,
remeasured"; margin 1.35). Same harness as above: `simengine`, retimed against unretimed, on each app's
`test.properties` packets plus a random one, with random input gaps and output back-pressure.

| app | kind | latency / II at 10 ns (old model) | register bits, unretimed → retimed (old model) |
|---|---|---|---|
| layer2-md5 | feed-forward | latency 27 (168) | 0 → 40,054 (255,664) |
| layer2-aes | feed-forward | latency 2 (28) | 0 → 6,340 (83,384) |
| layer2-crc32 | feed-forward | latency 13 (144) | 0 → 6,295 (67,607) |
| layer2-aes-ctr | loop (scan) | II 3 (30) | 132 → 7,505 (101,202) |
| layer2-regex | loop | II 2 (52) | 7 → 100 (8,749) |
| layer2-bloom-filter / -cms | loop (scan) | II 28 (165) | 259 → 115,144 / 142,241 (732,213 / 907,904) |
| layer2-md5-stream-simple | loop (fold) | II 28 (169) | 450 → 84,160 (534,299) |
| layer2-md5-stream | loop (fold_with_last) | II 28 (169) | 738 → 201,251 (not simulated) |

- *Behaviour holds* for all nine, `layer2-md5-stream` included this time (17 minutes, against hours before: far
  fewer registers to simulate).
- *Everything is 5-25× smaller*, as the old model's over-count predicted. Loops still gain no throughput: MD5-stream
  is 28 cycles × 10 ns = 280 ns per beat against 213 ns at its unretimed board clock - retiming buys the system clock
  domain, not throughput, which still needs `map_channels`.
- *At 5 ns* every app but `layer2-bloom-filter` compiles (`aes-ctr` II 6, `md5` latency 64, `md5-stream` II 65,
  `cms` II 63); bloom-filter's 256-output demux alone needs 4.0 × 1.35 + 0.56 ≈ 6 ns, and one operator cannot be split.
- *Still pessimistic where logic is linear*: CRC32's 13 stages and the bloom / CMS hashes' 28 sum XOR chains that
  Vivado collapses (todo.md, "Collapse linear (XOR) logic before retiming"). Model numbers only - no Vivado runs of
  these apps yet, and the margin rests on AES alone. *(2026-12-18: `--collapse-xor` takes `layer2-crc32` to latency 0
  and `layer2-aes` to 1; bloom's and CMS's paths turned out to be adds, not XOR chains, so they barely move -
  timing-optimizations.md, "Built 2026-12-18: collapsing linear (XOR) logic".)*

**Logic that needed latency, tested (2026-12-17).** todo.md's "Waiting on 2d" listed two pieces nothing could observe
while everything was combinational. `IslandRetimingTest` now runs each with pipelined functions; one held, two bugs
were found and fixed (the author agreeing to both fixes).

- *`map_stages` gating each call's `ready` by its stage: correct, and retiming was not what it waited for.* An
  island says `ready` only when offered an item (`in_ready = valid && enable`), so an inactive stage's island never
  says it, pipelined or not. What needs the gating is a stage whose `ready` does not wait for `valid` - a `buffer`
  with room - which existed before 2d. Tested by a buffered header stage against the same design unbuffered; it fails
  with the gating removed.
- *Bug: `map_lifecycles` routed the outer `last` around its function as a wire.* Over `stream(stream(beat))` the
  output's outer flag was whatever was at the input that cycle - right only if the function took no time. A pipelined
  function (or a `buffer` inside one, with no retiming at all) gave the wrong flag; the data was right. *Fix:* a
  `LifecycleFlagQueueFunction` - one flag pushed as each inner lifecycle enters the function, popped as the lifecycle
  made from it leaves; empty, a pop takes the flag pushed that cycle, so at capacity 0 it is the old wire. Under
  `@ready_valid` the function's input waits while the queue is full, so any capacity is correct (1 unretimed; island
  retiming sizes it to the function's latency + 1, for throughput). Under `@valid`, which cannot wait, island retiming
  sizes it to every lifecycle in flight; the simulator asserts it never overflows. *Limit:* a function ending an output
  lifecycle before its input one ends (a `take_front`) cannot know the outer flag yet; the wire got that wrong too, and
  the simulator now says so.
- *Bug: `@valid` `map_stages` merged stages of different latencies out of order* - the constraint 3d recorded ("2d
  must equalise them") had not been built. A header stage pipelined four deep and a body stage not at all sent body
  beats out before their header. *Fix:* each stage's output (valid, flags, data) passes through a
  `StageDelayFunction`, which island retiming sets to the slowest stage's latency less its own. Under `@ready_valid`
  the output tracker already makes the faster stage wait.
- *How the compiler knows a function's latency.* `ValidLatency` follows `valid` forward through delay lines, island
  controls, buffers and calls once their depths are set - exact under `@valid`, an unstalled item's under
  `@ready_valid`. `IslandRetimer.sizeLatencyControl` runs it after lanes are shared, callees first; in a function a
  coercion C freezes, the queue and delays move only on its `island$$enable` (both tested, and both tests fail
  without it).
- *Output changes.* Only designs using `map_lifecycles` over a `stream` or `@valid` `map_stages`: unretimed, a
  `@ready_valid` lift now holds one flag where it had a wire; a `@valid` one, and `map_stages`, add only nodes that
  lower to wires (the `nested-streams` and `stages-valid` fixtures' Verilog is identical but for node numbering;
  `gapl-example` and the netfpga apps are byte-identical).

**`buffer_ram`, built (2026-12-18).** A lane holding a whole packet needs a RAM, not registers: at 9 KB frames and
c ≈ 10 lanes, register `buffer`s would need more flip-flops than the SUME's FPGA has. The author chose an explicit
combinator over the compiler switching on size.

- *Meaning.* `buffer_ram(D, n)` is `buffer(D, n)` - n items, each item's data and flags together, `@ready_valid` only,
  never marked - held in a RAM. `buffer` is unchanged (registers, n one-entry stages).
- *Built from a memory primitive.* `RamFifoFunction` (a handshake primitive like the rest) lowers to binary read and
  write pointers, a count, and a `MemoryFunction`: one write port, one read port whose data is registered, the form
  block RAM needs. The memory's read register is the FIFO's head, so an item is offered two cycles after it is taken
  whatever n (a register `buffer`, a chain of n stages, takes n); `in_ready` comes from registers alone (the count),
  so there is no path from `out_ready` to `in_ready`; one item a cycle needs n ≥ 3. `MemoryFunction` is the one
  primitive lowering leaves that is not a gate or a register: Verilog gets an array and one `always` block, the
  simulator keeps the words as state, and timing analysis treats it as a register. It follows the implicit `enable`;
  its contents are never reset. No GAPL syntax reaches it yet - it is shaped to become the user-facing memory primitive later.
- *Verified.* A `buffer-ram` fixture (sim-test, and Verilator unretimed and retimed): a 64-item buffer carrying packets,
  a 1-item one before a `map`, and a 5-item one feeding a 3-item one, under random gaps and long spells of heavy
  back-pressure; with nothing leaving, each takes exactly n items; with no gaps, the 64- and 5-then-3-item ones pass
  one item a cycle. Four mutants of the lowering (one more item let in, the head not refilled as it leaves, the head
  not cleared, the count ignoring the head) each fail the simulator test. Vivado 2020.1 on the SUME's part maps a
  2048-item buffer of 65-bit items to 4 RAMB36 and a 32-item one of 8 bits to 8 LUTs of distributed RAM, 60
  flip-flops in all (registers would need about 133,000). Default output is unchanged.
- *Not yet.* Block RAM's own output register (Vivado notes the read path would be faster with it) would add a cycle;
  worth measuring once a lane's timing shows it.

**Decided 2026-12-14: the spacing number is a bound, not an exact rate.** "Retiming" here covers the whole family
built on it (pipelining, C-slowing, folding, unfolding; Parhi's *high-level transformations*). Write II for the
cycles between items an implementation can accept.

- *One contract, two sides.* A spacing of k means the implementation may take **up to** k cycles per item
  (II ≤ k), and the caller must keep items at least k cycles apart. They are one statement: a slower
  implementation is legal only because the producer promises not to send faster, and `@valid` cannot refuse.
- *"Exactly k" was considered and is not a separate meaning.* Under `@valid` it is unobservable: inputs never
  come faster than k, and each output follows its input by a fixed latency, so output timing depends on input
  timing, not on II. An II-2 and an II-4 implementation fed every 4 cycles produce identical outputs.
- *Using the slack is a separate setting.* When the clock needs II 2 and the bound allows 4, the compiler may
  take II 2 (margin) or spend the spare cycles on area (folding, sharing, narrower datapaths). That is an
  optimisation goal, not a contract: a compiler flag for now, perhaps a per-function annotation later. **Default:
  the smallest II that meets the clock**, the closest to today's behaviour.
- *The bound says nothing about latency.* Retiming adds pipeline depth freely; a latency bound, if a design ever
  needs one, is a separate thing.
- *`@ready_valid` takes no number (decided 2026-12-14; revisit if needed).* No contract is needed for correctness,
  and the compiler chooses the rate freely, as HLS does. A ceiling ("reach II ≤ k or fail") would be a performance
  assertion, useful exactly where `@valid(k)` is unavailable: functions with joins, buffers, item-creating
  combinators or several inputs, such as `md5-stream`, which at 5 ns would silently compile to about one beat in
  230. Not added, because line rate is a whole-kernel requirement (the top-level rate printed on every compile, or
  later a flag such as `--max-interval k`, covers it), and below the top level a `@ready_valid` function's
  throughput is data-dependent, so only per-loop II is checkable. The area-target reading ("use II = k") has no
  use yet.

**Decided 2026-12-14: `@valid(k)`, `@valid(*)`, and how a chosen spacing propagates.**

- *Syntax.* `@valid(k)`: the compiler may cut the function's throughput to one item per k cycles and no further.
  `@valid` alone means `@valid(1)`, which is also what "no promise from the producer" means: items may come every
  cycle. Writing `@valid(1)` is allowed. Rejected: `@valid(1 per 4)` (a keyword for windows we have deferred), a
  separate annotation, and the datatype (layer 2, compared by equality).
- *`@valid(*)`: no limit.* The compiler picks the smallest k that meets the clock, and that k becomes the function's
  requirement on its callers. A function without a loop picks 1, so `*` costs nothing where it is not needed.
- *How a chosen k propagates*, like an inferred type:

  | caller | what happens |
  |---|---|
  | `@ready_valid` | nothing to write: the island holds `ready` low for k − 1 cycles after each item |
  | `@valid(k′)` | checked: k′ ≥ k, else an error naming the callee and its k |
  | `@valid(*)` | its own k is the largest of what it needs and what its callees chose, and passes upward |
  | the top level | the chosen k is a requirement on the environment |

- *The top-level k is printed on every compile*, not only in the timing report, and `simengine` asserts it: with
  `@valid(*)` at the top, a new clock or delay model silently changes what the environment must guarantee. A fixed
  `@valid(k)` there is the safer habit.
- *No whole-design mode.* A flag making every `@valid` mean `@valid(*)` was rejected: every function's requirement
  would then be the compiler's choice, landing on the environment with nothing in the source to show it.
- *Spending spare cycles on area applies only to an explicit k.* Under `@valid(*)` there are none, and the compiler
  could otherwise slow a function down without limit; `*` always takes the smallest k that meets the clock.

**Decided 2026-12-14: running independent streams at once is a multi-stream `map`, not an interleaved datatype.**
Settled before 2d's loop path because C-slow shapes it: contexts are what the accumulator, `valid` delay lines and
done bits must hold, and slowing a loop to one item per k cycles is C-slow with one context used.

- *The need.* C-slow by c makes a stateful loop (a `fold`) serve c independent streams, one beat from each in turn.
  Independence is already visible (`scan`, `fold` and `fold_with_last` restart every lifecycle; `standing_scan` does
  not), but nothing grants permission to share one implementation among several streams, and nothing describes
  input that arrives interleaved.
- *Chosen: `map_channels`, taking c channels and returning c, applying F to each independently.* The `map` family
  by what it maps over (`map` beats, `map_lifecycles` lifecycles, `map_stages` stages); `share`, `parallel` and
  `replicate` (a stdlib name) rejected. It
  **means c independent copies of F**; C-slow is only how the compiler builds it, so there is no new semantics, the
  type checks are F's own, and `simengine` simulates c instances (C-slow exists only after retiming). The compiler
  picks C-slow, replication or a mix. Its implementation is 2d's context machinery plus a round-robin scheduler and a
  per-lane output demux.
- *Lanes and slots.* If F's loop needs k registers to meet the clock, the loop gets max(c, k) slots. With c < k,
  k − c slots per round are idle (correct, since an empty slot is a lane with nothing on its turn); with c ≥ k every
  slot is used and the loop carries more registers than timing needs. So each lane's turn comes every **max(c, k)**
  cycles: under `@valid` its inputs need `@valid(max(c, k))`, which `@valid(*)` infers and an explicit smaller k′
  fails; under `@ready_valid` the scheduler holds a lane's `ready` low between its turns. Idle slots are nearly free
  throughput (the loop's registers exist either way; raising c costs only per-lane state), so the compiler reports
  them ("3 lanes leave 2 of 5 slots idle"), without an error.
- *It composes to cover the other cases.* Packets arriving one after another: a combinator handing lifecycles out
  round-robin to c channels, the multi-stream `map`, an in-order collector (the split / merge duals under "Rate
  contracts"). Input already interleaved: `deinterleave` into c channels, the map, `interleave`; these two are
  cycle-based, so `@valid`-only, and next to a C-slowed F the compiler can fuse all three into one pipeline with no
  buffers.
- *Limitation.* GAPL has no vectors of channels, so c is fixed at the call site (`a, b, c, d => …(F) => w, x, y,
  z`, as `zip` and generated joins already are); a function generic over c cannot declare c channel ports. Channel
  vectors would be the fix, much smaller than an interleaved datatype. *(2026-12-16: superseded - channel arrays,
  below, are step 4's first piece and `map_channels` takes one.)*
- *Rejected for now: `interleaved(c, D)`*, a datatype for c channels taking turns beat by beat. Roughly a 3c-sized
  stage: every position-tracking combinator (stage trackers, `in_lifecycle`, coverage, runt checks) made lane-aware
  or made to reject it, plus `simengine`, `simgen` and the harnesses. Worse, "beat j belongs to lane j mod c" is a
  property of cycles: it survives retiming under `@valid`'s fixed latency, but under `@ready_valid` a `buffer`
  holding a beat one cycle longer would move it to another lane. Fixing that needs a lane tag on every beat, which
  is keyed state (CMS's per-flow counters), a separate and harder problem. Revisit if a real source of interleaved
  data appears and `deinterleave` is not enough.

**Decided 2026-12-14: on one merged stream, parallelism is written `dispatch → map_channels → collect`.**

- *Why not lanes per port.* The NetFPGA's four ports are merged by the arbiter, and a packet's egress port need not
  be its ingress port, so `map_channels` over the ports would leave two lanes contending for one output. Ports are
  where packets enter and leave; packets (or flows) are what is independent. As in the reference switch (and
  FlowBlaze, built on it): merge at ingress, process, route by egress port into per-port buffers.
- *`dispatch` and `collect` are user-facing combinators* around `map_channels`: `dispatch` turns one channel into c,
  a whole lifecycle at a time (switching only at `last`); `collect` turns c back into one. Their policies are
  parameters: `dispatch` in turn, to the least-loaded lane, or by key (a flow hash); `collect` in input order or as
  lifecycles finish. In turn for both keeps order with no bookkeeping; least-loaded dispatch with in-order collect
  needs `collect` to read the order `dispatch` chose. Design still open, including whether buffering lives in them
  or in explicit `buffer(n)`s. *(Settled 2026-12-16 for in-turn: "`dispatch` and `collect`", below; lanes keep the
  input's datatype.)*
- *Rejected: `map_lifecycles(D, F, c)`*, a count on `map_lifecycles` with dispatch, buffers and collect built
  inside. A mapping combinator's function argument describes one item, and this form hides that c lifecycles run
  in one shared, C-slowed F; the parallel structure should be visible.
- *Collecting as lifecycles finish makes output order depend on timing*: retiming changes latency, so unretimed
  `simengine` and hardware could legitimately differ, and tests would compare per flow, not whole streams. The first
  time GAPL's output would not be fixed by its input; its own decision when a design needs it (FlowBlaze-style
  per-flow state: dispatch by flow hash, each lane owning its flows, merged as they finish).
- *Where it pays.* Chained work per packet (MD5, SHA, CBC/CFB/OFB encryption): packets in flight ≈ k (the loop's
  cycles per beat), buffers ≈ k × the maximum packet, doubled for slack, at each end whose output is whole packets.
  Parallel modes (CTR, GCM, CBC decryption) are plain pipelining, with no dispatch or buffers; GCM's GHASH loop
  takes look-ahead. Worked through in `timing-optimizations.md`.

**Decided 2026-12-16: channel arrays, with the dimension on the name.** Step 4 first adds arrays of ports, so that c
channels are one port and a function can be generic over c; `map_channels` takes them instead of a parameter-
dependent port count.

- *The dimension goes on the name*, as a Verilog unpacked array: `i[c]: stream(word)` is c channels, each with its
  own handshake; `i: word[4]` keeps its meaning, one channel of four-word beats. Putting it on the type
  (`stream(word)[c]`) was rejected: one character's placement from `stream(word[c])`, the opposite meaning, and a
  bare interface would need `single(word)[c]`. The same on `declare`: `declare lanes[2]: stream(word)`.
- *At use sites, vector accessors are reused*: `i[0]` is a channel, `i[1:2]` a sub-array, and a whole array is one
  position in a group (`i => map_channels(per_packet()) => o`, c read from the arrays). What `[k]` selects follows
  from the declaration; a stream channel cannot be indexed today, so the only overlap is an array of single-beat
  vector channels, where the channel index comes first (`i[1][3]`, beat element 3 of channel 1, Verilog's unpacked
  then packed). Indices are static; choosing a channel at run time is `dispatch` / `collect`'s.
- *A group never fills an array port*: `a, b, c => map_channels(F)` is an error, as a group does not fill a vector
  port today. The array is declared and wired element by element (`a => lanes[0];`), every element under the
  ordinary channel rules. An array literal (`[a, b, c]`) can come later if that proves tedious.
- *(2026-12-17: these built-ins become one family of splits and joins, "variable port counts live only in a family
  of splits and joins".)* *Port counts that vary with a parameter* exist today only in built-ins - `fork_eager(T, n)` / `fork_lazy(T, n)`
  (n outputs), `split(D)` / `concat(D)` (one channel per stage) - and they move onto arrays: a fork returns `o[n]`.
  *(Built 2026-12-17: "Forks give an array", below.)*
  A user function cannot have one, and with arrays never needs to.

**Channel arrays built (2026-12-16).** As decided above. The builder expands an array into c ordinary ports or
nodes, `i$0` … `i$(c-1)`, each with its own handshake (`i$0$$valid`), so transformers, `simengine`, retiming and
Verilog see ordinary ports; diagnostics show `i[0]`, `simgen` `i_0`. A size is a static expression, 1 to 65536, so a
function can be generic over c (`lanes(c: integer) i[c]: …`). Group positions carry a shape (one channel, or an array
of n), and a connection's sides must match: `ArrayShapeMismatch` for a group into an array port or arrays of two
sizes; `ArrayIndexOutOfRange`, `ArrayNeedsIndex` (`a.x` on an array), `InvalidArraySize`, and `ArrayOfCalls` for
`declare f[2]: g()`. Checked by `ChannelArrayDiagnosticsTest` and `sim-test/tests/channel-arrays` (random gaps and
back-pressure per element).

- *Limits, for now.* A `@valid` function still takes at most one input port, so under `@valid` an input array can
  only be of one; `@valid` lanes (step 4's fourth part) revisit that. *(Done: an array is one input position, below.)* A declared call referenced by name exposes
  only its first port, as before, so a call with array ports is wired in the expression that makes it. Forks,
  `split` and `concat` keep their per-channel ports until they move onto arrays.

**`map_channels` built by copying F (2026-12-16, step 4's second part).** `x => map_channels(F) => y, z`: c is the
size of the array wired in (the builder hands each group the positions of the one before it), and the call is c
ordinary calls of F, one per lane, so every lane is a copy - the combinator's meaning, with nothing shared yet. F takes
one channel and has no array ports; each of its outputs becomes an array of c. F may have any protocol at or below
the caller's, coerced by a mark on the argument as for `map_lifecycles`. Retiming needs nothing new: each copy is an
ordinary call, and its islands retime as any call's. Checked by `ChannelArrayDiagnosticsTest` (count from the array,
output order, one input, no array ports) and `sim-test/tests/map-channels` (a per-packet `fold` over three stream
lanes and a coerced `@pure` F over two, random gaps and back-pressure per lane; crossing two lanes fails it), which
the compiler's corpus test also runs retimed.

- *Not yet:* `map_channels` must be wired from one array (`x => map_channels(F)`), not stand first in an expression
  or share its group; sharing F's loop among the lanes is the third part.

**Lanes share F's loop step (2026-12-16, step 4's third part).** Under `--retime`, after every island has its
latency, `LaneSharing` (run by `IslandRetimer`) looks at each `map_channels` call's lanes - the builder records them
as `Module.channelLanes`, metadata every module copy carries. If F holds a pipelined loop directly (an accumulator's
`IslandControlFunction` over a step call, depth L > 0), the c calls are inlined into the caller and one step is kept:

- *Turns.* A `LaneScheduleFunction` (a one-hot ring) grants the lanes one cycle each every P = max(c, L + 1) cycles,
  and gives the granted lane's number to a multiplexer per step input. L + 1 so a lane's item has left before its next
  turn - one item per lane in flight with no busy bit; c so every lane gets one. With c <= L + 1 no lane is slower
  than its own copy would be; with more, each lane gets one item per c cycles instead of L + 1, and the step is busy
  every cycle.
- *Lane controls.* Each lane's control becomes a `lane` one: its item enters only on a grant, the pipeline never
  stalls (`enable` is 1, the shared step's `island$$enable` with it), and as the item leaves the step's outputs are
  held in that lane's own registers, offered from then on by a pending bit per output. The accumulator takes the
  step's outputs directly, storing in that very cycle; a scan's output `last` (the control's accumulator `last`) is
  held like the outputs. The lane's next item waits until nothing is pending, or what is, is taken that cycle -
  without that, a lane at one item per turn would lose every other turn.
- *No head-of-line blocking.* A lane whose result is not taken skips its turns; the step keeps serving the others.
  Stalling the shared step instead would let one lane's consumer hold up every lane - and deadlock a consumer that
  joins two lanes' results, one waiting on the other's item stuck behind it.
- *Everything else in F is copied per lane* (accumulator, seed, control), as inlining does; F's module goes once
  nothing calls it. A lane group whose F has no pipelined loop directly in it stays c calls (logged at info level).

Checked by `IslandRetimingTest` ("map_channels' lanes share their loop's pipelined step"): folds with an idle slot
(c = 2, L = 2) and with c > L + 1 (c = 5), a two-output scan over three lanes (L = 3), `fold_with_last`,
`standing_scan` (L = 1, P = 2), and two lanes' results joined by one consumer - one step per group, F inlined away,
the schedules' periods, and behaviour against the unretimed design with random gaps and back-pressure. Mutations
caught: grants ignored, a lane firing while its result waits, crossed multiplexer inputs, the accumulator fed the held
outputs, a period below L + 1, and a scan's `last` not held. On that design (16 lanes in 6 groups, period 5 ns) sharing
takes register bits from 1,727 to 1,243 and adders from 36 to 14. `verilator-test/tests/map-channels-lanes` does the
same in hardware: three fold lanes taking turns every 3 cycles and two scan lanes every 4, one slot idle.

- *Not yet:* `@valid` lanes (F's loop under `@valid` is a `ValidDelayFunction`, and `@valid` functions take one
  input) *(built next, below)*; a loop inside a call F makes, rather than in F itself; turns given by demand rather than fixed slots (a
  lane with nothing to do still holds its slot); the timing report showing turns.

**Decided 2026-12-16: `@valid` lanes (step 4's fourth part).**

- *An array is one input position under `@valid`.* A `@valid` function, or a call in a `@valid` body, takes at most one
  input position - one channel or one array - instead of one port. The elements of an array are separate channels and
  are never joined (the per-call no-join check still holds for each), so the rule's reason - nothing can hold one
  channel while another catches up - does not apply between them.
- *Sharing a `@valid` loop's step needs fixed latency.* Under `@valid` a lane cannot wait for its turn by holding
  `ready` low: its item arrives when it arrives. Each lane's items must be at least P = max(c, L + 1) apart (the rate
  limit); an item is held until its lane's turn (at most one waits, given the rate limit), and its result until a
  fixed L + P - 1 cycles after it arrived. The wait depends on when the item arrives - `@valid(k)` is a minimum gap,
  not a phase - so without re-aligning the results, a lane's outputs could come closer together than its inputs
  (c = 3, L = 2, k = 4: items at cycles 3 and 7 enter at 4 and 7, results at 6 and 9, only 3 apart).
- *`@valid(*)` raises its spacing to share.* Where the lanes' spacing comes from a `@valid(*)`, it is chosen at least
  P, so the lanes share one step at one item per P cycles each rather than keeping c copies at one per L + 1: area
  over throughput, chosen silently. A declared `@valid(k)` is never changed: its lanes share if k >= P and stay
  copies otherwise. The alternative - share only where the spacing already allows it, leaving a `@valid(5)` to ask
  for the trade explicitly - was considered and not taken.

**`@valid` lanes built (2026-12-16, step 4's fourth part).** As decided above.

- *The rule.* `NodeBuilder.validateInputCount` counts declared input ports (an array is one), and a call in a `@valid`
  body (`validateNoJoin`) counts its callee's input positions - unless the call is an island: a `@pure` callee takes
  all its inputs at once, so an island over one with an array input joins its elements. Joining two elements
  (`i[0], i[1] => sum()@valid`) is `JoinInValidFunction` as before.
- *Planning.* `LaneSharing.validLanes` runs in `IslandRetimer` once loop depths are set and before spacings are chosen:
  a `@valid` caller's lane group whose F holds a pipelined `@valid` loop (an accumulator's `ValidDelayFunction`, not
  held) is shared if its caller's spacing can be at least P - a `@valid(k)` with k >= P, or a `@valid(*)` with no
  smaller `@valid(k)` above it through `@valid(*)` callers (raising it would break that caller). A shared group adds a
  loop of interval P to its caller, which is how a `@valid(*)` comes to choose at least P. Not beneath coercion C,
  whose stalls the shared step would have to take (`held` delay lines): those lanes stay copies, logged at info level.
- *Lane delays.* Each lane's `ValidDelayFunction` becomes a `lane` one with the turns' `period`: `waiting` is set by an
  item arriving off its turn and cleared by the turn; the item enters on the turn, arriving or waiting; the pipeline
  of what entered raises `store` (and the item's `last`) as it leaves the step, when the accumulator stores; and its
  ordinary outputs, `valid` and the item's `last`, come a fixed L + P cycles after the item arrived - P, not P - 1, as a
  result stored in the last cycle allowed is in its hold register only the cycle after. Things feeding the
  accumulator are moved to the `store` side, looking through AND gates: a stateful `@valid` function's accumulator
  fires on `valid` and its `island$$enable`.
- *Step inputs.* What the item brings (its beat, its `last`) is held in the lane's registers from its arrival and read
  from there while it waits; the accumulator's state is read live as the item enters, since the lane's last item may
  store after this one arrived but always before it enters. Results are held from `store` until offered, as under
  `@ready_valid`.

Checked by `IslandRetimingTest` ("@valid lanes share their loop's step", "a declared @valid(k) is never raised"): under
`@valid(*)` a five-lane fold group raises the spacing to 5, so the other groups (three- and two-lane folds, a two-lane
scan with its `last`, `fold_with_last`) see items at every phase of their turns; under `@valid(4)` three lanes share
and five inside a `@valid(*)` function beneath it stay copies; behaviour against unretimed throughout. Mutations caught:
a waiting item's inputs read live, the state held from arrival, results offered a cycle early, the accumulator storing
when the result is offered, items entering only as they arrive, the entering `last` read live, the `@valid(*)` not
raised. `ChannelArrayDiagnosticsTest` covers the rule; `verilator-test/tests/map-channels-valid-lanes` checks it in
hardware (four fold lanes and two scan lanes, every 4 cycles, items 4 or more apart at random phases).

On the first test's design (12 lanes in 4 groups, period 5 ns) sharing takes register bits from 1,322 to 1,236 and
adders from 26 to 9, but multiplexer input bits from 1,320 to 3,126: each lane's held inputs, the choice between held
and live, and the lane multiplexers. A smaller win than under `@ready_valid` (1,727 to 1,243 registers there), since
every lane pays for holding its item; it grows with the step's size, which these small steps understate.

- *Not yet:* lanes beneath coercion C (the schedule, the lane delays and the holds would all have to freeze on
  `island$$enable`); the rest of part 3's list.

**Decided 2026-12-16: `dispatch` and `collect` (step 4's fifth part).** In-turn only, around `map_channels`. *(Revised
the same day from lanes of one lifecycle's datatype; see the last two bullets. Renamed 2026-12-17 to
`split_lifecycles` / `join_lifecycles`: "variable port counts live only in a family of splits and joins", below.)*

```
@ready_valid function lane() i: infinite(stream(axi_beat)) => o: infinite(stream(axi_beat)) {
    i => buffer(...) => map_lifecycles(infinite(stream(axi_beat)), per_packet()) => o;
}
...
i => dispatch(infinite(stream(axi_beat)), 8) => declare l[8]: infinite(stream(axi_beat));
l => map_channels(lane()) => declare r[8]: infinite(stream(axi_beat));
r => collect(infinite(stream(axi_beat))) => o;
```

- *A lane has the input's datatype, and keeps step with it.* Over a top-level D (`stream(word)`, repetition
  implicit), each D lifecycle goes whole to one lane - a demultiplexer, one lifecycle out per lifecycle in. Over
  `infinite(D)` - one lifecycle that never ends - each lane gets one never-ending lifecycle too, a fork whose branches
  each take every c-th D. `dispatch` switches lanes only at a D's end (the level under `infinite`, as the datatype
  parameter says). `collect(D)` is the reverse: c channels of D into one.
- *Why not lanes of one lifecycle's datatype* (`infinite(D)` in, c of D out; considered first). F would be the
  per-packet function itself and the one-to-one contract `map_lifecycles`' own - but the signature `infinite(D) =>
  D[c]` would say one D per lane for the whole run, when each lane carries unboundedly many: it unwraps `infinite`
  rather than keeping step, which no other combinator does (once `split` / `concat` were fixed the same day: "`split`
  and `concat` keep step", below). It would also be non-uniform, a top-level `stream(word)` giving `stream(word)`
  lanes but `infinite(stream(word))` giving `stream(word)` too. A lane typed `infinite(D)` claims nothing false: an
  in-turn subsequence of a never-ending run is itself one. What it gives up is that a lane's consecutive items were
  not adjacent in the original - a matter of meaning, as with any `fork`.
- *One lifecycle out per lifecycle in.* In-order `collect` takes lane after lane, one output D lifecycle each, so F
  must produce exactly one per input D lifecycle. Written as `map_lifecycles` over a per-packet function, as above,
  it does; a general F over `infinite` could hold state across packets, drop or merge them, and its type would not
  say. Assumed, not checked; whether and how to check it is a TODO (`todo.md`), shared with `map_lifecycles`.
- *`@ready_valid` only.* In turn, both ends are a lane pointer and multiplexers: `dispatch` gives its input's `ready`
  the current lane's and moves on as a D's last beat is taken; `collect` holds every other lane's `ready` low and
  moves on as the current lane's D ends. Nothing is stored for correctness, and nothing deadlocks: a lane waiting its
  turn at `collect` only stops taking its own input. Under `@valid`, a lane whose D finishes early would have to be
  stored until the earlier ones finish, without bound unless lengths are; whether a minimum-bandwidth contract could
  make `@valid` safe is a TODO.
- *Buffers are explicit*: a `buffer` in each lane, written by the user (the first stage of the lane's function above),
  not built into `dispatch` / `collect`. Without them nothing runs in parallel - `dispatch` waits on lane 0 until it
  has taken the whole packet, at the loop's rate - so for chained work each lane needs about two packets; a
  RAM-backed `buffer` is its own step. *(Built 2026-12-18: `buffer_ram(D, n)`, "`buffer_ram`, built".)*
- *c is a parameter of `dispatch`* (`dispatch(D, c)`): there is no array upstream to read it from. `collect` reads it
  from the array wired into it, as `map_channels` does.
- *One combinator per policy, built when needed.* Plain `dispatch` / `collect` are in turn, the pair that keeps order
  with no bookkeeping. Other policies differ in more than a name - by key needs a function from item to lane,
  least-loaded needs the lanes' loads, and with in-order `collect` it needs the order `dispatch` chose - so each will
  have its own name and parameters (`dispatch_by_key(D, c, hash)`), rather than a policy code (GAPL has no enums) or
  a chooser function (in turn and least-loaded need state a user function cannot see).
- *Not supported:* dispatching the inner level of `stream(stream(X))`. The outer `last` rides on a beat only one lane
  gets, so every other lane's outer lifecycle would never end. The outer level dispatches like any top-level stream.

**Changed 2026-12-16: `split` and `concat` keep step.** `split(infinite(packet))` now gives `infinite(hdr0)`,
`infinite(hdr1)` and `infinite(stream(beat))`, and `concat(infinite(packet))` takes them; `split(packet)` is unchanged,
one lifecycle of each stage per packet. Typed `hdr0`, a stage channel said one header for the whole run while
carrying one per packet - the unwrapping found while deciding `dispatch`. The 3e choice was pragmatic (an island could
not take an `infinite(hdr1)` channel), and that remains so, deliberately: an island runs its callee once per item, and
an `infinite(hdr1)` channel is one lifecycle, so per-item work on one is `map(infinite(hdr1), hdr1, swap())`, two
stage channels are joined by `zip` and a `map` over the `pair`, and `to_stream` per header is
`map_lifecycles(infinite(beat), to_stream(beat))`. The `split-concat` fixture (sim-test and Verilator) is rewritten
so; its wires are unchanged, since `infinite` adds no flag. `SplitConcatDiagnosticsTest` pins the rule both ways.

**Decided 2026-12-17: variable port counts live only in a family of splits and joins.** A user function cannot have a
port count that varies: differently typed ports in a varying number would need type inference, and same-typed ones are
already an array (`i[c]`). So the built-ins whose port count follows a parameter form one family, each a split (one
channel into many) or a join (many into one), named by what it splits over, as the `map_` combinators are by what
they map over:

| shape | split (one → many) | join (many → one) | replaces |
|---|---|---|---|
| copies | `fork_eager(D, n)` / `fork_lazy(D, n)` → `o[n]` | none: `join_elements`, then a `map` | unchanged |
| vector elements, side by side | `split_elements_eager(D)` / `split_elements_lazy(D)`: D over `T[n]` → `o[n]`, each D over T | `join_elements(D)`: `i[n]`, each D over T → D over `T[n]` | new |
| record fields, side by side | `split_fields_eager(D)` / `split_fields_lazy(D)`: D over a record → one channel per field | `join_fields(D)` | `zip` (join); the split is new |
| `seq` stages, in time | `split_stages(D)` | `join_stages(D)` | `split` / `concat` |
| lifecycles, taking turns | `split_lifecycles(D, c)` → `o[c]` | `join_lifecycles(D)` | the planned `dispatch` / `collect` |

- *D is always the combined side*, the single channel's whole datatype, wrapping included (`infinite(…)`), and every
  member keeps step: one lifecycle in, one on each output, as "`split` and `concat` keep step" (above) made
  `split` / `concat` do. `join_fields(infinite(pair(hdr0, hdr1)))` takes `infinite(hdr0)` and `infinite(hdr1)`; today's
  `zip(A, B)` names its two inputs instead, so it changes shape as well as name. The per-port types come from D (a
  record's fields, a `seq`'s stages, a vector's element type), so no inference is needed; arrays carry counts.
- *Eager and lazy forms only where one item goes to several outputs at once* - `fork`, `split_elements`,
  `split_fields`. Eager lets each output take the item when its own consumer is ready (a done bit per output, the
  input moving on once all have it); lazy moves it only when every consumer is ready in the same cycle (no state, the
  slowest holding the rest). `split_stages` and `split_lifecycles` send each beat to exactly one output.
- *Later policies* of the lifecycle pair are suffixes: `split_lifecycles_by_key(D, c, hash)`, and so on.
- *`map_lifecycles` lifts only a function of one input and one output.* Several inputs need a join at the lifecycle
  level, decided in meaning on 2026-12-01 ("whichever ends first holds") but not built, and under a `stream` outer
  level it has an unanswered question: each input carries its own outer `last`, and from independent sources they may
  end their groups at different lifecycles (headers saying a burst is two packets, bodies three), so which reaches the
  output, or whether they must agree, is open. Several outputs were allowed (a fork, nothing to decide) but nothing
  in the repo lifts a function of more than one output; restricting them keeps every varying port count inside the
  family. The cost: lifting a `scan` and keeping both `o` and `final` means lifting it twice (as the `nested-streams`
  fixture already lifts two functions); with `final` discarded, a one-output wrapper lifts as now.
- *Hence every family member takes the wrapped datatype*, splits included: a split has one input, but several
  outputs, so it cannot be lifted either. This replaces "multi-input combinators take the whole channel's datatype"
  (2026-12-01) with: the family, and joins of fixed arity, take the whole datatype; everything else is written per
  lifecycle and lifted.
- *Outside the family, with fixed ports:* `splice(D, n)`, an in-time join packed at byte granularity, two inputs - a
  join, so it keeps taking the wrapped D, and its name; `scan` / `fold` with a seed, two inputs, wrapped in a
  one-input function and lifted, as now; and the stdlib's `@pure` `make_pair` / `unpair`, which as islands do for
  single-beat channels what `join_fields` / `split_fields` do (`make_pair`'s comment, "the single-item counterpart of
  zip", to be updated with the rename).
- *Considered and not taken.* Restricting `split` to a `seq` and lifting it (`map_lifecycles(infinite(packet),
  split(packet))` compiles today) needs several-output lifting. Joining first and lifting a one-input F that unpacks
  the bundle (`zip` the headers, then F) moves the exception into the joiner rather than removing it, and a header
  and a body differ in shape, so it would need a new broadcasting joiner. A multi-input `map_lifecycles` as the one
  join would leave the `stream` outer question above to answer first.
- *Built 2026-12-17*, all but the lifecycle pair (next): see "The split / join family built", below. *(Was: not
  built.)* The renames (about 12 `zip` lines and 25 `split` / `concat`, aspirational files included; `fork_`
  is unchanged), the new splits and `join_elements`, `zip`'s reshaping into `join_fields(D)`, and `map_lifecycles`'
  one-output rule. `dispatch` / `collect` are to be built as `split_lifecycles` / `join_lifecycles`.

**The split / join family built (2026-12-17)**, but for `split_lifecycles` / `join_lifecycles` (built the same day:
"`split_lifecycles` and `join_lifecycles` built", below). `split` / `concat` are
`split_stages` / `join_stages`, unchanged but for their names. `zip(A, B)` is `join_fields(D)`: one input per field of
D's record, each D's lifecycle over the field's beat, the same `IslandControlFunction` join, its wires laid as `zip`'s
were (the `realign`, `encap` and `payload-xform` fixtures, sim-test and Verilator, are rewritten to it).
`join_elements(D)` is the same over a vector's elements, taking an array. `split_fields_*` / `split_elements_*` are
forks whose branches each take one part's bits, so eager is the identity island and lazy `LazyForkFunction`, and
`split_elements` gives an array. `SplitJoinParts` finds a part's bits (`ViewLayout.selectedBits`; a vector of records
lays its fields out field-major, so an element's bits are not contiguous) and names its datatype (an element of
`byte[4]` is `byte`, a field of `pair(a, b)` reads `pair(a, b).first`). `map_lifecycles` rejects a function of more
than one output. `make_pair`'s comment points at `join_fields`.

- *A lazy split feeding a join* is a combinational loop - the split's outputs are valid only when every branch is
  ready, the join's inputs ready only when every branch is valid - unless each branch passes a register (a `buffer`)
  first, as for `fork_lazy`. The loop check reports it; the eager forms do not have it.
- *Verified.* `SplitJoinDiagnosticsTest` (shapes, keep-step types, arrays never groups, records and vectors only,
  `@ready_valid` only, the one-output lift) and `sim-test/tests/split-join` (all six members, random gaps and
  back-pressure, packets and single beats, each part on a path of its own latency); a mutant reversing the elements on
  both sides is caught. Simulation only for the new splits and `join_elements`: Verilator covers `join_fields`
  through the rewritten `zip` fixtures, and the rest lower to the same fork wiring and join control.

**`split_lifecycles` and `join_lifecycles` built (2026-12-17)**, step 4's fifth part, as decided in "`dispatch` and
`collect`" (above) under the family's names. Both are a `StageTrackerFunction` over c stages, one per lane: each a
`stream` stage ending on the depth-0 `last` when D's lifecycle (the level under `infinite`, or D's own) is a stream,
a single beat otherwise (`LaneLifecycles`), so the tracker moves to the next lane as a lifecycle's end is taken and
wraps after the last. `split_lifecycles(D, c)` gives every lane the input's data and flags, sets only the current
lane's valid, and gives the input that lane's ready; `join_lifecycles(D)` reads c from the array wired into it (as
`map_channels` does), takes the current lane's beat (one-hot multiplexers, as `join_stages`) and holds every other
lane's ready low. Lanes have D's datatype. `@ready_valid` only; D's lifecycles must be beats or streams (a `seq` or
`repeat` lifecycle has no flag marking its end at depth 0 - not yet).

- *Verified.* `SplitJoinDiagnosticsTest` (lanes of the input's datatype, a lane typed one lifecycle rejected, arrays
  never groups, the array into `join_lifecycles`, `@valid`, c = 0, an `infinite(infinite(…))`) and a
  `split-lifecycles` fixture, sim-test and Verilator (retimed and not): the packets of a never-ending run over three
  lanes, each lane a buffer then `map_lifecycles` of a per-packet scan; a top-level stream's packets over two lanes of
  the per-packet scan itself; single beats over two lanes of different latencies - each output in input order under
  random gaps and back-pressure. Four mutants caught: lanes switching every beat (packets split across lanes),
  `join_lifecycles` offering every lane ready, moving on without the output taking the beat, and `split_lifecycles`
  giving every lane valid.
- *Not yet:* the other policies (`split_lifecycles_by_key`, least-loaded, as finished); a `@valid` pair (todo.md's
  minimum-bandwidth question); checking the one-lifecycle-per-lifecycle contract (todo.md); RAM-backed buffers, so
  real packet sizes fit a lane; lifecycles that are a `seq`.

**Forks give an array (2026-12-17)**, as the family's table has it: `fork_eager(D, n)` / `fork_lazy(D, n)` give
`o[n]`, like `split_elements` and `split_lifecycles`, so `i => fork_eager(D, 2) => a, b;` is now `ArrayShapeMismatch`
and is written `i => fork_eager(D, 2) => declare copy[2]: D;`, then `copy[0]`, `copy[1]` (an array output port takes
the whole array, `=> o;`). Only the builder's output shape changed; the wiring is the fork's as before. Every fork
in the fixtures (sim-test and Verilator), the analyzer and compiler tests and `aspirational/` was rewritten so;
`gapl-example` and netfpga have none. `SplitJoinDiagnosticsTest` pins both forms for both forks.

**Decided 2026-12-18: the family's taxonomy, and its deliberate gaps.** Every member moves n things between one
channel and several, and the n things differ on two axes - what they are, and whether they sit side by side in one
beat (space) or one after another (time):

| the n things | in space (side by side) | in time (one after another) |
|---|---|---|
| different types | record fields: `split_fields_*` / `join_fields` | `seq` stages: `split_stages` / `join_stages` |
| same type | vector elements: `split_elements_*` / `join_elements` | lifecycles: `split_lifecycles` / `join_lifecycles` |
| identical copies | `fork_eager` / `fork_lazy` (no join) | empty: repeating in time (below) |

The rows pair up (a record and a `seq` are "different types" in space and in time, a vector and a run of lifecycles
"same type"), so the grid is the completeness check: every cell has a split and a join unless a reason is recorded.

- *Naming.* `split_<what>` / `join_<what>`, a plural noun. `_eager` / `_lazy` on exactly the space splits, where one
  beat goes to several outputs at once; a time split sends each beat to one output, so the question does not arise.
  Routing policies are suffixes on the time pair (`split_lifecycles_by_key`, `join_lifecycles_as_finished`). A count
  parameter only where neither the types nor the wires give it (`fork(D, n)`, `split_lifecycles(D, c)`); joins read it
  from the array wired in. `fork` is the one exception to the names, kept because it is universally known and because
  it alone copies all of D rather than cutting D into parts.
- *No join of copies*, on purpose: copies that rejoin have usually been processed differently, so they are no longer
  copies; rejoining them is `join_elements`, then a `map`.
- *Copies in time, the empty cell.* A fixed count, `repeat_lifecycles(D, n)` (each lifecycle n times back to back),
  and its inverse (keep one lifecycle in n) are a recorded gap: repeating a packet means storing it, which should be a
  buffer the user sizes rather than one hidden in a combinator (and waits on RAM-backed buffers), and nothing needs it.
  A single beat repeated n times as one n-beat lifecycle is probably `replicate` into `T[n]`, then `regroup` back to
  `T` (not checked that `regroup` takes that shape). The other form - one beat per lifecycle held across every beat of
  another channel's lifecycle, a header or a key beside each body beat - is the "broadcasting joiner" above: a
  `join_fields` with one input held over time, so `join_fields_held(D)` would fit the names. `scan`'s seed does it today
  (the seed is taken once per lifecycle and carried in the state, as `payload-xform`'s keystream seed is), so it is the
  likelier addition but not needed now.
- *Other gaps, decided or planned elsewhere:* no user-defined varying port counts (2026-12-17, above); policies other
  than in turn (`_by_key`, least loaded, `_as_finished`) not built; a lazy split feeding a join is a combinational loop
  unless each branch is buffered (the loop check reports it). `regroup` / `to_stream` reshape one channel between space
  and time and `map_*` lift a function over one, so none changes the channel count and none belongs in the grid.
- *Considered and not taken.* **Removing fork** for `map(D, T[n], replicate(T, n))` then `split_elements_*(D over
  T[n])`, mirroring "join of copies is `join_elements`, then a `map`": the same hardware for a `stream` or a single
  beat, but the intermediate datatype of a `seq` channel ("a packet whose beats are all `beat[2]`") cannot be written,
  `split_elements` refuses a `seq`, and the `stages` and `split-concat` fixtures (and md5 / aes in `aspirational/`)
  fork packets. Fork is the lifecycle-level replicate: making n channels from one is where the outputs' readies meet,
  so it cannot be a `@pure` function like `replicate` and must choose eager or lazy. A builder-side shorthand
  expanding into the pair was rejected as no simpler. **Renaming the space splits `fork_fields_*` /
  `fork_elements_*`** (fork: every output gets every beat; split: each beat to one output): accurate, but two verbs
  are more to remember than one exception, and `fork_lifecycles` for all of them would mislead outright (lane 0
  gets P1 and P3, not every packet).

---

## 2. The three layers

| layer | describes | status |
|---|---|---|
| 1 | spatial layout — which bits on which wires, for one beat | **exists** (`interface`) |
| 2 | temporal layout — how many beats make one value, what each means | **new** (`datatype`) |
| 3 | timing discipline — when a beat is accepted (`fire`) | **new** (annotation) |

This maps onto the three questions already posed in `protocols.md`: what data is in a request (the
abstract value), how it is represented (spatial + temporal encoding), and when each transmission is
made (flow control).

### The interface between layers 2 and 3 is one wire

Layer 3's entire job is to produce `fire` — "this cycle carries an informative event" — and to
guarantee layer-2 state cannot change when `fire` is low.

- **Layer 3 owes:** `fire`, and no state change without it.
- **Layer 2 owes:** given `fire`, visibility and next state.

Everything else in layer 3 (valid/ready, credits, static schedules) exists only to compute `fire`.
Consequences: layer 3 is *swappable* under a fixed layer 2 (`fire = 1`, `fire = valid`,
`fire = valid && ready` are three instantiations), and the old `raw`/`signal`/`stream` taxonomy in
`protocols.md` turns out to be three values of `fire` rather than three concepts.

**Stall-invariance is the enabling property, not a limitation.** "The layer-2 FSM cannot observe
stalls" is a property of the *description*, not a claim that stalls happen at runtime. When `fire` is
statically known, the FSM's state is a compile-time constant, the next-state logic folds away, and the
generated hardware is indistinguishable from a hand-written static pipeline. Had layer 2 been written
in terms of *cycles*, it would be fused to one schedule and could only ever lower one way. The
theoretical backing is Carloni/McMillan/Sangiovanni-Vincentelli's latency-insensitive design (TCAD
2001), which proves the informative-event sequence is invariant under arbitrary stalling.

**Where it is not free.** A layer-2 description is schedule-neutral only if its transitions are
**causal and local** — next state a function of the current beat and current state. Violations cost in
both regimes: *lookahead* (a length field in a trailer forces buffering the whole body), *late-arriving
control* (a transition depending on a value arriving the same beat puts data on the critical path to
`fire`), and *non-integer rate relationships* (forced bubbles). These are derivable, so the compiler
should **report** them — "this description requires 3 beats of lookahead ⇒ 3 registers of buffering" —
turning an invisible efficiency trap into a diagnostic. That is goal 7 applied.

Three regimes, worth keeping in mind because only the third pays the full latency-insensitivity tax:

| layer-2 extent | backpressure | hardware |
|---|---|---|
| static (`repeat(4)`) | none | nothing — the FSM evaporates at compile time |
| data-dependent (`until(last)`) | none | real FSM register, no handshake |
| data-dependent | yes | FSM + handshake + buffers |

---

## 3. Layer 1 — spatial (exists today)

Unchanged: `interface` definitions, records, aliases, vectors, flattened to `WireVector`s. See
`brainstorming/archive/interfaces.md` for the concept, but **not for the syntax** (see warning at top).

The one change is subtractive: `valid` and `last` leave the interface. Compare
`netfpga/src/md5/processor.gapl`'s `netfpga_packet_body`, which carries both and passes them through by
hand at lines 30–32. `last` becomes derived by layer 2, `valid`/`ready` by layer 3.

### Views

A **view** is a named selection of an interface's bits — a set of names bound to bit ranges of a
**base** interface. **A view is a type** (decided 2026-10, reversing the September lens model; see
"Views are types" below): a view-typed node holds *only* the named bits, laid out like a record of its
fields, and converting a base value to it is a projection.

```text
interface axi_beat { data: wire[256]; keep: boolean[32]; }

view eth_hdr  of axi_beat { dst: .data[0:47]; src: .data[48:95]; ethertype: .data[96:111]; }
view ipv4_hdr of axi_beat { ihl: .data[0:3]; version: .data[4:7]; /* ... */ }
```

(Corrected 2026-10: an earlier version had `version: data[0:3]; ihl: data[4:7]`. `version` is the *high*
nibble of byte 0, which on AXI is bits 4–7 — an instance of the bit-order trap in §10 item 20. The
offsets here are still positions in AXI numbering, so multi-byte fields like `ethertype` read
byte-swapped.)

**Views cost nothing.** `data[0:47]` is the same 48 wires under another name — the IR already models
this as `WireVector.Projection` rather than a copy, and in Verilog it is a slice of the same net. No
mux, no register, no LUT.

**Why they exist.** The original sum-type sketch proposed "a tag plus one field per case, no overlay,"
with overlaying onto a shared wire budget deferred as "a pure optimization for later" the compiler
would perform. That is in real tension with goal 7 — deferring the actual wire layout to an invisible
compiler pass is exactly what GAPL should not do. Views make the overlay something the user writes.
The "tagged union over a shared wire budget" in §4 stops being derived and becomes authored.

Their justification is **interop, legibility, and storage — not combinational area.** Cost hierarchy
for this design, worth internalizing before arguing about layout:

| tier | what | cost |
|---|---|---|
| 1 | wire naming, slicing, views, statically-known lifecycle extent | free — nothing emitted, or it constant-folds |
| 2 | a data-dependent layer-2 FSM | small, bounded — sized by *stage count*, not data width; order of tens of FFs |
| 3 | anything **stored** (buffers, skid buffers, a beat held across a stage) | real, proportional to width |
| 4 | the datapath (MD5's 64 rounds, AES's 10, the CMS sketch) | dominant |

Overlay-vs-duplicate is immaterial at tier 1 and decisive at tier 3: a parsed 5-tuple *held* while the
body streams past really does cost N× the flip-flops if each variant gets its own fields.

### Rules for views

- **A view is a type, and a view-typed node holds only the named bits.** Nodes and function ports may be
  view-typed. `h: eth_hdr` is 112 wires, not the base's 288. Projecting a base value to a view drops the
  unnamed bits, which is free — the same wires, nothing emitted.
- **Structural, not bit-flat.** A view is defined over the base's named fields and their slices, never
  over its flattened bit string — otherwise you can write a view cutting incoherently across `data` and
  `keep`, which is never meaningful.
- **Widening (view → base) is always explicit, and always says where the missing bits come from.** Two
  forms:
  - **fill** — the gaps take a stated value. (Not a primitive of its own: see "Conversions" below, where
    fill is `overlay` onto `zeros(T)`.)
  - **overlay** — the gaps take their values from a base value **the user supplies**:
    `base, h => overlay(t, eth_hdr) => o`. This is in-place modification (rewrite the TTL, pass the rest
    through), and it is expected to be the most common widening in the applications.

  There is **no implicit promotion**: the compiler never remembers what a view's unnamed bits were. See
  "Why overlay takes the base explicitly" below.
- **No don't-care fill in stage 1.** Under this model nothing needs one — every widening states its
  source — so stage 1 needs no X semantics in `simengine` or the IR.
- **External (hardware) ports may not be view-typed** — **but not enforced in stage 1** (decided
  2026-10). The compiler has no notion of a top-level function: `ModuleBuilder.buildAllModules` builds
  every concrete function as a module, and external Verilog picks one by name (`gapl_wrapper.v`
  instantiates `packet_body_processor`). "Every concrete function" would ban ordinary helpers. And the
  ban's original reason — undriven bits reaching a real bus — cannot arise under view types, since a
  view-typed port is a fully driven record port; what remains, "the port list must match the bus", already
  fails at Verilog elaboration against the wrapper. The ban arrives with the boundary keyword (§4), when
  the compiler first learns which ports are external.

**Undriven wires are a hard error today, at bit granularity** — `NodeBuilder.validateWiresConnected`
(`analyzer/.../netlistir/builder/NodeBuilder.kt:121-147`) reports `UndrivenOutputPort` if *any single
wire* of an output group lacks a driver. Under the rules above that check stays exactly as it is: a
view-typed output has no unnamed bits to leave undriven, and every widening drives all of the base.

### Why overlay takes the base explicitly

The alternative is implicit promotion: "widen `h` back to `t`, filling each gap with the value it had
before projection." That requires the compiler to track provenance — which base each view value came
from — and it fails in every direction a value can travel:

- **Function boundaries.** `h` arrives at a function through a port; nothing inside knows the rest of the
  bits unless the compiler adds hidden ports to carry them.
- **Registers.** If `h` is held for a cycle, the rest of the base must be held too — storage the source
  never mentions, which goal 7 forbids.
- **Merges.** `if_else(c, h1, h2)` with `h1` and `h2` projected from different bases has no answer.
- **Constructed views.** An `eth_hdr` built field by field never had a base.

Explicit `overlay` makes all four disappear: a function that rewrites in place takes the base in its
signature; a held `h` means the user holds `base` too, as a visible register; merges and constructed
views raise no question. The only check is that `base` has the view's base interface type.

One requirement survives, and it is not new: `base` and `h` must belong to the same beat. If the path
modifying `h` is registered and the base path is not, they are misaligned — the same problem as any two
GAPL signals with different delays today, left to the user as it is now, and helped later by layer 3's
delay coercion.

### Views are types — reversing the September lens model

**Decided 2026-10.** In September a view was a **lens**: a base value stayed its base type and was read
or written *through* a view, and views produced no ports. "View as a narrower port type" was considered
then and rejected, for two reasons. Neither survives:

1. *"Narrow view ports solve a diagnostic problem, not a hardware problem."* The problem was partial
   writes leaving base bits undriven; since views cost nothing in hardware, restructuring the type system
   to fix a diagnostic seemed wrong. But that shows the narrow model is not *needed*, not that the lens
   is *better*. The hardware is essentially identical either way — synthesis deletes nets and flip-flops
   nobody reads. The difference is what the **source** says: under the lens, `register(t)` read through
   `eth_hdr` states 288 bits of storage and synthesis quietly removes 176; under view types the source
   states the 112 that get built. That is goal 7, and the storage argument views were justified by.
2. *In-place modification* (the L4 load balancer) seemed to need the lens. It does not help: GAPL allows
   one driver per wire, so `i => o; new_ttl => ipv4(o).ttl` drives the TTL bits twice, and the lens
   still leaves "everything except TTL" to be wired by hand. Both models need `overlay`.

What the lens did guarantee — that every view had a real base value under it, which is why the
top-level "raw interfaces only" rule mattered — held only because a view could never travel without its
base. Under view types it no longer holds, which is exactly why overlay must take the base explicitly
(above). The top-level rule survives for the simpler reason that external port lists must match the bus.

The one real ergonomic loss: building one base from several partial views ("write the Ethernet fields
and the IPv4 fields into one outgoing beat") read naturally as several writes through different lenses;
under view types it is a `fill` followed by a chain of `overlay`s.

### Conversions (decided 2026-10)

Three compiler primitives. They cannot be stdlib GAPL — a GAPL body cannot inspect a view's field list —
but their *use sites* need no grammar change: interface-parameterized primitives already parse as
ordinary calls (`if_else(wire[512])`, `register(T)`).

| primitive | shape | meaning |
|---|---|---|
| `project(t, v)` | `i: t => h: v` | keep the named bits, drop the rest |
| `overlay(t, v)` | `base: t, h: v => o: t` | write `h`'s fields into `base`, keep the rest |
| `zeros(T)` | `null => o: T` | a constant all-zero value of any interface |

- **There is no `fill`.** It is `overlay` onto a constant:
  `zeros(axi_beat), h => overlay(axi_beat, eth_hdr) => o`. `zeros(T)` is needed because `literal(size,
  value)` produces only a flat `wire[size]`, not a record — and it is the same primitive `fsm-sugar.md`
  §9 wanted for default values, so one primitive serves both tracks.
- **Projection is explicit.** No implicit `i => h`, per "explicit conversions at layer boundaries" (§4).
  The usual pattern is one `project` into a declared node, then field access (`h.dst`). An implicit rule
  could be added later without breaking code; removing one could not.
- **Parameter order is (base, view)** for both view primitives.
- **No fill declared on the view.** The September rules had partial views declare a fill; with `overlay`
  every widening states its source at the use site, so a declared fill has nothing left to do.

### Definition syntax (decided 2026-10)

Mirrors `recordInterfaceDefinition`, with `of <base>` added and a **path into the base** in place of each
field's type. Supersedes the illustrative form at the top of this section.

```text
view eth_hdr of netfpga_packet_body {
    dst: .data[0:47];
    src: .data[48:95];
    ethertype: .data[96:111];
}
view md5_head of md5_input_block { first: [0]; rest: [1:15]; low_byte: [0][0:7]; }
view hdr(n: integer) of beat(n) { payload: .data[0:n-1]; }
```

```text
viewDefinition: View Id parameterDefinitionList? Of base=expression CurlyL viewField* CurlyR;
viewField:      Id Colon viewPath SemiColon;
viewPath:       accessor+;
program:        (interfaceDefinition | functionDefinition | viewDefinition)+;
```

- **Every path is an accessor chain from an implicit base**, so a record member is written with a leading
  dot (`.data[0:47]`) and a vector base starts with a bracket (`[0]`). Vector bases are common
  (`md5_input_block word[16]`, `aes_block aes_block_column[4]`) and have no member names, which is why a
  path cannot simply be an `expression` (those must start with a name).
- **The leading dot also settles scoping.** A name after a dot is a member of the base; a name inside
  brackets is a static expression resolved in the parameter scope. Without it, a base field and a view
  parameter sharing a name would need a precedence rule.
- **Field types are inferred from the path** — `.data[0:47]` is `wire[48]`, `[1:15]` is `word[15]`,
  `.a.b` is whatever `b` is. No annotation in stage 1; `dst: mac_addr` would only mean something under
  the deferred nominal checking.
- Two new tokens, `view` and `of`. Views share the interface namespace, since both are types.

### A view is an interface in every respect except its definition (decided 2026-10)

A view lowers to an **ordinary record interface** — its fields, with their inferred types — plus a
**link to its base**, which only `project` and `overlay` consult. Everything else falls out of existing
machinery:

- **Generics:** `T: interface` accepts a view — `register(eth_hdr)`, `if_else(eth_hdr)`, `vector_map`.
- **Composition:** vectors of views (`eth_hdr[4]`), record fields of view type, aliases of views.
- **Views of views** are allowed: a view's base is just an interface. `project(l4_hdr, tcp_ports)`
  checks against the immediate base only. Forbidding them would be a special case with nothing gained.
- **The netlist IR, Verilog emission and `simengine` never see "view"** — by the time the netlist is
  built it is a record. Only the resolver and the two conversion primitives know the difference, which
  keeps stage 1 small.

**The one exception is the external-port ban**, which must be checked in the resolver, since after
lowering the builder cannot tell a view from a record. Because views compose, the check looks *inside*
port types: a record containing an `eth_hdr` is barred too. (Deferred past stage 1 along with the
boundary keyword; see the rules above.)

### Implementation notes (2026-10, branch `views`)

Stage 1 is implemented as designed, with three details the design left open settled as follows:

- **A slice must be the last accessor in a path** (`.data[0:47]`, not `[0:3].x`) — the rule circuit
  references already follow, which the wire-projection machinery depends on. Reported by the resolver.
- **`project`/`overlay` check the base structurally, not by name.** Generic parameters have lost their
  names by the time the builder runs, and nominal checking is deferred (§10 item 18).
- **Path, range and overlap checks run when a view is *used*, not when it is parsed**, since a
  parameterized view's bounds are unknown until instantiation. An unused, broken view reports nothing.

How it is built is recorded in `analyzer/CLAUDE.md` ("Views and their conversions are the exception"):
views lower to records in `ProgramContext`; the conversions lower to plain wiring in `NodeBuilder`; the
bit mapping travels as integer parameters on the invocation. Nothing past the netlist builder changed.

**Regression result.** `gapl-example` output is byte-identical to the baseline (`fdd2489`), and so is
every `verilator-test` output *except* `aes/register-minimization`. That one differs only in register
placement (488 registers either way) and passes its Verilator simulation. It is a determinism wrinkle,
not a behaviour change: unretimed, the branch is byte-identical and stable, but with
`minimal-register` retiming it produced a different (equally optimal) placement on each of three runs,
while the baseline produced the same placement on all five. So retiming's output depends on something
the change perturbed — most likely iteration or input order reaching the OR-Tools solver — and
byte-identical output is not a usable bar for retimed designs. Not investigated further.

### Still open for stage 1
- ~~**Overlapping fields.**~~ **Decided 2026-10: fields within one view may not overlap.** Overlapping
  interpretations (a byte and its two nibbles) are written as separate views of the same base; project
  into both. The alternatives were allowing overlap and rejecting `overlay` for such views — which makes
  overlay-ability an invisible property of the definition, erroring far from its cause — or letting one
  field win in `overlay`, which silently discards a write. With the rule, every view supports both
  directions, and the check is a bit-range comparison at the definition site.
- ~~**Byte and bit order.**~~ **Deferred 2026-10, as beyond the scope of views** — see §10 item 20.
  Stage-1 view paths index the base in plain GAPL numbering, and swaps stay explicit as today.
- ~~**Non-adjacent fields**~~ — deferred with byte order: their motivating case (IPv4's fragment offset)
  is a bit-order artifact, contiguous in network numbering.
- **Field types** (`dst: mac_addr` rather than `wire[48]`) — touches the deferred nominal checking.
- **Parameterized views** (`view hdr(n: integer) of beat(n)`), with slice bounds as static expressions.
- **Width-only checking** (§10 item 18, deferred) means `eth_hdr` connects to any 112-bit value; the
  base link is checked only inside the conversions.
- **Tooling** — LSP semantic tokens and go-to-definition for view fields; `simgen` wrappers for
  view-typed ports.

**Scope.** Views describe **static** header layouts, which covers the near-term applications. The
dynamic case — fields at runtime-computed offsets — is a stdlib `parse` over a stream, deliberately
deferred; see §6.

---

## 4. Layer 2 — temporal (new)

> **Terminology (2026-10):** a `seq`'s components are **stages**. Earlier text called them *phases*; it was
> renamed throughout `brainstorming/claude/` (type-system, applications, the header-parser and MD5
> sketches) when stage-generic functions (§6) made the word part of the language (`I: stage of D`).
> `fsm-sugar.md` is untouched — its `phase` is an identifier in its FSM examples.

### The keyword, and what a datatype is anchored to

`brainstorming/examples/md5-fsm.md` already established the keyword split, with each layer defined over
the one below and all three sharing the shape of the existing `aliasInterfaceDefinition` in `CST.g4`
(`Interface Id parameterDefinitionList? expression`), so this is a small grammar delta:

```text
interface partial_byte_array(size: integer) { data: byte[size]; valid: boolean[size]; }   // layer 1
datatype  byte_array_stream(size: integer)  stream(partial_byte_array(size));             // layer 2
```

> **`md5-fsm.md` is stale on two points** (confirmed with its author): it types the NetFPGA top level as
> a bare `stream` rather than `infinite(stream(...))`, and it introduces `protocol` as a *definition
> form* for layer 3, which is superseded by the function annotation + call-site coercion in §5. The
> `interface`/`datatype` keywords from it stand. That file lives outside this directory and has not
> been edited.

**A datatype is anchored to exactly one base interface, and its constructs range over views of that
base.** Hard rule. The compact statement:

> The base interface pins the wire budget, the views are the alphabet, and the datatype is the regex
> over that alphabet.

This is what keeps the wire budget explicit: on a 256-bit AXI beat, every stage is physically one
`axi_beat`, and the datatype describes only how the meaning of those same 256 bits changes over time.
The apparent awkwardness of a narrow stage inside a wide base argues *for* the rule — anything crossing
a physical channel has uniform width anyway, so the cost is identical either way and the rule merely
makes you write it down. It also gives `regroup` a clean type: a function between two datatypes with
*different* bases, i.e. crossing base interfaces requires an explicit gearbox.

### Compatibility is nominal

**Decision (2026-09): two datatypes are compatible iff they are the same declared type. Aliases are
transparent; separate declarations with identical structure are distinct.** The same applies to views.

No new syntax is needed — GAPL already has the transparent half (`interface data_metabyte(size):
data_byte(size, 8)` is an alias, not a new type), and distinctness is simply the default. A `distinct`
or newtype keyword would only be required if *structural* compatibility were the default.

Note this is deliberately **inconsistent with layer 1 as it stands**, where the only connection-level
check in the entire analyzer is `BuilderDiagnosticKind.WireCountMismatch` — bit width. Two interfaces
with no relationship whatsoever connect silently if they flatten to the same wire count, so a 48-bit MAC
address happily drives a 48-bit checksum port. That looseness is an artifact of what was easy to
implement, not a design position, and it is precisely the failure "producer and consumer agree on what
the data is" exists to fix. Layer 2 is where the discipline arrives; it should not inherit layer 1's
permissiveness.

**Tightening layer 1 itself is deferred from this round** (settled 2026-10) — small to decide, large to
do, and the only part of this whole effort that would break existing code. Strict nominal checking would
reject every connection from a slice into a named field (`data[0:47] => o.mac`), which is pervasive. The
obvious repair — anonymous `wire[N]` structural, named interfaces nominal — partially reopens the hole,
since a field access like `checksum.value` yields an anonymous `wire[48]` that would then connect to
`mac_addr`; and view fields, being named slices, need a rule of their own. So it needs its own design.
Deferring blocks nothing here, because datatype compatibility is nominal *by datatype name* regardless of
how base interfaces are checked. When it is picked up, the migration path is **a warning first, promoted
to an error once existing code is migrated** — and keeping it out of this round means regressions in the
layer-2/3 work stay attributable.

The arguments for structural, recorded because they are real: a protocol type *is* a serialization
scheme (§1), so two identical schemes arguably are the same thing; external formats are defined by
standards bodies rather than by your naming, so two independent descriptions of Ethernet describe the
same Ethernet; and imported or generated definitions (from a Kaitai spec, a P4 program) would
interoperate without adapters. What decided against them:

- **Structural gives agreement about layout; nominal additionally gives agreement about meaning.** The
  layout errors are the rarer and less damaging class.
- **The forgotten-annotation asymmetry.** Under structural-by-default, failing to mark a type distinct
  yields an *unsafe* program (a raw packet silently satisfies a port expecting a validated one); under
  nominal-by-default, failing to alias yields a *verbose* one. This design has twice rejected defaults
  whose forgotten case fails silently — `@valid` in §5, inlay hints in §7.
- **Diagnostics.** "These names differ" is a tractable error message. "These two regex languages differ,
  at some position, for some reason" is not, and §10 item 9 already budgets one hard diagnostic for
  this compiler.
- **Cost.** Structural equivalence over lifecycle types means deciding language equality for
  regexes-with-predicates. Nominal needs none of it — see below.

The nominal choice does **not** restrict generic combinators: `map(L: lifecycle, T, U, op)` needs
parametric polymorphism and unification, not structural equivalence, and parametric polymorphism works
perfectly well in nominal systems.

**A distinct-type mechanism is still worth having eventually** — declaring a type that shares a layout
but not an identity lets you encode properties the bits don't carry ("this frame's checksum has been
verified"), so that the only way to obtain one is to call the function that establishes the property.
Under nominal-by-default that falls out for free rather than needing a keyword.

A **regular expression over beat types**:

```text
null               // zero beats
single(T)          // exactly one beat — the default when a bare interface appears
stream(T)          // one or more beats, bounded, carries a derived `last`
infinite(T)        // unbounded, no `last`
repeat(T, n)       // exactly n beats, n a static parameter
seq { a: D; b: E } // concatenation; stages may have DIFFERENT beat interfaces
choice { a: D; b: E } // alternation — NO embedded selector; the producer chooses
```

> **`choice` carries no selector** (decided 2026-09). A datatype never contains an expression. The
> *producing* function decides which branch its output takes, and publishes that decision as a tag on
> the channel; consumers are bound by it. See "Alternation: the producer chooses" at the end of this
> section — and note that the `choice` material immediately below, which assumed an *embedded* selector
> (`choice(h0.eth.ethertype) { ... }`), is superseded by it.
>
> **How any of this is realised in hardware** — what the compiler actually builds from a datatype, and
> which control wires are transmitted rather than derived — is in §5's **"Realization"** subsection.

### Decisions

**Bare interface means `single` in a lifecycle position.** So `i: word => o: word` already declares a
lifecycle, and every existing signature in `processor.gapl` keeps its exact text. The rule is
positional and needs stating because the same syntax means different things:

| position | bare interface means |
|---|---|
| function IO (`i: T => o: U`) | `single(T)` |
| function-typed parameter (`op: T => U`) | `single(T)` |
| record port (`data: wire[256];`) | layer-1 interface, *not* a lifecycle |

This collapsed a trade-off. Requiring explicit `single(T) => single(U)` on leaves would have been
uniform but rewritten every signature; keeping bare `T => U` as a layer-1-only function would have kept
two kinds of function whose difference is invisible. With bare-means-single they are the same option.

**`single(T)` means one beat, not one clock cycle.** Under backpressure the value is held until
accepted. Defining it in cycles re-entangles layers 2 and 3 and destroys the swappability property.

**Bounded vs. unbounded is explicit**, because configuration scope is otherwise *inexpressible*:

```text
needle: single(string), haystacks: infinite(stream(character))   // one needle for the whole run
needle: single(string), haystack:  stream(character)             // one needle per haystack
```

Under an implicit outer stream there is nowhere to attach the longer scope. Consequences:

- `fold` requires a **bounded** stream — an `infinite` one never reaches `last`, so a fold over it never
  emits. A type error, and a useful one.
- `scan` works over both. That gives CMS's persistent sketch a real type: a `scan` over an infinite
  stream, replacing today's raw `register(sketch4(16))` at `netfpga/src/cms/processor.gapl:29`.
- **`single` over an infinite lifetime lowers to a sticky latch** — it participates in the join until it
  first arrives, then latches and drops out, behaving as `@pure` from then on. Under `@ready_valid`
  the consumer simply stalls until configured, so there is no ordering obligation to check.
- **The invocation boundary is the outermost bounded lifecycle.** This answers `protocols.md`'s
  "who controls the FSM, i1 or i2?" A top-level module whose streams are all infinite is a standing
  process with no invocation boundary — the honest description of a hardware module. Where a bounded
  `stream` exists, its `last` is where per-lifecycle state resets. Two bounded `stream` inputs is
  genuinely ambiguous and should be a type error requiring an explicit declaration.
  *Reversed (2026-12-01): a function may take any number of bounded inputs.* Per-lifecycle state no longer
  resets at a function-wide boundary — since 3c each `scan` / `fold` resets on its own input's `last` — and
  islands take single beats, so nothing in the hardware needed one `last` per function; the rule only refused
  reasonable code (two `stream` ports feeding `zip`). Where a function *is* used as a unit, once per lifecycle —
  lifted by `map_lifecycles`, or behind a coercion island — its meaning is: one lifecycle from each bounded
  input, and whichever ends first holds its next lifecycle (ready low) until the rest have ended, a join at the
  lifecycle level (`@ready_valid` only; `@valid` functions take one input anyway). That is the multi-input
  `map_lifecycles` of the 3e design (aspirational ISSUE 21), built when it is; until then `map_lifecycles` still
  requires an `F` of one input. `MultipleBoundedInputs` is gone.

**`seq` stages may have different beat interfaces.** This subsumes the visibility idea from an earlier
draft's state-machine sketch (`brainstorming/archive/protocols.md:110–140`, which frames a protocol as
`hardware`/`states`/`transitions`): physically it is a **tagged union over a shared wire budget, where
the FSM state is the tag**. No in-band tag bits are needed because the state *is* the tag — which is the
same insight as "no valid signal is needed, the state carries that information."

**Nested streams cost one `last` per bounded level.** `stream(stream(character))` with the outer
infinite carries exactly one `last`, matching AXI-Stream. This is `brainstorming/archive/protocols.md`'s
`section_last`/`packet_last` pair (lines 153–179), re-derived.

### Two formulations of layer 2, and which is primary

- **Value-centric** (`protocols.md`): "a packet is a header followed by a body." Oriented toward
  serialization.
- **Access-centric** (the state-machine sketch in `brainstorming/archive/protocols.md:110–140`):
  "right now you may read these wires." Oriented toward checking module bodies.

**The value-centric description mechanically determines the access-centric one**; the reverse does not
hold — a visibility FSM never tells you what value is being carried. So serialization is primary and the
visibility FSM is *derived*. The `hardware`/`states`/`transitions` syntax from that draft is better
understood as something the compiler produces than something the user writes.

### The known gap: alternation

The lifecycle language has concatenation, bounded repetition, and Kleene star. **It has no `|`.** So it
can describe decoders (fixed structure, possibly variable length) but not parsers (structure chosen by
content). P4's parser model — `select(etherType)` transitioning to IPv4 vs. IPv6 — is not expressible.

**Two kinds of alternation, and only one of them is `choice`.** Keeping these apart matters because
their costs differ by orders of magnitude:

| | selector and selected content | mechanism | cost |
|---|---|---|---|
| **spatial** | in the *same* beat (ethertype at bytes 12–13 decides how bytes 14+ of beat 0 read) | comparator + mux, everything on the wires at once | combinational, cheap |
| **temporal** (`choice`) | continuation differs in *beat count* after this stage | real FSM state | small but real |

Spatial alternation is the **sum type** — the thing this design started from, before views arrived —
and it needs to come back in, because the straddling problem forces it: protocol headers do not align
to beat boundaries, so a beat routinely contains a selector and the field it selects. It is the cheap
one. `choice` is the expensive one, and it is what the rest of this section is about.

This unifies with something already wanted: `brainstorming/archive/protocols.md:193` asks for "a format
where the length of the packet is computed based on a parsed value." Data-dependent *length* and
data-dependent *branching* are both instances of one feature:

> **Lifecycle structure may be bound at runtime from values extracted in earlier beats.**

It is additive, not disruptive — causality holds (selectors depend only on consumed beats), layer 3 is
untouched, the I/O invariant holds, and the physical mechanism is the tagged union already needed for
heterogeneous `seq`. What is missing is the type constructor.

**It also collides with the static parameter system**, which is where this whole design started.
Parameters are compile-time; this introduces a runtime value determining structure. The boundary:
*static parameters size the hardware; runtime-bound structure selects among already-instantiated
alternatives.* Every branch is built; the tag only selects. That is what makes it tractable.

**One decision it forces: may the choice graph contain loops?** VLAN stacking and IPv6 extension headers
are genuinely recursive. DAG-only gives bounded extent and statically computable maximum header length;
loops give unbounded, data-dependent extent and undecidable buffer sizing — the same cliff as
CSDF → boolean dataflow. **Recommend DAG-only, with `stream(T)` for the genuinely unbounded tail**,
which is the real structure of packet processing anyway.

**On the automata theory** — an earlier draft of this document claimed "implementation is not novel: a
lifecycle type is a regex over beats, and Brzozowski derivatives give a textbook regex→DFA
construction." That is too glib, and it points at the wrong problem:

- Classical Brzozowski assumes a finite alphabet of concrete symbols. Ours is 2²⁵⁶ possible beats with
  transitions guarded by *predicates*, which is **symbolic finite automata** — transitions labelled by
  predicates from a decidable Boolean algebra, where the derivative construction does generalize
  (Veanes et al., §9). Established, but a meaningfully larger body of work than "textbook." Predicates
  that also read `scan` state push further still, toward extended/register automata.
- **More importantly, none of it is needed for codegen.** Deriving the FSM from a datatype is plain
  structural recursion: a `seq` is a counter, a `choice` is a branch, a `stream` runs until `last`. The
  automata machinery is only needed to decide **structural type equivalence** — whether a producer's
  datatype and a consumer's describe the same beat language — and only if datatype compatibility is
  structural rather than nominal.

**It is nominal, so none of this is needed** (see "Compatibility is nominal" above). Codegen is
structural recursion over the datatype; compatibility is name equality. The symbolic-automata work
drops off the list entirely. It would return only if structural compatibility, or subtyping over
lifecycle types, were ever wanted.

### Decisions for `choice` and spatial alternation

Settled in the 2026-09 session.

> **Mostly superseded — read "Alternation: the producer chooses" below first** (noted 2026-10). This
> subsection assumed `choice` embedded a selector expression. Once the producer chooses, everything here
> about selectors falls away: where the `select` lives, selector provenance and cost, the mandatory
> `else` and don't-care, selectors as register-free `expression`s. What **still stands**: spatial
> alternation (sum types) is a language construct, not a stdlib function, by the circuit-vs-static-
> guarantee line below; branches need not reconverge; nesting is allowed; DAG-only. Spatial alternation
> itself — value-level sum types and `match` — now lives with the FSM-sugar track (`fsm-sugar.md`'s
> `enum` + `match`), scheduled after layer 2, so that `match` covers both enum tags and `choice` tags.
> *(Updated 2026-10: matching on a lifecycle's stages briefly moved into layer 2, then was replaced by
> stage-generic functions — see §6, "Stage-generic functions". `match` stays with the FSM-sugar track.)*

**The `select` lives in the datatype definition, not in the function body** (confirmed 2026-09). The
header parser sketch writes it that way —
`h1: single(select(h0.eth.ethertype) { 0x0800 => beat1_v4; ... })` — and the alternative of matching
inside a function body was raised only because the datatype form appears to read an earlier stage's
field. That objection is resolved above: the compiler registers the *resolved branch index*, one bit
for a two-way select rather than the selector's full width. Putting it in the datatype is also what
makes the guarantee available to consumers, which is the point of the next decision.

**Spatial alternation is a language construct, not a stdlib function.** It emits only a mux over wires
already present, and `if_else` could nearly express it today — but what you want from it is the
*guarantee* that you cannot read `ipv4.src` off something that resolved to IPv6, and a stdlib function
cannot provide a compile-time property. This sharpens the language/stdlib line from §6:

> Anything whose value is a **circuit** may live in the stdlib. Anything whose value is a **static
> guarantee** has to be in the language.

**Selector provenance falls out of the access rule.** Since a stage's view is live only during that
stage, `choice(hdr.ethertype)` is legal only while still in `hdr` — which is exactly the moment the
transition out of it is computed. So:

| selector reads | legality | cost |
|---|---|---|
| the stage being transitioned out of | legal | a comparator on the path to the FSM transition — §2's "late-arriving control" |
| anything earlier | not reachable as a view; must be in `scan` state | registered, free |

The two are syntactically distinct, so the cost is visible in the source without needing a report.

**Every `choice` declares an `else`, and don't-care is the sugared form.** Requiring it turns an
implicit assumption into a written assertion; sugaring it keeps the efficient option available. Two
constraints:

- **Don't-care means "synthesis may route this to any existing branch," not "undefined state."** For a
  temporal `choice` the FSM lands somewhere physically, and an undefined state may never reach `last` —
  which desynchronizes every subsequent lifecycle on that channel, permanently. Same reasoning §5 used
  for `zip`: deadlock is debuggable, desync is not. Routing to an arbitrary existing branch costs
  nothing and keeps the lifecycle terminating.
- **`simengine` asserts on the don't-care case.** This is the lesson of Verilog's
  `full_case`/`parallel_case`, whose bad reputation came not from the idea but from simulation and
  synthesis disagreeing about unlisted cases. Synthesize to nothing, assert in simulation — the same
  move §5 makes for `zip`, "where it is free."

Spatial alternation may leave its no-match case as genuine don't-care: undefined bits, bounded damage.

**A selector is an `expression`, not a `circuitExpression`.** `CST.g4:68-82` already gives arithmetic,
comparison, logical operators and accessors — enough for `ethertype == 0x0800` or
`version == 4 && ihl > 5` — with zero grammar delta and combinational-by-construction for free. Letting
a full circuit expression into a datatype definition would embed the connection sublanguage inside type
definitions. Anything more complex is computed into `scan` state by an ordinary function first and
branched on there, which is already the idiom for cross-stage data.

Selectors must additionally be **register-free**. Note this has an independent justification from
`map`'s superficially similar rule: a selector sits in the FSM's state → next-state → state loop, so a
registered selector would mean branching on state from a *previous cycle* — different semantics, not
merely different timing. For the same reason, **selector logic is not retimeable** (the loop-invariant
argument from `md5-lifecycle-sketch.md` finding 3), so deep selector logic lowers the clock rather than
being pipelined away. Allowed, but worth keeping shallow.

**Branches need not reconverge.** `seq { pre; choice { ... } }` is legal and is the common packet-
processing shape; each branch then independently reaches `last`. Reconvergent branches are equally
fine — the post-choice stage has one type on all paths, since it is one `seq` stage.

**Nesting is allowed.** Ethernet → IPv4 → TCP/UDP is two levels. DAG-only bans cycles, not depth.

### `null`, and what happens when `last` arrives early

Both settled after the header-parser sketch, which found them together (see
`header-parser-sketch.md` findings 3 and 4). They are two halves of one question: **what does it mean
for a lifecycle to end before the `seq` structure is exhausted?**

**`null` is a zero-beat lifecycle.** It exists because `stream(T)` is one-or-more, and a body of zero
beats is not an edge case — a minimum-size Ethernet frame is 64 bytes, exactly two beats, and the
headers account for 54 of them, so the body is empty. `null` composes two ways: as a `choice` branch
(`choice(...) { ... => stream(T); ... => null; }`) and as the way to declare a trailing stage absent.

> *Naming:* GAPL already uses `null` in function IO for "no ports"
> (`function md5_initial_state() null => o: md5_state`). Reusing the keyword for "no beats" is the same
> intuition in a different position — deliberate, not an accidental collision.

The alternative considered was a stream whose length is declared before its first beat, which would
also admit zero. That is the **length-derived `last`** already filed as §10 item 15 (Kaitai's substream:
a down-counter rather than a flag). It does not help here — a packet body's extent comes from `tlast`,
not from a declared count — so `null` is the answer for this case and the counted form stays deferred.

**`last` returns the FSM to its initial state, regardless of stage.** A frame shorter than the datatype
permits — a runt, from a collision or a hostile sender — ends during `h0` when the type said at least
two beats would arrive. Without a rule, the FSM can still be mid-`seq` when the next packet starts, so
it reads that packet's first beat as its own second, and every subsequent packet is misparsed:
permanent desynchronization, the same catastrophic class as an undefined `choice` branch.

Worth separating two responses, because only one is obligatory:

- **Error detection** — "this packet was malformed." Optional and application-specific; drop, count, or
  ignore as the design prefers.
- **Resynchronization** — "the FSM is ready for the next packet." **Not optional**, and not really error
  handling. It costs nothing (reset on `last`) and is required whether or not anyone cares about the
  malformed packet.

Today's NetFPGA setup is accidentally immune, since `axis_mutual_exclusion` full-resets the kernel
between packets — but removing that serialization is the largest throughput win available
(`md5-lifecycle-sketch.md` finding 5), and this rule is a precondition for removing it.

**What a consumer *emits* on a truncated lifecycle is deferred** (2026-10; §10 item 19). Resync is
settled; the open half is the output. A header parser that saw `h0` but never `h1` can (1) emit anyway
with the unseen fields don't-care, (2) drop its output, or (3) flag it by typing its output as
`choice { ok: single(header); runt: null }` and picking `runt` on an early `last` — producer-chooses, no
new mechanism. The working lean: (1) by default, (3) as opt-in, and **never (2)**. Dropping breaks the
one-output-per-lifecycle rate that split/recombine depends on: the header path loses the packet while
the payload path does not, and the rejoin pairs every later header with the wrong payload — the same
desynchronization one level up. Dropping, if wanted, belongs after the rejoin, as a filter on `runt`.
Option (3) needs the body to observe "`last` arrived early", which is part of the grammar's
stage-surfacing question.

### Alternation: the producer chooses

> **`choice` is deferred from layer 2's first implementation** (2026-10; §10 item 24). Nothing on the
> near-term roadmap needs it: the fixed-protocol header parser never changes beat count by branch
> (`header-parser-sketch.md`), and temporal `choice` first matters with IHL > 5, VLAN stacking and IPv6
> extension headers — the same milestone as the deferred dynamic-offset package (§10 item 15). The design
> below stands; it is just not built yet.

**Decided 2026-09, superseding the embedded-selector `choice` material above.** `choice` survives as a
constructor but carries **no selector**:

```text
datatype ip_payload choice { v4: stream(ipv4_beat); v6: stream(ipv6_beat) }
```

The *producing* function decides which branch its output takes, using ordinary value-level logic in its
own body, and publishes that decision as a **tag on the channel** — one more control wire alongside
`valid`, `last`, `ready` and `stage`, costing log₂(branches) bits. Consumers are then bound by it: they
must match on the tag before reading branch-specific fields, and exhaustiveness is checkable.

The virtue is that it puts three different things in three appropriate places:

| what | where |
|---|---|
| selector *logic* | in the producing function, as ordinary value-level code |
| choice *structure* | in the datatype, with no expression in it |
| choice *outcome* | on the channel, as a tag |

**This eliminates two clusters of questions that an embedded selector forced**, because the producer
always picks a branch the type declares:

- **The mandatory `else` and its don't-care semantics.** Those existed because a selector *expression*
  might match nothing. There is no unmatched case here.
- **Selector provenance** — the whole four-cell analysis of same-beat versus earlier-beat selectors, and
  the "late-arriving control puts data on the critical path to `fire`" cost. With no expression there is
  no provenance question; the producer decides however it likes internally, and by the time the tag
  reaches the channel it is a registered value.

**What it costs:** the stage FSM is not purely a counter. It gains a registered branch tag selecting
which per-branch transition table applies — so it is sized by stage count × branch count rather than
stage count alone. Still tens of bits, still no deep logic.

**DAG-only still applies**, for the same reason as before: loops in the choice graph give unbounded,
data-dependent extent and undecidable buffer sizing.

**And it resolves the `null` question.** An optional trailing stage is just
`choice { present: stream(T); absent: null }`, with the producer picking — which it can, since it knows
whether `last` already arrived. No separate mechanism needed.

*History:* an intermediate position — no `choice` at all, alternation purely as value-level sum types
and `match` inside parser functions — was recorded and then superseded by this one. It would have given
up the type system's knowledge that beat structure varied ("type-safe parsed output, untyped
lifecycle," `applications.md` option A). The producer-chooses model keeps that knowledge while still
keeping expressions out of datatype definitions, which was the original motivation.

### The access surface: a stage's view is live only during that stage

**Cross-stage field access is forbidden. Anything you need later is `scan` state.** The L4 load
balancer does not reach back for `i.eth.dst` while the body streams; it runs a `scan` whose accumulator
is a `five_tuple`, filled during the header stages and read thereafter.

Two reasons, and the second is the real one:

1. The storage appears **in the signature**, as the declared state type. A `scan` over `five_tuple`
   says "104 flip-flops" in the source rather than in a compiler report. Reporting an implied cost was
   considered and rejected — a cost that matters has to be visible where the code is written, which is
   the same reasoning §7 used to reject LSP inlay hints for island boundaries.
2. §2 says a layer-2 description is schedule-neutral only if its transitions are **causal and local** —
   next state a function of the current beat and current state. That is exactly what `scan`'s `step`
   receives. So forbidding cross-stage access is not an arbitrary restriction; **it is §2's causality
   criterion made syntactic.** Cross-stage field access would permit descriptions that violate it,
   which is precisely why it would then need cost-reporting to stay honest.

A useful consequence for the alternation work: since a selector can only reference what is already in
scan state, and scan state can only contain what was extracted from consumed beats, **causality holds
by construction** rather than needing scoping rules to enforce it.

### Position is unambiguous, because a channel can delimit only one variable extent

A `packet = seq { h1: single(V1); h2: single(V2); hb: single(V3); body: stream(V4) }` carries exactly
one `last` — the body's — and because `body` is the final stage, the body's `last` *is* the packet's
end. The three `single` stages are statically sized, so tracking them is a 2-bit counter: §2's
"static extent → the FSM evaporates" row.

This generalizes: **at most one variable-extent level is delimitable per channel**, because the bus
carries one `tlast`. A datatype with two variable-extent stages (`seq { a: stream(X); b: stream(Y) }`)
is not physically expressible on a single AXI-Stream at all — there is no delimiter to mark where `a`
ends. So the rule falls out of the boundary rule below rather than needing to be imposed.

### The top-level type, and what "external" constrains

**A NetFPGA pipeline stage's top level is `infinite(stream(axi_beat))`**, not a bare `stream` and
certainly not raw. The deciding argument was configuration scope, per the bounded-vs-unbounded decision
above: `ss() needle: single(string), haystack: stream(char)` and
`ss() needle: single(string), haystacks: infinite(stream(char))` describe genuinely different
applications — one needle per haystack versus one needle for the life of the design — and only the
explicit form can say which.

An earlier instinct that "top-level interfaces must be raw" was mis-scoped. It is not the lifecycle that
must be raw; it is the **base interface at an external boundary**:

> At an external boundary, the base interface must be exactly the physical wire budget, and the
> lifecycle's **delimiters** must map onto signals the external protocol already carries.

For AXI-Stream: base = `tdata`/`tkeep`, `stream`'s `last` ↔ `tlast`, and (when layer 3 returns)
`@ready_valid` ↔ `tvalid`/`tready`. Every part of the layer-2 description corresponds to a wire that
already exists, so the type is **pure description** — zero synthesized hardware at the boundary, which
is the L1 "describe & check" ambition landing where it should. Structure *above* the delimiters
(`seq`, `choice`, views) is free there, because it is reconstructed internally by counting beats —
"the state is the tag, no in-band bits needed." What you cannot declare is a lifecycle whose delimiters
the bus does not provide.

A **keyword marks these boundaries**. It is needed anyway: the contract already exists implicitly, since
`gapl_wrapper.v` instantiates `packet_body_processor` by name with a hand-written port list. The same
marker should serve the foreign-IP escape hatch §6 requires — a port connecting to something GAPL did
not generate — rather than inventing a second mechanism, and it also gives `Flattener` and the Verilog
emitter a single thing to key off for "this module's port list is load-bearing."

### Definition syntax (decided 2026-10)

An alias form for a single constructor and a braced form for `seq` / `choice`, whose entries look like
record fields — mirroring the existing `interface` forms:

```text
datatype words of word stream(word)

datatype packet of axi_beat seq {
    h0:   single(eth_beat);      // eth_beat is a view of axi_beat
    h1:   single(ipv4_beat);
    body: stream(axi_beat);
}

datatype ip_payload of axi_beat choice {
    v4: stream(ipv4_beat);
    v6: stream(ipv6_beat);
}

datatype frames(n: integer) of axi_beat repeat(axi_beat, n)
```

- **Constructor arguments are datatypes**, and a bare interface there means `single` — the same rule as in
  function signatures — so `stream(stream(char))` and `infinite(packet)` nest naturally.
- **The base is written explicitly, with `of`.** §4's anchoring rule — one base interface per datatype,
  pinning the wire budget, since every beat on the channel is physically the base — could be inferred from
  the leaves (every view knows its base), but writing it makes the wire budget visible in the declaration,
  matches `view … of …`, and gives the checker a target: every leaf must be the base or a view of it.
- **The constructors are keywords**: `datatype`, `single`, `stream`, `infinite`, `seq`, `choice`, `repeat`
  (`null` already is one). None was in use as an identifier across the repo's GAPL — except `repeat`, an
  existing stdlib function (`repeat(I, factor, operation)`, function iteration) with 15 call sites. **The
  stdlib function is renamed `iterate`**, a mechanical edit made when `repeat` becomes a keyword; the
  constructor keeps the name the doc uses throughout. Renaming the constructor instead (`exactly`, `times`)
  was the alternative.

**Compatibility, refined (2026-10).** Purely name-based compatibility left unnamed constructor applications
unusable — a port `infinite(packet)` had no name to declare an intermediate node with. The standard fix from
nominal languages with generics (`List<Packet>` equals `List<Packet>`):

- **Declared names are nominal**: two `seq`/`choice` datatype declarations with identical structure are
  distinct types (likewise views);
- **constructor applications compare structurally over their arguments**: `infinite(packet)` equals
  `infinite(packet)` — same constructor, same named argument — so `declare d: infinite(packet)` works;
- **the alias form is transparent**, as for interfaces: `datatype pkts of axi_beat infinite(packet)` is just
  a name for `infinite(packet)`.

**In signatures and bodies** (decided 2026-10): one `datatypeExpression` rule serves ports, datatype
definitions, declared nodes and generic arguments — a constructor applied to datatypes, a name (interface,
view, datatype, generic parameter), or an interface expression like `wire[8]`. A `@pure` function's ports
must all be `single`; a function with a multi-beat port must be `@valid` or `@ready_valid`. **A multi-beat
channel connects whole in wiring** — routed, named, passed to a call, but never `.field`/`[i]`/sliced, since
its beats arrive over time; unpacking happens through combinators. That rule was judged too restrictive
to be usable without a good way to unpack a `seq`, which is what stage-generic functions provide (§6,
"Stage-generic functions").

### A general principle, now decided three times

**GAPL requires explicit conversions at layer boundaries.** No implicit widening (view → base), no
implicit lifting between lifecycle levels (§6), and mandatory call-site coercion once layer 3 returns
(§5). Bare-means-`single` is not an exception: it is notation for how a written type is *read*, not a
silent conversion of a value at a connection.

---

## 5. Layer 3 — timing discipline (new)

Three protocols. (This section originally opened "Two protocols only"; `@valid` was readmitted in
2026-09 — see below.)

| | producer may stall | consumer may stall | may join |
|---|---|---|---|
| `@pure` | no | no | n/a — no extent |
| `@valid` | yes | no | **no** |
| `@ready_valid` | yes | yes | yes |

Cells of a 2×2 defined by **who may stall**. The remaining cell (consumer-only) is degenerate: a
producer that can never stall means data is always available, so the consumer gates its own state and
uses `@pure`.

**Three protocols, and they correspond exactly to §2's three regimes** — which is the strongest
argument that this is the right number:

| §2 regime | protocol |
|---|---|
| static extent, no backpressure — "the FSM evaporates at compile time" | `@pure` |
| data-dependent extent, no backpressure — "real FSM register, no handshake" | `@valid` |
| data-dependent extent, backpressure — "FSM + handshake + buffers" | `@ready_valid` |

With only two protocols, one regime had no name.

### `@valid` — dropped, then readmitted with a rule

**Readmitted 2026-09, under one restriction: a `@valid` function may fork but may not join.** To fork
*and* join you create an island, exactly as with `@pure`. The original rejection (preserved below,
because its analysis is what the restriction is answering) held that "every one of its correctness
properties is an unchecked obligation." The restriction changes the status of three of the four:

| obligation from the original rejection | under fork-but-no-join |
|---|---|
| equal-latency forks | **evaporates** — branches need alignment only because they eventually meet; forbid joining and latency skew stops mattering |
| at most one stream input | **becomes a rule**, not an obligation |
| nothing downstream ever stalls | **becomes checkable** — mandatory call-site coercion already catches wiring a `@valid` producer to a stalling consumer |
| init before stream | **survives** — a `@valid` consumer cannot wait for a configuration value |

The one residual turns out to be **already forbidden by the no-join rule** (settled 2026-10). A
configuration port is a second input channel, and firing a function with two input channels requires
both valid — `fire = valid_a && valid_b` — which *is* a join. So `@valid` functions cannot take
configuration ports at all. (An earlier draft offered "require the config port to be `@ready_valid`" as
an alternative; that is incoherent, since a function carries exactly one protocol and per-port overrides
are rejected.) The escapes:

- **compile-time configuration** → a static parameter, which has no arrival-timing problem;
- **runtime configuration** → make the whole function `@ready_valid`, where §4's sticky latch lets it
  stall until the value arrives.

Note the difference in kind from what was rejected — the original argument was *expose it and trust
the user*; this is *expose it with the dangerous compositions forbidden*.

**Where the no-join check lives** (settled 2026-10): alongside coercion checking. Both are per-call-site
protocol checks, and both need only protocol-per-function and datatype-per-channel, which are known after
resolution — so it can run early with a diagnostic pointing at the offending call. The rule: *inside a
`@valid` function's body, no call may take more than one input channel.* Fork-and-join is not banned
outright; it goes **inside a single-input `@pure` island**, where there is no handshake at all, so
forking and recombining are ordinary wires and gates rather than a join in the handshake sense. The
island's boundary has one input and no join.

**Two consequences.** `@valid` is what the NetFPGA pipeline actually speaks, so this is the protocol
that lets `processor_controller` disappear without forcing full `@ready_valid` into the kernel. *(Wrong —
corrected 2026-12-10: the pipeline is AXI-Stream, ready/valid; `@valid` is only the kernel's view inside the
wrapper, and a kernel without the wrapper's freeze must be `@ready_valid`. See "Correction: the NetFPGA pipeline
is ready/valid".)* And it
may substitute for §10 item 11, the downgrade pass, which exists specifically to recover `@valid`-like
efficiency from `@ready_valid` automatically — less urgent once you can simply write it.

### The original rejection, preserved

`@valid` (producer-only stalling) is the natural third cell and is what the NetFPGA pipeline actually
speaks *(wrong, corrected 2026-12-10: the pipeline is ready/valid; `@valid` is what the wrapper presents to the
kernel)*. It is excluded from the surface language because **every one of its correctness properties is an
unchecked obligation**: init before stream, equal-latency forks, at most one stream input, nothing
downstream ever stalls. None is checkable without static latency analysis, and the failure mode is
silently dropped data. `@pure` and `@ready_valid` are each safe by construction.

It survives in the NetFPGA boundary wrapper, written once, where the "downstream never stalls"
assumption is stated in one place rather than implied everywhere.

**Do not re-expose it to recover performance.** The right move is an optimization pass: let the user
write `@ready_valid` and have the compiler downgrade where it can prove nothing downstream stalls — a
backward reachability question over the elastic graph (does any rate-reducing combinator, join, or
stalling sink lie downstream?). Far easier than the latency analysis `@valid` would need, and it inverts
the burden correctly: the compiler proves the unsafe thing safe rather than the user asserting it.

Same shape as the `register` decision: the dangerous construct lives in the compiler, not the surface
language.

### The annotation goes on the function; call sites coerce

```text
function f()@pure    i1: wire, i2: wire => o: wire { ... }

function g()@ready_valid i1: wire, i2: wire => o: wire {
    i1, i2 => f()@ready_valid => o;   // coercion: an island, with a join before it
}
```

> **Syntax settled (2026-10)** — the example above is the older illustrative form. Decided:
>
> ```text
> function f() i1: wire, i2: wire => o: wire { ... }      // unannotated = @pure
>
> @ready_valid function g() i1: wire, i2: wire => o: wire {
>     i1, i2 => f()@ready_valid => o;   // an island, with a join before it
> }
> ```
>
> - **`@` + name, not keywords.** A new `@` token followed by an ordinary identifier; the resolver
>   accepts `pure`, `valid`, `ready_valid`. `valid` cannot be reserved — the stdlib already has an
>   interface `valid(T)` (`StandardLibrary.kt:45`) and it is a common field name — and nothing else
>   gets reserved either, so the set can grow without touching the lexer.
> - **On a definition, the annotation leads**, decorator-style. **No annotation means `@pure`**, so
>   every existing function keeps its meaning and layer 3 stays purely additive. ("Every function carries
>   a protocol" below still holds; the unannotated case simply carries `@pure`.)
> - **At a call site, an annotation marks an island and nothing else.** It always names the *caller's*
>   protocol, since a coercion converts the callee into it — so it carries no new information, and its
>   whole job is to make the island visible. It is **required** when the callee's protocol is below the
>   caller's, an **error** when they are equal (there is no island), and an **error** if it names anything
>   but the caller's protocol. Every `@` at a call site is an island, and every island has one. It
>   attaches to the call; the resolver rejects it anywhere a call is not being made.
> - **Function-typed parameters are `@pure` only, for stage 2.** `operation: I => O` carries no
>   protocol, so passing a protocol'd function as an argument is an error. Combinators over protocol'd
>   operations belong with layer 2's combinators; if needed later, the parameter type extends to
>   `(I => O)@valid`.
> - **Out of scope until 2b:** how `valid`/`ready` are named as Verilog ports.
>
> **Renamed `@dataflow` → `@pure` (2026-10).** Everything in this document, including text written
> before the rename, now says `@pure`. The reason: once layer 2 forbids explicit registers in user code
> (§6, "`@pure` is combinational"), every user function in this protocol is a pure function of its inputs
> each cycle. Considered and not taken: `@lockstep` (names the timing property — every port advances
> every cycle — and has no exceptions) and `@bare` (names it by its handshake wires, matching `@valid` /
> `@ready_valid`). Known exceptions to the literal reading, all temporary or internal: the `register`
> primitive and the stdlib lifecycle FSM are `@pure` but stateful, and until layer 2 so is existing user
> code that still uses `register`.

- **Coercion is mandatory where protocols differ.** `i1, i2 => f() => o;` is a type error. **That error
  is the entire enforcement mechanism** — without it, islands get created invisibly and their cost
  becomes unreadable again.
- **Upgrade only.** `@pure => @ready_valid` is always sound. The reverse requires proving the
  function never stalls, so it is illegal.
- One definition, many protocols: `add` is written once as `@pure` and instantiated as
  `add()@pure` in a datapath or `add()@ready_valid` at a boundary. This is layer-3 swappability
  realized syntactically.

### The coercion matrix (decided 2026-10)

The protocols are totally ordered by what they tolerate — `@pure` (no gaps, no stalls) < `@valid`
(gaps) < `@ready_valid` (gaps and stalls) — and **a call is legal exactly when the callee's protocol is
at or below the caller's.** This generalises "upgrade only" to all three. A callee can always be *made*
to tolerate more, by freezing it; nothing can make a callee *produce* less — gaps cannot be hidden from a
consumer that assumes none, and stalls cannot be absorbed by a consumer that cannot stall.

| caller ↓ / callee → | `@pure` | `@valid` | `@ready_valid` |
|---|---|---|---|
| **`@pure`** | — | ✗ gaps would read as data | ✗ |
| **`@valid`** | ✓ A | — | ✗ its stalls would drop data |
| **`@ready_valid`** | ✓ B | ✓ C | — |

- **A — `@pure` in `@valid`.** The island runs every cycle and `valid_out = delay(valid_in,
  latency)`. The no-join rule limits the callee to one input channel.
- **B — `@pure` in `@ready_valid`.** The island below: a join over the input `valid`s, the island
  frozen while its output is stalled, and `valid` carried through a delay line frozen the same way.
- **C — `@valid` in `@ready_valid`.** Freeze the callee while its output is stalled, so it never needs to
  stall itself; `valid` comes from the callee, and `ready_in` is the same not-stalled signal.
- **Zero-input callees** (constants, `zeros`): `valid = 1`, no join.

**A port is a channel.** Each input port of a protocol'd function carries its own `valid` (and, under
`@ready_valid`, its own `ready`); a function with several input ports joins them when it fires. Already
implied by the island example below, which joins `f`'s two ports, and by `@valid`'s "at most one stream
input" rule — so **a `@valid` function has at most one input port**. A multi-operand computation in a
`@valid` context bundles its operands into one record, or happens inside a `@pure` island (which is
where fork-and-join goes anyway).

**Per-port protocol overrides are rejected, not merely deferred** (clarified 2026-09; an earlier draft
of this section said both that "mixed protocols across ports are fine and common" and that overrides
were "not supported yet," which contradicted itself).

The motivating case was a configuration value alongside a stream — seemingly a port that wants
`@pure` while its neighbour wants `@ready_valid`. Supporting that introduced problems of its own,
and the case turns out to be served by **lifecycle choice instead of protocol choice**: a configuration
value that persists for the life of the application is a `single` over an `infinite` lifetime, which §4
already lowers to a sticky latch — it participates in the join until it first arrives, then latches and
drops out. So a function carries one protocol, and the situation that appeared to need two is expressed
in layer 2.

### Assigning protocols (2026-09)

**Every function carries a protocol.** There is no unannotated state.

**Every existing GAPL function is already `@pure`**, and this is not a coincidence to be checked
case by case — existing code uses bare interfaces throughout, bare interfaces are implicitly `single`
(§4), and `@pure` requires exactly that every port be `single` (§6). So **layer 3 is purely
additive: no existing program changes meaning.** That is worth protecting as the design proceeds.

**`oneach` is transparent.** It emits no hardware of its own, and it inherits the protocol of the
function it wraps — which has temporal extent and is therefore `@ready_valid`.

**The protocol set is closed: `@pure`, `@valid` and `@ready_valid`, hardcoded.** (Originally written
as just `@pure` and `@ready_valid`, before `@valid` was readmitted.) This **defers goal 6** from
§1 ("protocols are user-definable, not a fixed builtin menu"), which is also a standing item in
`brainstorming/future-work.md` as "how to allow the user to define arbitrary handshakes." Recorded as a
deliberate deferral rather than left to silently contradict the goal list.

When it is picked up, §2 supplies the framing and makes the problem much smaller than it sounds:
"everything else in layer 3 — valid/ready, credits, static schedules — exists only to compute `fire`."
A user-defined protocol is therefore a user-defined way to compute `fire`, not an open-ended handshake
description language.

### Islands

A coercion site is an **island**: a region that freezes as a unit. The boundary is a function boundary,
which matters because the out-coercion needs uniform latency across all paths — and
`MinimalRegisterSolver`'s `VirtualIONode` constraint already gives exactly that per module.

**So creating an island means writing a `@pure` function and promoting it inside a `@ready_valid`
one** (confirmed 2026-09). There is no separate island-declaration mechanism; function boundaries are
the only boundaries.

**Do not conflate this with the external-boundary marker** from §4. That one marks a port connecting to
something GAPL did not generate — it bars views, pins the base interface to the physical wire budget,
and doubles as the foreign-IP escape hatch §6 requires. An island marks a *protocol transition*, which
is an internal concern. The two coincide at the top-level module, which is both, but they answer
different questions and merging them would be confusing later.

- **In-coercion** (`@ready_valid → @pure`) is the **join**: `fire = (∧ valid_i) && ready_out`,
  `ready_i = fire`. Its arity is the coerced function's input port count — visible in the signature.
- **Out-coercion** (`@pure → @ready_valid`) is `valid_out = delay(fire, latency)`, plus
  `enable = fire` on every register in the island.

  > **Corrected (2026-10): the enable is `ready_out || !valid_out`, not `fire`.** `fire` requires a *new*
  > valid input, so with latency > 0 a gap in the input would freeze the island and the item already
  > inside would never drain until more input arrived — a packet's last beat could sit there
  > indefinitely. The enable must depend only on the output side: the island advances whenever its
  > output can move, i.e. downstream is ready *or* the output slot is empty. The second term fills
  > bubbles; it costs one OR gate (`valid_out` is registered when latency > 0, so it adds no new
  > combinational path), and was preferred over the plainer `enable = ready_out`. The input side follows:
  > `fire = (∧ valid_i) && enable`, each `ready_i = fire`, and the `valid` delay line shifts on `enable`,
  > taking `∧ valid_i` in. With latency 0 there are no registers, and this reduces to the join alone.
  > The same enable freezes a `@valid` callee in coercion C.

**Islands are rate-preserving by construction, and this enforces itself.** A `@pure` function cannot
contain a `fold` or `regroup`, because those are lifecycle-aware and need a handshake. So
`valid_out = delay(fire, latency)` is always correct without a separate check.

**Joins belong at merge points, not blindly at every function boundary.** A function that merely routes
whole channels to sub-functions needs no join — the merge happens inside the callee. Since `Flattener`
usually runs in `RECURSIVE` mode (module boundaries survive), this needs a per-function
**channel-merge summary** — which input port subsets are merged internally, which outputs fork from
which inputs — computed bottom-up, structurally like `HierarchicalMinimalRegisterSolver`'s timing
summaries.

### Lowering

- `enable` becomes a port on every generated module, threaded down the hierarchy, applied at
  **serialization**: every `always @(posedge clk)` becomes `if (enable)`. The netlist IR never models
  it, so `Retimer`, `CombinationalLoopDetector`, and the graph converters keep working unchanged.

  > **Two corrections (2026-09), both verified against the code — see §8.** First, this is **already
  > implemented**: the serializer emits `if (reset) r <= 0; else if (enable) r <= next; else r <= r;` for
  > every register, and both signals are already threaded, which is how `gapl_wrapper.v` passes
  > `.enable` into the kernel today. Second, "keep working unchanged" holds **only while all registers
  > are interchangeable.** Retiming does not move registers — it deletes them, collapses them into
  > integer edge weights, and re-synthesizes anonymous shared shift registers whose bits aggregate
  > across unrelated sources. Per-lifecycle reset would make accumulators distinguishable from pipeline
  > registers, and nothing survives retiming to carry that distinction. See §10 item 6.
- `valid`/`ready`/`last` **do** become real netlist wires, materialized **before** the transformer
  pipeline, so the `VirtualIONode` lag constraint keeps them aligned with the data they qualify.

  > **The stated reason is retired (2026-09); the conclusion is weaker than it looks.** Retiming happens
  > *inside* islands, islands are `@pure` and therefore have no `valid`/`last` at all, and the
  > out-coercion **synthesises** `valid_out = delay(fire, latency)` from the island's known latency. So
  > nothing travels through retimed logic needing alignment, and "materialize early to stay aligned" is
  > not a requirement. The hand-written precedent is `cms/processor.gapl:53-55`, which delays
  > `valid`/`keep`/`last` by one to match its latency — delay-at-boundary, not carry-through. What
  > replaces this is in "Realization" below.
- Inside a stall island, retime with **plain registers plus one island-wide enable**, not elastic
  buffers. A full-throughput elastic buffer costs roughly 2× the flip-flops plus control, and buys
  nothing when everything freezes together. Elastic buffers are for cutting the **backward `ready`
  path**, which is combinational, has no registers, and is therefore invisible to retiming.

  > *Wording clarified 2026-09: "island-wide," not "global."* There are two different enables and
  > conflating them causes confusion. The **wrapper's** enable (`processor_controller`) is one signal
  > for the entire kernel, hand-written, and is the thing this design deletes — it is why
  > `axis_mutual_exclusion` has to serialize packets around the kernel. The **island** enable is
  > compiler-generated per `@pure` function. Same mechanism, radically different granularity; the
  > second is what replaces the first.

- **Elastic buffers as the *general* retiming primitive: considered and deferred (2026-09).** The
  proposal was for retiming to insert FIFOs rather than plain registers everywhere, so backpressure
  propagates correctly with no enable at all. Deferred for three reasons:
  - **The elastic graph is coarse — islands are its nodes.** All the deep combinational paths (MD5's 64
    rounds, AES's 10, the hash functions) live *inside* islands, where plain registers are correct. What
    remains between them is shallow: a stage counter, a comparator, a join computing
    `fire = (∧ valid_i) && ready_out`. Few edges, so few buffers. Contrast fine-grained elastic HLS,
    where every operation is a node — which is why buffer placement is MILP-hard there (Josipović et
    al., §9) and a much smaller problem here.
  - **It would not fix the timing problem we actually have.** `md5-lifecycle-sketch.md` finding 3 is the
    `fold` recurrence, where register count around a cycle is invariant so nothing can pipeline it.
    Elastic buffers do not change that invariant. C-slow retiming is the fix there, not buffering.
  - **Deferring costs nothing to reverse**, because the decision that *would* be expensive to retrofit —
    `ready` being modelled in the netlist IR — is being taken anyway, for independent reasons.

  **Revisit trigger**, stated narrowly on purpose: *a path in the elastic layer between islands that
  fails timing and cannot be fixed by restructuring the islands.* A failing path inside an island is
  ordinary retiming's job; the backward `ready` path is already handled by boundary buffers above; a
  recurrence is C-slow's.

This is what `processor_controller` in `gapl_wrapper.v` does today, hand-written once at the top level.

### Realization: what actually gets built

Worked out 2026-09. This covers both layers, since "what the compiler emits from a datatype" spans
them; §4 points here.

**No new IR — two annotations on the existing one.** A whole function carries one protocol (per-port
overrides are rejected), and a call to a differently-protocol'd function gets a coercion island whose
ports speak the caller's protocol. So *within* one function every channel has the same handshake
structure, and its presence needn't be represented per channel. Mark **protocol per function** and
**datatype per channel** on today's `Module`/`MutableModule`, and every control wire is derivable:

| control wire | derived from |
|---|---|
| `valid` | protocol — `@valid`, `@ready_valid` |
| `ready` | protocol — `@ready_valid` only |
| `last` | datatype — one per bounded level |
| `stage` | datatype — `seq` |
| branch tag | datatype — `choice` |
| `enable` | coercion structure — where the islands are |

So the high level never models wires; it models the things wires are derivable from. A parallel
representation is unnecessary, and this matches a pattern the codebase already uses for coarse views
(`HierarchicalLeisersonCircuitGraph`, `CombinationalLoopDetector`'s port-reachability summaries).

**Transmitted vs derived.** The useful split among those signals is not by name but by *who holds the
information*:

- **Derived** — computable by the consumer from a counter against the static structure: `stage`, a
  `repeat`'s iteration index, and `last` *when the extent is static*.
- **Transmitted** — the consumer cannot compute it: `last` when the extent is **data-dependent** (a
  `stream`), and a `choice`'s branch tag.

The criterion is §2's static-versus-data-dependent extent axis again. A `stream`'s `last` must arrive on
a wire for the same reason a `stream`'s FSM cannot evaporate at compile time.

**Which settles what crosses module boundaries (decided 2026-09):**

> **A channel carries exactly what the consumer cannot derive, and nothing else.**

So the crossing set is `{valid, ready, last, branch tag}` — the transmitted signals, which cross by
definition since the producer holds information the consumer lacks. **`stage` is re-derived locally**,
per module, by counting `fire`s against the static structure and resetting on `fire && last`. Note a
`choice` makes the stage structure differ per branch, so deriving `stage` needs the branch tag — which
is transmitted anyway, so the dependency is already satisfied.

The alternative — transmitting `stage` — is not free: it would have to stay aligned with its data
exactly as `valid` and `last` do, widening the delay lines those already require by log₂(stages) bits
per stage. Re-deriving costs a counter but *no* delay line, since it is computed at each stage from
signals already aligned there. Both are small, and smaller still because the elastic layer is coarse —
"per module" means per island boundary, not per gate. The single-source-of-truth objection to deriving
in N places dissolves too, since the derivation lives in one stdlib function instantiated N times.

> **Superseded (2026-10):** the lifecycle FSM and the combinators are **compiler-built components**, not
> stdlib GAPL — computing `fire` and position needs raw `valid`/`ready`, which bodies cannot see. See "How
> combinators are built, and how position reaches user code" in §6. The paragraph below is the original
> reasoning.

**The lifecycle FSM is a stdlib GAPL function**, not compiler-synthesised nodes. Everything it needs —
a register for the stage, one for the branch tag, comparators, an increment, muxes — is expressible in
GAPL, and it is parameterised by *static* properties of the datatype (stage count, which stage is the
trailing stream, branch count). Lowering a datatype becomes *instantiating* it. That keeps it on §6's
stdlib line (hardware whose source you can read), makes it testable as ordinary GAPL through `sim-test`,
and needs no new synthesis machinery in `NodeBuilder`. The `fire` gating and the lifecycle reset are
both **muxes on the register's input**, so the register stays ordinary and its only special property is
*don't retime me* — and because the FSM is a function, that pinning is expressible per-module rather
than per-register.

Note a stateful function is still `@pure`: the rule is that every *port* is `single`, which says
nothing about registers inside.

> **Narrowed (2026-10).** True of the stdlib lifecycle FSM, which is plumbing the compiler places inside
> protocol'd functions and is never coerced into an island. For user code the rule is now stronger:
> **`@pure` functions are combinational** — see "`@pure` is combinational" in §6.

**`fire` is §2's layer-2/layer-3 interface, not a channel wire.** It is one AND gate computed locally at
each consumer — `fire = valid` under `@valid`, `fire = valid && ready` under `@ready_valid`. Feeding the
FSM `fire` is what makes the same stdlib function work under both protocols with nothing parameterising
the difference, which is §2's swappability claim made concrete.

**The coercion plumbing is three pieces, and one is already built.**

| piece | how |
|---|---|
| the join — `fire = (∧ valid_i) && ready_out`, `ready_i = fire` | stdlib function, parameterised by arity |
| the out-coercion delay — `valid_out = delay(fire, latency)` | stdlib function, parameterised by depth |
| `enable` threading | **already exists** — see §8; every generated module has the port and every register is already gated |

> **Superseded (2026-10): the plumbing is first-class compiler primitives, lowered late — not stdlib
> functions.** Decided as stage 2's topic 6. Three options were weighed:
>
> - **(a) new compiler primitives** (join, `fork_eager`, `fork_lazy`, the `valid` delay line, the
>   island enable) as `PredefinedFunction` kinds;
> - **(b) a raw handshake syntax** ("Tier 4", §6) so the plumbing is readable stdlib GAPL — costly:
>   `ready` flows backwards, so a body would drive a wire on an *input* port; `valid` collides with the
>   stdlib `valid(T)` record's field; and a join over *n* separate channels needs variable arity;
> - **(c) gates built in `NodeBuilder`** from existing primitives, like views.
>
> **Chosen: (a), with a late lowering step.** The primitives stay first-class through the transformer
> pipeline, retiming included. One function in `analyzer` expands them into ordinary gates and
> registers; the compiler calls it just before Verilog emission, and `simengine` calls it when loading a
> design — so neither needs per-primitive support. Only what runs before lowering must know them:
> retiming and its delay model, and `ConstantSimplifier`. Cost: roughly (c) plus a fifth, since the
> expansion is the code (c) would have written anyway.
>
> Why not (c): the switch is one-way. Going (a) → (c) means calling the lowering earlier; going (c) → (a)
> means rebuilding the plumbing, since nothing marks which `and` is a join or which register is a done
> bit. And first-class plumbing pays off later, in a problem already on the books — **retiming erases
> register identity** (§8, §10 item 6). Done bits and `valid` delay lines are control state; as opaque
> primitives retiming cannot shuffle them like datapath registers, which is the pinning they need. A
> C-slow pass needs the same distinction (a `valid` delay line deepens ×*C*, done bits get one copy per
> slot), and so do several planned channel-level passes: the `fork_lazy` reconvergence check, the
> downgrade pass (§10 item 11), deadlock diagnostics (§10 item 9), elastic buffer insertion.
>
> **Still no separate layer-3 IR.** A channel-level graph (islands as nodes holding today's netlist,
> channels as edges) is what those passes want, but with first-class primitives it can be *derived* from
> the existing IR when a pass needs it — islands are call nodes, plumbing primitives are identifiable,
> channels are their ports — the same move `CombinationalLoopDetector` makes for port summaries. Build a
> separate IR only once a pass needs one.
>
> **`valid` and `ready` are ordinary extra IR ports** on protocol'd functions: per channel `i`, an input
> `valid` under `@valid`, plus an output `ready` (it flows backwards) under `@ready_valid`. Retiming,
> `simengine`, Verilog emission and `simgen` already handle extra ports. In Verilog they are named
> `i$$valid` / `i$$ready`: record fields are joined with `$`, so `i$valid` would collide with a port
> `i: valid(T)`, and since GAPL identifiers cannot contain `$`, a doubled separator can never collide
> with anything a user writes.

**Ordering: FSM early, coercion delay late.** The lifecycle FSM derives from the datatype and is fully
known at netlist-build time. The out-coercion's delay depth is the island's *latency*, which **retiming
determines** — an island may be combinational before retiming and *k* stages after. So the coercion
plumbing is a **post-retiming pass**. This is precisely why §5 cares about the `VirtualIONode`
constraint: forcing all of a module's outputs to share one lag is what makes "the island's latency" a
single well-defined number rather than a per-path one.

**Open from this work:** how `stage` and the branch tag are *surfaced* to a consumer's body (§10 item
14 — really a grammar question); and two small checks — whether a static `clog2` exists or needs
writing by static recursion, and `if_else`'s actual signature. (Scope-tagging of lifecycle registers,
formerly listed here, turned out to need no mechanism — see "State scoping" in §6.)

### Fork and join

**Where forks and joins may happen (decided 2026-09, recorded 2026-10).** Proposed on 2026-09-17
alongside `@valid`'s readmission; only the `@valid` half was recorded at the time.

| protocol | fork | join |
|---|---|---|
| `@pure` | ordinary fanout | ordinary wiring and gates |
| `@valid` | implicit and free — there is no `ready` | ✗ — only inside an island |
| `@ready_valid` | **explicit only:** `fork_eager()` / `fork_lazy()` | **only at an island** (coercion B) |

- **Joins happen only at islands**, and islands are explicit coercions, so there is nothing to infer. This
  makes the "channel-merge summary" in "Islands" above unnecessary. Passing several channels into a
  `@ready_valid` callee is not a join — the channels just connect, and the callee deals with them.
- **No `join()` function.** The island *is* the explicit join (see the `join`/`zip` bullet below). The
  `single` equivalent of `zip` — wait for one item from each input, emit a pair — is a coercion of a
  pure-wiring packing function, so it needs a stdlib function, not a primitive:
  `x, y => make_pair(t, u)@ready_valid => p`, where `make_pair` is `@pure a: T, b: U => o: pair(T, U)`.
  Its contract, |a| = |b| = |o|, is automatic for `single`. Other ways of combining `single`s — first
  arrival, arbitration, round-robin — depend on arrival order rather than values, and belong to §6's
  `merge`/`select` family in layer 2.
- **Multi-output islands are allowed, and their outputs behave as an eager fork**: one done bit per
  output, and the island advances once every output has been taken or is empty. Symmetric with the
  input side: an island's input is a join and its output is a fork, and both are explicit because the
  coercion is. (A stricter rule — coerced callees must have exactly one output — was considered and not
  adopted.) §10 item 8's concern, outputs at genuinely different *rates*, cannot arise with `single`
  ports, since each output emits once per `fire`; it returns with layer 2 alongside
  `header-parser-sketch.md` finding 6.
- **`fork_lazy` can deadlock when its branches rejoin with unequal latency**: the short branch reaches the
  join first, the join cannot fire without the long branch's item, so the short branch never becomes
  ready — and a lazy fork will not deliver to the long branch until it does. `fork_eager` cannot
  deadlock this way. Because joins only happen at islands, reconvergence is visible to the compiler, so
  a `fork_lazy` whose branches meet at a join could be rejected; that check is deferred.

- **Lazy vs. eager is a fork distinction, not a join one.** A lazy fork asserts valid only when all
  consumers are ready (cheap, couples consumers, deadlocks on unequal-latency diamonds); an eager fork
  stores one copy and tracks *n* done-bits so consumers take independently.
- **Eager fork is a genuine primitive; "eager join" is not.** A fork sends the *same* data to *n*
  consumers, so sharing one copy plus *n* done-bits costs `width + n` bits where *n* FIFOs would cost
  `n × width`. A join carries *different* data per input, so tolerating skew means storing each one
  anyway — `join ∘ fifo-per-input` is already minimal. Decompose it.
- **Multi-output functions imply a fork**, and "partially delivered" is a real state — which is why an
  eager fork needs a register per output. The strategy choice needs somewhere to live in the syntax.
- **`join` is a lowering artifact; `zip` is a value-level combinator.** Conflating them is what creates
  an arity problem. Joins are generated (any arity, ports keep their own names and types); `zip`
  materializes the pairing as data.
- **`align` over `zip` when lengths may differ.** `align: stream(T), stream(U) => stream(pair(valid(T), valid(U)))`
  is total. This is *already invented* in `brainstorming/archive/protocols.md:290` as
  `function combine() ... => o: pair<valid<datatype>, valid<datatype>>`, and the stdlib already has
  `valid(T)`.
- **`zip` on unequal lengths: no static check, no hardware error handling — but implement it to
  deadlock, not desynchronize.** Requiring both `last`s to coincide costs the same as the alternative and
  gives a stalled pipeline you can see on a waveform, instead of permanent corruption of every
  subsequent lifecycle. Put the actual assertion in `simengine`, where it is free.

---

## 6. Combinators and state

**`register` is restricted to the stdlib**, not removed. `register` is exactly `scan` over an infinite
unit stream, so nothing is lost in principle — but the analogy to structured programming cuts finer than
it looks: Böhm–Jacopini needs `while`, not just `for`. Dropping `register` while offering only `fold`
and `map` would be dropping `goto` *and* `while`.

Four requirements before restricting it:

1. **`scan`, not just `fold`** — state visible during the lifecycle, not only at the end.
2. **A global/unbounded lifecycle** so cross-lifecycle state has a home (CMS's sketch).
3. **Memory as a distinct primitive** — random access is not a scan under any encoding.
4. **An explicitly marked escape hatch** for stdlib primitives and foreign IP; the elastic machinery
   cannot be built from itself.

Deferred but eventually needed: a time-multiplexing combinator with an explicit initiation interval,
which is where resource sharing gets recovered.

### `@pure` is combinational (decided 2026-10)

The restriction above, stated as the rule it amounts to: **`@pure` functions are combinational.
Registers exist only inside the stdlib (combinators, the lifecycle FSM) and inside protocol'd
primitives.** All pipelining comes from retiming — already true of MD5, which has no `register` at all.

**Why it matters for layer 3:** it settles what an island's latency is. An island — a `@pure`
function coerced into `@valid` or `@ready_valid` — has latency **0 before retiming**, which is what
`simengine` sees, and afterwards exactly what retiming created; starting from zero on every path, that is
well-defined per input–output pair, and the post-retiming delay pass reads it off. No uniformity check,
no padding. (The alternatives were to reject unequal path latencies with a diagnostic, or to pad them
silently; the second violates goal 7.)

**Enforcement is staged.** The full rule lands with layer 2, in the same change as `scan`, which is what
replaces the registers in today's application code. Until then — i.e. in stage 2 — only the narrower
consequence is checked: **a function coerced into an island must be register-free**, transitively.
Register-using code keeps working exactly as today while everything around it stays `@pure`.

**Every current use of a register has a home** (checked 2026-10, when asked whether anything would block
enforcement — nothing does, but three homes are undesigned):

| need | eventual home | designed? |
|---|---|---|
| state within a lifecycle (CMS, regex, `email-with-opt`, `count-min`) | `scan` / `fold` | yes — layer 2 |
| state across lifecycles (HyperLogLog) | `standing_scan` | yes — layer 2 |
| hand-aligned control delay (`cms/processor.gapl:53-55`) | layer 3's generated coercions | yes — stage 2 |
| pipelining for timing | retiming | already the case |
| large random-access state | a memory primitive (prerequisite 3 above) | **no** |
| fixed-latency hard macros (BRAM, DSP, vendor IP) | escape-hatch primitives (prerequisite 4) | **no** |
| state advancing every clock, not every beat (token-bucket refill) | — | **no** (`applications.md`) |
| iterative datapaths (one AES round per cycle) | time-multiplexing combinator (§10 item 10) | deferred; everything unrolls today |

Two of these fit the rule without special cases. **Hard macros** have real fixed latency, so they are
naturally `@valid`/`@ready_valid` primitives with a declared latency — and the coercion matrix (§5)
already forbids calling one from `@pure`. **Every-clock state** has a plausible answer: a zero-input,
always-valid source with a `standing_scan` over it is a counter that advances every cycle. The subtlety is
that inside a `@ready_valid` island a downstream stall would freeze it, and a refill timer must keep
counting through stalls — so it has to live where nothing stalls, in `@valid` or as its own island.

**Structuring *enables* the optimization you most need.** C-slow retiming — the fix for the fold-loop
problem below — is only safe if the compiler can prove successive iterations are independent. With state
expressed as `scan`/`fold` over an explicit lifecycle it can; with a raw `register` in a user-written
feedback path it cannot.

### How combinators are built, and how position reaches user code (decided 2026-10)

> **Partly superseded (2026-10) by "Stage-generic functions" below.** Still standing: combinators are
> compiler-built, there is no body syntax for querying lifecycle machinery, and a stream's per-beat
> position reaches a `scan` step as data (`last(T)`). Superseded: the *indexed* combinator with a
> position record, the before/after-`match` picture, and with them the need for `match` in layer 2. A
> beat's stage is never data at all — it selects which *instantiation* handles the beat.

**Position reaches step functions as data; combinators are compiler-built; there is no body syntax for
querying lifecycle machinery.** The model is Kotlin's `forEach` / `forEachIndexed`: alongside a plain
combinator, an *indexed* variant whose step receives a position record (first, last, which stage) with
each beat. This extends the rule already recorded below — "lifecycle position reaches such functions as
*data*, via the stdlib's existing `last(T)` and `valid(U)` record interfaces, never as control" — of
which `scan`'s `last(T)` step argument is the smallest case.

It covers every case that seemed to need bodies to see position: a **parser** gets the stage with each
beat and branches on it; a **producer choosing a `choice` branch** returns the branch as data in its step's
output; a **truncated lifecycle** (§10 item 19's opt-in) shows up as `last` arriving during an early stage.

**Why the combinators are then compiler-built.** Something must compute position and make an accumulator
update only on beats that transfer (`fire`) and reload its seed on a lifecycle's first beat. GAPL code
cannot do that without seeing `valid`/`ready` — the raw-handshake syntax stage 2 chose not to build — so
`scan`, `fold` and their indexed variants are first-class compiler components in the style of stage 2's
handshake control (§5, "the plumbing is first-class compiler primitives, lowered late"); users' step
functions stay ordinary `@pure` GAPL. Their state lives inside those components, so it is opaque to
retiming — the pinning §10 item 6 asks for — and it lives in protocol'd modules, which 2d never retimes.

Three options were weighed: **(a)** this; **(b)** combinators and the per-channel position tracker written
in stdlib GAPL, needing raw `valid`/`ready` access in bodies (the "Tier 4" of "Graduated access" below);
**(c)** the tracker compiler-built but exposed to bodies through read-only predicates ("Tier 2"), with
combinators as stdlib GAPL on top. (c) was the first recommendation, on the grounds that parsers would need
Tier 2 anyway; position-as-data removes that need, so (a) costs nothing extra. What (a) gives up is
combinators as readable source — the line §6 drew below between "hardware you can read the source of" and
"hardware conjured from a type". The call itself stays explicit and its state type stays in the signature,
so cost is still legible where the code is written. This **supersedes §5's "the lifecycle FSM is a stdlib
GAPL function"**.

**What this gives up until `match` exists, and when checking moves to the compiler.** Before `match`, the
indexed step receives each beat as its **base** type — the only type every stage shares — plus the stage
as a number. Projecting is free, so every stage's view is available on every beat:

```text
// illustrative only
function step() p: indexed(axi_beat), s: hdr => o: …, s2: hdr {
    p.beat => project(axi_beat, eth_beat)  => declare e: eth_beat;
    p.beat => project(axi_beat, ipv4_beat) => declare v: ipv4_beat;
    p.stage, literal(2, 0) => equals(2) => declare in_h0: boolean;
    in_h0, e.dst, s.dst => if_else(wire[48]) => s2.dst;   // capture dst only during h0
}
```

So it is the **user's** responsibility to read the right view in the right stage (reading `v.src_ip`
during `h0` silently yields Ethernet bytes), to keep stage numbers in step with the datatype (`literal(2, 0)`
means `h0` only because `h0` is listed first; inserting a stage shifts every constant after it), and to
cover every stage. The damage is bounded: a wrong-view read gives wrong values, never undefined hardware,
and lifecycle tracking (`last`, resynchronization) stays correct regardless.

**Once `match` exists, the position type becomes a tagged union** whose variants are the datatype's stages,
each carrying the beat already projected to that stage's view, reachable only by matching:

```text
// illustrative only
match p {
    h0(e)   => { e.dst => s2.dst; }   // e: eth_beat — ipv4 fields cannot even be named here
    h1(v)   => { v.src_ip => s2.ip; }
    body(b) => { … }
}
```

The compiler then checks that each arm sees only its own stage's view, that arm names match the
datatype's stage names (so renaming or inserting a stage is a compile error, not a silent shift), and that
every stage is covered or an explicit default is written. The hardware is unchanged — free projections, and
`match` lowers to a stage comparison plus muxes — so this is §4's "tagged union over a shared wire budget,
where the FSM state is the tag", made visible to the type system. **Responsibility moves to the compiler
exactly when the indexed combinator's position type changes from the untyped record to the tagged union.**
The producer side moves at the same point: before `match`, a step choosing a `choice` branch returns a
branch number plus base-type data, unchecked against each other; after, it returns a variant value
(`v4(x)`) the compiler checks.

Left for when `match` lands: whether the untyped record survives as an escape hatch. The lean is to
retire it — kept, it would be the easy path around every check.

Also left open: naming (`scan` / `scan_indexed`, or one `scan` whose step always receives the full position
record).

### Producing structured output, and how much the language guarantees (decided 2026-10)

**The asymmetry.** On input, position is *observed*: the per-channel tracker says which stage each beat is
in. On output it must be *constructed*: stages emitted in declared order, each beat of its stage's view,
`last` on the right beat, the branch tag set for every `choice` — and output beats need not align with
input beats (encapsulation adds a header beat, decapsulation drops one, a summary changes the structure
entirely). The lifecycle constructs also split by who supplies the boundary: **data-dependent** delimiters
(`stream`'s `last`) must be signalled by someone, while **structural** ones (`single`, `seq`'s stage
boundaries, `repeat`'s count) follow from their components ending — and the structural ones are what a
type system can guarantee, because a correct producer has no freedom there.

**What any solution must provide**: (1) type safety — stages in order, each of the right view, `last` only
where the datatype allows; (2) an explicit rate relationship between input and output beats, as a rate
contract; (3) visible cost — inserting a beat means holding an input beat or stalling the input, and which
must be obvious; (4) causality — an output stage depending on input not yet seen (a header carrying the
body's checksum) means buffering the whole lifecycle, and that buffer is written, not hidden.

**Is a guarantee always possible? Two routes, with opposite limits.**

- **By construction**: combinators whose types force conforming output. Fully safe, not complete — no
  fixed set covers output whose structure depends on data arbitrarily (encapsulation chosen by content,
  variable-length rewrites, compression).
- **By checking an arbitrary producer**: decidable *in principle*, which is specific to hardware. Every
  circuit is a finite-state machine, datatypes are regular languages over beats, and transducers preserve
  regularity — so "does this machine only ever emit sentences of that language?" reduces to regular-language
  inclusion. Infeasible in practice: the state space is 2^(register bits).
- **The practical middle separates safety from liveness.** Safety ("never out of order, never the wrong
  view, never `last` misplaced") is cheap if the compiler tracks only the *output's stage* as control state
  — typestate, as in session types — checking that each arm emitting in stage *X* emits only stages legal
  after *X*, while data still chooses among legal branches. Liveness ("eventually reaches `last`") becomes
  a `simengine` assertion, as rate contracts already are: hangs are debuggable, silent corruption is not.

**So the language offers a ladder**, each rung trading guarantee for expressiveness, and which rung code is
on is always visible:

| rung | guarantee | covers |
|---|---|---|
| 1. combinators | full, static, by construction | `map`, `scan`, `fold`, concatenation, splitting, stage-aligned transforms |
| 2. a typed **unfold** producer | static safety (output-stage typestate) + runtime liveness | arbitrary data-dependent structure |
| 3. raw registers (`@pure` + `register`, as today) | runtime assertions only | anything a circuit can do |

The recursion-schemes vocabulary names the shape: consuming a structure is a **fold** (catamorphism —
`match` plus `scan`), producing one is an **unfold** (anamorphism — the step yields the next output element
and next state, and the output *type* fixes what is legal next), and transforming one into another is their
composition (a hylomorphism). Hence rung 2 is designed as a typed unfold, not an arbitrary state machine.
Precedents are listed in §9.

**Decided: layer 2 is "by construction" only.** Rung 1, with a good set of combinators, grown by working
through the application corpus and adding combinators as each application needs them. Rung 2 is deferred
(§10 item 22). The initial output-structure combinators, all typed and rate-explicit:

- **(A) stage-aligned transform** — the output `seq` has the input's shape; each input stage maps to the
  corresponding output stage. Rate-preserving and cheap. Covers header *rewriting* (TTL decrement, NAT,
  MAC swap). With stage `match`, it is one step whose arms each return the matching output variant, checked
  for correspondence.
- **(B) concatenation** — an output `seq` built from independently produced channels
  (`single(eth)`, `single(ipv4)`, `stream(body)` → `seq { eth; ipv4; body }`). Rate contract: one lifecycle
  of each. A small sequencer plus backpressure on its inputs. Covers encapsulation and recombining after a
  split. §6's `merge` with the append policy.
- **(C) splitting**, the dual of (B) — a `seq` into separate channels per stage. With (B), the
  split → transform → concatenate architecture (§10 item 2); with a dropped channel, decapsulation. §6's
  positional split.

~~**Stage `match` moves into layer 2.**~~ *Reversed the same day.* Without some way to unpack it, `seq` is
barely usable, and (A) needs one — but stage-generic functions (next subsection) provide it with no
`match` at all. `match` stays with the FSM-sugar track as originally scheduled.

### Stage-generic functions (decided 2026-10)

**A stage is handled by an instantiation, not by a value.** The user writes one function generic over
datatypes, and branches on them with GAPL's existing static `if` — which is compile-time elaboration,
not a mux. A combinator instantiates it once per stage and its stage tracker selects which instantiation's
result each beat uses:

```text
// illustrative only
function packet_processing(I: stage of packet, O: stage of out_packet) i: I => o: O {
    if (I == eth_beat) { … }          // elaborated only in the instantiation for that stage
    else if (I == ipv4_beat) { … }
    else { … }
}

incoming => map_stages(packet, out_packet, { I, O -> packet_processing(I, O) }) => outgoing;
```

The stage is a **parameter, not a port**: resolved at compile time, with no hardware of its own; the runtime
"which stage am I in" stays inside the combinator. This replaces three earlier shapes in turn — a position
record handed to the step as a port, a handler function per stage passed as a list (`forEachStage`), and a
dedicated `stage(D)` parameter kind — on the grounds that a function generic over datatypes reuses
machinery GAPL already has.

- **`I` is bound to the stage's whole datatype**, not its beat type. For a `single` stage that *is* the bare
  interface (`single(eth_beat)` = `eth_beat`), so `i: I` is an ordinary one-beat port and the instantiation
  behaves per beat. For a `stream` stage, `I` is `stream(axi_beat)`, so that instantiation receives the
  stage's whole sub-stream and can `map`/`scan` inside it. One semantics, compositional. The cost: a function
  generic over stages that include a `stream` must be `@valid` or `@ready_valid` — protocol belongs to the
  function, not an instantiation — so its `single` instantiations carry it too, harmlessly.
- **Checks mostly fall out of existing machinery.** In the `eth_beat` instantiation the `ipv4_beat` branch is
  never elaborated, so a wrong-stage read cannot happen; a stage reaching no branch that drives the output
  is today's undriven-output error, pointing at that stage's instantiation; code outside the `if`s is shared.
  The bound (`I: stage of packet`) additionally gives the compiler the closed set of possible `I`s, so it can
  check coverage directly. New: static `if` must compare **types** (`I == eth_beat`), where today it compares
  only integers.
- **The stage-aligned transform (A) is `map_stages`**, binding `I` and `O` pairwise to the input and output
  datatypes' corresponding stages; the compiler checks the two datatypes' stages correspond.
- **State across stages is `scan_stages`**: each instantiation receives the state when its stage starts and
  returns it when the stage ends, threading state through the sequence — §4's "carry it in `scan` state",
  stage by stage. *Confirmed 2026-11-25 with `I` still bound to the whole stage:* the state arrives as a seed
  channel and leaves as the stage's `s_end`, so `scan_stages` is `@ready_valid` only — see §1, "3d design".
- **Nesting.** A `choice` stage is presumably handled by a nested stage-generic combinator over its branches;
  how that composes is not yet worked out.
- **Known limitation, deferred (§10 item 23):** dispatching on *type* merges stages that share a datatype.

**Grammar.** Two additions, against `CST.g4`:

```antlr
Arrow: '->';

parameterDefinitionType:
      Integer                                                    #integerParameterDefinitionType
    | Interface                                                  #interfaceParameterDefinitionType
    | Datatype (Stage Of bound=expression)?                      #datatypeParameterDefinitionType
    | inputs=… Connector outputs=…                               #functionParameterDefinitionType
    | ParenL parameterDefinition (Comma parameterDefinition)* ParenR
        Arrow inputs=… Connector outputs=…                       #genericFunctionParameterDefinitionType
;

parameterValues: ParenL (parameterValue Comma)* parameterValue? ParenR;
parameterValue:  expression | lambda;
lambda:          CurlyL Id (Comma Id)* Arrow body=expression CurlyR;
```

- **A datatype parameter kind**, `I: datatype`, optionally bounded: `I: stage of D` (a datatype that is one of
  `D`'s stages). This settles grammar piece 3 — the owed `lifecycle` kind is this kind. `stage` becomes a
  keyword; `of` already is one.
- **A generic function type**: `op: (I: stage of D, O: stage of E) -> I => O` reads "a function that, given
  datatypes `I` and `O`, is a function from `I` to `O`." The part after `->` is today's function type. The
  pairing of `I` with `O` is the combinator's job, not the type's.
- **A lambda whose parameters the caller names**, after Kotlin: `{ I, O -> packet_processing(other1, I, O,
  other2) }`. The binders' kinds come from the expected parameter type; the resolver only checks counts and
  scope. The body is restricted to **one instantiation** for now, and grows into full anonymous functions
  (§10 item 21) rather than being replaced. Kotlin's trailing-lambda form,
  `map_stages(packet, out_packet) { I, O -> … }`, is a later convenience.
- **Only built-in combinators may receive a generic function.** A user-written function cannot declare a
  generic-function parameter, which keeps this from becoming general higher-rank polymorphism — and the
  combinators are compiler-built anyway. *(2026-12-15: the author wants this lifted eventually, with user functions
  able to do whatever a built-in can; `todo.md`, "Open the built-ins' generic features to user code".)*
- `->` is new as a token; it currently lexes as `-` then `>`, which never occur adjacent in valid GAPL.
  Alternatives kept in reserve: the bound as `datatype in stages(D)` or `datatype < D`; and, if lambdas prove
  heavier than expected, positional holes (`packet_processing(other1, _, _, other2)`), which lose the names.

### The combinator set

```text
// rate-preserving, protocol-polymorphic
map(L: lifecycle, T: interface, U: interface, op: T => U)   i: L(T) => o: L(U)
scan(T, U, S: interface, step: last(T), S => U, S)          i: stream(T), seed: single(S) => o: stream(U)

// rate-reducing, @valid or @ready_valid (output is inherently intermittent)
fold(T, A: interface, step: T, A => A)                      i: stream(T), seed: single(A) => o: single(A)
regroup(in_bytes: integer, out_bytes: integer)              i: stream(beat(in)) => o: stream(beat(out))

// stateful transform with an optional trailing beat
scan_with_tail(T, U, S: interface,
               step: last(T), S => U, S,
               tail: S => valid(U))                         i: stream(T), seed: single(S) => o: stream(U)
```

> *Updated 2026-10:* the signatures originally took `init: null => S`, which could only seed from a
> constant; the initial state now arrives as a `single` seed port (decided 2026-09, see "State scoping"
> below and §10 item 16). And `fold` was originally marked `@ready_valid` only, which predates `@valid`'s
> readmission — see the correction in the next bullet. The surface syntax for all of these is still open.

- **`scan` is the primitive.** `map` = scan with unit state; `fold` = scan + take-last.
- **`step` should be Mealy** (`T, S => U, S`), not `T, A => A`. The regex processor's state is an NFA-
  shaped struct but its output is one match bit (`netfpga/src/regex/processor.gapl:177`); CMS is the
  degenerate case where output *is* state.
- **A combinator's protocol is determined by whether any of its ports has temporal extent.** An earlier
  draft claimed rate-*reducing* combinators "force at least `@valid`-like intermittency, hence
  `@ready_valid`" — the conclusion is usually right but the reason was wrong, corrected 2026-09.

  **`@pure` requires every port to be `single`** (bare interfaces being implicitly `single`, §4).
  The interlock with layer 2 is then exact:

  - `@pure` ⟹ no temporal extent ⟹ no layer-2 state to protect ⟹ `fire` is trivial.
  - extent ⟹ a layer-2 FSM exists ⟹ its state must not advance on a non-beat cycle ⟹ `fire` is
    required ⟹ a handshake is required.

  > *Corrected 2026-10.* This passage originally went on: "Which is also why §5 rejects `@valid`:
  > multi-beat-with-no-handshake is exactly the excluded case," and "extent forces `@ready_valid`". Both
  > predate `@valid`'s readmission (§5). `@valid` **is** a handshake — `fire = valid` — so it satisfies the
  > interlock above; it is exactly §2's "data-dependent extent, no backpressure" regime. The correct
  > statement: **extent forces a handshake, i.e. at least `@valid`**; `@ready_valid` is needed only where
  > a consumer can stall.

  **The implication runs one way only.** Extent forces at least `@valid`; an all-`single` signature does
  *not* force `@pure`, since a single-beat function containing a buffer may legitimately not be
  ready — §5's own `function g()@ready_valid i1: wire, i2: wire => o: wire` is the example. So this is a
  legality constraint on `@pure`, not a derivation of the protocol.

  **Consequently the fold family is two functions with a space/time conversion between them**, not a
  spectrum of protocols. The `@pure` fold is the *vector* fold — `fold() i: single(T),
  v: single(U[s]) => o: single(T)`, everything present at once, which is the stdlib's existing
  `combinational_vector_fold`. Anything with temporal extent, `repeat(T, n)` included, is `@valid` or
  `@ready_valid`. You reach the first from the second by converting time into space, which is a
  `regroup`-shaped operation — Aetherling's space-time types (§9), here as a conversion step rather
  than a third protocol.

  This also keeps §5's islands argument intact: a `@pure` function cannot contain a stream `fold` or
  `regroup`, because those require extent on a port and a `@pure` function has none. It may contain
  a vector fold, which preserves the rate trivially.
- **A combinator's function parameter may not stall — in v1.** Lifecycle position reaches such
  functions as *data*, via the stdlib's existing `last(T)` and `valid(U)` record interfaces, never as
  control. That is the ergonomic bet, and the non-stalling requirement is what lets a combinator promise
  a rate contract at all: if `scan`'s `step` could stall, `|o| = |i|` stops holding.

  **Corrected (2026-09).** An earlier draft of this document stated the rule as "every function
  parameter is pure `@pure`," which bundled two claims and justified only one. *Must not stall* is
  justified as above. *Must be beat-level rather than lifecycle-level* is not justified anywhere, and it
  is already false of this design — `oneach(f)` takes `f: stream(T) => stream(U)`, a whole pipeline.
  Nothing requires a combinator's function parameter to be beat-level.

  Moreover the surviving half is the same v1 simplification as "`map` requires a combinational `op`":
  non-stalling is only needed to keep a combinator usable in a `@pure` context, since under
  `@ready_valid` a stalling step merely propagates backpressure and slows the combinator down. **The two
  restrictions should lift together when layer 3 lands.**
- **`map` requires a combinational `op`** — **as a v1 simplification, not a permanent rule.** Non-zero
  latency enters only through hard macros (BRAM, DSP, vendor IP), which are latency-declaring channel
  functions, not lifted pure functions. The point is that v1 needs no latency analysis — just "does `op`
  contain registers." Once layer 3 exists, a multi-cycle `op` is expressible, because the handshake
  stalls for it; the restriction should be expected to lift. (Contrast the register-free rule on
  `choice` selectors in §4, which looks similar but has an independent justification that does *not*
  expire.)
- **`map` was overloaded; the per-lifecycle sense is now `oneach`.** Beat-wise `map` takes a
  combinational `op` and generates logic. Per-lifecycle `oneach` takes a whole pipeline and generates
  *nothing* — a module already is a standing process. The overload was never *ambiguous* (it resolves by
  kind: `op`'s argument is an interface in one case, a datatype in the other), but the reader could not
  tell from the source whether a given `map` instantiated a datapath or nothing at all, which is goal 7.
  Making the per-lifecycle case implicit was considered and rejected — no implicit lifting. Note
  `oneach` is a **type-level** operator rather than a combinator: it emits no hardware, so it does not
  belong in the same list as `map`/`scan`/`fold`/`regroup`.

### State scoping, and scanning an infinite lifecycle

**A scan's state is scoped to the lifecycle it is applied to.** Scan over `stream(T)` resets at that
`last`; scan over `infinite(T)` never resets. That much falls out, and it handles MD5's per-packet
padding count directly.

**The initial state arrives as a `single` port, for both bounded and infinite scans** (decided
2026-09, replacing §6's `init: null => S`, which could only seed from a constant — see §10 item 16).
One mechanism, with the scope following from the lifecycle the scan is applied to: a seed on a scan
over `stream(T)` arrives once per bounded lifecycle, while a seed on a scan over `infinite(T)` is a
`single` over the infinite lifetime and therefore lowers to the sticky latch described in §4. That
covers AES-CTR's nonce, a seed parsed from a header field, and the inner scan of the CMS structure
below, which is seeded from the outer scan's state.

Note the seed port is itself an instance of the value-alongside-a-stream relationship deferred in §10
item 2, so it needs an entry in the rate contract table and a `simengine` assertion rather than a type
rule.

**Per-beat updates with cross-lifecycle persistence compose from two features decided separately**, so
no flattening operation is needed. CMS is the motivating case — the sketch must survive across packets
while updating on every beat, meaning its state scope and its step scope are different levels. The
structure:

```text
function cms_netfpga() i: infinite(packet) => o: infinite(packet) {
    // outer scan over the infinite lifecycle: state is the sketch,
    //   and its step consumes a whole `packet`
    // inner scan over that packet's beats: seeded from the incoming sketch,
    //   returning the updated one
}
```

The outer step takes a whole `packet`, which is legal once the function-parameter rule above is
corrected. The inner scan is seeded from the outer scan's state, which is exactly the data-seeded init
in §10 item 16. Between them the case is covered.

> **Corrected 2026-10 — two problems with the above.**
>
> **CMS is per-packet, so this is the wrong structure for it.** Its initial version treats each packet
> independently (confirmed with the author), so it is `oneach` over the packets with a `scan` over each
> packet's beats inside — one accumulator, reset per packet, no outer state at all.
>
> **And the nested structure doubles storage whenever the outer state only round-trips the inner's.**
> The outer register holds the sketch between packets; the inner holds the running sketch during one;
> the outer sits idle for the whole inner lifecycle, then is overwritten. That is two full banks of
> silent hardware. Precisely, the pair is redundant when *both* hold: the outer's next value is exactly
> the inner's final value, *and* the inner's seed is exactly the outer's current value. Then one
> non-resetting register behaves identically. If either side transforms the value, the two registers
> hold genuinely different information and nothing is redundant.
>
> So "no flattening operation is needed" was wrong. Per-beat state that persists across lifecycles
> needs either a flatten from `infinite(stream(T))` to `infinite(T)`, or a standing scan able to
> consume a nested channel at beat granularity. Of the near-path applications only the **token bucket**
> needs it: CMS is per-packet, and HyperLogLog updates once per packet (hashing the header), so it is a
> standing scan over `infinite(packet)` with **no** inner scan — no second bank, no flatten. See §10
> item 17. The nested structure remains correct when the two scopes hold *different* state, e.g. a
> per-packet byte count beside a running total.

**Scope-tagging is a wiring rule, not a mechanism** (settled 2026-10). When a lifecycle ends, which
registers reset? Three existing decisions answer it without any new machinery: `register` is
stdlib-restricted, so every lifecycle-scoped register lives inside a stdlib combinator; each combinator
is applied to one specific channel, whose lifecycle FSM provides `first`; and lifecycle reset is an
init-select mux driven by `first`. So an accumulator's reset is wired to the FSM of the channel its
combinator consumes, and *that* is its scope. A standing scan over `infinite(T)` connects to an FSM
whose `first` fires once, at hardware reset. Pipeline registers inside `@pure` islands get no
lifecycle reset, correctly, since they hold in-flight data. The answer is always unambiguous because of
§4's rule that two bounded `stream` inputs to one function is a type error — a combinator has at most
one bounded-lifecycle input. *(2026-12-01: that §4 rule is reversed; what keeps the answer unambiguous is the
second half alone — every stateful combinator has exactly one bounded input whose `last` resets it. `zip` has two,
but holds no state.)* Under nesting, an outer combinator's effective `fire` is "an inner
lifecycle completed," i.e. inner `fire && last`, and the same rule applies.

**A scan over an infinite lifecycle should not share a name with a scan over a bounded one.** They
differ in whether state resets — a semantic difference invisible at the call site, which is precisely
the failure that split `map` from `oneach`. Same reasoning, same remedy. (Note `fold` over an infinite
lifecycle is already a type error per §4, since it never reaches `last` and so never emits.)

**Named `standing_scan`** (settled 2026-10). It stays visibly a scan, reuses vocabulary the doc already
has (§4 calls an all-infinite top-level module "a standing process"), and the extra length marks it as the
rarer case — the short name stays with the common, bounded behaviour. `accumulate` was the alternative;
rejected because it does not look related to `scan`, and English hears it as summation where a
HyperLogLog updates with `max`. Worth noting this split is lower-stakes than `map`/`oneach`: that one
was about **cost** (one generates logic, the other nothing), whereas both scans build the same
accumulator and differ only in whether reset is wired — so this is about **semantics**. `oneach` needs no
rename: it sits on a different axis, being a lifting operator rather than a computation. The resulting
scheme is `map` stateless, `scan` stateful per-lifecycle, `standing_scan` stateful standing, `fold`
reducing per-lifecycle, `oneach` lifting.

**`scan`'s step takes `last(T)` and `fold`'s does not, and that asymmetry is deliberate** (settled
2026-09; it had looked like an oversight). `scan` emits an output *per beat*, so per-beat position is
part of its contract — MD5's padding step relies on exactly this, taking `b: last(md5_beat)` and using
`b.last` to mark the beat that receives the `0x80`. `fold` emits *once*, at an endpoint the combinator
already handles, so its step has no use for position. The apparent counterexamples — CRC32's final
inversion, a one's-complement checksum's carry fold — are "do something different at the end," and read
better as a post-fold operation (`fold(...) => final_xor()`) than as a branch inside the step.

### Rate contracts — stated precisely, checked at runtime, not typed

**Decision (2026-09): rate relationships between ports get no type-level syntax for now.** Length
variables (`stream(T)[n]`, with `[m + n]`, `[max(m, n)]` and so on) were designed and rejected for the
moment — not on principle, but because `choice` makes data-dependent lengths the *common* case for
parsers rather than an edge case, so the system would meet its hardest problem immediately and in the
place it is most needed.

This extends a call §5 already made for `zip`: "no static check, no hardware error handling — but
implement it to deadlock, not desynchronize... Put the actual assertion in `simengine`, where it is
free." The reason it is acceptable here and was *not* acceptable for `@valid` is the failure mode:
`@valid` fails as silently dropped data, whereas a rate violation deadlocks, which §5 explicitly calls
debuggable.

Two conditions attach to the deferral, and they are what keep it reversible:

1. **Every rate requirement carries a `simengine` assertion.** Free, and it converts a documented
   obligation into one that fails loudly in test rather than silently on hardware.
2. **Every rate requirement is written as a spec, not as guidance.** Stated precisely enough to *become*
   a typing rule later, so adding types is mechanical rather than a redesign. Vague prose ("the streams
   should be the same length") would make this decision irreversible; a formula does not.

Writing `|x|` for the beat count of port `x` within one lifecycle:

| mechanism | rate contract | notes |
|---|---|---|
| `join` (generated, arity *n*) | `\|i₀\| = \|i₁\| = … = \|iₙ₋₁\| = \|o\|` | the contract currently asserted **silently**; this is the live bug class |
| `zip` | `\|a\| = \|b\| = \|o\|` | same as join, materialized as data |
| `align` | `\|o\| = max(\|a\|, \|b\|)` | no constraint on inputs — total by construction |
| `merge` (append / round-robin / eager) | `\|o\| = Σ \|iₖ\|` | one mechanism, the policy only decides ordering |
| `select` | `\|o\| = \|i_sel\|`; `\|iₖ\|` unconsumed for `k ≠ sel` | picks one input, does not drain the others |
| `map` / `scan` | `\|o\| = \|i\|` | rate-preserving |
| `fold` | `\|o\| = 1` | rate-reducing |
| `scan_with_tail` | `\|o\| = \|i\|` or `\|i\| + 1` | data-dependent; MD5 padding |
| `regroup(in_b, out_b)` | `\|o\| = ceil(\|i\| × in_b / out_b)` | static ratio only |

**The combining mechanisms, and their duals.** These are five distinct operations, not variants of one:
`join` and `zip` combine *within* a beat (length preserved); `merge` combines *across* beats (lengths
summed) with append, round-robin and eager-by-arrival as policies on one mechanism — note
`axis_3_to_1_arbiter` is already `merge` with the append policy hardcoded 3-way; `select` consumes only
the winner; `align` is the total variant of `zip`. Each has a dual on the fork side — join↔fork,
merge↔positional split, select↔route-by-value — so building the family symmetrically hands you the
split side for free, which is what the header/body split architecture in `applications.md` needs.

**The failure this leaves open**, recorded so it is not a surprise: a `parse` function emitting
`o: stream(beat)` alongside `key: single(five_tuple)` will have a join generated against it that
asserts 1:1, stall after the first beat waiting for a second key, and deadlock — with every fact needed
to catch it statically already present. Until the assertion exists in `simengine`, that surfaces only on
hardware.

### Graduated access to layers 2 and 3

> **Status (2026-10):** this tier list came in with the original handoff and was never itself decided.
> Two points are now settled against it. **Tier 2 is not adopted as body syntax**: position reaches step
> functions as data instead (see "How combinators are built…" above), so no body queries lifecycle
> machinery. **Tier 4's examples become compiler primitives, not stdlib**: an arbiter is the
> `merge`/`select` family, which must drive `ready`, so it is built like stage 2's handshake control.
> Tiers 0 and 1 describe what users write; Tier 3 (guarded actions) is untouched and undecided.

The tier a function occupies should be legible from its signature.

- **Tier 0** — pure datapath, `T => U`. Sees neither layer. Should be the overwhelming majority.
- **Tier 1** — combinator instantiation. Signature mentions lifecycles; body is combinators fed pure
  functions. Where essentially all pipeline-level business logic belongs.
- **Tier 2** — lifecycle-aware bodies. Read-only derived predicates (`i.first`, `i.last`, `i.stage`) and
  lifecycle-scoped state (`register_per_lifecycle`). Never raw wires.
- **Tier 3** — rate control as guarded actions: declare "consume a beat" / "emit a beat" and let the
  compiler derive valid/ready. This is Bluespec's guarded-method model, and it is precisely what
  `brainstorming/archive/examples/checksum_gadl.txt` asks for: *"I still need to think up some
  'syntactic sugar' for 'if valid and ready, do this'."*
- **Tier 4** — raw `valid`/`ready`/`fire`. For writing primitives (skid buffers, arbiters) and foreign IP
  wrappers. `axis_arbiter`, `duplicate`, `stream_case` in `brainstorming/archive/examples/checksum_gadl.txt`
  are all Tier 4 — and would become *stdlib*, not application code.

### The language/stdlib line

> **Lifecycle structure belongs in the language. Field extraction belongs in the stdlib.**

Layer 2's job is temporal agreement and delimiters — `stream`/`seq`/`choice`, `last`, stage — because
that is what producer and consumer must agree on and what nothing else can check. Offsets, straddling,
shifting, and accumulation move out.

This resolves a real tension (efficient-and-visible hardware versus ordinary software-engineering
reuse) along a line the design had already drawn once: §6 restricts `register` to the stdlib rather than
removing it, and requires "an explicitly marked escape hatch for stdlib primitives and foreign IP." A
stdlib function's cost is visible **because you can read its source**. So the line goal 7 draws is not
*compiler generates hardware vs. does not* — it is **hardware you can read the source of vs. hardware
conjured from a type.**

**The evidence this works is already in the repo**, hand-written:

- `netfpga/.../hdl/util/axis/axis_parser.v` extracts a field between static `START_INDEX`/`END_INDEX`
  *of the whole packet*: it tracks `bits_read`/`bits_written`, masks each beat to the contributing
  sub-range, shifts it into position, ORs it into an accumulator, and raises `parsed_value_ready` when
  complete. It handles straddling internally and **never aligns the datapath**. It is a prober — it does
  not drive `tready`.
- `netfpga/.../hdl/util/axis/axis_trim_front.v` is the alignment half, statically parameterized by
  `BYTES_TRIMMED`.

Together they are the extract-into-registers model — the same shape as P4's extract-into-PHV.

**What GAPL needs to write `axis_parser` as a stdlib function**, against what exists today:

| needs | status |
|---|---|
| static parameter arithmetic (`END - START + 1`, comparisons) | exists — MD5 already does `(5 * iteration + 1) % 16` and static `if` chains |
| cross-beat state (`bits_read`, `bits_written`, accumulator) | `register` today, `scan` later |
| dynamic shift by a runtime amount | stdlib has `single_shift_left/right`, `constant_shift_left/right`; a barrel shift is the classic log-depth composition, buildable with existing static recursion |
| mask over a computed range | comparisons + `replicate` |
| a "field complete" flag | `valid(T)`, already in the stdlib |

So it appears to need **no new language primitives** — only the barrel-shifter composition is worth
prototyping before believing. And because `START`/`END` are static while `bits_read` advances by a fixed
stride, the field starts in a statically known beat at a statically known offset, so most of those
"dynamic" shifts are constant-foldable *per instantiation* — something GAPL's static parameters can do
and the hand-written Verilog leaves to the synthesis tool. (`axis_parser.v:78` says as much: "Let's just
do the lazy method. There's a faster way to do this that we can implement if this doesn't meet timing.")

### Where parsing actually gets expensive

| | mechanism | cost |
|---|---|---|
| branching on a parsed value | comparator + FSM state | cheap |
| extent bounded by a length field | down-counter + zero compare | cheap |
| **reading at a runtime-computed offset** | **alignment / barrel shifter** | **the expensive one** |

Almost all of general parsing is affordable provided "read inside a variably-offset region" stays out —
and P4 arrived at exactly that restriction independently, by making `varbit` opaque (see §9). Two ideas
worth taking when the dynamic case is tackled: **length-derived `last`** (a bounded sub-lifecycle whose
extent comes from a parsed value rather than an in-band flag — Kaitai's substream, a down-counter in
hardware), and **opaque variable regions** (carriable and re-emittable, readable only after explicit
normalization). Both deferred; neither blocks the static-header applications.

---

## 7. Rejected alternatives

Recorded so they are not re-derived.

| considered | rejected because |
|---|---|
| Implicit lifting of `f: T => U` to any lifecycle | Unsound for non-zero-latency `f`, and silently inserts control-delay registers. Replaced by explicit `map` with a combinational-only `op`. |
| Leaves declared `single(T) => single(U)` | Rewrites every signature; mislabels functions like `left_rotate` that are called from inside other pure functions. Dissolved by bare-means-single. |
| Higher-order wrapper for the `@pure → @ready_valid` coercion | Arity problem (one variant per shape), forces restructuring into a function purely to mark a boundary, and still does not expose the buffering knob. Replaced by call-site coercion. |
| Inferring islands by transitive `@pure` connectivity + LSP inlay hints for visibility | Developers do not read warnings; a cost with throughput consequences must be visible in the source. Replaced by mandatory call-site coercion. |
| `lazy_join` / `eager_join` as separate primitives | Lazy/eager is a *fork* distinction. "Eager join" is `join ∘ fifo-per-input`. |
| ~~`@valid` as a surface protocol~~ | **Reversed 2026-09.** Rejected because every safety property was an unchecked obligation with silent data loss as the failure mode — but restricting it to *fork, never join* turns three of the four obligations into rules or checkable conditions. See §5. |
| Padding produces `seq { message; footer }` | Wrong for MD5 — padding starts mid-beat, output blocks are homogeneous, only the *count* is data-dependent. |
| "GAPL's retiming lacks a constraint keeping `valid` aligned with data" | **False.** `MinimalRegisterSolver.kt:308-321` forces `r(sink) − r(source) = 0` on every edge touching a `VirtualIONode`, and `NetlistLeisersonCircuitConverter.kt:127-149` attaches one super-input and one super-output node. All IO shares a lag, so every input→output path shifts by the same delta. What survives is a `ready`-related concern: retimed registers have no enable, so in-flight beats need a stall enable or skid buffers. |
| Coroutine/generator-style FSM transformation | GAPL bodies are dataflow graphs, not statement sequences; suspension points need a program-counter model. Largest erosion of "the user decides the structure." |
| Adopting Calyx as GAPL's IR | Its value-add is the *control program* — scheduling, which GAPL declines to do. Would trade away `Retimer` integration for little. Revisit only if layer 3 goes dynamic with compiler-generated control. |
| Wire sorts now | Deferred, with a known bill (see open questions). |

---

## 8. Verified facts about the codebase

Each of these cost real investigation; do not re-derive or assume otherwise. Re-verified against the
tree during the 2026-09 merge of this document — locations below are current as of that pass.

- **`MinimalRegisterSolver.kt:308-321`** (`compiler/.../transformer/solver/`) constrains every edge
  touching a `VirtualIONode` to `r(sink) − r(source) = 0`; **`NetlistLeisersonCircuitConverter.kt:127-149`**
  (`analyzer/.../util/graph/`) attaches a single `superInputNode` to every source node and a
  `superOutputNode` from every output node. Consequence: all input ports share one lag and all output
  ports share another, so `valid`/`last` stay aligned with data through retiming automatically.
  **Caveat:** `SccSolver.kt:18-20` and `DagSolver.kt:22-23` (same package as `MinimalRegisterSolver`)
  both carry comments saying they do *not* enforce this invariant, citing `brainstorming/todo.md` —
  unverified whether that matters for where those solvers are actually used.
- **`gapl_wrapper.v`** (`netfpga/packet-processor/projects/reference_switch/hw/hdl/gapl_wrapper.v`)
  instantiates `packet_body_processor` with `.clock`, `.reset`, **`.enable`**, and
  `i$data/valid/keep/last` — **no `ready` on the kernel at all**. `processor_controller`
  (`.../hw/hdl/util/processor_controller.v`) drives that `enable` from an internal FSM gated on AXI
  valid/ready signals — not a direct 1:1 `tready`→`enable` wire, but functionally the same conversion.
  **The kernel is already a stall island.**
- **`axis_mutual_exclusion.v`** (`.../hw/hdl/util/axis/axis_mutual_exclusion.v`) is a three-state FSM
  (`STATE_INGRESSING → STATE_EGRESSING → STATE_RESETTING`) whose `module_reset` drives the kernel's
  reset (wired in `gapl_wrapper.v`). **The kernel handles one packet at a time with a full module
  reset between packets** — so there is no packet-level pipelining today, and the pipeline drains
  between packets.
- **`netfpga/src/md5/processor.gapl` is not streaming.** `packet_body_processor` is stateless per beat:
  `pad_nf_data` prepends padding hardcoded for a 256-bit message (`generate_256bit_padding` sets exactly
  bit 255 and bit 48 — the mandatory `1` and a length field of 256), `md5_single_round_hash`
  re-initializes from the IV constants every beat, and `keep`/`valid`/`last` pass straight through
  (lines 30–32). `md5_hash_block_from_iteration` statically recurses 64 deep, so the whole hash is
  combinational — **there is not one `register` in the file**; all pipelining comes from `--retime`.
  Three build variants exist under `netfpga/src/md5/` (`min-register-count/`,
  `per-port-min-register-count/`, `unretimed/`) with delay models, confirming the retimed/unretimed
  matrix.
- **`md5_hash_block(i: md5_input_block, input_state: md5_state) => output_state: md5_state` is already a
  fold step function**, complete with the Davies–Meyer feed-forward. MD5's block is **512 bits**
  (`md5_input_block = word[16]`, `word = wire[32]`); 128 bits is the digest width.
- **`SignatureGenericParameterType`** (`analyzer/.../builder/util/`) is a sealed interface with one
  `Integer` data object and two `// TODO`s (`Basic types`, `Functions`). `ParameterValue.fromNode` does
  no type checking beyond a null-check.
- **The stdlib already has `valid(T)`, `last(T)`, `conditional(T)`, and `pair(T, U)`** as record
  interfaces (`StandardLibrary.kt:34-58`) — hand-rolled versions of things this design needs.
- **Nothing in GAPL currently has cross-packet state**, because `axis_mutual_exclusion` drives
  `module_reset` into the kernel between packets (`processor_controller` only gates `enable`). So
  CMS's `register(sketch4(16))` is wiped every packet and accumulates within one packet only.
  **Corrected 2026-10:** an earlier version of this note claimed the code "wants cross-lifecycle state"
  that the deployment cannot provide. That was an inference, and the wrong one — CMS's initial version
  is *intended* to be per-packet, treating each packet independently. So here the deployment and the
  intent agree; it is the absence of cross-packet state *in general* that the serialization imposes.
- **`register` usage in application code** is: per-packet sketch state (`netfpga/src/cms/processor.gapl:29`),
  per-lifecycle feedback (`netfpga/src/regex/processor.gapl:169`,
  `verilator-test/tests/email-with-opt/test.gapl:248`, `gapl-example/src/count-min.gapl:128`), and
  **hand-matched control delay** (`cms/processor.gapl:53-55` delays `valid`/`keep`/`last` by one to
  match the sketch's latency; `regex/processor.gapl:175` registers the whole output interface). The
  third category disappears entirely under this design.
- **`Flattener.Mode`** (`compiler/.../transformer/Flattener.kt:18-22`) is an enum with `NONE` / `ALL` /
  `RECURSIVE`; `RECURSIVE` is the common mode and inlines only *self*-recursive calls, leaving other
  module-invocation calls un-inlined — so there is no single flat netlist to analyze, matching the
  claim in substance.
- **Undriven wires are a hard error, at bit granularity.** `NodeBuilder.validateWiresConnected`
  (`analyzer/.../netlistir/builder/NodeBuilder.kt:121-147`) walks every input wire of every
  `OutputNode`/`BodyNode` and reports `BuilderDiagnosticKind.UndrivenOutputPort` if *any single wire* in
  a group lacks a connection. There is no "it'll be optimized away" path — the compile fails before
  codegen. The check runs per-module during netlist construction, so it has no whole-program liveness
  information (contrast the combinational-loop check, which is whole-program and runs after all modules
  build).
- **There is a hand-written `axis_*` utility library** at
  `netfpga/packet-processor/projects/reference_switch/hw/hdl/util/axis/` — roughly fourteen modules
  including `axis_parser`, `axis_trim_front`, `axis_data_width_converter`, `axis_queue`,
  `axis_hold_metadata`, `axis_3_to_1_arbiter`, `axis_mutual_exclusion`. This is, in effect, the
  hand-written version of the stdlib this design implies, and it is the right baseline to compare
  against. `axis_parser`/`axis_trim_front` are dissected in §6.
- **Retiming erases registers rather than moving them** — established 2026-09, and it refutes a claim
  §5 makes about lowering. `NetlistLeisersonCircuitConverter.fromModule` filters every register node out
  of the graph (`:118`), collapsing register chains into integer edge weights; `toModule` copies every
  body node *except* registers (`:340`); and `addSharedWeightedConnections` mints fresh anonymous ones,
  emitting one shift register per driving wire as deep as its most-delayed consumer and tapping each
  consumer at its own depth. Consequences:
  - **No register identity survives.** "Which source register did this come from" is ill-posed in the
    IR's own terms — source registers are not objects in the graph, only integers on edges. Emitted
    registers aggregate bits from *unrelated* sources that happen to share a driving node, under
    machine-generated names, and retiming may place one where no source register was.
  - **Nothing can be pinned.** `MinimalRegisterSolver` constrains only edge weights, clock period,
    `VirtualIONode` zero-lag, caller-supplied equality constraints, and an anchor. No register-specific
    casing exists in any solver, nor in `Retimer`.
  - So **any per-register attribute is destroyed by retiming** unless it rides on the edge weights *and*
    the shared-shift-register merge refuses to combine bits with differing attributes. Neither exists.
    §5's "the netlist IR never models [enable], so `Retimer`, `CombinationalLoopDetector`, and the graph
    converters keep working unchanged" holds only while all registers are interchangeable, which
    per-lifecycle reset would end.
- **`enable` and `reset` already exist and are already threaded to every register.**
  `PredefinedFunctionNodeCreator.kt` emits, per register, `always @(posedge clock)` with
  `if (reset) r <= 0; else if (enable) r <= next; else r <= r;`. So §5's lowering plan for `enable` —
  "a port on every generated module… every `always @(posedge clk)` becomes `if (enable)`" — is **already
  implemented**, which is why `gapl_wrapper.v` can pass `.enable` into the kernel today. What does not
  exist is a per-register *choice* of reset value for ordinary registers; the literal zero is hardcoded.
- **There is precedent for a register carrying extra state, and evidence it has never survived
  retiming.** `PredefinedFunction.kt` defines two variants: `RegisterFunction` (a bare one-cycle delay)
  and `IntegerRegisterFunction`, which carries a `default` emitted as its reset value. But
  `IntegerRegisterFunction` is excluded from the retiming graph (via `isRegister`, which covers both)
  while *not* excluded from `toModule`'s copy (which tests `!is RegisterFunction` only) — so such a node
  would be copied into the retimed module with nothing reconnecting it, its connections having been
  erased into weights. Currently unreachable, since no `.gapl` file in the repo instantiates
  `integer_register`, but it should be fixed on its own account.
- **Realignment is expensive to hand-write even for a fixed offset.**
  `netfpga/packet-processor/lib/hw/contrib/cores/vlan_remover_v1_00/hdl/vlan_remover.v` is 415 lines: a
  seven-state FSM (one state commented "Realigning packets"), a 4-deep input FIFO, and a 512-bit
  holding register concatenating the previous beat with the current one to slice a 256-bit window out
  (`ns_tdata = {32'd0, fifo_axis_tdata, tdata[223:0]}`) — all for a **hardcoded 4-byte** shift. There is
  a matching `vlan_adder`. That window structure is the same one hardware packet parsers use generally
  (§9).

### The hand-written FSM corpus

Surveyed in the 2026-09 session across `gapl_wrapper.v`, `util/**` and `packet_processor/**` — every
finite state machine the author wrote by hand. This is the most direct evidence available of what the
language needs to absorb, because **these modules are in Verilog precisely because GAPL could not
express them.** Sixteen state machines (8 with named states, 8 implicit — counters or flags driving
distinct stages), plus the three that MD5 and AES-CTR would add.

| FSM kind | instances | covered by | status |
|---|---|---|---|
| **Position** within a lifecycle | `packet_packer` (eth→ip→udp→body), `packet_processor` (header vs body), `axis_mask_back`, `axis_trim_front`, `variable_width_queue`'s first-beat flag | `seq` + compiler-derived stage/`first`/`last` | designed |
| **Accumulation** across a lifecycle | `axis_parser` (field assembly), MD5's byte count, AES-CTR's counter | `scan` state, auto-reset on `last` | designed |
| **Conditional trailing emission** | `axis_pad_output`, MD5's extra padding block | `scan_with_tail`'s `tail: S => valid(U)` | designed |
| **Per-lifecycle reset by serialization** | `axis_mutual_exclusion`, `packet_parser`'s nine-parser reset | `scan`/`fold` reset on `last` — *deletes* these | designed |
| **Flow control / stall** | `processor_controller`, `fallthrough_variable_width_queue` | layer 3 `@ready_valid` | deferred |
| **Value held alongside a stream** | `axis_hold_metadata`, `axis_user_tracker` (two FSMs) | — | **gap** |
| **Multi-stream merge / interleave** | `axis_3_to_1_arbiter`, `axis_transmission_combiner` | — | **gap** |
| **Rate adaptation** | `axis_pad_output` | partial — needs the output lifecycle's length declared | **gap** |

Rows 1 and 2 are both `scan`-shaped but differ in **who writes the state**: position is derived by the
compiler from the lifecycle type and costs the user nothing to declare; accumulation is user-declared,
with the accumulator's width visible in the signature. That is the derived-predicate/`scan`-state line
from §4, confirmed against real code.

**Tally:** of nineteen FSMs, roughly ten are covered by what is designed, two or three need layer 3, and
**six are the rate-relationship gap** — which §10 item 2 had filed as orthogonal and safely deferrable.
Six hand-written modules say otherwise. Two further findings worth keeping:

- **Not one iteration FSM exists in the corpus.** No "which round am I on" counter anywhere, and neither
  MD5 padding nor AES-CTR chaining introduces one. Time-multiplexing is a real future want (§10 item
  10) but it is not what the hand-written FSMs are doing.
- **MD5 and AES-CTR add no new FSM *kinds*** — both land in rows 2 and 3. But *deployed*, both hit the
  gap rows: running MD5 for real means holding parsed header fields alongside the body stream while the
  kernel works, which is exactly what `axis_hold_metadata`/`axis_user_tracker` were built for.

### The wrapper is a list of missing features

A second way to read the same corpus. `gapl_wrapper` layers the generated kernel in adapters, and each
one exists because the kernel lacks a capability:

| layer | exists because the kernel... | goes away when... |
|---|---|---|
| padder (`axis_pad_output`) | can't emit a variable number of output beats | the output lifecycle's length is declared |
| mutex (`axis_mutual_exclusion`) | has no per-lifecycle state reset | `scan`/`fold` reset on `last` |
| controller (`processor_controller`) | has no `ready`, only a global `enable` | layer 3 lands (§5 already names this one) |
| byte reversal (`reverse_bytes`) | uses a different byte convention than the bus | never — a genuine adapter, belongs in the stdlib |

A useful test for whether a future layer is an adapter or a workaround: *would it still exist if the
kernel were hand-written Verilog?* For these four: yes, no, yes-if-non-elastic, yes.

**The padder's real origin** (from the author, 2026-09): an earlier version used `packet_parser` and
`packet_packer` to decompose and rebuild packets, but that workflow could not be debugged and was
abandoned — which is why both modules are now dead code. The replacement assumes the header is **always
two beats**, achieved by padding the front of the body, and leaves the original header untouched. That
forces the packet length to stay constant, hence padding the output back up to the input's beat count,
and it forces the checksum to be omitted. So the padder is downstream of an abandoned architecture, not
a considered design choice, and the author wants to back out of it.

---

## 9. Literature map

Confidence marked. Unverified items were recalled, not checked.

**Producing typed output** (added 2026-10 for §6, "Producing structured output…"; recalled, not checked)
- *Session types* and *typestate* (Strom & Yemini) — a process must follow a protocol of sequence, choice
  and recursion, with the checker tracking protocol state through the program. The closest match to the
  *output* side, and the basis of rung 2's output-stage tracking.
- *XDuce* (Hosoya & Pierce) and *CDuce* — regular-expression types for XML: types are regular languages,
  programs transform one to another, and the checker verifies output conformance. Milo, Suciu & Vianu,
  "Typechecking for XML Transformers" — undecidable for general transformations, decidable for restricted
  transducer classes: the same split as combinators versus general producers.
- *Streaming string transducers* (Alur & Černý) — finite state plus registers transforming streams, with
  decidable type-checking; essentially what a GAPL `@valid`/`@ready_valid` function is. Connects to the
  symbolic-automata work below.
- *Recursion schemes* (Meijer, Fokkinga & Paterson, "Functional Programming with Bananas, Lenses, Envelopes
  and Barbed Wire") — fold/catamorphism for consuming, unfold/anamorphism for producing, hylomorphism for
  transforming one structure into another.
- *Bidirectional programming* (Boomerang lenses; Kaitai Struct's serializer) — parsing and printing from one
  description; relevant if a datatype should yield both a parser and a deparser.

**Foundational**
- *Theory of Latency-Insensitive Design* — Carloni, McMillan, Sangiovanni-Vincentelli, TCAD 2001.
  Proves informative-event sequence invariance under stalling. **This justifies the layer-2/3 split.**
- *Synthesis of Synchronous Elastic Architectures* — Cortadella, Kishinevsky, Grundmann, DAC 2006 (SELF).
  Join/fork primitives, elastic buffers, eager vs. lazy forks.

**Types for hardware**
- *A Typing Discipline for Hardware Interfaces* — de Muijnck-Hughes & Vanderbauwhede, ECOOP 2021.
- *Modular Hardware Design with Timeline Types* (Filament) — Nigam, Thomas, Sampson, PLDI 2023.
- *Predictable Accelerator Design with Time-Sensitive Affine Types* (Dahlia) — Nigam et al., PLDI 2020.
- *Wire Sorts* — Christensen, Sherwood, Hardekopf, Balkind, PLDI 2021. Modular combinational-cycle safety.
- *Aetherling* — Durst et al., PLDI 2020. **Space-time types** — the same sequence laid out in space vs.
  time, with type-directed rewriting. Direct prior art for the gearbox/`regroup` problem.
- *ShakeFlow* — Han, Jang, Kang, ASPLOS 2023. Typed valid-ready channels + combinators. Already in
  `brainstorming/archive/examples/checksum_shakeflow.txt`.
- *Interface Automata* — de Alfaro & Henzinger, 2001. Component type as protocol state machine.

**Packet parsing specifically** (surveyed in the 2026-09 layer-2 session; sources checked, not recalled)
- *Design Principles for Packet Parsers* — Gibb, Varghese, Horowitz, McKeown, ANCS 2013 (best paper).
  Hardware parsers **consume the packet in fixed-size chunks per cycle**, and fields straddling a chunk
  boundary are handled by multiplexing over a window spanning the previous and current chunk, with
  alignment circuitry to extract a field regardless of its position in that window. Ships a parser
  generator emitting synthesizable Verilog. *Architecture confirmed from the paper; the quantified area
  numbers were not extracted and are worth reading first-hand.*
- **P4.** `varbit`'s width is inferred as `(8 * length) - sum_of_fixed_fields`, at most one per header,
  and the length must be known **before** extraction, from earlier fixed-width fields. The restriction
  list is the informative part: you may emit a varbit unchanged in the deparser, `setInvalid()` it, copy
  a whole header of identical type, or assign from another varbit of matching max width — you may
  **not** use it as a table key, do arithmetic, compare, do bitwise ops, or extract/modify any of its
  bits. So P4's answer to dependent offsets is *let the region exist but make it opaque*, because
  reading bit *k* at a runtime offset needs a dynamic mux. Header **stacks** handle regularly-formatted
  repetition (VLAN, SRv6) as "1 to N instances of identically-sized portions," N statically bounded —
  independent confirmation of the DAG-only + bounded-repetition call above. Deparsing is explicit
  (`packet.emit(hdr)`, conditional on a per-header **validity bit** — literally `valid(T)`), which is
  how P4 avoids output alignment: emit the valid headers in order, then the residual payload.
  *A wart to avoid:* because varbit is so restricted, P4 users define two header types, one with varbit
  for parsing and one without for construction.
- **Kaitai Struct.** Declarative binary formats. **Substreams** are the idea worth stealing: `size` on a
  type reference creates a bounded sub-stream the inner type physically cannot read past, and
  `size-eos` inside means "end of *my* allotment" — so the inner type is written once and reused
  bounded or not. Also `switch-on`/`cases` (spatial choice on a parsed value), `if` (conditional
  presence), three `repeat` forms, and `params`/`args`. Its explicit negative is `instances` with
  `pos:` — random access, lazy, and documented as *incompatible with forward-only parsing*. That is the
  line streaming hardware cannot cross.

**Note on P4's model vs. GAPL's.** P4 is target-dependent: on fixed-function ASICs the compiler
*configures* an existing programmable parser (allocating parser states, packing the PHV) and **fails to
compile** if the program exceeds the budget; on FPGA targets it compiles to HDL. GAPL is unambiguously
in the generation camp. The consequence is that P4's restrictions are a mix of two kinds and only one
transfers: *cost-driven* ones do (varbit opacity, bounded repetition, length-known-before-extraction —
which is just §2's causal-and-local condition restated), while *budget-driven* ones do not (max parser
state count, PHV width, one-varbit-per-header). The deeper structural difference: **P4 hides beats,
GAPL exposes them.** A P4 parser is an imperative state machine the programmer writes (`state` blocks,
`transition select`), and chunking is a target detail the compiler handles; a GAPL `datatype` is a
declarative format description from which the FSM is derived. Kaitai is the stylistic cousin, P4 the
domain cousin — and P4 therefore offers no precedent for deriving an FSM from a format, which is why
the pointer above is to Brzozowski rather than to P4.

**Scheduling as a design space**
- *Combining Dynamic & Static Scheduling in High-Level Synthesis* — Cheng, Josipović, Constantinides,
  Ienne, Wickerson, FPGA 2020, and the DASS follow-on. **Most on-point for "support both efficiently."**
- Josipović et al., buffer placement and sizing for dataflow circuits, FPGA 2020. MILP for where elastic
  buffers actually need to go.
- *Dataflow Process Networks* — Lee & Parks, Proc. IEEE 1995. Canonical survey of KPN/SDF/CSDF/BDF and
  their decidability. Best map of the static/dynamic boundary.
- *A Framework for Comparing Models of Computation* — Lee & Sangiovanni-Vincentelli, TCAD 1998.
- *Dynamically Scheduled High-Level Synthesis* (Dynamatic) — Josipović, Ghosal, Ienne, FPGA 2018.
- *A Compiler Infrastructure for Accelerator Generators* (Calyx) — Nigam, Thomas, Li, Sampson, ASPLOS
  2021. Separates cells/wires from an explicit control program; `go`/`done`. **Unverified:** the static
  control extension (static `seq`/`par`, cycle-counted groups) is recalled but the paper not confirmed.

**Relevant but unverified**
- Session types in hardware (Scribble→hardware synthesis, and whether the ECOOP-2021 group has related
  work) — believed to exist, not confirmed.
- *Timed Multiparty Session Types* — Bocchi, Yang, Yoshida, CONCUR 2014. Adds clocks, but aimed at
  real-time deadlines, not cycle-level backpressure.

**Note on session types vs. timing.** Session types govern **order, not time** — sequencing, branching,
duality. They say nothing about cycles, rates, or backpressure. Mapping them onto layer 3's *timing* is
wrong; they belong to ordering and obligation. Also, typestate and session types are closely related and
inter-encodable, so splitting problems along that line is artificial — the axis that matters is
**order vs. time**. Duality does not transfer cleanly to hardware: both endpoints are wired
simultaneously and every cycle carries something, so duality appears as complementary obligations on the
same wires each cycle rather than as alternation.

---

## 10. Open questions

Ordered roughly by how much they block.

1. **Alternation in the lifecycle language** (§4) — **semantics now decided; syntax and one typing rule
   remain.** The 2026-09 session settled DAG-only, spatial-vs-temporal, spatial alternation as a
   language construct, selector provenance and cost, the mandatory `else` with don't-care sugar,
   selectors as register-free `expression`s, non-reconvergent branches, and nesting. See §4. What is
   left:
   **Reshaped (2026-09): `choice` exists, but carries no selector — the producer chooses.** See
   "Alternation: the producer chooses" in §4. That settles the semantics and eliminates the mandatory
   `else` and the selector-provenance analysis entirely, since a producer can only pick a branch the
   type declares. It also resolves `null`'s optional-trailing-stage spelling. What remains of this item:
   - **Surface syntax**, for `view`, `datatype`, and the boundary keyword — folded into the grammar
     work that has to happen before implementation regardless.
   - ~~**Datatype compatibility: nominal or structural?**~~ **Resolved (2026-09): nominal.** Aliases
     transparent, separate declarations distinct, no new syntax required since distinctness is the
     default and GAPL already has aliases. Deliberately stricter than layer 1, whose width-only checking
     is the problem being solved rather than a convention to preserve. See "Compatibility is nominal" in
     §4 — and note this also removes the symbolic-automata work from the project entirely.
   The overlay hint that used to sit here is superseded: variants share a wire budget through **views**
   (§3), authored rather than optimized into place.
2. **Rate relationships between two ports have no syntax.** Blocks two-stream joins, `zip`, and any
   `regroup` whose ratio is not statically known. A generated join silently asserts 1:1, and violation
   manifests as deadlock rather than a type error. **Classification (2026-09):** the *enforcement* is
   layer 3 (the join, the handshake), but the *specification* is layer 2, since a rate relationship is
   stated purely in beat counts and is stall-invariant. Pushing the whole concern to layer 3 would
   repeat the mistake of leaving `last` in the interface. The gap is narrower than it reads in one
   respect: static single-in/single-out ratios already work, expressed in the beat types
   (`regroup(32, 64)` is `stream(beat(32)) => stream(beat(64))`); what is missing is ratios not
   statically known, and relationships between two separate ports.

   **Promoted to the top of this list by the FSM corpus survey (§8).** This was previously filed as
   "orthogonal to the datatype grammar, safe to defer." It is not: **six of the nineteen surveyed FSMs
   are this gap** — more than layer 3 accounts for — and it is the only category with no design answer
   at all. Concretely it blocks: holding parsed header fields alongside a body stream (`axis_hold_metadata`,
   `axis_user_tracker`), merging or interleaving multiple streams (`axis_3_to_1_arbiter`,
   `axis_transmission_combiner`), and rate adaptation (`axis_pad_output`). Critically, it is on the path
   for **both** named target applications: deploying MD5 means holding headers while the body is hashed,
   and AES-CTR needs the keystream aligned with the plaintext once AES is pipelined.

   The shape the author wants to write (2026-09): split a packet stream into a header stream and a body
   stream, transform each independently, then concatenate and repack to remove the dead space between
   them. That is a positional demux, a `seq`-style concatenation of two independently-produced streams,
   and a gearbox — all three of which are this gap. It is also `packet_packer`'s architecture
   generalized, and the packing is *statically* determined when the header sizes are constants, so it is
   meaningfully easier than the dynamic-offset case in item 15.

   **Resolved for now, deliberately, without types (2026-09).** Length variables were designed and set
   aside: `choice` makes data-dependent lengths the common case for parsers, so the system would meet
   its hardest problem immediately. Instead each combinator's rate contract is **stated as a formula**
   and **asserted in `simengine`** — see §6, which carries the contracts. This is the same call §5 made
   for `zip`, and it is acceptable here only because rate violations deadlock rather than silently
   dropping data. The two conditions are what keep it reversible: precise specs become typing rules
   mechanically, vague prose would not.

   **If it proves insufficient, the cheapest next step is 1:1 only** — no arithmetic, no sums or maxes,
   no data-dependent lengths, no solver, just a way to say "these two ports advance together." That
   would not express `merge` or the parser's key, but it would make the generated join's silent 1:1
   assumption checkable, which is the actual bug class.

   **The compiler-generated join is less exposed than it first appears.** A join at a coercion site
   synchronizes the coerced function's input ports, and for everything currently legal that assertion is
   already safe: all-`single` signatures satisfy 1:1 trivially, `single` + `stream` is handled by §4's
   sticky latch, and two bounded `stream` inputs are *already a type error* under §4's invocation-boundary
   rule *(reversed 2026-12-01 — but a coerced function's ports are all `single`, since an island takes single
   beats, so the conclusion stands)*. What remains is two `infinite` ports, which is a deliberate authoring choice like writing `zip`
   and gets the same treatment. The residual concern is therefore diagnostic rather than safety — a
   failure points at a generated join instead of at user code — which is item 9 below, not a separate
   problem.
3. ~~**`map` is overloaded**~~ — **resolved (2026-09):** the per-lifecycle sense is now `oneach`, a
   type-level operator that emits nothing; `map` keeps the beat-wise, logic-generating meaning. See §6.
4. **Direction reversal / control plane.** Runtime-configurable rule tables need a host write path
   (AXI4-Lite: address, write-enable, request/response). Information flow reverses by stage, which the
   unidirectional lifecycle language cannot express. This is the deferred session-types case. An
   `optional<T>` sketch was recalled from the original conversation as reaching for this, but **it could
   not be located anywhere in the current tree** (not in `brainstorming/archive/interfaces.md`,
   `brainstorming/archive/protocols.md`, or elsewhere) during the 2026-09 merge — flagged rather than
   silently dropped or pointed at the wrong file.
5. **Memory primitive.** Not expressible as `scan` under any encoding. Blocks Bloom filters, realistic
   sketch sizes, per-flow state. Read-modify-write hazards on consecutive same-bucket updates will need
   forwarding logic.
6. **`enable` is not `reset`.** After this change they sit on the same registers. A stalled cycle is not
   a lifecycle boundary; cross-wiring them is a subtle bug.

   **Deferred until after the typing work (2026-09), and cheaply so.** An unretimed island is
   *combinational* — retiming is what inserts pipeline registers, and `register` is stdlib-restricted so
   user datapath carries none of its own. So before retiming an island has latency 0 and the
   out-coercion's `valid_out = delay(fire, latency)` collapses to `valid_out = fire`. The post-retiming
   ordering constraint in §5's "Realization" only bites once retiming is in play. Existing designs are
   untouched: today's MD5 retimed configurations contain no lifecycle state. What is deferred is
   retiming *new*, lifecycle-using designs.

   > **What keeps the deferral cheap, and must not be casually reversed:** module-level retiming
   > exclusion is only available because the lifecycle FSM is a **stdlib function** — a `ChildGraphNode`
   > the hierarchical converter can decline to descend into. Synthesise the FSM inline into its parent
   > instead and that route closes, leaving only the harder lag-constraint approach.

   **Much of the rest is addressed; two things are not.** Each mechanism is designed *separately* (§5
   makes `enable` a port applied at serialization; §4/§6 make `scan`/`fold` state reset per lifecycle).
   Of the three difficulties below, the *ordering* one dissolves — using the lifecycle FSM's own `first`
   output to select `init` is correct whether a combinator reads its result combinationally or from a
   register, and costs nothing since the FSM computes `first` anyway. The *three mechanisms* difficulty
   also largely dissolves: hardware `reset_n` is already handled and already not enable-gated, `fire`
   gating is the existing module-level `enable` port, and lifecycle reset is an init-select mux. What
   remains is the retiming interaction, and a check on whether `enable` can be driven per-instance
   rather than only threaded down uniformly.

   **Verified 2026-09, and it corrects an assumption:** `IntegerRegisterFunction` is **not** excluded
   from retiming and is not a precedent to follow. `isRegister` (`PredefinedFunction.kt:243-244`) covers
   both variants, so `isRegisterNode` treats it identically to a plain register — erased into edge
   weights at `NetlistLeisersonCircuitConverter.kt:55/63/119`. Retiming then redistributes those weights
   and mints plain `RegisterFunction`s at `:202`, so the `default` is **silently lost**; and the
   original node is *also* copied into the rebuilt module, because `toModule`'s filter at `:340` tests
   `!is RegisterFunction` specifically — leaving a dangling node whose connections were already erased.
   Unexercised only because nothing in the repo instantiates `integer_register`. **Worth fixing on its
   own account**, independently of this design.

   Note the obvious repair does not work either: making `isRegister` false would move such a node into
   the *non*-register branch, where it is scored as combinational — so the clock-period constraint would
   try to fit a path that really does contain a clock edge, and a feedback loop through a lifecycle
   register would present as a zero-weight cycle, which `LeisersonCircuitGraph`'s constructor rejects
   outright. What is needed is a third category the model cannot currently express: a node contributing
   register delay whose weight is *pinned*. Two routes — constrain the lag difference across it
   (`r(sink) == r(source)`, expressible through `MinimalRegisterSolver`'s existing
   `additionalEqualityConstraints`), or exclude at module granularity per the note above.

   The three original difficulties, for the record:

   - **Ordering.** "Reset on `last`" is imprecise. If the reset lands on the cycle the last beat fires,
     that beat's contribution is wiped before `fold` can emit it. It has to take effect at the *first
     beat of the next lifecycle* instead.
   - **Three mechanisms, not two.** Hardware `reset_n` overrides everything and must *not* be
     enable-gated; lifecycle reset *must* be enable-gated, since a `last` presented during a stall has
     not fired and must not reset anything; `enable` holds. `if (enable) state <= (lifecycle_reset ?
     init : next)` handles the latter two and says nothing about the first.
   - **They live at different levels of the compiler.** §5 deliberately keeps `enable` out of the
     netlist IR so `Retimer`, `CombinationalLoopDetector` and the graph converters keep working — but it
     also says `valid`/`ready`/`last` *do* become real netlist wires before the transformer pipeline.
     Lifecycle reset derives from `last`, so it is modelled; `enable` is not. The IR therefore sees only
     part of each register's update rule. Worse, lifecycle reset applies to `scan`/`fold` accumulators
     but **not** to ordinary pipeline registers, so retiming moving a register across that boundary
     would change semantics — and retiming currently assumes the registers it shuffles are
     interchangeable. This is a *second*, distinct reason accumulators are special to retiming; the
     first is `md5-lifecycle-sketch.md` finding 3, where the fold loop cannot be pipelined at all.
7. **Enable fanout.** A function-sized island puts its whole register set on one net. Fine at MD5's
   scale, a placement problem later.
8. **One stall domain per island.** A function with two outputs consumed at genuinely different rates
   cannot be one island. Worth a diagnostic rather than a silently under-performing design.
9. **`CombinationalLoopDetector` becomes the elastic-deadlock detector** once `ready` is a real netlist
   wire, since forks and joins can close a cycle through it. Correct behavior, but the diagnostic will
   point at compiler-generated nodes in a flattened graph. **This is the bill for deferring wire sorts** —
   budget a good error message.
10. **Time-multiplexing combinator** with an explicit initiation interval. Everything currently unrolls
    spatially; this is where resource sharing gets recovered.
11. **The `@ready_valid` → `@valid`/`@pure` downgrade pass** (§5). Without it, the first end-to-end
    comparison against hand-written Verilog will look bad for a non-fundamental reason.
    **Downgraded in urgency (2026-09):** `@valid` is now a surface protocol, so its efficiency can be
    written directly rather than recovered automatically. The pass remains desirable — the compiler
    proving the unsafe thing safe still beats the user asserting it — but it is no longer the only route
    to that performance.
12. ~~**Per-port protocol overrides.**~~ **Rejected (2026-09), not deferred.** The motivating case — a
    configuration value beside a stream — is served by lifecycle choice rather than protocol choice: a
    `single` over an `infinite` lifetime, lowered to §4's sticky latch. A function carries one protocol.
    See §5.
13. **Compile time.** Flagged during the 2026-09 merge as unconfirmed: the original claim was that
    `ModuleBuilder.kt` carries an open `TODO` noting an unexplained ~72s compile time on
    `verilator-test/tests/aes/test.gapl`. That TODO does not exist. What `ModuleBuilder.kt:102-114`
    actually documents is a *resolved* historical bottleneck — 696s down to ~0.05s, caused by
    `CombinationalLoopDetector`'s old flattening approach and already fixed. Whether layer-2/3 work
    reintroduces a compile-time concern worth tracking is genuinely open, but the specific evidence
    cited for it was wrong.
14. **Field-access syntax.** The *mechanism* is settled — current-stage access only, via the stage's
    view; cross-stage carry via `scan` state; lifecycle position reaching pure functions as data through
    wrapper records (§4, §6). The concrete surface syntax is not written down.
    **Resolved (2026-10):** bodies never query position. A stage is handled by an instantiation of a
    stage-generic function (§6, "Stage-generic functions"), and a stream's per-beat position reaches a
    `scan` step as data (`last(T)`). There is no position record.
15. **The dynamic-offset path**, deliberately deferred as a package: a stdlib `parse(START, END)` over a
    stream (§6), **length-derived `last`** (a bounded sub-lifecycle whose extent comes from a parsed
    value — Kaitai's substream, a down-counter in hardware), and **opaque variable regions** (P4's
    varbit discipline). None of it blocks the static-header applications; all of it is needed for a
    general parser. Note this is the same machinery as dynamic `regroup` in (2), so deferring one
    largely defers the other.

    **Scheduling clarified (2026-09).** `header-parser-sketch.md` finding 5 says the stdlib `parse` is
    needed for *static* headers too, because protocol fields straddle beat boundaries — which appeared
    to contradict this item's deferral. The two were disagreeing about *when*, not *whether*: `parse`
    is deferred relative to the language changes, and required before the header-parser application is
    attempted. The rest of item 15 — length-derived `last`, opaque variable regions — stays deferred.
16. **`scan`/`fold` cannot seed the accumulator from data.** §6 types `init: null => A` — a constant.
    AES-CTR's counter starts from a nonce or IV that arrives as data; the round-level fold in a
    time-multiplexed core would need to seed from the incoming block; and any `scan` whose initial state
    depends on a parsed header field needs it. Small, concrete, and it has now come up three times from
    unrelated directions, which usually means the signature is wrong rather than the use cases being
    exotic. **Resolved (2026-09):** the initial state arrives as a `single` port, for both bounded and
    infinite scans, with its scope inherited from the lifecycle the scan is applied to. See "State
    scoping" in §6. **Reversed (2026-11): the initial state is a constant again (`init: null => S`).** The
    three motivating cases dissolve — the nonce and the header-field seed are state written by a header
    stage (3d's `scan_stages`), and the time-multiplexed fold takes the block as its input — and a survey of
    the roadmap found no seed that must arrive on an independent channel before memories exist. See "Seeds
    are constants" in §1's 3c design, and item 25 for what a real data seed will need. **Reopened
    (2026-11-25): a seed is a `single(S)` channel again, `@ready_valid`-only and with no timing guarantee** —
    see "Seeds are channels again" in §1's 3c design.
17. **Round-tripping outer state, and the beat-granular standing scan.** *Not a blocker; deferred
    2026-10.* When an outer state only round-trips an inner scan's state — outer's next value is exactly
    the inner's final value, and the inner's seed is exactly the outer's current value — the two
    register banks are redundant, and one non-resetting register behaves identically. See the
    correction under "State scoping" in §6.

    *Detecting it:* the general question ("is this register redundant with that one?") is sequential
    equivalence checking, expensive and not worth attempting. But this specific pattern is trivially
    syntactic **at the combinator level, before lowering** — an inner `scan` seeded straight from the
    outer state, inside a step returning the inner's final state straight back. After lowering it is
    much harder, since the reason the banks are equal is gone.

    *Optimising versus linting:* a silent rewrite is possible but sits badly with goal 7 — the source
    implies two banks and the compiler builds one — and, worse, it creates a **cliff**: insert any
    non-identity transform on the round trip and the pattern stops matching, so area silently doubles
    by the full width of the state. Leaning instead toward making the efficient form *writable* and
    using the detection as a **lint** ("this outer state only round-trips the inner scan's state; write
    it as a standing scan"), which keeps source and hardware in agreement. §7's point that developers do
    not read warnings applies, but less sharply: ignoring this one costs area, not correctness.

    *The efficient form* is a standing scan able to consume a nested channel at beat granularity (or a
    flatten from `infinite(stream(T))` to `infinite(T)`). It is **independently required by the token
    bucket** (`applications.md` #6), which keeps per-beat state across packets — so one feature serves
    both. Not needed by CMS (per-packet) or HyperLogLog (one update per packet).
18. **Tightening layer-1 connection checking.** *Deferred from this round, 2026-10.* Replacing today's
    width-only check with nominal checking is the only breaking change in this effort and needs its own
    design (slices, anonymous `wire[N]`, view fields). Migrate warning-first. See "Compatibility is
    nominal" in §4.
19. **Consumer output on a truncated lifecycle.** *Deferred 2026-10.* Resync on early `last` is settled;
    whether a consumer emits, drops, or flags its output is not. Lean: emit by default, flag via `choice`
    as opt-in, never drop. Also open: whether the compiler should warn when a `seq` consumer ignores
    truncation. See "`last` returns the FSM to its initial state" in §4, and `header-parser-sketch.md`
    finding 4. *Still deferred (2026-11-25), as an assertion in 3d* (§1, "3d design"): the target
    applications guarantee three or more beats. Worked out for when that changes: `map_stages` routes the
    lifecycle's depth-0 `last` to the output of the stage that ended it (as `map_lifecycles` routes outer
    flags), giving a truncated output; `scan_stages` records one bit — "this stage ended the lifecycle" —
    beside each `s_end` and steers that `s_end` to `final` instead of to the next stage's seed, so exactly one
    `final` leaves per lifecycle and no seed is stranded; a stream stage cut short has its own flag set too
    (3d's flag well-formedness). A lifecycle running past an all-`single` `seq` would drop beats until `last`.
20. **Byte and bit order of network fields.** *Deferred 2026-10, as beyond the scope of views.* AXI puts
    byte 0 at `tdata[7:0]`; network fields are most-significant-byte first. Two consequences: multi-byte
    fields read byte-swapped (`ethertype` `0x0800` as `0x0008`), and sub-byte fields sit in surprising
    places — IPv4's `version` is the high nibble of byte 0 (AXI bits 4–7), and its 13-bit fragment offset
    is AXI bits 48–52 plus 56–63, **not a contiguous slice at all**. Not a views problem: existing code
    already swaps by hand (`netfpga/src/cms/processor.gapl:233` `reverse_endianess`, applied 16 times;
    `crc32`'s `vector_chunk` + `reverse(wire[8], 32)`). Options considered: (a) explicit swaps, the
    status quo, which leaves the fragment offset inexpressible as one field; (b) a per-field byte-order
    mark, which fixes byte swapping but not sub-byte layout; (c) a "network" bit numbering in which
    bit 0 is the MSB of byte 0, as in RFC diagrams, so every header field is a contiguous slice with
    offsets copied from the spec — the compiler maps network bit *k* to `8·(k/8) + 7 − k%8`, a free,
    invertible permutation. (c) fixes both and was the lean; it needs a marker scoped to byte-multiple
    `wire[N]` paths (`.data`, not `.keep`). Adding it later is non-breaking if plain numbering stays the
    default.
21. **Anonymous functions.** *Todo, recorded 2026-10.* Combinators take function parameters (`step`, `op`),
    and today each must be a named top-level function. Lambdas would make `map`/`scan`-style code — and
    stage `match` arms handing beats to small transforms — much lighter. Worth designing once the
    combinator set has settled from the application corpus.
22. **A typed unfold producer** (rung 2 of the ladder in §6, "Producing structured output…"). *Deferred
    2026-10: layer 2 is by-construction only.* For output whose structure depends on data in ways no
    combinator covers: a step yielding the next output element and next state, with the compiler tracking
    the output's stage as typestate (static safety) and `simengine` asserting liveness. Revisit when an
    application in the corpus needs something the combinators cannot express.
23. **Stage dispatch by type merges stages that share a datatype.** *Deferred 2026-10.* Stage-generic
    functions (§6) dispatch on the stage's datatype, so two stages with the same datatype — two
    `single(axi_beat)` header stages, say — get the same instantiation and the same treatment. Usually fine:
    stages that differ usually have different views, and views are nominal, so two distinct views over the
    same bits keep them apart. The possible future answer is a separate combinator family branching on a new
    kind of enum parameter whose values are a datatype's stage *names*. Until then the compiler could at
    least point it out (a bounded `if` on a type that matches two stages).
24. **`choice`, and with it optional stages.** *Deferred 2026-10.* Nothing in the near-term corpus needs
    temporal `choice` (see the note heading "Alternation: the producer chooses" in §4). Two consequences,
    both accepted for now:
    - **Choosing an interpretation from a field in the same beat** (IPv4 vs IPv6) stays at value level: the
      stage's function projects both views and selects with `if_else` on a field saved in `scan` state,
      unchecked until the FSM-sugar `match` exists. An IPv4-only parser does not meet this at all.
    - **Packet bodies must be at least one beat.** The settled answer to empty bodies
      (`header-parser-sketch.md` finding 3) was `choice { present: stream(T); absent: null }`. Without it,
      `seq { h0: single(eth_beat); h1: single(ipv4_beat); body: stream(axi_beat) }` keeps its typed header
      stages and simply requires `body` to be non-empty. **The cost is real:** a minimum-size Ethernet frame
      is exactly two beats — the dominant case in switching benchmarks — so it ends during `h1`, which the
      datatype treats as a truncated lifecycle: the tracker resynchronizes (§4, "`last` returns the FSM to
      its initial state"), `body`'s function never runs, and what the consumer emits falls under §10 item 19.
      Two ways out when this starts to matter: restructure the datatype so the trailing stream absorbs the
      last header beat (`seq { h0; rest: stream(axi_beat) }`, losing the typed view for that beat), or add a
      one-off optional trailing stage — `choice`'s simplest case, whose branch is derived for free from
      whether `last` already arrived, so no tag is transmitted. General `choice` is not needed for either.
25. **Joins between channels whose relative timing must be proved — a clock analysis.** *Designed in outline,
    deferred 2026-11 until memories (or another independent per-lifecycle input) arrive.* Worked out while
    seeds were still ports; kept because a real data seed or a lookup result will need it. *Since
    2026-11-25 data seeds are allowed without it* (§1, "Seeds are channels again"): this analysis would be a
    checker for them, no longer a prerequisite.

    *The problem.* A seed is a join of two channels. Under `@valid` nothing can wait, so a join is sound only
    when the second channel is known to arrive in time; under `@ready_valid` a join waits, but can deadlock.
    The motivating bad program folds a stream and uses the result to seed a scan over **the same** stream:
    under `@valid` the scan's first beat arrives long before the seed (silently wrong), under `@ready_valid`
    the scan holds the first beat waiting for a seed that needs every later beat, and the fork feeding both
    cannot advance (deadlock).

    *The insight.* 2b's no-join rule is a coarse approximation of "channels may only be combined when their
    relative timing is known". 2b already exempts one join — an island's outputs share a `valid` — and a
    seed latch is a one-deep buffer, sound exactly when ordering is guaranteed. This is synchronous
    languages' clock calculus (Lustre: every flow has a clock; operators combine flows on the same clock;
    `when` / `current` move between clocks under a static check) and Esterel's causality analysis (reject a
    value that depends on its own future).

    *Logical clocks, not cycles.* `@ready_valid` stalls and 2d adds latency, so a clock must count a source's
    own beats and lifecycles, not cycles — which also makes the analysis immune to retiming. Clocks:
    `always` (constants), `beats(x)` (inputs, `map`, `scan`, forks, islands), `ends(x, d)` (`fold`: one per
    depth-*d* lifecycle, at its last beat), `starts(x, d)` (a header-derived value), `stage(x, s)` (3d), where
    `x` is an independent source.

    *Derived, not annotated.* Combinators are compiler-built, so each has a fixed timing rule (`map` keeps
    its input's clock, `fold` maps `beats` to `ends`, `map_lifecycles` shifts depths by one, an island
    needs one clock on all inputs). User functions get **inferred summaries** per instantiation, bottom-up,
    like `CombinationalLoopDetector`'s port summaries. State lives only in combinators, so the channel graph
    is acyclic and inference is one topological pass — Esterel's hard part, cyclic causality, cannot arise.

    *The checks.* A join needs equal clocks — which **loosens** 2b's rule: forking `i` and recombining two
    `map`s of it is `beats(i)` with `beats(i)`, legal under `@valid` (2d must then balance the branches'
    latencies). A seed or other sample-and-hold must be no later than `starts(in)`; the fold-then-seed program
    is `ends(i)` against `starts(i)` and is rejected under both protocols. The same labels give §10 item 9's
    deadlock diagnostics and §5's deferred `fork_lazy` reconvergence check.

    *Where the user must say something.* Only between **independent** inputs (separate top-level inputs,
    separate inputs of a `@ready_valid` function), whose relationship cannot be derived. Default: independent
    — they meet only through a `@ready_valid` join, an obligation on the environment checked in `simengine`.
    Optionally, a boundary declaration ("same clock", "`seed` precedes `i`"), naturally on §4's boundary
    keyword. Harder cases, all still compiler-derived: data-dependent sampling (Lustre's `when`: flows sampled
    by the **same** wire share a clock, conservatively), and combinators with data-dependent output counts
    (`scan_with_tail`, `regroup`), whose output gets a fresh beat clock aligned with the input only at
    lifecycle ends.

    *Realization of the runtime half.* `simengine` has no assertions; combinators are lowered before it sees
    them. An `AssertFunction` primitive (a boolean input and a message) survives lowering, is checked by
    `simengine` every cycle and dropped by Verilog emission; every rate contract reuses it.

    *Under `@ready_valid`, one gap remains even with the analysis:* an **extra** seed on an independent
    channel waits and pairs with the next lifecycle, silently shifting every later seed — indistinguishable
    locally from an early seed for the next packet.

    *Reading (recalled, not checked):* Benveniste et al., *The Synchronous Languages 12 Years Later*, Proc.
    IEEE 2003 (entry point); Halbwachs, Caspi, Raymond, Pilaud, *The Synchronous Data Flow Programming
    Language LUSTRE*, Proc. IEEE 1991; Caspi & Pouzet, *Synchronous Kahn Networks*, ICFP 1996 (clocks counting
    a flow's own elements — the logical-clock move); Colaço & Pouzet, *Clocks as First Class Abstract Types*,
    EMSOFT 2003, and *Type-based Initialization Analysis of a Synchronous Data-flow Language*, STTT 2004 (the
    first-lifecycle latch problem); Cohen et al., *N-Synchronous Kahn Networks*, POPL 2006 (joins whose
    clocks differ by a statically bounded buffer — the closest prior art for the seed latch); Berry &
    Gonthier, *The Esterel Synchronous Programming Language*, SCP 1992, and Berry, *The Constructive
    Semantics of Pure Esterel* (draft book); Shiple, Berry, Touati, *Constructive Analysis of Cyclic
    Circuits*, ED&TC 1996. What looks new: clocks counted against **lifecycles** (`ends`, `starts`, `stage`)
    rather than a base clock, so one analysis covers seeds, joins and header-derived values.
26. **Protocol headers are not beat-aligned: what is a `seq` stage?** *Deferred 2026-11-25 (aspirational
    ISSUE 44); not a blocker.* A `seq` stage is whole beats, but header boundaries fall at byte offsets (on the
    32-byte bus, Ethernet + IPv4 ends at byte 34, mid-way through beat 1). Today's `ipv4_frame` copes with
    beat-layout views ("the first two beats are the header"), which serves fixed stacks and 3d's exit test, but
    breaks on branch-dependent offsets (VLAN: a full set of beat views per protocol combination), runtime offsets
    (IHL > 5, item 15), and payloads starting mid-beat (aspirational ISSUE 5). Three answers were laid out:
    - **A. `seq` stays beat-level; headers are described by beat-layout views** (the status quo). Reads are free
      wires; the cost is authoring.
    - **B. A parser is a chain of realign + `parse_as` steps** (P4's extract model). Modular, but each
      realignment costs a beat-wide register and a cycle, and keeping the original frame means a fork whose
      header-derived values need joins and buffers back (aspirational ISSUES 25, 26).
    - **C. A header-level `seq`, compiled to beats**: the compiler derives beat views from byte-sized headers.
      A's cheap reads with B's modularity, but a beat can then hold parts of two stages, which breaks
      per-stage dispatch — the largest redesign.

    The lean was A for 3d, stating in §4 that stages are beat-granular and not headers, with C recorded as a
    later compile-time *layout generator* that emits A's views (header-parser-sketch finding 5's stdlib `parse`,
    generalised; it would absorb aspirational ISSUE 6). Every option needs 3e's byte-granular `drop_front` and
    `concat` for payloads. Revisit with `choice` (item 24) and the dynamic-offset package (item 15).

---

## 11. The efficiency question, and how to answer it

The standing worry: writing layer 2 without layer 3 in view produces less efficient code than Verilog's
co-design. The causality criterion in §2 bounds it, and the reporting discipline makes it visible — but
the magnitude is empirical.

**You are well positioned to measure it.** The repo has hand-written Verilog for these applications, a
NetFPGA synthesis flow, and `netfpga/src/md5/` carries a matrix of retimed/unretimed configurations with
delay models. LUT/FF/Fmax against the hand-written baseline is an available experiment.

Two findings already shape the expected result, in opposite directions:

- **Against:** a streaming `fold` creates a cycle through the compression function that Leiserson–Saxe
  cannot pipeline (register count around a cycle is invariant), flooring the clock period at the full
  64-round combinational delay. See `md5-lifecycle-sketch.md` finding 3.
- **For:** the current wrapper serializes packets with a full module reset between them, so there is *no
  packet-level pipelining at all today*. Internalizing lifecycle state removes that serialization —
  likely the largest single throughput win available, and a precondition for the C-slow fix to the
  finding above.
