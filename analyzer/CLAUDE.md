# CLAUDE.md

This file provides guidance to Claude Code when working in this directory.

## What this is

The shared core of the GAPL compiler: parses GAPL source, resolves names/types, and builds a netlist
intermediate representation (IR) — the dataflow graph GAPL functions compile down to. Everything else
in the repo builds on this: `../compiler` turns the netlist IR into Verilog, `../lsp` wraps this
module directly for editor diagnostics/go-to-definition/semantic-tokens. See the root `../CLAUDE.md`
for the overall module graph.

`analyzer` is deliberately dependency-light (`analyzer/build.gradle.kts` only pulls in `:antlr` and
the antlr-kotlin runtime — no OR-Tools, no snakeyaml, no protobuf) since it's shared by both
`compiler` (which needs those, for retiming) and `lsp` (which doesn't want that weight in every editor
plugin's bundled server jar). If something needs a `compiler`-only concept (the real Verilog AST, the
retiming solver, OR-Tools), it belongs in `compiler`, not here — `compiler` depends on `analyzer`,
never the reverse.

Directory structure changed recently (commit `be5a026`, "Refactored analyzer and compiler directory
structures") — don't trust a stale mental model of where things live; the paths below are current as
of that commit.

## The pipeline: `Analyzer.kt`

The single entry point, an `object` with two orchestration functions:

- **`analyze(gapl, options)`** — preprocess (see stdlib trick below) → `Parser.fromString(...).program()`
  → `Resolver.analyze(program)` → merge in a second lex pass for keywords/operators/numbers/comments
  (`lexicalTokens`/`commentTokens` — these never make it into the AST, so semantic-token classification
  for them needs its own pass) → shift all spans back to user-source coordinates. Parse + resolve
  only, **no netlist building**. Cheap, and what an LSP wants for live-as-you-type feedback.
- **`analyzeFull(gapl, options)`** — calls `analyze()` first; if there are already diagnostics, returns
  immediately with `modules = null` (deliberately — `ModuleBuilder` assumes a well-formed resolved AST
  and can crash on a structurally incomplete one); otherwise runs
  `ModuleBuilder(analysis.ast, stdLibLineOffset(options)).buildAllModules()` and merges its
  diagnostics in too. If the builder reported any error, `modules` is null as well — the simulator entry
  points (`simgen`, `interpreter`, `netfpga:sim-kernel-test`) only check for null modules. What
  `compiler` needs before generating Verilog, and what any test asserting on `BuilderDiagnosticKind` diagnostics (undriven wires, width mismatches, combinational loops) must call
  — see `AnalyzerDiagnosticsTestUtil.compileFullExpectingDiagnostics` in Testing below.

**The stdlib-prepended-source trick**: `Options.includeStdLib` (default `true`) makes `preprocess()`
textually prepend the entire standard library source (`util/StandardLibrary.kt`'s `standardLibary`
string — note the misspelling is in the actual identifier, grep accordingly) to the user's source and
parse the whole thing as one program — no separate stdlib-loading mechanism exists. Every span computed
downstream is therefore in *preprocessed* coordinates until explicitly shifted back by
`Analyzer.shiftToUserSource`/`shiftDefinitionsToUserSource`/`shiftSemanticTokensToUserSource` (only
called from `analyze`/`analyzeFull` — a caller that invokes `Parser`/`Resolver`/`ModuleBuilder`
directly with stdlib included will get spans that don't match the original file). A diagnostic whose
span still lands inside the prepended region after shifting is kept but flagged as likely a compiler
bug (no user code to blame); definitions and semantic tokens in that region are silently dropped
instead, since there's no real file for an editor to point at.

## Parsing → Resolution → Netlist building

Three distinct stages, each producing a different tree:

1. **`Parser.kt`** wraps the ANTLR-Kotlin generated lexer/parser (from `:antlr`, built from
   `antlr/src/main/antlr/CST.g4`) and produces **raw ANTLR parse-tree context objects**, no AST of its
   own. Every parse method is wrapped in `guarded { ... }`, which throws `DiagnosticsException`
   immediately if any syntax errors were collected — the resolver must never run on a tree ANTLR's
   error-recovery synthesized from invalid input.
2. **`resolver/`** walks that raw parse tree and produces the actual semantic AST (`ast/node/`,
   rooted at `ProgramNode` — plain `data class`es implementing `GAPLNode { val span: SourceSpan }`,
   roughly mirroring the grammar). This is also where name resolution, symbol validation, go-to-definition
   linking, and semantic-token classification for identifiers all happen, as side effects of walking
   the tree.
3. **`netlistir/builder/`** walks the semantic AST and produces the netlist IR (`netlistir/netlist/`)
   — the actual dataflow graph.

### Resolution: the `Scope` pattern

`resolver/scope/Scope.kt` is an interface with one real owner: `ProgramScope` (the root,
`parentScope = null`) is the only class that actually constructs `DiagnosticsCollector`/
`DefinitionsCollector`/`SemanticTokensCollector` instances. Every other `Scope` gets them "for free"
via default-interface-getter delegation to `parentScope!!` — the pattern used consistently for all
three collectors. `Scope.resolve(identifier)` is the shared choke point that records both a
`DefinitionLink` and a semantic token as a side effect of resolving any identifier.

Concrete `*Scope` subclasses use one of two patterns: **interface delegation**
(`class Foo(parentScope: Scope, ...) : Scope by parentScope`) when a scope introduces no new locally-scoped
declarations, or **explicit override** (`override val parentScope`, custom `resolveLocal`/`symbols`)
when it does. `resolver/scope/functions/circuits/CircuitExpressionScope.kt` is the largest file here
(handles every `CircuitExpressionNode` variant).

### Netlist building

`netlistir/netlist/` holds the IR types, all reference-identity (not structural-equality) by design —
see gotcha below:
- `Node` (sealed): `VirtualNode` (→ `VirtualIONode`/`VirtualBodyNode`, synthetic, never produced here,
  only by graph-conversion machinery), `IONode` (→ `InputNode`/`OutputNode`), `BodyNode` (→
  `ModuleInvocationNode`, `PredefinedFunctionNode`, `PassThroughNode`).
- `Wire`/`WireVector`/`WireVectorGroup` — a GAPL interface (record/vector/wire, possibly nested)
  flattens down to a list of `WireVector`s, each holding indexed `Wire`s. `WireVector.Projection`
  handles slicing (`i[0:size-1]`).
- `Module`/`MutableModule` — `Module.Invocation(gaplFunctionName, interfaces, parameters)` is the
  identity key for one concrete instantiation of a (possibly generic) function, used as a map key
  throughout. `MutableModule.connect()` throws if an input wire already has a driver (each input can
  only ever have one).

`netlistir/builder/ModuleBuilder.kt` orchestrates building every module in a program (two-phase: build
concrete functions first, then loop building whatever's newly-referenced-but-unbuilt until nothing new
appears, via `ModuleInstantiationTracker`'s `Module.Invocation`-keyed memoization). `NodeBuilder.kt`
does the actual per-function-instantiation node/wire construction, tracking `nodeSpans` separately
from the IR (so diagnostics get precise declaration spans without the IR itself carrying
source-location baggage that would go stale once transformers relocate nodes). After all modules build
diagnostic-free, `ModuleBuilder` runs the whole-program combinational-loop check — see below.

## Generic graph utilities (`util/graph/`) and the combinational-loop check

`util/graph/{Graph,WeightedGraph,LeisersonCircuitGraph,HierarchicalLeisersonCircuitGraph}.kt` are
fully generic (netlist-agnostic) graph algorithms, moved here from `compiler` specifically so an
analyzer-side combinational-loop diagnostic could reuse the exact same graph machinery `compiler`'s
retiming pass builds on — without pulling OR-Tools/snakeyaml into `analyzer` (those stayed with the
retiming *solvers* in `compiler`, which are genuinely netlist-coupled and OR-Tools-dependent; the
generic graph representation and cycle-detection logic aren't).

- `Graph.kt` — base type; `topologicalSort()` (Kahn's, throws on a cycle), `stronglyConnectedComponentsTarjan()`
  (hand-written **iterative**, not recursive — a real GAPL netlist can be thousands of nodes deep, and
  a naive recursive DFS would blow the JVM stack once something runs it unconditionally on every
  compile rather than only on retiming-opted-in designs), `subgraph()`, `condenseToDag()`.
- `LeisersonCircuitGraph.kt` — adds the "retiming-ready" invariant: its constructor validates the
  zero-weight-edge subgraph has no cycle, throwing `IllegalArgumentException` if it does. This is why
  `HierarchicalLeisersonCircuitGraph.flatten()` (which returns one of these) crashes on a cyclic
  design — use `flattenToWeightedGraph()` instead (returns a plain, unvalidated `WeightedGraph`) if you
  need to inspect *which* nodes are in a cycle rather than treat one as unrecoverable.
- `HierarchicalLeisersonCircuitGraph.kt` — a call site becomes a `ChildGraphNode` wrapping the callee's
  own nested graph, so `flatten()`/`flattenToWeightedGraph()` can recursively inline an entire call
  tree into one flat graph. Takes explicit `rootAttachment`/`leafAttachment` nodes at construction
  (not inferred from degree) — a function can have more than one graph-theoretic leaf (e.g. a
  legitimately-unused generated value), which used to make degree-based inference pick the wrong one.

`netlistir/util/graph/{NetlistLeisersonCircuitConverter,HierarchicalNetlistLeisersonCircuitConverter}.kt`
convert between the netlist IR and this graph representation — register nodes get walked through to
compute per-edge register-hop weight, non-register connections become graph edges.

Going back the other way, **registers are shared across fanout**:
`NetlistLeisersonCircuitConverter.addSharedWeightedConnections` emits one shift register per *driving
wire*, as deep as that wire's most-delayed consumer, and taps each consumer at its own depth. So it
has to run over a whole module's connections at once — an edge-at-a-time API can't see that two edges
leaving the same node are the sharing opportunity. All three converters (including
`PortHierarchicalNetlistConverter`) funnel through it. `compiler`'s `MinimalRegisterSolver` prices a
retiming with the matching cost model, so if you change the emission strategy here, that objective has
to move with it or the solver starts optimizing hardware that never gets built.

`netlistir/builder/util/CombinationalLoopDetector.kt` (`findCombinationalLoops`, called from
`ModuleBuilder.buildAllModules` after a clean build) is the payoff — but does **not** use the
hierarchical flattening machinery above for this; it computes bottom-up port-reachability summaries
per module instead (see the file's own doc comment for the full design and why: an earlier
implementation that did flatten via `HierarchicalLeisersonCircuitGraph` took 696s on netfpga's aes
processor, since it re-flattened a shared child graph once per call site rather than once per
distinct module). Loop nodes are ranked deterministically (real name over
`AnonymousIdentifierGenerator`-synthesized name; a declared `BodyNode` over a function's own
`IONode` parameter, since parameter names are inherently generic — reused identically on every call;
alphabetical as a final tie-break) specifically so the same textual bug rediscovered through different
generic instantiations produces byte-identical diagnostics and collapses via `DiagnosticsCollector`'s
dedup (below) instead of showing up once per instantiation. The hierarchical flattening machinery
above is still live code — `compiler`'s retiming pass depends on it — just no longer used here.

## Diagnostics system (`diagnostics/`)

`Diagnostic(severity, span, kind: DiagnosticKind, note)`. `DiagnosticKind` is a sealed interface;
concrete families are `SyntaxDiagnosticKind` (parser), `ResolverDiagnosticKind`, `BuilderDiagnosticKind`
(netlist builder — includes `CombinationalLoop`) — every concrete kind is a `data class`, meaning real
structural equality, which matters directly below.

**`DiagnosticsCollector` dedups exact repeats.** Its backing store is a `LinkedHashSet<Diagnostic>`,
not a `List` — a diagnostic that's identical in severity, span, and full kind content to one already
reported is silently dropped, preserving order for everything else. This is load-bearing for the
combinational-loop check: the same textual bug can be legitimately rediscovered once per otherwise-unrelated
generic instantiation (e.g. a buggy helper called with 10 different unrelated parameter values), and
this is what collapses those into one diagnostic instead of ten. Two genuinely different diagnostics
never collide by accident, since their `kind`'s own fields (port names, node names, etc.) always
differ — but this does mean any new `DiagnosticKind` should stay a plain data class with real
structural equality, and that node-ranking anywhere feeding a diagnostic's content needs to stay fully
deterministic (not dependent on `Set`/`Map` iteration order) for the dedup to actually catch true
duplicates.

`SourceSpan(startLine, startColumn, endLine, endColumn)` — lines 1-indexed, `of(token)`/`of(context)`
factories, `shiftedLines(delta)`. `DiagnosticFormatter` renders a diagnostic against source as a
`message\nN | <line>\n    ^` snippet. `ParserErrorListener` is the ANTLR `BaseErrorListener` that
feeds syntax errors into a `DiagnosticsCollector`.

`ModuleBuilder` skips the combinational-loop check entirely if *any* earlier diagnostic already
exists (not just resolver diagnostics — including its own from failed instantiations), since the
check's graph-flattening resolves wire connections eagerly and will throw/NPE on a structurally
incomplete netlist, which is expected whenever something upstream already failed. Don't "fix" this to
always run — it would crash instead of gracefully surfacing the more fundamental earlier error.

## Semantic tokens

`resolver/scope/SemanticTokensCollector.kt` holds `SemanticTokenKind` (KEYWORD/OPERATOR/NUMBER/
FUNCTION/INTERFACE/PARAMETER/VARIABLE/TYPE_PARAMETER/COMMENT). Identifiers get classified as a side
effect of `Scope.resolve()` plus separate declaration-site recording; keywords/operators/numbers/comments
come from `Analyzer.kt`'s independent re-lex pass, since none of those appear in the AST. Comments are
on ANTLR's hidden channel in `CST.g4` (`-> channel(HIDDEN)`, not `-> skip`) specifically so this re-lex
pass still sees them — both editor clients depend on this (see `../vscode-extension/CLAUDE.md`). Not
elaborated further here — fully built out already, see those two CLAUDE.md files for editor-integration
context.

## Verilog IR — a naming gotcha, not a stub

`analyzer/src/main/kotlin/com/uabutler/verilogir/` contains exactly **one file**,
`builder/creator/util/Identifier.kt` — a pure name-mangling utility (`Identifier.wire()`,
`Identifier.module()` for disambiguating generic instantiations), imported directly by
`netlistir/netlist/Module.kt`/`MutableModule.kt` for human-readable error messages and by
`compiler`'s real Verilog generator for consistent naming. **This is not Verilog code generation** —
the actual Verilog AST, builder, and serializer live entirely in `compiler`'s own (much larger,
same-named) `verilogir/` package. Don't go looking for Verilog-generation logic here, and don't assume
this package is a leftover stub to delete.

## Standard library

`util/StandardLibrary.kt`'s `StandardLibraryFunctions` enum lists every stdlib-*defined* helper
(written in GAPL itself — `replicate`, `vector_map`, `vector_zip`, `unpair`, etc., several of them
recursive); its `standardLibary` string is the literal GAPL source text prepended per the trick above.
`util/PredefinedFunctionNames.kt` is the disjoint set of true compiler *primitives* (`register`,
`integer_register`, `add`, `mux`, `literal`, etc. — no GAPL source, `Scope.resolve()` treats these
specially with no declaration site). `netlistir/util/PredefinedFunction.kt` is the netlist-IR-level
realization of each primitive, one sealed subtype per operation, dispatched from a `Module.Invocation`
via `PredefinedFunction.search()`.

**Views and their conversions are the exception.** A `view` (an `interfaceDefinition` alternative,
design in `brainstorming/claude/type-system.md` §3) lowers in `ProgramContext` to an ordinary
`RecordInterfaceStructure`, so nothing past the builder ever sees one. Its three conversions
(`project`, `overlay`, `zeros`) are listed in `PredefinedFunctionNames` for name resolution but have
**no `PredefinedFunction` subtype**: `NodeBuilder.invokeFunction` lowers each to plain wiring between
anonymous `PassThroughNode`s, so `compiler`, `simengine` and retiming need no changes for them. The
one non-obvious part: `project`/`overlay`'s view-to-base bit mapping (`ViewLayout`) travels as the
invocation's integer parameters. That's what keeps two same-shaped views at different offsets from
memoizing into one `Module.Invocation`, and what lets `project(t, v)` be passed to a higher-order
function like `vector_map` and still know its mapping.

**Layer-3 handshake plumbing follows the same "keep it out of downstream" pattern, one step later.**
Protocol'd functions get extra one-bit ports named `i$$valid` / `i$$ready` (`HandshakePorts`; `$$` can't
collide with anything a user writes; `ready` flows against the data, so an input channel's ready is an
output port), which every downstream stage carries as ordinary ports. `NodeBuilder.wireChannels` wires
them, inserting control primitives — `ValidDelayFunction` (a `@valid` island; it carries the island's `last`
flags beside `valid`, and a feed-forward island over a call names that call in `island`, which is how the
compiler's 2d island retiming sets its depth; a `held` one shifts only on an extra `enable` input; an `accumulator`
one, a `@valid` loop's, also delays the entering item's `last` for the accumulator),
`IslandControlFunction` (a `@ready_valid` island, and `fork_eager`; it too carries the island's `last` flags and names
its call, and for an accumulator island also carries the accumulator's `last` and its `store` strobe - wires and the
fire at depth 0; at depth > 0 it lowers to a pipeline with an `enable` output that stalls the island, one item at a
time for an accumulator; a coercion C with a `spacing` also spaces its callee's items), `LazyForkFunction`.
These *are* `PredefinedFunction` subtypes,
deliberately first-class through the transformer pipeline (so retiming can tell control plumbing from
datapath), but `netlistir/util/HandshakeLowering` expands them into gates and registers after the
compiler's transformers and in `simengine`'s `Engine.build`, so Verilog emission and the simulator never
see one — their `when` branches for them just throw. **They declare their own combinational paths**
(`PredefinedFunction.combinationalPaths`, null = all-to-all for every other primitive), which
`CombinationalLoopDetector` honours: they carry `valid` forward and `ready` back through one node and hold
state, so all-to-all would invent loops between connected islands. Anything else that builds a
combinational graph from primitives (retiming's converters, from stage 2d) must honour it too. See
`brainstorming/claude/type-system.md` §5 for why.

**Channel arrays** (`i[c]: D` on a port or `declare`, the grammar's `arraySize`) never reach the netlist as arrays:
`ProgramContext.portElements` (signatures, `ModuleInstantiationTracker`) and `NodeBuilder.declareArray` expand one into c
ordinary ports or nodes named `i$0` … (`util/ChannelArrays`), each with its own handshake, so nothing downstream changes.
`NodeBuilder.channelArrays` maps an array's name to its elements for `referenceArray` (`x`, `x[a:b]`, `x[k]…`), and
`IOGroups.inputShape` / `outputShape` record which entries of the flat group lists form one array position, so a
connection whose sides differ in shape - a group of channels against an array port - is `ArrayShapeMismatch`.
Diagnostics show elements as written (`ChannelArrays.shown`: `l$1` is `l[1]`); `simgen` names them `l_0`.
`map_channels(F)` (`NodeBuilder.lowerMapChannels`) takes its count from the array wired into it - each group is built
knowing the positions of the one before it (`upstreamShape`) - and is c ordinary calls of F, `name$0` …, its outputs
one array per output of F. Those calls' names are recorded in `Module.channelLanes` (metadata every module copy carries,
like `spacing`: copy it with `copyMetadataFrom`), which is how the compiler's island retiming finds lanes whose loop
step they may share (an `IslandControlFunction` or `ValidDelayFunction` with `lane` set, taking turns from a
`LaneScheduleFunction`). Under `@valid` an array is one input position: a `@valid` function takes one declared input
port, array or not, and a call to a `@valid` callee one input position - but an island over a `@pure` callee counts
every element, since that callee takes them all at once.

A `@valid` function's spacing (`@valid(k)` / `@valid(*)`, `util/Protocol.kt`'s `Spacing`) rides on the netlist as
`Module.spacing`, which every module copy carries: `simengine`'s `Engine` asserts a top-level `@valid(k)`'s input
spacing, and the compiler's island retiming checks and chooses spacings.

**Layer-2 datatypes (stages 3a-3e).** A port or `declare` type is a datatype expression
(`ast/node/datatypes/`); the builder resolves each to a canonical `netlistir/builder/util/Datatype`, whose
equality is the compatibility rule (see its doc comment). A channel is built as its base interface's wires,
plus one `last` handshake port per `stream` level (`i$$last`, `i$$last1`, … by depth from the top) that
`NodeBuilder` wires along exactly `valid`'s path; a `seq` channel is no different. Only the stage combinators read
a `seq`: `map_stages` / `scan_stages` (`NodeBuilder.lowerStages`) take a lambda that `ProgramContext` resolves into
one function instantiation per stage, track position with two `StageTrackerFunction`s (input and output side) - under `@valid` each stage's output
passing a `StageDelayFunction` the compiler sets so every stage takes the same time - and
hand `scan_stages`' state between stages through `ChannelBufferFunction`s; a static `if` may compare datatypes
(`DatatypeComparisonStaticExpressionNode`) to elaborate one branch per stage. `HandshakeLowering` adds
`SimulationAssertFunction` checks (runts, ill-formed flags) only for `simengine`. Datatypes ride along per channel group in
`NodeBuilder.groupDatatypes`; a group with none is a single beat. The combinators are lowered in `NodeBuilder`:
`map` to an island over its step; `scan`/`fold`/`fold_with_last`/`standing_scan` to an island plus an `AccumulatorFunction`
(a handshake primitive, expanded by `HandshakeLowering`), whose second input port is the seed — a channel taken
once per lifecycle, gated by the accumulator's `in_lifecycle` output (stage 3d.1) — and `scan` has a second
output, `final`; `discard` to a pass-through sink whose `ready` is 1; `map_lifecycles` invokes its function (one
input, one output) as any call and then shifts that call's channel flags down a depth - over a `stream`, the outer
flag waits in a `LifecycleFlagQueueFunction` until the inner lifecycle made from it leaves, since the function may
take time (under `@ready_valid` its input waits while the queue is full). **The split / join family** is the
only place a port count varies with a parameter (type-system.md, "variable port counts live only in a family of splits
and joins"), D always the combined side, wrapping included: `fork_eager` / `fork_lazy` (giving an array, `o[n]`);
`split_stages` / `join_stages`
(`lowerSplitStages` / `lowerJoinStages`, `lowerStages`' two halves with no calls); `split_fields_*` / `split_elements_*`,
lowered as forks whose branches each take one part's bits (`SplitJoinParts`; `split_elements` gives an array); and
`join_fields` / `join_elements` (`lowerJoinParts`, an `IslandControlFunction` join; `join_elements` takes an array);
and `split_lifecycles` / `join_lifecycles` (lifecycles to c lanes of D in turn and back, a `StageTrackerFunction` over c
stages per `LaneLifecycles`; `split_lifecycles` gives an array, `join_lifecycles` takes one, reading c from it).
The output-structure combinators (3e) are lowered the same way: `to_stream` is plain wiring around a handshake, and `buffer`, `take_front`, `drop_front`, `splice`, `trim_last` and `regroup` are each a
handshake primitive (`ChannelBufferFunction`, `TakeFrontFunction`, …) expanded by `HandshakeLowering`. The lane-level
ones work on any vector `T[w]`, finding each lane's bits with `ViewLayout.selectedBits`, and read no field: `keep`
is the user's to realign alongside `data`. `buffer_ram` is
one `RamFifoFunction`, which `HandshakeLowering` expands into pointers, a count and a `MemoryFunction` - the one
primitive it creates that is **not** gates or registers: a RAM (one write port, one registered read port, contents never
reset) that reaches Verilog as an array plus an `always` block, so synthesis infers block or LUT RAM, and that
`simengine` keeps as state beside its registers (`ModulePlan.memoryNodes`). Its `combinationalPaths` is empty, so
timing analysis treats it as a register: its read data starts a path and its inputs end one. A `@valid` function that holds state gets an
`island$$enable` input (`ProgramContext.needsEnable`) — coercion C drives it with the island's `fire` to freeze
the callee's state — and because that makes a C island's control and callee depend on each other at instance
granularity, `simengine`'s `PlanBuilder` iterates such strongly connected groups to a fixpoint instead of
assuming a DAG. See `brainstorming/claude/type-system.md`, "3a implemented" through "3e complete".

## Source locations after the builder: `Node.origin` and `nodeSpans`

The IR carries no source spans, but the compiler's timing report needs them. `NodeBuilder` records a span per node
it makes; `analyzeFull` returns them as `FullAnalysisResult.nodeSpans` (identity-keyed, shifted to user lines,
stdlib-declared nodes left out). Every later copy points back with `Node.origin` — the builder's node, never an
intermediate copy: `NodeCopier` sets it on every copy (inlining and `toMutableModule` alike) and `HandshakeLowering`
on every gate it lowers a primitive to (`HandshakeLowering.isHandshakePrimitive` tells the compiler which nodes
those are). A copy's span is `nodeSpans[node.origin ?: node]`. Neither field changes any output.

`MultiAdditionFunction` is a `PredefinedFunction` with no `PredefinedFunctionNames` entry: only the compiler's
multi-operand-add pass creates it, so the builder never sees one, but `simengine` evaluates it.

## Known gotchas

- **Reference equality, not structural equality, for `Node`/`Wire` and anything keyed by them.**
  `Node`/`Wire` are plain `sealed class`es (no `equals`/`hashCode` override) on purpose — two node
  objects are only equal if they're the same object. `Graph.kt`'s internal adjacency/SCC bookkeeping
  is built on `IdentityHashMap`-backed maps/sets for the same reason: `WeightedGraph.Node`/`Edge`
  wrapper types *are* data classes, so two genuinely distinct graph positions (e.g. the same generic
  function inlined from two different call sites) can coincidentally wrap structurally-equal
  `(weight, value)` pairs — relying on structural equality there previously let unrelated call sites
  silently merge into one shared adjacency entry, corrupting the graph. Keep any new lookup on these
  types identity-based.
- **The stdlib line-offset is computed by counting `\n` in the raw `standardLibary` string**, not
  derived any other way — if `StandardLibrary.kt`'s formatting ever changes (an extra blank line, a
  changed leading blank), `stdLibLineOffset` needs re-verifying by hand.
- **`Logger` defaults to `DEBUG` and writes via bare `println`.** Same "stdout is sacred" hazard as
  the LSP server (`../lsp/src/main/kotlin/com/uabutler/lsp/Main.kt` redirects `System.out` to protect
  against exactly this) — any new entry point embedded in something stdio-protocol-sensitive needs to
  set the log level down or redirect stdout before any analyzer code runs. Tests set
  `Logger.setLevel(Logger.Level.WARN)` in a `@BeforeEach` to quiet this.
- **`ObjectUtils.toStringBuilder`** exists so `Node`/`Wire`/`WireVector`/`WireVectorGroup`/`Module`
  can implement safe `toString()` despite circular back-references (`Node.parentModule`, etc.) —
  renders anything passed as an `identityProps` entry as `ClassName@identityHash` instead of
  recursing. Any new IR type with a parent back-reference should follow this pattern rather than
  relying on default `data class` `toString()`.
- **The Netlist Builder's combinational-loop check works at named-port granularity, not per-bit.**
  `CombinationalLoopDetector.kt`'s bottom-up port-reachability-summary approach (replacing an earlier
  full-flattening implementation that took 696s on netfpga's aes processor) assumes every bit of one
  port has the same zero-weight reachability to every bit of another. True for how GAPL functions are
  actually written, and the same coarseness the old per-node approach already assumed — but a
  function that combinationally connects some bits of a port to another while registering the rest
  would be under-analyzed at the port level. Not currently possible to express in GAPL as far as this
  was checked, but worth knowing if that ever changes. See the file's own doc comment for the full
  design (why per-bit tracking was tried and reverted — it regressed a design without deep call reuse
  from ~19s to ~154s before being collapsed to port granularity).

## Testing conventions

`src/test/kotlin/` has `diagnostics/` (`ResolverDiagnosticsTest.kt`, `NetlistBuilderDiagnosticsTest.kt`)
and `semantictokens/` (`SemanticTokensTest.kt`). The shared helper is
`diagnostics/AnalyzerDiagnosticsTestUtil.kt`: `compileExpectingDiagnostics` (calls `Analyzer.analyze`,
resolve-only) and `compileFullExpectingDiagnostics` (calls `Analyzer.analyzeFull`, needed for any
`BuilderDiagnosticKind`) — both `check()` that diagnostics are non-empty and both catch
`DiagnosticsException` (thrown for syntax errors rather than returned). `defaultOptions` sets
`includeStdLib = false` — tests write minimal self-contained GAPL and don't want stdlib line-offset
noise in their span assertions; only opt into `includeStdLib = true` when a test specifically needs a
real stdlib function.

Pattern for a new test: pick the right package, write GAPL as a `""".trimIndent()"` string, call the
matching helper, assert with `assertIs<SpecificDiagnosticKind>(...)` rather than matching message
text (kind types are the stable contract; message wording isn't). `SemanticTokensTest.kt`'s
`positionOf(text, needle, occurrence)` helper is worth reusing for any test that needs a line/column
without hand-counting it in the source string.
