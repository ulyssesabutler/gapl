# CLAUDE.md

This file provides guidance to Claude Code when working in this directory.

## What this is

The actual GAPL compiler: takes `analyzer`'s netlist IR (already parsed, resolved, and diagnostic-clean),
runs a transformer pipeline over it (flattening, simplification, retiming), and serializes the result
to Verilog. Also home to the `gapl` CLI (`GAPL.kt`) and its Debian/RPM packaging. See the root
`../CLAUDE.md` for the overall module graph — `compiler` depends on `analyzer` and nothing depends on
`compiler`.

If you're debugging something that looks like a parsing/resolution/diagnostic bug (wrong error, wrong
go-to-definition, wrong semantic token), that's almost certainly `../analyzer`, not here. This
directory is where a *correctly-built* netlist can still turn into wrong or suboptimal Verilog, or
where retiming/flattening/CLI behavior lives.

## Architecture

### Pipeline entry points

- `GAPL.kt` — CLI entry point, built on [Clikt](https://ajalt.github.io/clikt/) (pinned to 5.0.0, not
  latest — see gotchas). `Gapl` (a `CliktCommand`) declares each flag as a typed, validated property
  and builds `Compiler.Options` directly from them in `run()`; unrecognized flags, missing required
  options, and bad choice values are all rejected by Clikt itself, with `--help` generated from the
  same option declarations rather than hand-maintained separately. `compile()` reads/joins input
  files, calls `Compiler.compile`, and distinguishes four outcomes: `DiagnosticsException` (your GAPL
  is wrong — formatted diagnostics, exit 1), `InvalidCompilerOptionsException` (your flags are wrong —
  e.g. `--flatten`/`--retiming-solver` kind mismatch — clean "Error: ..." message, exit 1),
  `RetimingInfeasibleException` (your requested clock period is unreachable for this circuit — no
  solver-found feasible retiming, same clean "Error: ..." message, exit 1), or any
  other `Throwable` (the compiler is wrong — generic "contact a TA" message, stack trace at ERROR log
  level, exit 1).
- `Compiler.kt` — `Compiler.compile(gapl, options)` calls `Analyzer.analyzeFull(gapl, options.analyzerOptions)`,
  throws `DiagnosticsException` if any diagnostics came back, otherwise runs `runNetlistTransformers`
  over `analysis.modules!!` and serializes to Verilog.

### Transformer pipeline

Every transformer implements `netlistir/transformer/Transformer.kt`'s one-method interface
(`transform(original: List<Module>): List<Module>`). `Compiler.runNetlistTransformers` builds a
conditional list and folds over it, **in this order**:

1. **`Flattener`** (only if `--flatten` isn't `none`) — inlines `ModuleInvocationNode`s. `ALL` mode
   fully inlines everything (breadth-first from `InvocationGraph`'s roots down to zero invocations);
   `RECURSIVE` only inlines *self*-recursive calls, leaving other module calls as separate modules.
2. **`StandardLibraryFilter`** (only if stdlib was included) — the stdlib is textually prepended
   source (see `../analyzer/CLAUDE.md`), so its functions show up as ordinary root modules after
   parsing; this drops the redundant standalone stdlib module definitions from the final output
   (their uses are already inlined/synthesized elsewhere).
3. **`ConstantSimplifier`** (only if `--constant-simplification`) — **do not enable this**, see gotchas.
4. **`LiteralSimplifier`** (default on, `--no-literal-simplification` to disable) — dedupes identical
   literal nodes to one canonical node per `(size, value)` signature.
5. **`PassThroughRemover`** — always runs. Cleans up `PassThroughNode`s left behind as inlining shims
   by `Flattener`, rewiring sinks directly to sources.
6. **The timing passes**, each only with its flag — `PartialConstantPropagator` (`--propagate-constants`),
   `XorCollapser` (`--collapse-xor`), `Reassociator` (`--reassociate`), `MultiOperandAdder` (`--multi-operand-add`).
   See "Timing passes" below.
7. **`Retimer`** (only if `--retime` was passed) — see below.
8. **`Renamer`** — always runs, last. Gives every body node a short synthetic name (`node0`, `node1`,
   ...) per module — post-flattening names get extremely long (concatenated invocation chains), which
   can be a problem for downstream synthesizers. `runNetlistTransformers`' optional `beforeRename` hook
   sees the netlist just before it; `--timing-report` uses it.

### Retiming

The most complex part of this module. Leiserson-Saxe retiming: each node gets an integer lag `r(v)`;
a retimed edge's register count is `w(e) + r(sink) - r(source)`. Two modes, chosen by
`Compiler.runNetlistTransformers` based on `--flatten`: `Flattener.Mode.ALL` → `Retimer.Mode.MONOLITH`
(each module retimed independently); `RECURSIVE`/`NONE` → `Retimer.Mode.HIERARCHICAL` (modules retimed
bottom-up, coordinated across the call graph).

- `netlistir/transformer/Retimer.kt` — top-level dispatch between the two modes.
- `netlistir/transformer/util/retiming/Retiming.kt` — the core lag bookkeeping and
  `findMinimumClockPeriod` (binary search over all achievable clock periods using a solver's
  feasibility check as the oracle).
- `netlistir/transformer/util/retiming/HierarchicalRetimer.kt` — builds
  `HierarchicalLeisersonCircuitGraph`s for every module and delegates to
  `HierarchicalMinimalRegisterSolver`, which solves bottom-up (leaf modules first) so a caller's
  retiming can be pinned against its already-solved callees' boundary timing.
- `netlistir/transformer/util/retiming/solver/FastSolver.kt` — greedy/iterative, does **not**
  minimize register count, just finds *a* feasible retiming for a target clock period (bounded
  iteration count). Used as the cheap oracle for `findMinimumClockPeriod`'s binary search.
- `netlistir/transformer/util/retiming/solver/MinimalRegisterSolver.kt` — the true optimal solver, an
  ILP formulated with Google OR-Tools CP-SAT (Leiserson-Saxe constraints: non-negative edge weights,
  clock-period constraints only on paths that actually need them, and an anchor constraint since
  retiming is only defined up to a global constant). Slower than `FastSolver`, used only when a
  `minimal-register` family solver is selected via
  `--retiming-solver`/`--retiming-min-clock-period-solver`. Three things worth knowing:
  - **It minimizes flip-flops, not edges.** The objective is
    `Σ over driving bits b of (max over edges carrying b of w_r(e))`, *not* Leiserson-Saxe's textbook
    `Σ (fanIn(v) - fanOut(v)) * r(v)`. That form counted one register per edge per unit weight
    regardless of bit width and with no fanout sharing, which priced a 512-bit bus the same as a 1-bit
    wire and charged a shared shift register once per consumer — on netfpga's CMS the two together
    were a 12.6x hardware error. The bridge to the netlist is the `edgeSourceBits` constructor
    parameter, which reports an edge's driving `OutputWire`s (one per bit, identity-compared so shared
    fanout is visible). Its default — one anonymous bit per edge — reproduces the old objective
    exactly, which is what keeps the unit tests and any wire-less graph working unchanged. This has to
    stay in step with `NetlistLeisersonCircuitConverter.addSharedWeightedConnections`, which is what
    actually emits the shared registers; change one and the other is pricing hardware nobody builds.
    Neither puts a register on a literal's edge (`isLiteralNode`): it would only delay a constant, reset
    to 0 rather than the literal, and hide a lookup table's constants from synthesis and from the delay
    model's `lookup` price (netfpga's AES S-boxes became 256:1 multiplexers, 2.751 ns each, not 0.685).
  - It solves **twice** on failure — first inside a cheap heuristic box derived from `FastSolver`'s
    register count, then, only if that reports infeasible, inside the `(|V| - 1) * max|b|`
    difference-constraint bound, since the heuristic box isn't a proof and can in principle exclude
    every feasible point. Note that wider bound is only sound for *feasibility* now: the objective is
    a sum of maxima rather than linear in `r`, so the vertex argument no longer carries optimality.
  - It publishes the chosen labels via `lastSolveNodeLags`, because a retiming is defined by its
    labels and several things (a hierarchical child's component retiming difference, retimed edge
    weights) can't be recovered from the retimed graph alone.
- `netlistir/transformer/util/retiming/solver/PerPortHierarchicalMinimalRegisterSolver.kt` — the
  second hierarchical solver (`--retiming-solver per-port-hierarchical-minimal-register`), built
  *alongside* the one below rather than replacing it. It summarises a module boundary **per port**
  (a lag per port, delays per port, register counts and combinational delays per port *pair*) instead
  of per module, so a module's ports may sit at different pipeline depths. That is what lets a caller
  hold a feedback loop through a submodule: the whole-module summary forces every input-to-output
  path to share one retiming difference, which a loop cannot absorb. It uses its own graph type
  (`PortHierarchicalCircuitGraph`) and converter (`PortHierarchicalNetlistConverter`), has no
  super-nodes at all — root port alignment is an explicit equality constraint — and is the only
  solver that compiles netfpga's CMS hierarchically. See
  `../brainstorming/per-port-hierarchical-retiming.md`. **Its model construction must stay
  deterministic**: node order drives CP-SAT's variable order and the anchor-node choice, so the maps
  feeding `graph.nodes` are insertion-ordered `LinkedHashMap`s (already identity-keyed, since netlist
  `Node` has no `equals` override). An `IdentityHashMap` there previously made compilation output
  depend on `--log-level`.
- `netlistir/transformer/util/retiming/solver/HierarchicalMinimalRegisterSolver.kt` — orchestrates
  `MinimalRegisterSolver` per-module across a hierarchy: rather than inlining already-solved children
  wholesale, it "expands" each into a small synthetic summary (boundary nodes carrying the child's
  already-computed `TimingProperties`) so each module's own ILP stays small regardless of call-tree
  depth, then pins the child's boundary via equality constraints so its own already-solved timing
  can't be silently changed.

The delay model: `PropagationDelay` (interface, actually defined in
`../analyzer/src/main/kotlin/com/uabutler/util/PropagationDelay.kt` since the graph-conversion code
that consumes it lives there too) is implemented here by `util/YamlDelayModel.kt`, a snakeyaml-based
parser for `--retime`'s YAML file — maps operator names to per-bit-width delay values. **Units:** the YAML and
`--retiming-clock-period` are nanoseconds (decimals allowed); inside the compiler every delay and period is an `Int`
of **picoseconds** (`Compiler.Options.retimingClockPeriod` too, so tests passing one directly pass picoseconds). The
YAML's top-level `registerOverhead` (ns) and `margin` (a factor) are paid once per register-to-register path:
`Retimer.logicBudget` = (period − overhead) / margin is what the solvers retime to, and
`PropagationDelay.periodFor` is what the timing report and warnings print. Both default to nothing, so a model of
whole nanoseconds without them behaves exactly as before. An operator's `widths` slices are indexed by its operand
width (a comparison's too, not its one-bit result), a mux's inputs, a demux's outputs, a priority's conditions; two
optional entries price what synthesis makes of constants - `lookup` (a mux whose data inputs are all literals, by
selector bits) and `constantShift` (a shift by a literal amount). `netfpga/delay.yaml` is generated by
`../netfpga/delaymodel/probe.py` from Vivado runs - see its README; don't edit it by hand. Flow:
`--retime FILE` → `GAPL.kt` → `YamlDelayModel` → `Compiler.Options.retime` → `Retimer` →
`NetlistLeisersonCircuitConverter.fromModule` (analyzer-side) assigns per-node combinational-delay
weights when building the graph.

**Note on where the graph classes actually live**: `LeisersonCircuitGraph`/`HierarchicalLeisersonCircuitGraph`
themselves, and the netlist↔graph converters (`NetlistLeisersonCircuitConverter`,
`HierarchicalNetlistLeisersonCircuitConverter`), all live in `../analyzer` now (moved there so an
analyzer-side combinational-loop diagnostic could reuse them without needing OR-Tools/snakeyaml in
`analyzer`). Only the *solving/orchestration* logic above — which needs OR-Tools and has real netlist-type
coupling — stayed here. See `../analyzer/CLAUDE.md` for those.

### Timing passes

The automatic passes of `../brainstorming/claude/timing-optimizations.md` (its pass table numbers them), every
one behind a flag so default output stays byte-identical. Those needing delays take `--delay-model FILE`, falling
back to `--retime`'s (`Options.effectiveDelayModel`).

- **Pass 1, `--timing-report FILE`** — `netlistir/analysis/TimingAnalysis.kt` (arrival times per node output group,
  honouring handshake primitives' `combinationalPaths`; the critical path; loops found per strongly connected part,
  reduced to register-to-register longest paths, critical cycle by Karp's maximum mean cycle) and `TimingReport.kt`
  (the text). It runs on a **lowered copy** of the netlist just before `Renamer`, so handshake control is timed as
  gates. Steps are placed by source line through `Node.origin` and `FullAnalysisResult.nodeSpans` (see
  `../analyzer/CLAUDE.md`); inlining loses the call site, so every copy of an operation shows its function's line.
- **Pass 2, `--propagate-constants`** — `PartialConstantPropagator`: removes an operator only when *every* output bit
  is a constant or a copy of an input bit; never touches registers, handshake primitives or calls. It reuses
  literals by `(size, value)` instead of rerunning `LiteralSimplifier`, whose canonical node names would collide
  with the first run's.
- **`--collapse-xor`** — `XorCollapser` (todo.md's linear-logic item, not one of the numbered passes): a per-bit
  analysis over GF(2) - XOR, NOT, and / or with a constant per bit, constant shifts, and a mux whose inputs differ by a
  constant (`s ? (x ^ K) : x`) are linear, everything else a source - rebuilds each bit leaving a connected linear
  region as a Huffman-by-arrival tree of one-bit XORs (loop sources last, as pass 3), only when that is earlier and has
  no more bit operations than the region. CRC32: 94 ns → 1.1 ns in the model.
- **Pass 3, `--reassociate`** — `Reassociator`: rebuilds maximal same-operator, same-width trees (add, multiply,
  bitwise and/or/xor, logical and/or; an inner node must feed one operand of its parent bit for bit and nothing
  else) Huffman-style by arrival, ranking a loop's own operands after everything else. It re-creates
  `TimingAnalysis` after each rebuild — fine on MD5-sized designs, worth revisiting if a design has thousands of trees.
- **Pass 4, `--multi-operand-add`** — `MultiOperandAdder`: fuses `(a + b) + c` into `MultiAdditionFunction` (a
  compiler-only primitive, emitted as `a + b + c`) only where the delay model says it arrives earlier.
  `YamlDelayModel` prices a `multiAddition` it has no entry for as the add tree it replaces, so a model without one
  never fuses; `netfpga/delay.yaml`'s entry is measured (`netfpga/delaymodel`).
- **Pass 10, `--max-fanout N`** — at Verilog emission (`verilogir/builder/FanOut.kt`, `VerilogBuilder`): marks
  `(* max_fanout = N *)` on the implicit `enable`, the `ready` / `island$$enable` ports, and one-bit nets lowered
  from handshake control whose load exceeds N (a mux selector counts as its whole output).

**Testing a pass**: `src/test/kotlin/PassEquivalence.kt` compiles a design with and without a pass and drives both
netlists through `simengine` (a test dependency) with the same random inputs, comparing every output each cycle;
when a simulation check rejects the random input (a runt `seq`, say) both must reject it alike and that module's
comparison stops. `PassEquivalence.corpus()` is every `../sim-test/tests/*/test.gapl`; each pass's test runs it
flattened (skipping `aes`, whose flattened netlist is too big to simulate twice) and module by module.

### Verilog output

`compiler` has its **own**, completely separate Verilog IR and serializer under `verilogir/` — not
reused from `analyzer` (whose own `verilogir/` package is nearly empty, just a shared `Identifier.kt`
naming-scheme helper). Pipeline: `VerilogBuilder.verilogModuleFromGAPLModule(module)` turns a
`netlistir.netlist.Module` into a `verilogir.module.Module` (name, ports from `InputNode`/`OutputNode`,
statements via `StatementBuilder`), then `.verilogSerialize()` turns that into text.
`StatementBuilder` does two passes per node: `createNodes` (declarations/instantiations, one creator
per node kind under `builder/creator/` — `PredefinedFunctionNodeCreator.kt` is the largest file in the
subproject, one branch per primitive operation) and `connectNodes` (wire connections → `Assignment`
statements, with range-coalescing so consecutive same-source-vector bit connections collapse into one
`[hi:lo]` assignment instead of one per bit). The one primitive left after `HandshakeLowering` that is neither a gate
nor a register is `MemoryFunction` (from `buffer_ram`), emitted as the `Memory` statement: an array, a read register,
and one `always @(posedge clock) if (enable)` block, written so Vivado infers RAM.

Constants are bare decimals (`IntLiteral`), except one of 2^31 or more going into a wire wider than 32 bits, which
is written sized (`128'h2b7e...`): Verilog reads a bare decimal as a signed 32-bit integer, so Vivado silently cut
such a constant to 32 bits and Verilator refused it (`VerilogLiteralTest`; found by netfpga's direct/aes-ctr key).

### Packaging

`build.gradle.kts` uses the `application` plugin (`mainClass = "com.uabutler.GAPLKt"`,
`applicationName = "gapl"`) plus `com.netflix.nebula.ospackage` for `buildDeb`/`buildRpm` — both stage
`installDist`'s output at `/usr/lib/gapl`, symlink `/usr/bin/gapl`, and declare a Java 17 runtime
dependency. `jvmToolchain(17)` matches. `./gradlew :compiler:installDist` is the normal way to get a
runnable `gapl` binary at `compiler/build/install/gapl/bin/gapl` without building a package.

## Known gotchas

- **Clikt is pinned to 5.0.0, not the latest 5.1.x.** Clikt >=5.0.2 is compiled against Kotlin 2.1+
  metadata; this repo's Kotlin plugin is pinned to 2.0.21 (see root `../CLAUDE.md` on the Gradle/Kotlin
  version constraints), and a newer Clikt fails at `:compiler:compileKotlin` with "Module was compiled
  with an incompatible version of Kotlin." 5.0.0 is the last release built against Kotlin 2.0.0.
  Bumping Clikt requires bumping the project's Kotlin version first (untested — see the root
  `../CLAUDE.md` warning about Gradle/Kotlin version bumps having broken the build before).
- **`--constant-simplification` always crashes if passed.** It's a `hidden = true` option in
  `Gapl` (parseable, but excluded from `--help`) precisely because `Compiler.runNetlistTransformers`
  calls an unconditional `TODO()` right after adding `ConstantSimplifier` to the pipeline, so this
  flag always throws `NotImplementedError`. The underlying `ConstantSimplifier.kt` logic is actually
  mostly implemented (full bit-array constant folding for binary/unary ops and registers) except
  `MuxFunction`/`DemuxFunction`/`PriorityFunction`, which are separately stubbed `TODO("dont wanna")`
  — so even fixing the outer crash wouldn't make this fully functional yet.
- **`--retime` on a design using a protocol retimes island by island (stage 2d).** Retiming a protocol'd module
  itself would add latency at its boundary and break the handshake, so `Compiler.checkIslandRetiming` switches the
  pipeline when any module has `$$` handshake ports: `Flattener` runs with `keepProtocolBoundaries` (protocol'd
  modules keep their calls; every `@pure` module is flattened as `all` would), and `IslandRetimer` replaces
  `Retimer`. That retimes each `@pure` module whose every call is an island over a call on its own
  (`Retimer.retimeModule`, monolithic: inputs share one lag, outputs another, so it gains one latency L on every
  path, read back by `IslandRetimer.latency`) and gives the island's control depth L: a `ValidDelayFunction` delays
  `valid` and the `last` flags; an `IslandControlFunction` holds an L-stage pipeline and an `enable` that stalls the
  island as a whole - for an accumulator's step (a loop) taking one item per L + 1 cycles and raising `store` as each
  leaves. A stalled callee gets an `island$$enable` port on which every one of its registers holds
  (`next = enable ? in : current`). Coercion C (a `@valid` callee under `@ready_valid`) pipelines inside the callee:
  its control (depth 1) advances the callee on `enable`, and every `@valid` function beneath it holding a pipeline
  gets an `island$$enable` and `held` delay lines. Each call to a module given an enable drives it from its island's
  control, else the caller's own enable, else high. A `@valid` loop (2d step 3) takes L + 1 cycles per item, which its
  function's spacing must allow: `IslandRetimer.resolveSpacings` checks each `@valid(k)` (`SpacingException`,
  printed by the CLI as `Error:` lines) and chooses each `@valid(*)`'s k (`Spacing.Chosen`), and a coercion C over a
  callee taking II cycles per item spaces its items II apart (`IslandControlFunction.spacing`). With no target clock
  a `@valid(k)` loop step that would exceed k stays combinational. `Compiler.topLevelSpacings` is what the CLI prints
  for a top-level `@valid(k)` / `@valid(*)`. Last, `LaneSharing` (2d step 4) inlines a `map_channels` call's lanes
  (`Module.channelLanes`) when their function holds a pipelined loop and keeps one step for them all: the lanes take
  fixed turns (`LaneScheduleFunction`, every max(c, L + 1) cycles), the step's inputs are multiplexed by turn, and
  each lane's control (`IslandControlFunction.lane`) never stalls the step, holding its results in its own registers
  until taken. Under `@valid` (`ValidDelayFunction.lane`) an item cannot wait by refusing, so it is held until its
  lane's turn and its result offered a fixed L + P cycles after it arrived; that needs the lanes' items P apart, so
  `LaneSharing.validLanes` picks the groups before spacings are resolved and adds a loop of interval P to the caller
  (a `@valid(*)` is raised to P; a `@valid(k)` below P keeps copies). It reuses the `Flattener`'s single-call inlining
  (`inlineInvocation`). After that, `sizeLatencyControl` sizes what waits on a function's latency, callees first:
  `ValidLatency` follows `valid` through the control and calls, and each `@valid` map_stages stage's
  `StageDelayFunction` is set to its slowest sibling, each map_lifecycles `LifecycleFlagQueueFunction` to the
  lifecycles in flight in its function (in a held function both hold on `island$$enable`). Left combinational, with a
  warning when one misses a target clock: stage instantiations and combinators' function arguments (`trim_last`'s predicate). Protocol'd modules are never
  retimed; a `@pure` root retimes as before. Refused: hierarchical solvers / `--flatten` other than `all`. Designs without a protocol take the old path. `Retimer.registersOffVirtualEdges` moves
  registers a solver leaves on a virtual IO edge (a multi-output module whose outputs sit at different depths) onto
  the real edges beside it; it is a no-op wherever `toModule` used to accept the graph. `IslandRetimingTest` checks
  behaviour latency-insensitively (each design run alone with random gaps and back-pressure, then each output's items
  compared; a spaced `@valid` top gets its items k apart); `../verilator-test/tests/{valid,ready-valid}-retiming`,
  `ready-valid-loops`, `valid-spacing`, `map-channels-lanes` and `map-channels-valid-lanes` do the same in hardware.
- **Hierarchical retiming has hard cross-flag constraints, driven implicitly by `--flatten`, not
  obviously by anything `--retime`-related.** Any `--flatten` mode other than `all` forces
  `Retimer.Mode.HIERARCHICAL`, which requires `--retiming-solver`/`--retiming-min-clock-period-solver`
  to be a hierarchical solver (currently just `hierarchical-minimal-register`) — an explicit monolithic
  solver choice with a non-`all` flatten mode throws `InvalidCompilerOptionsException` (`Compiler.kt`'s
  `resolveFlattenMode`/`resolveMinClockPeriodSolverId`), reported by `GAPL.kt` as a clean CLI error, not
  an internal-error crash. `--retiming-maintains-timing` is similarly incompatible with hierarchical
  mode (`Retimer.transform`), same exception type.
- **`--log-level`'s default is `error`**, matching what `--help` now shows (Clikt derives the displayed
  default from the option declaration itself, so this can no longer silently drift the way the old
  hand-written help text once did). Pass `--log-level info` (or `debug`) explicitly if you're not
  seeing expected log output.
- **`LeisersonCircuitGraph`'s constructor is itself a cycle check that hard-crashes** (`IllegalArgumentException`)
  if the zero-weight-edge subgraph has a cycle — this is a real, unrecoverable error path used during
  retiming, distinct from `../analyzer`'s own graceful combinational-loop diagnostic. If you need to
  inspect *which* nodes are in a cycle instead of just crashing, use
  `HierarchicalLeisersonCircuitGraph.flattenToWeightedGraph()` instead of `.flatten()` — the escape
  hatch exists specifically because of this.
- **Every generated Verilog module implicitly gets `clock`/`reset`/`enable` ports**, hardcoded in
  `verilogir/module/Module.kt`'s `verilogSerialize()` — not visible anywhere in GAPL source or the
  netlist IR itself. Don't be surprised comparing a generated module's port list against its GAPL
  declaration.
- **Two unrelated `verilogir` packages exist** — `../analyzer`'s is nearly empty (one shared naming
  helper), `compiler`'s is the real, full Verilog AST + serializer. Grepping "verilogir" across the
  repo can be misleading about which one actually renders anything.
- **`Module.toMutableModule()` and `MutableModule.connect()`/`disconnect()` are on the hot path of
  every transformer.** Both used to be O(n²) (immutable `List + List`/`List - element` accumulation
  instead of a mutable list) - `LiteralSimplifier` alone took ~840s compiling netfpga's aes processor
  before this was fixed, mostly from `toMutableModule()`'s defensive full-module copy (called at the
  start of most transformers) rather than anything LiteralSimplifier itself does. Fixed now (see
  `Module.kt`/`MutableModule.kt`), but worth remembering if a future change reintroduces an immutable
  accumulation pattern in either of these - they're called on the whole flattened netlist, so an O(n²)
  regression there is easy to not notice on small test fixtures and very noticeable on a real design.

## Testing

`src/test/kotlin/graph/` holds the retiming-math tests (six files: `TestUtil.kt`/`HierarchicalTestUtil.kt`
DSL helpers for building small string-keyed test graphs by edge list, plus tests for
`LeisersonCircuitGraph`, clock-period minimization, register minimization, and the hierarchical
solver) — pure algorithm tests against synthetic hand-built graphs. At the top level are
`RetimeGuardTest`, one test class per timing pass (`TimingAnalysisTest`, `PartialConstantPropagatorTest`,
`XorCollapserTest`, `ReassociatorTest`, `MultiOperandAdderTest`, `FanOutTest`) and their shared `PassEquivalence` harness (see "Timing
passes"). There is still no coverage of `Flattener`/`Renamer`/`PassThroughRemover` on their own.
