# Meeting a target clock period

Design notes on everything a designer — or GAPL's compiler — can do to meet a target clock period, which of it
GAPL should do automatically, which it should let designers choose, and how to make the trade-offs visible.
Started 2026-12-10/11, prompted by the question of whether retiming (2d, `type-system.md`) can close timing on
applications like streaming MD5. Companion to `type-system.md` (stages 2d/2e, §10 items 10, 11 and 25) and
`md5-lifecycle-sketch.md` (finding 3, the fold recurrence).

## The bound retiming cannot cross

Retiming moves registers but never changes how many lie on a cycle. A loop's **iteration bound** — its
combinational delay divided by the registers on it, maximised over the design's cycles — is therefore a floor on
the clock period no retiming can go below. Paths with no cycle have no such floor: any period is reachable by
pipelining, at a cost in latency and registers.

`md5-stream`'s fold is `state → 64 rounds → state`: one register, so the floor is the whole 64-round delay —
dozens of times a ~5 ns NetFPGA period. Retiming still serves the feed-forward kernels (`layer2-aes`, `layer2-md5`,
AES-CTR's two cores, which sit outside its only loop, a 128-bit add) and everything around a loop, but not a deep
`scan` / `fold` step.

**Work per chain is fixed.** One packet's MD5 needs 64 dependent rounds per 64-byte block, so one block takes at
least 64·d/T cycles (d a round's delay, T the period) *however the hardware is built*. With one chain in flight,
hardware choices only trade area against that time; more throughput needs more independent chains in flight. At
NetFPGA line rate that is roughly one to two dozen packets in flight under any technique.

**Rounds are a red herring.** If d < T, build T/d rounds and iterate; if d > T, a round spans ⌈d/T⌉ cycles and,
with one item in flight, its pipeline stages idle most of the time — recoverable only by sharing hardware *within*
a round or by interleaving contexts (C-slow). What is fixed is the chain's length in cycles; what is free is how
much hardware is built and kept busy along it.

## The techniques

### A. Feed-forward paths

1. **Pipelining / retiming** (2d). Registers on acyclic paths: latency up, throughput unchanged, registers spent.
   Hand pipelining, Leiserson–Saxe (what GAPL has), the synthesis tool's own retiming. Flow control must follow the
   latency (valid delay lines, freezing on stalls).
2. **Shorter logic per operation.** Tree rebalancing (`((a+b)+c)+d` → `(a+b)+(c+d)`), faster adders
   (carry-lookahead / select), good use of carry chains and of hard DSP / BRAM blocks with their internal
   registers. Retiming does none of this.

### B. Loops, accepting lower throughput

3. **Iterative / time-multiplexed datapath** — "pause the input while busy". Build r rounds of hardware, run them
   64/r times per block with a round counter, `ready` low meanwhile. Initiation interval (II) 64/r; area falls by
   about the same factor. The planned `loop(S, n, round)` (`type-system.md` §10 item 10).
4. **Multicycle path constraints.** Keep the 64 rounds combinational, sample every k cycles, and tell the timing
   tool so. Item 3's throughput at full area with no counter/mux overhead; correctness rests on the enable
   discipline matching the constraint — which a compiler that knows the II could emit consistently, unlike hand
   Verilog.
5. **A pipelined loop holding one item.** Retime the step to L stages and accept a beat every L cycles. Falls out of
   the 2d design: an island of latency L in a `@ready_valid` scan drops `ready` for L cycles.
6. **Don't run at line rate.** Process a subset (the first N bytes, some packets), or split a fast path from a slow
   one. A rate-contract question more than a circuit one.

### C. Loops, running independent chains at once

7. **C-slow.** Replace each loop register with C, interleave C independent contexts round-robin, retime: period
   ≈ loop delay / C, total throughput up to C×. Item 5 plus C = L contexts *is* C-slow, so 2d's island machinery
   plus "the accumulator holds C states" gets there. State ×C. On one AXI stream packets arrive serially, so C in
   flight needs input buffering and output reordering or tagging, and fewer than C contexts waste slots.
8. **Replication.** N engines, a dispatcher, a reorder buffer or merge: throughput ×N, area ×N. Hashing flows to
   engines keeps per-flow order with no reorder buffer.
9. **The extreme:** fully unrolled and fully pipelined with ~64 contexts in flight — one block per cycle. How
   miners and crackers build hashes; worth it only with abundant independent work.

### D. Loops, behaviour-preserving rewrites of the step

10. **Moving work off the cycle.** Only operations on the cycle count toward its delay, but the description fixes an
    evaluation order: MD5's `((A + F) + K) + M` keeps K and M on the cycle; `A + (F + (K + M))` moves them off. So
    this is *reassociation by arrival time* — a general pass, not loop-specific, and not free from the description.
11. **Redundant (carry-save) arithmetic.** Within a cone, a compressor tree and one carry-propagate add. Across the
    loop register — the state stored as sum and carry, resolved only where it leaves — a non-local change of what
    the register holds. **Does not reach MD5**: its rotate-after-add forces the carries to resolve every round (a
    rotated sum is not the sum of the rotated parts). Useful for rotate-free accumulators, counters, checksums.
12. **Look-ahead for linear steps.** Compute state[n+k] from state[n] and k inputs; for steps linear over GF(2)
    (CRC32, LFSRs) or adding constants (counters) the k-step form is cheap, puts k registers on the loop, and keeps
    full rate with *one* chain — the only behaviour-preserving way past the iteration bound. Not MD5.
13. **Associative folds as trees.** A fold whose step is `acc ⊕ g(beat)`, ⊕ associative and commutative, can keep k
    interleaved partial accumulators and combine them at the end. GAPL can see this because `fold` is a combinator.
    A `scan` needs every prefix (parallel prefix), which is harder.
14. **Speculation.** Plain branch speculation is free in spatial hardware — `if_else` computes both sides. Going
    further is *Shannon expansion*: duplicate a cone for both values of a late-arriving signal and select at the end
    (carry-select is the adder case). Area for delay.
15. **A parallel-friendly algorithm** — CTR rather than CBC (AES-CTR did), tree hashing. Changes results: the
    designer's call only.

### E. Control, handshakes, clocks

16. **The `ready` path.** Combinational backwards through every stage and invisible to retiming: skid buffers (AXI
    register slices), FIFOs, credit-based flow control. Every NetFPGA kernel is `@ready_valid` (corrected
    2026-12-10), so every kernel has one.
17. **Fan-out of control nets.** One enable or freeze driving every register of an island is a classic timing killer:
    register duplication (`max_fanout`), pipelined enables (with a skid), local enables.
18. **Control depth.** One-hot encoding, registered outputs, next-state a cycle early — for the compiler-generated
    stage trackers, beat counters and island control.
19. **Clocking.** Wider and slower (a 512-bit bus at half the clock: helps feed-forward kernels, not one chain); a
    separate clock domain for a heavy unit, with CDC FIFOs; double-pumping a small shared unit.
20. **Physical / tool level.** Floorplanning, placement, Vivado's retiming and physical optimisation, registers at
    SLR crossings. Not expressible in GAPL, but GAPL can emit constraints.

## Three kinds of technique

The split that decides what goes where:

- **(a) Timing-driven rewrites** that preserve behaviour and apply everywhere: reassociation by arrival time, tree
  balancing, Shannon expansion, redundant arithmetic, adder choice, skid buffers, fan-out control. They pay most in
  loops — the only way to lower the iteration bound — while off a loop retiming can stand in for them (at a cost
  in registers and latency). **Automatic compiler passes.**
- **(b) Loop-structure transforms** that change rate, area or ordering: iterative datapaths (folding), unfolding,
  C-slow, replication, look-ahead and fold-splitting (these two preserve results but spend area). **Language
  surface:** the designer states an II, a context count, a replication and ordering policy; the compiler reports
  the iteration bound and each choice's cost. GAPL's state being `scan`/`fold` over explicit lifecycles is what makes
  C-slow and replication safe to automate: successive lifecycles are visibly independent.
- **(c) Algorithm changes** (CTR vs CBC, tree hashing): the designer's alone.

## Resource sharing, in general

The general problem — schedule one item's dataflow graph into cycles and bind operations to shared units, under a
target rate — is high-level synthesis' core: NP-hard to solve optimally, with mature heuristics (list scheduling,
force-directed, ILP, SDC-based scheduling as in Vivado HLS and LegUp), modulo scheduling for overlapped items
(parameterised by II), and left-edge / clique-partitioning binding. "Everything is a pipeline" is the standard
frame: II = 1 is fully pipelined, II = latency holds one item, anything between is modulo-scheduled. The rounds
case is Parhi's **folding** (N operations onto one unit, closed-form register counts on folded edges), dual to
**unfolding** (J iterations per cycle — packing rounds into a cycle); with retiming and look-ahead, the classic
loop toolkit.

**On FPGAs most of the value is in the easy case.** Sharing costs a mux on every input of the shared unit: a 32-bit
adder (~32 LUTs) costs about what a 2:1 mux on its inputs does, so sharing small operations loses area and
lengthens paths. It pays for big units — an AES or MD5 round, DSP multipliers, memories — which are what the
regular, repeated-function case exposes. And **rate contracts** connect here: a compiler told a stage needs one item
every k cycles could choose the II and fold automatically — the strongest argument for first-class rates
(§10 item 25).

## The (a) passes

| # | pass | changes area? | difficulty |
|---|---|---|---|
| 1 | Timing analysis and report | no | small |
| 2 | Partial constant propagation | shrinks it | small |
| 3 | Reassociation by arrival time | no | medium |
| 4 | Multi-operand addition | neutral or smaller | medium |
| 5 | Splitting associative folds | yes (+k accumulators) | medium |
| 6 | Look-ahead for linear steps | yes (can be large) | large |
| 7 | Shannon expansion / carry-select | yes (cone ×2) | medium mechanics, hard heuristics |
| 8 | Redundant (carry-save) state | yes (state ×2) | large, limited reach |
| 9 | Skid buffers on `ready` paths | yes (+registers) | medium |
| 10 | Fan-out control on enable / `ready` | yes (replication) | small |

What the compiler builds on: a word-level netlist (`add(n)`, `bitwise_xor(n)`, `mux`, …), the right level for these
rewrites; a measured per-operator delay model (`netfpga/delay.yaml`, used by retiming); flattening, so an island can
be rewritten flat. What it lacked: any timing analysis saying where time goes, any reassociation, and constant
propagation beyond whole-node folding (`ConstantSimplifier`, itself disabled).

1. **Timing analysis and report.** Arrival times and slack from the delay model; for every loop, its iteration bound
   and critical cycle. Everything else needs it, and the report is most of the visibility below.
2. **Partial constant propagation.** `x & 0`, `x ^ 0`, `x + 0`, a mux with a constant select, … — so our own
   analysis and later passes see what will be built; Shannon expansion depends on it.
3. **Reassociation by arrival time.** Maximal trees of one associative, commutative operator at one width (`add`,
   `multiply` — modular at fixed width — and the bitwise and logical and/or/xor), rebuilt by repeatedly combining
   the two earliest operands, which minimises the latest arrival. Only same-width trees with no truncation between;
   an intermediate used elsewhere ends the tree. MD5's biggest win for the least risk.
4. **Multi-operand addition.** An add tree as compressor-style multi-input adds: on 7-series a three-input add maps
   to one carry chain, so emitting `a + b + c` as one expression may be all it takes.
5. **Splitting associative folds** (D13). 6. **Look-ahead** (D12). 7. **Shannon expansion** (D14) — the cloning is
   moderate, the choice of signal and cone hard, and on FPGA carry chains a carry-select 32-bit add often loses.
8. **Redundant state** (D11). 9. **Skid buffers** (E16): needs the analysis extended to handshake paths and a
   full-throughput two-entry buffer. 10. **Fan-out control** (E17): `(* max_fanout = N *)` on enable and `ready`
   nets so Vivado replicates their drivers; pipelining the enable would change behaviour and belongs with 9.

Cross-cutting: every pass changes the emitted Verilog, so the byte-identical regression keeps them behind flags;
validating a pass is a before/after simengine comparison on random inputs; and each pass's real payoff needs
measuring in Vivado, which restructures some logic itself within a combinational cone — but not across registers
or around loops, which is where GAPL can.

## Making the trade-offs visible

Passes 5–10 trade area for delay; whatever mechanism they get should be shared, not invented per pass.

1. **A compiler flag** (`--shannon=off|auto`, an optimisation level). Simplest; global, blind to which loop is hot,
   silent about cost.
2. **A target period driving the choice.** `--target-period 5ns`: area-for-delay passes fire only on paths missing
   it, cheapest first, optionally under an area budget. How synthesis tools work. Goal-oriented, still global.
3. **The report.** Each critical path and loop with its source, each pass that fired, the delay saved and area
   added — on the command line and as LSP hints on the function ("on critical loop: 213 ns; Shannon expansion here
   +1.1k LUTs, −3 ns").
4. **An explicit stdlib function** — exists in effect today: a generic `speculate(I, O, f)`, `f: I, boolean => O`
   instantiated with the late input tied to 0 and to 1, then an `if_else`. Guaranteed structure, visible in source,
   no new syntax; but the designer must isolate the late signal as an input.
5. **A parameter**: a library function's integer `style`, chosen by a static `if` (carry-select or plain). Works
   today, only where a library author planned for it.
6. **An annotation** on a definition or call site, forcing or forbidding a pass. The most targeted; needs syntax.
   `@…` means a protocol today, and protocols change meaning: hints should be syntactically distinct from
   semantics, so a reader always knows whether an annotation can change behaviour.

**Long-term plan (agreed 2026-12-11):** layered — the target period (2) as the main input, the report (3) as how cost
becomes visible, annotations (6) as targeted overrides, the stdlib function (4) when the structure must be
guaranteed. **For now: compiler flags (1).** Open: the annotation syntax.

## Decision and status

**2026-12-11: implement passes 1, 2, 3, 4 and 10, each behind a compiler flag.** The rest — 5–9, the (b) language
surface, the layered visibility — later.

### Worked example: chained work per packet, in parallel (2026-12-14)

MD5 over a packet, or CBC encryption, is one chain: block i needs block i − 1. With L beats and a loop of k cycles
per beat, a packet takes about L·k cycles while its body arrives at one beat per cycle. By Little's law **about k
packets must be in flight** to keep up, whatever their size (big packets come less often but stay longer), and
each must be **held until its chain catches up: buffers ≈ k × the maximum packet**. That holds for C-slow,
replication and full unrolling alike; C-slow is just the cheapest way to get k contexts. Which ports packets use
does not matter: per-port lanes give only 4 contexts, still need buffers, and contend at egress.

- *MD5 on the NetFPGA* (our model's 1156 ns per block at 5 ns, which over-counts): k ≈ 115 per beat, so dozens to
  ~100 packets in flight; at 1.5 KB, tens to ~150 KB of block RAM (the 690T has ~6 MB); a 1500-byte packet's
  latency ~27 µs. One digest beat out per packet, so reordering is cheap.
- *Chained AES* (CBC encryption, CFB, OFB): k perhaps 4–8 per block, doubled per 256-bit beat, so about ten contexts.
  Output is whole packets, so both ends buffer. Throughput rises from 1/k of line rate to about line rate; one
  packet's latency does not improve.
- *Parallel modes* (CTR, GCM, CBC decryption): every AES call independent, so plain pipelining at one block per
  cycle, no buffers. GCM's GHASH is a loop (a GF multiply per block), fixed by look-ahead over powers of H.
- *Buffer size.* Per lane, about two packets (one being processed, the next), a double-buffering margin rather than
  a strict bound: equal-length packets dispatched in turn need only one, but mixed lengths leave long-packet lanes
  backlogged and short-packet lanes idle, and a lane's turn is lost when empty. Least-loaded dispatch or one shared
  pool needs less. Size for the largest accepted frame: 1518 B standard, ~9 KB jumbo.
- *Contexts, not buffers, set throughput*: with c < k lanes, throughput is c/k of line rate however deep the buffers.
- *Contrast FlowBlaze* (NSDI '19, NetFPGA SUME, 40 Gb/s at 156.25 MHz, headers only): its per-packet work is a few
  cycles, so bodies wait only for that latency (~8 cycles, ~3–4 packets in flight). Minimum-size packets still put
  headers 2–3 cycles apart, so its multi-cycle per-flow state updates need a scheduler: headers queued by flow hash,
  served round-robin, skipping a queue whose head's flow is already in the pipeline, stalling if none qualifies —
  per-flow order kept, not global.

### Built (2026-12-11)

All five, each off by default so the byte-identical regression still holds; `compiler/CLAUDE.md`, "Timing passes",
has the mechanics. The delay-using ones take `--delay-model FILE` (else `--retime`'s).

| # | flag | what it does |
|---|---|---|
| 1 | `--timing-report FILE` | critical path and every loop's iteration bound, per operator and per source line |
| 2 | `--propagate-constants` | removes an operator when every output bit is a constant or a copy of an input bit |
| 3 | `--reassociate` | rebuilds same-operator trees, earliest operands first and a loop's own values last |
| 4 | `--multi-operand-add` | fuses `(a + b) + c` into one three-operand add where the model says it is faster |
| 10 | `--max-fanout N` | `(* max_fanout = N *)` on `enable`, the `ready` ports and wide lowered control nets |

**On `layer2-md5-stream`** (`netfpga/delay.yaml`, units as measured): the fold's loop bound is **1545** — 193 adds,
three per round, since K + M is already off the cycle — and the critical path **4627**, three blocks back to back
(the step, then `md5_finish`'s two) into the output. `--reassociate` takes them to **1156 (−25%)** and **3460**: each
round's `a + F + K + M` becomes `((K + M) + a) + F`, two adds on the cycle. `--multi-operand-add` then changes
neither, correctly: every sum on those paths has one late operand, which a three-operand add only slows. The bound
is still roughly 230× NetFPGA's 5 ns: only the loop-structure transforms (b) close that gap. The report also shows
the handshake control's own loop (the fold's and `map`'s control, 49–53).

**What the report made visible.** Without source locations it was unreadable — a flattened node's name spells its
inlining chain — so the builder's spans now follow every copy (`Node.origin`). Inlining loses the call site, so
all 64 rounds show the same line in `md5_iteration`; telling round 17 from round 18 needs the call chain.

**Validation.** Every pass is checked by simulating the netlist with and without it on random inputs over the whole
`sim-test` corpus (`PassEquivalence`); for each pass a deliberately broken version was caught. None of it has met
Vivado: the delay model sums register-to-register measurements (so it over-counts long chains), the three-operand
add's delay is an unmeasured estimate, and whether Vivado honours `max_fanout` on a port, or already reassociates
what pass 3 does, is unknown. `todo.md`, "From the timing passes", lists what to measure.

### Decided 2026-12-17: the delay model, remeasured and composed per path

`netfpga/delay.yaml` over-counts by about 7-10× (type-system.md, "2d measured on the netfpga apps"), for three
reasons: each entry is a whole register-to-register path (clock-to-out, routing, the operator, setup), so a chain of
N operators pays N register overheads where the hardware pays one; each carries 25% headroom and is rounded up to a
whole nanosecond (`bitwise_or(8)` measured 1.9-2.9 ns, stored as 4), compounding along the chain; and it was
measured on an Artix-7 (xc7a200t), not the SUME's Virtex-7 (xc7vx690t-3). The probe design behind it
(`netfpga/src/delaymodel`) was never committed.

- *Units.* Delays and clock periods are integers in **picoseconds** inside the compiler (the solvers need
  integers). The YAML takes nanoseconds and accepts decimals (`0.43`); `--retiming-clock-period` does too. A file or
  flag of whole nanoseconds means what it meant, so existing output is unchanged.
- *Composition.* An operator's entry is its **combinational delay** alone. The YAML gives, once for the whole model,
  a **register overhead** (`registerOverhead`: clock-to-out plus setup) and a **margin** (`margin`, a factor on a
  path's summed delay). A clock period P fits a path of delay D when D × margin + overhead ≤ P, so retiming works to a
  logic budget of (P − overhead) / margin, and the timing report gives the period a path needs. Both default to
  nothing (0, 1), so an old file keeps its meaning. Headroom is applied once per path, not per operator.
- *The probe, committed this time:* a small registered module per operator and width, synthesised, placed and
  routed out of context on the SUME's part, `report_timing` split into clock-to-out, logic, routing and setup.
  It also measures what the old probe left at the 1 ns default (multiplexers, a register's enable).
- *Then* `netfpga/delay.yaml` is regenerated from it and 2d's netfpga numbers measured again.

### Built 2026-12-17: the delay model, remeasured

Units and composition in the compiler (picoseconds; `registerOverhead` and `margin` per path); the probe in
`netfpga/delaymodel/` (README there), its runs in `results/`; `netfpga/delay.yaml` generated from them.

- *The probe.* 93 GAPL functions (register, operator, register) at several sizes, compiled by `gapl`, placed and
  routed together out of context on the SUME's part at 2.5 ns and 10 ns; the **best** of the two, what Vivado achieves
  when it has to - under a loose constraint it places lazily, and taking the worst priced a 256-output demux at 7.2 ns
  (4.0 when pushed), making bloom-filter's 9 ns retiming infeasible. A bare register-to-register path needs 0.56 ns:
  the **register overhead**. Beyond it: a LUT-level bitwise or logical operator ~0.1-0.2 ns (the old model: 4), a
  32-bit add 0.86 (5), a 256-input mux 2.7 (the 1 ns default, too low), a 256-entry lookup table 0.7, a shift by a
  literal 0.
- *Constants.* A mux whose data inputs are all literals is priced as a lookup table by selector bits (`lookup`); a
  shift by a literal as wiring (`constantShift`). Only a model listing them does so, so every other model's output is
  unchanged.
- *Two lookup bugs fixed.* Comparisons were sized by their one-bit result, so every compare got the 8-bit price; and
  the slice search compared the wrong way, which only one-slice entries (all of the old file's) survived.
- *Calibration* (SUME, Vivado 2020.1, out of context, ports registered):

  | design | model, margin 1 | Vivado needs | routing share | margin implied |
  |---|---|---|---|---|
  | AES unretimed | 14.5 ns logic + 0.56 | 19.7 ns (37 levels) | 88% | 1.32 |
  | AES retimed to 4 ns | ≤ 3.44 ns logic + 0.56 | 4.16 ns (9 levels) | 82% | 1.05 |
  | AES retimed to 4 ns, margin 1.35 | ≤ 2.55 ns logic + 0.56 | **3.84 ns: met** | 81% | - |
  | CRC32 unretimed | tens of ns | 2.1 ns (3 levels) | 83% | - |

  (old model: AES 243 ns, CRC32 1412 ns). The margin is routing in a real design, which a probe placed alone cannot
  see. **Margin 1.35**, covering both AES figures, checked by retiming AES to 4 ns and meeting it. (A first pass took
  each probe's worst run and needed 1.65; the best run is the better measure, above.)
- *Not captured: linear logic.* CRC32 collapses to 3 LUT levels, which no per-operator sum sees; passes 2 and 3 do not
  help (todo.md, "Collapse linear (XOR) logic before retiming"). *(Built 2026-12-18 as `--collapse-xor`: "Built
  2026-12-18: collapsing linear (XOR) logic", below.)* The model is pessimistic there, so retiming adds stages
  it did not need.
- *Not yet:* more calibration designs (MD5, a `@ready_valid` kernel with its control, CMS); the margin may differ for
  them. 2d's netfpga numbers, measured again with this model.

### Built 2026-12-18: collapsing linear (XOR) logic

`--collapse-xor` (`XorCollapser`, after `--propagate-constants`, before `--reassociate`; needs a delay model). One pass
where todo.md planned two: the mux rewrite (`s ? (x ^ K) : x` is `x ^ (s & K)`, per bit `x[j] ^ s` or `x[j]`) is just a
mux being linear, so it is part of one analysis over GF(2).

- *The analysis.* Every output bit of a linear node is the XOR of a set of source bits, plus perhaps 1. Linear: XOR,
  NOT, an and / or with a constant operand per bit, a shift by a constant, and a mux whose selector is constant or one
  bit with inputs differing by a constant. Every other output (an add, an AND of two signals, a register, a port, a
  call, a handshake primitive) is a source; a literal is a constant. A *region* is a connected set of linear nodes; its
  *roots* are the bits leaving it.
- *The rebuild.* Each root becomes a tree of one-bit XORs over its sources, Huffman by arrival as pass 3 does (a loop's
  own sources last), then a NOT if its constant is 1. A region is replaced only if that is earlier - by arrival, or
  around a loop, ranked as pass 3 ranks - and later by neither, and takes no more one-bit operations than the region's
  bit operations (a shift's are wiring): it never grows a design. Plain two-input trees, priced per level, already match
  Vivado (CRC32 below), so there is no n-input XOR primitive and no new delay-model entry.
- *Measured* (`netfpga/delay.yaml`, flattened, critical path in the model):

  | app | before | after |
  |---|---|---|
  | crc32, layer2-crc32 | 94.0 ns (period 127.4) | **1.10 ns (period 2.05; Vivado: 2.1)** |
  | aes, layer2-aes | 14.5 ns | 10.6 ns |
  | layer2-aes-ctr | 16.3 ns | 12.5 ns |
  | regex, layer2-regex | 10.4 / 10.6 ns | 10.0 / 10.2 ns |
  | bloom-filter, cms (both forms) | 188 / 184 ns | 182 / 178 ns |
  | md5 family | 189-568 ns | 3% less |

  Retimed to 10 ns: `layer2-crc32` latency 13 → **0**, every register gone (20,782 register bits in its Verilog → 0);
  `layer2-aes` latency 2 → 1, 15,880 register bits → 7,236. Compile time at most doubles (AES 19 s → 45 s). The Verilog
  has more lines (one statement per one-bit XOR: CRC32 6.9k → 23.8k), not more logic.
- *Where it does not help.* Bloom's and CMS's critical paths are 187 32-bit adds (160 of 188 ns) with XORs between
  them, so only short pieces are linear - the earlier guess that their hashes were XOR chains like CRC32's was wrong;
  their limit is the adds (passes 3 and 4). MD5's F / G / I mix AND / OR of signals, not linear either. AES keeps its
  S-box lookups (`Mux[8]` x10 on the path); the XORs between them collapse.
- *Verified.* `XorCollapserTest`: a byte of CRC32 (34 → at most 12 in the test model, only one-bit XORs left), the mux
  rule bit by bit, non-linear logic kept as sources, a region kept when not earlier and when it would grow, a loop's
  own value entering its tree last (iteration bound 6 → 2), and the whole sim-test corpus behaving as before, flattened
  and module by module. Mutants caught: no loop ranking, the mux rule inverted, no size budget. Separately (a temporary
  test, removed), crc32, bloom-filter, cms, md5, regex and md5-stream-simple behave as before on random inputs with the
  real model. Default output byte-identical.
- *Not yet:* Vivado runs of the collapsed designs; sharing subtrees between roots (each root's tree is its own, so a
  region with heavy sharing is kept rather than grown); counting a mux whose inputs differ by a non-constant as linear in
  its selector.
