# CLAUDE.md

This file provides guidance to Claude Code when working anywhere in this repository. Subdirectories
with their own `CLAUDE.md` (currently `analyzer/`, `compiler/`, `vscode-extension/`, `intellij-plugin/`)
have more detailed, module-specific guidance — read this one first for the overall shape of the
project, then the relevant subdirectory file(s) for what you're actually touching.

## What this is

GAPL (Gate Array Programming Language) is a hardware description language and its compiler: GAPL
source (`.gapl` files) compiles down to synthesizable Verilog. The project is a Kotlin/Gradle
monorepo with editor tooling (LSP server + VSCode/IntelliJ clients) built alongside the compiler
itself.

## Module graph

See `settings.gradle.kts`'s own comment for the authoritative pipeline diagram (ANTLR → Analyzer →
Compiler/Simengine → Verilog → Vivado).

Concretely, as Gradle subprojects:

- **`antlr`** — the `CST.g4` grammar and generated lexer/parser (via `com.strumenta.antlr-kotlin`).
  Nothing hand-written here beyond the grammar file itself.
- **`analyzer`** — parses, resolves, and builds a netlist IR from GAPL source; owns the diagnostics
  system, the netlist IR types, and (recently) the generic graph utilities used for cycle detection.
  Everything downstream depends on this. See `analyzer/CLAUDE.md`.
- **`compiler`** — takes analyzer's netlist IR, runs a transformer pipeline (flattening, retiming,
  simplification passes), and serializes the result to Verilog. Also the `gapl` CLI's home. See
  `compiler/CLAUDE.md`.
- **`simengine`** — interprets analyzer's untransformed netlist IR directly, simulating a GAPL design
  without going through Verilog at all; depends only on `analyzer`, not `compiler`.
- **`vcd`** — a small, standalone, GAPL-independent VCD waveform writer.
- **`simtrace`** — wires `simengine` and `vcd` together: walks a running `Engine`'s instance tree and
  emits real VCD output as it runs.
- **`simgen`** — uses KotlinPoet to generate a named-port Kotlin wrapper class for a compiled GAPL
  design, so a test can drive `simengine` through typed properties instead of `simengine`'s own
  stringly-typed port API.
- **`lsp`** — a thin LSP server wrapping `analyzer` (diagnostics, go-to-definition, semantic tokens)
  for editor integrations. No compiler/Verilog logic here — that's `compiler`'s job, and this module
  doesn't depend on it.
- **`vscode-extension`** / **`intellij-plugin`** — thin editor clients that spawn and talk to `lsp`.
  Both are intentionally minimal (no real logic of their own) — see their own `CLAUDE.md` files.
- **`verilator-test`** — Verilator-based simulation testing for compiler output; see
  `verilator-test/README.md`. Each test lives in its own `verilator-test/tests/<name>/` directory
  with `.gapl` source plus a C++ test harness.
- **`sim-test`** — the Kotlin-native counterpart to `verilator-test`: drives designs through
  `simgen`-generated wrappers instead of a Verilator-compiled C++ model. Owns its own local
  `sim-test/tests/<name>/` fixtures (`.gapl` + a `test.kt` harness), independent of
  `verilator-test`'s own copies.
- **`gapl-example`** — example `.gapl` programs (`gapl-example/src/`) compiled to Verilog as part of
  the build, both as living examples and as an implicit regression surface (see Verification below).
- **`basys`** / **`netfpga`** (+ `netfpga:hw-test`) — real FPGA hardware targets (Basys 3, NetFPGA),
  driving actual synthesis via Vivado. Only relevant if you're touching hardware-target build
  configuration, not general compiler/language work. `netfpga:sim-kernel-test` is the exception —
  it's a `simengine`-backed counterpart to `netfpga/kernel-test`'s Verilator harness (same
  packet-in/packet-out `test.properties` vectors, one shared CLI wrapper for every application, no
  Vivado/Verilog involved), so it's relevant to general GAPL/simengine work too, not just hardware
  builds. The NetFPGA GAPL kernels live in `netfpga/kernels/<wrapper>/<application>/`, chosen with
  `-PprogramName=<wrapper>/<application>`: `wrapped/` holds `@pure` kernels driven through the hand-written
  Verilog wrapper (NetFPGA project `packet-processor/projects/gapl_wrapped`, formerly `reference_switch`),
  `direct/` the `@ready_valid` rewrites, which go straight onto the AXI-Stream bus (project `gapl_direct`, whose
  adapter `gapl_stream_wrapper.v` only renames ports; byte order is the kernel's, through the prelude
  `netfpga/kernels/prelude/*.gapl`, compiled after it - `brainstorming/claude/netfpga-integration.md`). The wrapper picks the project.
- **`latency-finder`** — a small utility subproject, works with retiming delay models
  (`latency-finder/delay.yaml`).
- **`python-tests`** — standalone Python scripts, unrelated to the Gradle build.
- **`brainstorming/`** — not a Gradle subproject, just design-notes markdown. **Start with
  `brainstorming/claude/type-system.md`** — the active design work on GAPL's type system (the
  three-layer model: spatial interfaces / temporal lifecycles / timing discipline), including decisions
  made, their rationale, alternatives already rejected, and verified facts about this codebase that were
  expensive to establish. `brainstorming/claude/md5-lifecycle-sketch.md` is the worked example;
  `brainstorming/claude/applications.md` is the application roadmap with per-application feasibility.
  `brainstorming/claude/` is also where the other canonical per-effort design/status docs live
  (`netfpga-partial-synthesis.md`, `per-port-hierarchical-retiming.md` — each the entry point for its
  effort, with `todo.md` as the backing detail). `brainstorming/protocols.md` is a current, still-active
  rewrite of the spatial/temporal/timing framing the type-system work builds on. Everything under
  `brainstorming/archive/` (`functions.md`, `interfaces.md`, an older draft of `protocols.md`,
  `static-expressions.md`, `connector.md`, `design-patterns-in-the-wild.md`, `parser.md`, plus
  `archive/examples/`) predates the type-system work and is superseded — still useful for motivation and
  history, but see the syntax warning below. **`brainstorming/todo.md`** and
  **`brainstorming/future-work.md`** carry standing higher-level TODOs; check these before assuming
  something hasn't been thought about, and consider adding to them (rather than only leaving inline code
  comments) for non-urgent findings a future session should know about.

## Build & verification conventions

- `./gradlew build` from the repo root builds everything. Individual subprojects can be built/tested
  independently, e.g. `./gradlew :analyzer:test`, `:compiler:installDist` (produces the `gapl` CLI at
  `compiler/build/install/gapl/bin/gapl`).
- The Gradle wrapper is deliberately pinned to **8.14.5** (the final Gradle 8.x release), not 9.x —
  `com.strumenta.antlr-kotlin`, `org.jetbrains.intellij.platform` (in `intellij-plugin`), and
  `com.gradleup.shadow` (in `lsp`) all have version constraints tied to this. Don't bump the wrapper
  without checking all three first — a past attempt at a much smaller Gradle bump alone broke
  `antlr-kotlin` in a way that took down the entire build, not just one subproject.
- **Regression-checking a change**: this codebase doesn't have a snapshot-testing framework, so the
  pattern used repeatedly (and worth continuing) for verifying a refactor didn't silently change
  compiler output is: `git archive <baseline-commit> | tar -x -C <scratch-dir>`, build
  `:gapl-example:build` (and, if the change touches retiming, `:verilator-test:generateVerilog` too —
  several `verilator-test/tests/*` fixtures specifically exercise `-retime`) in both the scratch
  checkout and the current tree, then `diff -rq` the two `build/verilog` (or `build/tests/*/verilog`) output
  directories. Byte-identical output is the bar for "this refactor didn't change behavior."
- This repo is often worked in via git worktrees (`.claude/worktrees/` is gitignored) for parallel
  background sessions — if you're in one, it's an isolated checkout sharing the same underlying
  `.git`, not a separate clone.
- **Default to a new worktree (via `EnterWorktree`) for any substantive or multi-file change** —
  a real implementation, a refactor, anything touching more than one file or requiring a plan —
  without waiting to be asked. Trivial work (answering a question, a one-line fix, a single-file
  tweak) should stay in place on the current branch; don't create a worktree for those.

## Cross-cutting things worth knowing before diving into a subproject

- **The stdlib-prepended-source trick.** GAPL's standard library (`analyzer/.../util/StandardLibrary.kt`)
  is GAPL source text, textually prepended to whatever the user is compiling before parsing — there's
  no separate stdlib-loading mechanism. This means diagnostics/definitions/semantic-tokens spans are
  computed against the *combined* text and then shifted back to the user's own coordinates
  (`Analyzer.stdLibLineOffset`); anything whose span still falls inside the prepended region after
  shifting gets flagged as a likely compiler bug (or dropped, for things like go-to-definition where
  there's no real file to point at). See `analyzer/CLAUDE.md` for the details.
- **Diagnostics dedup.** `DiagnosticsCollector` collapses exact duplicates (same severity + span +
  full diagnostic kind content) automatically — every `DiagnosticKind` implementation is a Kotlin data
  class, so this is real structural equality, not just "same diagnostic type." This matters for any
  check that can independently rediscover the identical textual problem more than once (e.g. a bug
  inside a generic function, rediscovered once per otherwise-unrelated generic instantiation).
- **Netlist IR reference equality.** `Node`/`Wire` (in `analyzer/.../netlistir/netlist/`) intentionally
  do *not* override `equals`/`hashCode` — two node objects are only equal if they're the same object.
  Code that builds `Map`/`Set` structures keyed by these types generally needs that reference
  semantics; a past bug came from a *wrapper* type around `Node` incorrectly using structural
  (data class) equality in a graph algorithm, silently merging distinct nodes from different call
  sites of the same function. If you're keying a collection by a netlist type and something is
  behaving as if two different things are "the same," check this first.
- **Markdown design notes are not a reliable source of GAPL syntax.** `brainstorming/archive/interfaces.md`
  and several `gapl-example/wip/*.gapl` files use `<T>` generics and a `parameter` keyword that do **not**
  exist in the grammar. The authority is `antlr/src/main/antlr/CST.g4`: generic parameters are ordinary
  parameters (`interface pair(T: interface, U: interface)`,
  `function iterate(I: interface, factor: integer, operation: I => I)`), there is no `<>` syntax and no
  `parameter` keyword, and `parameterDefinitionType` is `integer | interface | <inputs> => <outputs>`.
  Check the grammar, or a current `.gapl` file under `netfpga/kernels/`, before writing GAPL.
- **Uncommitted work does not survive.** Sessions run in ephemeral containers that get reclaimed; a
  design document written but not pushed is lost with the container. Commit and push anything worth
  keeping before the session goes idle.
