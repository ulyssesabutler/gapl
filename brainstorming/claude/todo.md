# To do

Standing items from the `layer3` work that are not yet scheduled. Design decisions live in `type-system.md`; this is
the backlog that points into it.

## From the timing passes (recorded 2026-12-11)

Passes 1–4 and 10 of `timing-optimizations.md` are built, behind flags. What is left over from them:

- **Measure in Vivado.** Synthesise `layer2-md5-stream` with and without `--reassociate`, `--multi-operand-add` and
  `--max-fanout` and compare post-route slack. Nothing yet shows the passes help on the real tool, which reassociates
  some logic itself within a combinational cone.
- *(Done 2026-12-17: measured by `netfpga/delaymodel`'s probe.)* **Measure `multiAddition`** (a three-operand add) with the `netfpga/src/delaymodel` probe and replace the estimate
  in `netfpga/delay.yaml`; until then, `--multi-operand-add`'s decisions rest on a guess.
- **The delay model sums register-to-register measurements**, each including a clock-to-out and a setup, so a long
  chain is over-counted. Fine for ranking, wrong for absolute bounds; a per-operator combinational delay plus one
  register overhead would fix it. *(Done 2026-12-17: timing-optimizations.md, "the delay model, remeasured". Its
  margin rests on AES alone; calibrate on MD5, a `@ready_valid` kernel and CMS too.)*
- **The report should name the call site.** Every copy of an inlined operation shows its function's line; the
  64 MD5 rounds are indistinguishable. Keep the call chain alongside `Node.origin`.
- **Report in the editor** (option 3 of "Making the trade-offs visible"): LSP hints on a function with its loop
  bound and critical-path share — needs the analysis reachable from `lsp`, which does not depend on `compiler`.
- **Pass 2 only removes whole operators.** Narrowing (an add whose low bits are known zero) is left to synthesis; it
  matters only if our own analysis needs it.
- ~~**Collapse linear (XOR) logic before retiming**~~ Built 2026-12-18 as one pass, `--collapse-xor`
  (timing-optimizations.md, "Built 2026-12-18: collapsing linear (XOR) logic"): CRC32 94 ns → 1.1 ns in the model,
  retimed latency 13 → 0. Found calibrating the delay model, 2026-12-17. Unretimed CRC32
  is a chain of 288 XORs and 256 two-input muxes; Vivado maps it to 3 LUT levels (2.1 ns), the model sums 1129 ns,
  and passes 2 and 3 change nothing - the muxes split the XOR runs, and the shifts mix bit positions, which pass 3's
  word-level trees cannot follow. Two new transformers, flagged, before `Retimer`: (1) `s ? (x ^ K) : x` with K
  constant becomes `x ^ (s & K)`, so per bit `x[j] ^ s` or wiring; (2) bit-level XOR flattening: each output bit of a
  linear cone is the XOR of a fixed set of input bits, rebuilt as a balanced tree (CRC32: ~130 inputs per bit, 7
  two-input levels, 3 LUT levels). It matters beyond the model: retiming otherwise pipelines the 288-deep chain, and
  Vivado cannot rebalance across the registers it adds. Applies to CRC32, AES MixColumns, MD5's F/G/H/I.
- **Pass 3 leaves subtraction alone.** `a - b + c` could become `a + (c - b)` or an add of a negation.
- **Pass 3 re-runs the timing analysis after every rebuilt tree** — quadratic in the worst case; incremental arrival
  updates if a design has thousands of trees.
- **`--max-fanout` on a port** relies on Vivado carrying the attribute through hierarchy flattening to the driver
  in the wrapper; check it does, or mark the driver in `gapl_wrapper.v` too.
- **`PassEquivalence` skips flattened `aes`** (too big to simulate twice in the test JVM) and stops comparing a module
  once random inputs break a stream contract, so stream designs get few cycles. A contract-respecting random driver
  (valid/ready/last generated legally) would give the stream designs real coverage.

### For chained per-packet work in parallel (recorded 2026-12-14)

What a C-slowed CBC encryption (or MD5) on the merged NetFPGA stream needs beyond today's combinators
(`type-system.md`, "parallelism is written `dispatch → map_channels → collect`"). The per-packet chain itself is a
`scan` today.

- **`dispatch` and `collect`**: designed but for their policies; start with in-turn for both, which keeps order free.
  *(In-turn designed in full 2026-12-16: `type-system.md`, "`dispatch` and `collect`"; built 2026-12-17 as
  `split_lifecycles` / `join_lifecycles`: "`split_lifecycles` and `join_lifecycles` built".)*
- **The split / join family, before them** *(done 2026-12-17: `type-system.md`, "The split / join family built")*
  (`type-system.md`, "variable port counts live only in a family of splits and joins", 2026-12-17): rename `split` / `concat` to `split_stages` / `join_stages` and `zip(A, B)` to
  `join_fields(D)`; add `split_fields_eager` / `_lazy`, `split_elements_eager` / `_lazy` and `join_elements`; restrict
  `map_lifecycles` to one output; update `make_pair`'s comment and every fixture, test and aspirational file using the
  old names.
- **Check the one-lifecycle-out-per-lifecycle-in contract?** In-order `collect` assumes each lane gives one output D
  per input D, and `map_lifecycles` that F gives one output lifecycle per input lifecycle; neither checks it. Decide whether to enforce it (by type,
  by a simulation assertion, or not at all) and how. (Raised 2026-12-16.)
- **A minimum-bandwidth contract for `@valid` `collect`?** In-order `collect` is `@ready_valid` only: under `@valid` a
  lane finishing early must be stored until the earlier lanes finish, without bound. Consider whether a contract on
  each lane's rate (or bounded lengths) would make a `@valid` `collect` safe and worth having. (Raised 2026-12-16.)
- ~~**A RAM-backed `buffer`.**~~ Built 2026-12-18: `buffer_ram(D, n)` (type-system.md, "`buffer_ram`, built").
  Each lane needs about 2 × the maximum packet; at 9 KB jumbo frames and c ≈ 10, a register `buffer` would need more
  flip-flops than the SUME's FPGA has. Left open: block RAM's output register, which Vivado says would speed the read
  path at a cycle's cost - measure once a lane's timing shows it.
- **`map_channels`**, on 2d's context machinery. Until then `dispatch`/`collect` can be tested in `simengine` around
  c separate calls, which is what `map_channels` means anyway.
- **CBC padding**: an appended block needs `scan_with_tail`; ciphertext stealing needs lookahead; a partial last
  beat needs `keep`. Or require whole-block lengths.
- **Buffer sizing needs a maximum length**: from a bounded `stream`, or stated; jumbo frames (~9 KB) exceed the
  1.5 KB standard MTU. Overflow under `@ready_valid` stalls, which is correct.
- **`map_channels` over a several-input F** is open, as for `map_lifecycles`; carry a CBC IV in the packet.
- **c is written out at the call site** three times (dispatch, map, collect); channel vectors would fix it. *(Being
  fixed: channel arrays, decided 2026-12-16, are step 4's first piece.)*

## From the corpus applications (recorded 2026-12-02)

What writing the `layer2-*` NetFPGA rewrites and `layer2-aes-ctr` turned up. The author picked five to do
straight away — hex literals, rejecting built-in / stdlib name clashes, `fold_with_last`, naming the stage in coverage
errors, and a clear integer-vs-datatype comparison error (all done; `type-system.md`, "Small changes from the corpus
work"). The rest is here, roughly in the order suggested for doing it.

### Language and compiler

- **Mark-free constants in protocol'd code.** Allow `i, zero() => scan(…)` instead of `zero()@valid` /
  `zeros(S)@ready_valid`: a zero-input function is always valid and has nothing to freeze, so the mark adds nothing —
  and because it must match the caller's protocol, the same code cannot be shared between `@valid` and `@ready_valid`
  versions (the `stages` and `stages-valid` fixtures differ only in marks). It loosens the explicit-coercion rule
  (§5), so it needs the author's decision first. Implementation is a few lines in `validateCallProtocol`.
- **Warn on chaining a multi-output call straight into a multi-input call** (`i, s => scan(…) => fold(…)`). It
  compiles — `scan`'s `final` lands in `fold`'s seed — and deadlocks. One check where connections are built. Adding
  an output to a combinator also silently changes every existing call that chains it (the 3d.1 migration). Longer
  term: named outputs, which remove the whole class.
- **Imports, with file-aware spans.** The cheap part: the CLI already concatenates input files, so an
  `import "md5.gapl";` that inlines the file, as the stdlib is prepended, compiles almost immediately. The cost:
  `SourceSpan` has no file, only line and column, and diagnostics, go-to-definition and semantic tokens all assume one
  user file plus the stdlib mapped back by a line offset — making spans file-aware touches every span consumer in the
  analyzer and LSP (a few days). Also: duplicate imports, cycles, and the build tasks passing one `processor.gapl` per
  application. Imports fix the copied helpers (MD5 in four applications, AES in three) and would let the "realign a
  data+keep beat" sequence be one library function; they do not fix per-call boilerplate, the unchecked contracts or
  the chaining trap.
- **Namespaces.** The largest of these: `Scope.resolve` uses bare names, `Module.Invocation` is keyed by the
  function's name, Verilog module names and LSP definitions use the same names, and qualified names would be needed
  in every grammar position a name can appear (calls, interface and datatype expressions, generic arguments). The
  collision that prompted it (new built-ins vs user helpers) is now an error instead (`BuiltInNameClash`). Shadowing
  the stdlib, rejected for now, would come with this.
- **`discard()` without a type.** Needs local type inference: the datatype is not known when the call is built, only
  once it is connected.
- **`scan` and `fold` overlap** now that `scan` emits `final` and `fold_with_last` exists; they may want to be one
  combinator. Not urgent.
- **Lambdas cannot carry a coercion mark**, so a stage function must have exactly its caller's protocol.
- **Open the built-ins' generic features to user code** (the author, 2026-12-15: whatever a built-in can do,
  user functions should eventually do too; not now). Two pieces:
  - *Generic function parameters and lambdas.* A user function declaring `op: (I: stage of D, O: stage of E) -> I => O`
    and calling `op(X, Y)` in its body; callers pass a lambda, as to `map_stages`. Feasible on today's machinery:
    everything is instantiated at compile time, and `ProgramContext` already builds a lambda's body with its binders
    bound (`MAP_STAGES`). Needs: binding `op` to the caller's lambda together with the caller's context (a closure);
    `op(X, Y)` resolved as a call; errors in a lambda's body reported with the instantiation that reached them; and
    retiring `LambdaNotAccepted` and the generic-function-parameter rejection. Lifts the decision "Only built-in
    combinators may receive a generic function" (`type-system.md`, grammar section).
  - *Something to do with a datatype's stages.* `map_stages`, `split` and `concat` exist as built-ins because only the
    compiler can walk a `seq`'s stages, and `split` / `concat` have one channel per stage. A user-written one needs
    stage enumeration (a stage count and the k-th stage of D, with recursion or a static loop) and channel arrays
    (step 4's first piece) for the per-stage channels. Without it a generic function parameter can only be called on
    datatypes the function names itself.
  - Related: the lambda body's one-instantiation limit and full anonymous functions (`type-system.md` §10 item 21).

### Checking

- **Rate contracts are unchecked, and a violation hangs or misaligns silently**: one seed per lifecycle, `zip`'s 1:1
  pairing, a lifecycle longer than `n` for `drop_front` / `splice`, enough `buffer` depth for an out-of-order rejoin.
  In simulation it is a stall; in hardware, wrong output. The strongest argument for §10 item 25 (clock analysis) as
  a checker.
- **Empty trailing beats are routine and easy to forget.** `splice` at any offset that is not a multiple of the beat
  width always leaves one, `drop_front` often does, and forgetting `trim_last` gives a subtly malformed frame, not an
  error. A lint, or a contract check once item 25 exists.
- **Views zero what they do not name.** `map_stages` / `concat` rebuild beats through views, so a header view that
  misses bits drops them; the header parser needed `rest:` and `keep:` fields just to pass frames through unchanged.
  Perhaps a check that a stage's view covers its base, or a pass-through default.
- **Runt and ill-formed-flag checks exist only in simengine** (`SimulationAssertFunction`). In hardware a runt does
  whatever falls out — for example a stranded seed in `scan_stages`.
- **Interfaces compare structurally**, so two same-shaped views are the same stage to `if (I == …)` and their stages
  merge silently (§10 item 23).

### Design questions the applications sharpened

- **`scan_stages` did not serve the application it was designed around.** AES-CTR used a first-beat flag instead
  ("position as state"): a one-beat packet cannot be a `seq` with a stream stage, and per-stage instantiation needs
  three AES cores instead of two. (It being `@ready_valid` only was a third reason, withdrawn 2026-12-10: NetFPGA
  kernels are `@ready_valid`.) Needs `choice` or an optional stage; worth revisiting before more header-then-body
  applications.
- **Boilerplate the combinators impose**: the same `per_packet` wrapper in every stateful application, because
  `map_lifecycles` lifts only one-input functions and a seeded `scan` has two (aspirational ISSUE 21); `, discard(S)`
  with the type spelled out after every `scan`; realigning a beat as fork, two `map`s, two ops, `zip`, rebuild.
- **Two spellings of "many packets".** A port typed `stream(T)` repeats implicitly, but `map_lifecycles` wants
  `infinite(stream(T))`, and `split`'s outputs are typed by the stage alone. When to write `infinite` is not obvious.
- **Lane counts kept in sync by hand.** A `wire[256]` data field shifts by bits (112) while its `boolean[32]` keep
  shifts by bytes (14): the same offset in two units.
- **Byte order is re-derived per application.** MD5 has lane 31 as the first byte; AES is standard order in hex-string
  form, upper half first; the header parser reads fields in lane order, which is wrong against real IPv4 constants.
  Network byte order is §10 item 20.
- **Multi-output islands couple their outputs**: an island consumes its input only once all its outputs are taken.
  That deadlocked a direct `scan_stages` handoff and forced the buffers; any combinator with outputs at different
  rates must allow for it.

### Waiting on 2d (latency)

- ~~**Logic untestable until there is latency.**~~ Done 2026-12-17 (type-system.md, "Logic that needed latency,
  tested"): the `ready` gating held, and is tested with a buffered stage; `map_lifecycles`' outer flag and `@valid`
  `map_stages` were both wrong once a function took time, and are fixed.
- **Copies in time: the split / join family's one empty cell** (type-system.md, "the family's taxonomy"). A
  `join_fields_held(D)` - one beat per lifecycle held across another channel's lifecycle - is the likelier addition;
  `scan`'s seed covers it until something wants it plainly. `repeat_lifecycles(D, n)` waits on a user and on
  RAM-backed buffers.
- ~~**Combinational depth piles up unchecked.**~~ Closed 2026-12-17 (the author agreeing): 2d pipelines a deep fold
  step rather than leaving it combinational, and the cost shows as the loop's II (`md5-stream` II 28 at 10 ns,
  type-system.md, "2d remeasured with the new delay model"); a `@valid(k)` loop too slow for its spacing is a compile
  error. Winning the throughput back is `map_channels`' lanes, not a depth check.

### Tooling and testing

- **simgen: tie `island$$enable` high by default.** A stateful `@valid` function gains the port, and every top-level
  harness has to know to drive it. One line in simgen.
- **simgen quirks** harnesses must know: `byte[4]` becomes 32 booleans, and a view-typed port becomes a record with
  the view's field names.
- **Put the harness's short beat last, not first.** The sim and Verilator harnesses split a packet whose length is not
  a multiple of the beat with the short beat *first*, an artifact of their hex packing. Real AXI puts it last; it
  forced whole-beat vectors for `layer2-aes-ctr` and `layer2-md5-stream-simple`, and explains `md5-stream`'s "an earlier
  short beat is treated as full". Both harnesses mirror the behaviour and `md5-stream`'s vectors were computed around
  it, so they need recomputing too.
- **Any harness that reads sources at run time must declare them as Gradle inputs.** sim-test and sim-kernel-test both
  reported stale passes before theirs did (now fixed); a new harness can repeat it.
- **Equivalent mutants are common** when a fixture's inputs come from one `split` or fork; a mutated `concat` passed
  every same-packet case. Prefer independent sources.
- **`aes/register-minimization`'s output varies between runs**, so a byte-identical regression needs a
  register-count side check for it.
- **A full Verilator rerun takes over ten minutes.**
