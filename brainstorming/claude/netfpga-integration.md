# 2e: GAPL kernels on the NetFPGA — plan

**Status: agreed 2026-12-18, with the author renaming things** (below, "Names"). The entry point for 2e (type-system.md
§1's stage table, row 2e), as `netfpga-partial-synthesis.md` is for the build-speed work. Open questions 3 and 4 at the
end are still open.

**Names (decided 2026-12-18).** The two ways a kernel meets the pipeline are *wrapped* (a `@pure` kernel inside the
hand-written Verilog wrapper) and *direct* (a `@ready_valid` kernel on the AXI-Stream bus itself), and the same word
names both the NetFPGA project (the hardware shell) and the directory of GAPL kernels built into it:

| | wrapped | direct |
|---|---|---|
| NetFPGA project | `packet-processor/projects/gapl_wrapped` (was `reference_switch`) | `packet-processor/projects/gapl_direct` |
| GAPL kernels | `netfpga/kernels/wrapped/<app>/` (was `netfpga/src/<app>/`) | `netfpga/kernels/direct/<app>/` (the `layer2-*` applications, prefix dropped: `layer2-crc32` is `direct/crc32`) |

A kernel is chosen as `-PprogramName=wrapped/crc32` or `direct/crc32`, and the first part picks the project, so a
kernel cannot be built into the wrong shell. "Switch" is dropped from the names: the shell is still NetFPGA's learning
switch, but that is not what tells the two apart. Two directories rather than one told apart by configuration,
because a wrapped and a direct kernel are different source with different top-level contracts, not one source compiled
two ways. Notes written before 2026-12-18 use the old names.

## Where things stand

A NetFPGA build today puts a GAPL kernel inside the reference switch like this:

```
nf_datapath:  input_arbiter -> output_port_lookup -> packet_processor -> output_queues
packet_processor:  beats 0-1 (the headers) pass straight through;
                   beats 2+ (the body) go to gapl_wrapper
gapl_wrapper:  axis_pad_output -> axis_mutual_exclusion -> processor_controller
               -> reverse_bytes -> packet_body_processor (the GAPL kernel) -> reverse_bytes
```

- The kernel's contract is a `@pure` function `packet_body_processor` over a record port
  `netfpga_packet_body { data; keep; valid; last }` (`netfpga/ADDING_APPLICATIONS.md`).
- The test packets are UDP packets whose payload is **padded by 22 bytes** (`hw-test`'s `create_padded_udp_packet`) so
  that the body always starts at beat 2. That is why the headers can be skipped by counting beats.
- Each layer of the wrapper makes up for something the kernel could not do (type-system.md §8, "The wrapper is a list
  of missing features"):
  - **The controller** turns back-pressure into one `enable` for the whole kernel. Layer 3 replaces it: `@ready_valid`.
  - **The mutex** lets one packet into the kernel at a time and resets the kernel between packets. Replaced by
    `scan` / `fold` resetting on `last`.
  - **The padder** pads the output back to the input's beat count, since the headers it never touched still give the
    old length. It goes away once the kernel writes the headers itself.
  - **The byte reversal** is a genuine adapter: the bus's byte order is not GAPL's.
- The nine `layer2-*` applications are written in the new style (`@ready_valid`, `infinite(stream(axi_beat))`), and
  pass `sim-kernel-test` per packet, back to back, and under back-pressure. **None can be built for the board**: the
  wrapper drives a `@pure` kernel's record ports, and they have handshake ports (`i$$valid`, `i$$ready`, `i$$last`).
- `kernel-test` (Verilator) only drives the old contract; `sim-kernel-test` already drives both.

## What changes and what does not

**Changes:**
- the kernel's contract;
- the HDL around the kernel: most of the wrapper and the beat-counting hook go away;
- the kernel IP core's packaging, which no longer copies the wrapper's utility modules;
- the test vectors, once kernels see whole packets;
- `kernel-test`'s driver;
- `hw-test`'s packet building, which stops padding;
- the compile flags: island retiming needs `--flatten all`, and `--collapse-xor` is new.

**Stays the same:**
- Vivado and the vendored NetFPGA tree, with its ~20 IP cores;
- the clock-wizard solving;
- the partial-synthesis split (`makeSynthShell` / `makeBuild`) and the three Vivado bugs fixed along the way;
- the delay model and its probe;
- flashing, and the traffic-generator host.

Most of `netfpga/build.gradle.kts`'s 1,170 lines are in this second list, and they were expensive to get right.

## Decided: one subproject, a second NetFPGA project inside it

**Keep the `netfpga` Gradle subproject. Inside the vendored tree, add a second NetFPGA project, `projects/gapl_direct`
(copied from `gapl_wrapped`, then stripped), its kernels under `netfpga/kernels/direct/`.**

- **The project is the natural seam.** A NetFPGA project (`projects/<name>/hw/{hdl,tcl,constraints}`) is the unit
  NetFPGA itself builds, and the build already chooses one with `nfProjectName`. Everything that changes lives inside
  a project; everything that stays the same lives outside one.
- **Old applications keep building, untouched, on `gapl_wrapped`.** They become the baseline for the comparison
  that matters: the same algorithm as wrapper plus `@pure` kernel versus a `@ready_valid` kernel, in LUTs,
  flip-flops and clock. They can be deleted once nothing needs them.
- **Choosing an application chooses its project.** A kernel under `kernels/direct/` builds on `gapl_direct`, one
  under `kernels/wrapped/` on `gapl_wrapped`. The build branches in a few places (source root, contract, the kernel core's file
  list, which test driver to use), not throughout.

**Why not a new subproject.** It would mean copying the build script, or first moving it into a shared `buildSrc`
plugin, and then keeping two copies of hard-won Vivado plumbing in step. Two subprojects would also share one vendored
tree, whose IP catalog and core directories (`lib/hw/contrib/cores/…`) are built in place, so they would fight over
it. A new subproject pays off only if the old one is to be frozen for good. "Breaking stuff is fine", so freezing it
buys nothing a separate project directory doesn't already give.

**The one case for a new subproject** is if the build script is to be rewritten anyway: a much smaller one for the
new contract, leaving the old one to rot. That can still happen later, once `gapl_direct` shows what the new build
actually needs. It is easier to extract a working thing than to design one in advance.

## The plan, in stages

Each stage ends on the board. Every application climbs the same test ladder:
1. `sim-kernel-test`: simengine, with back-pressure;
2. `kernel-test`: Verilator;
3. `runSimulation`: Vivado's simulator, the whole switch;
4. `hw-test`: the board.

### Stage 0 — layout and harnesses (no board)

- The rename above: `reference_switch` → `gapl_wrapped`, `src/` → `kernels/wrapped/`, `layer2-*` →
  `kernels/direct/*`.
- `projects/gapl_direct`: a copy of `gapl_wrapped` whose `packet_processor` keeps the beat-counting hook for now,
  but whose kernel IP (`gapl_stream_kernel`, a new core beside `gapl_kernel`) is a thin adapter:
  - AXI-Stream names on the outside, the kernel's `i$$valid` / `i$$ready` / `i$$last` / `o$$…` ports on the inside;
  - nothing else, no padder, mutex or controller.
  - Done (2026-12-18): `hw/hdl/gapl_stream_wrapper.v`, packaged by `lib/hw/contrib/cores/gapl_stream_kernel_v1_0_0/`.
    The instance keeps its name, `gapl_kernel_ip`, so `packet_processor.v` and `run_impl.tcl`'s refresh logic are
    unchanged; the build picks the core by the kernel's kind. The project drops the wrapper-only utilities
    (padder, controller, `reverse_bytes`); `packet_processor`'s own mutual exclusion stays, since the beat-counting
    hook needs one packet at a time. The adapter needs a stream-to-stream kernel (`o$$last`). `direct/crc32` and
    `direct/aes-ctr` pass the whole-switch Vivado simulation (`runSimulation`); so does `wrapped/crc32`, still.
  - Found on the way, a compiler bug: a constant of 2^31 or more in a wire wider than 32 bits was written as a bare
    decimal, which Verilog reads as 32 bits. aes-ctr's 128-bit key reached Vivado as its low 32 bits, silently.
    Fixed (`IntLiteral` writes such a constant sized); no other design's Verilog changes.
- **Byte order moves into GAPL:** a shared prelude does what `reverse_bytes` did, with `reverse` from the stdlib.
  The adapter is then pure renaming.
  - Done (2026-12-18): `netfpga/kernels/prelude/beat.gapl` declares `bus_beat` (as on the bus, byte 0 first),
    `axi_beat` and `from_bus` / `to_bus`, which reverse `keep` with the data so its lanes stay matched. Each direct
    kernel maps them at its edges, except regex, which reads characters and takes bus beats as they come.
    `sim-kernel-test --bus-order` lays out vectors as the bus does, a short beat last with its bytes first.
  - Found on the way: the test harnesses put a short beat's bytes in its *low* lanes, where the bus and the wrapper
    put them at the top. md5-stream was written to that, moving them up, which on hardware moves them out of the
    beat. The direct md5-stream drops the move; the wrapped one keeps it, so it would hash a short last beat wrongly
    on the board.
- `netfpga/kernels/direct/<app>/` has the same layout as `kernels/wrapped/<app>/` (`processor.gapl`,
  `test.properties`, variation directories). Plus `netfpga/kernels/prelude/*.gapl`, a prelude of shared declarations (`axi_beat`, the header views, byte-order helpers),
  concatenated after the application by the build (after, so the kernel's diagnostics keep its own line numbers).
  This is the same trick the stdlib uses.
- `kernel-test` learns the handshake contract: inputs offered with random gaps and held until taken, outputs with
  random `ready`, as `sim-kernel-test --backpressure` does. The same `test.properties` drives it.
  - Done (2026-12-18): `kernel-test/stream_test.cpp`, chosen for a direct kernel: bus byte order, every packet back
    to back on one instance, `-PkernelTestSeed=<n>` for random traffic. It is what found the literal bug above.
- Variations: `unretimed`, and `retimed` with `flatten=all`, island retiming on `netfpga/delay.yaml`, and
  `--collapse-xor` where it helps.
  - Done (2026-12-18): `direct/crc32/collapse-xor` (unretimed, `collapseXor=true`, a new variation setting: about
    2 ns, so retiming would add nothing) and `direct/aes-ctr/retimed` (latency 2, a beat a cycle, 9.9 ns in the
    model). Both pass `runKernelTest` with seeds 1-3 and `runSimulation`.
  - aes-ctr had its AES cores inside the scan's step, so the loop ran through them, and island retiming stalls a
    loop's step for its whole latency: one beat every 3 cycles, slower than unretimed. The step now gives out the
    counters and a `map` after the scan (`ctr_cipher`) encrypts, as the kernel's header always said.
  - Found on the way: retiming put registers on literals' edges. Before the S-box's 256-entry tables that hid the
    constants, turning each lookup (0.685 ns) into a general multiplexer (2.751 ns), so `ctr_step` came out at 24.9
    ns. Those registers also reset to 0 rather than the constant. The converter now never puts a register on a
    literal's edge, and the minimal-register objective doesn't price one.
  - The island hold muxes (`enable ? new : held`) the retimer adds after retiming are outside its budget: 0.18 ns
    over the target on aes-ctr, so it retimes to 9.75 ns. On the FPGA a hold should become the flip-flop's clock
    enable, which is free; stage 1's timing reports will say whether the model should stop pricing it.

### Stage 1 — body-only kernels with ready / valid (2e as originally scoped)

- The kernel still sees only the body (beats 2 and on), and `hw-test` still pads.
- **Only length-preserving applications.** The padder tracks one packet at a time and relied on the mutex. With the
  mutex gone it cannot stay, so a kernel must give back as many beats as it took. That rules out `layer2-md5`, CMS and
  bloom, which emit one result beat per packet, until stage 2.
- First `layer2-crc32`: stateless, length-preserving, and at latency 0 with `--collapse-xor`. It is the smallest
  thing that proves the adapter, the handshake and the build.
- Then `layer2-aes-ctr`, the kernel the 2e row names: a loop (the counter), a pipelined AES core, length-preserving
  (the IV stays in clear).
- **Measure** each against its wrapped version (`kernels/wrapped/<app>` on `gapl_wrapped`): LUTs, flip-flops, BRAM, achieved clock. This
  is the first hardware number for what layer 3's `ready` path costs (§10 item 11), and the first check that the
  delay model's predictions hold on the board.
- **Done when** `processor_controller` and the mutex are out of the build for these two, and both pass on the board.
- Prepared (2026-12-29): every `makeBuild` archives the routed design's timing and utilization, the kernel's own
  included, under `netfpga/build/reports/<kind>/<app>/<variation>/`, and `programFPGA` refuses a bitstream with
  negative setup or hold slack (`-PallowTimingFailure=true` overrides). `netfpga/README.md`, "Building the project".
  There is no `wrapped/aes-ctr`: the nearest comparison is `wrapped/aes`, whose AES cores are most of the hardware but
  which has no counter. No test vector yet ends in a short beat (crc32's and aes-ctr's are whole beats), so `keep` is
  untried by every check so far.

### Stage 2 — whole packets: kernels that write their own headers

Revised 2026-12-30, after stage 1 passed on the board (every retimed application). The first version of this stage
had the payload start at byte 42, partway into beat 1. That needs splitting and splicing at a byte offset, and it
gives MD5 a 58-byte frame, under Ethernet's minimum. The author is fine with contrived requirements on the input for
now, as long as each is tracked to be removed, so this version keeps stage 1's framing.

**Requirements on the input** (each a TODO to remove):
- **The payload is padded to beat 2.** The UDP payload begins with 22 bytes of padding, so the headers are exactly
  beats 0 and 1 and the payload starts at beat 2: the framing `hw-test` and the Vivado simulation already use.
  *To remove:* split the frame at byte 42 and splice the header back (`take_front` / `drop_front` / `splice` /
  `trim_last`, as the `encap` sim-test does at 14 bytes). Split in bus byte order, before `from_bus`.
- **At least one payload byte**, so the frame has a beat 2: a `seq`'s `stream` stage has at least one beat.
  *To remove:* let a `seq`'s last stage be empty, or split by byte offset as above.

**Decided:**
- `packet_processor` in `gapl_direct` becomes the kernel alone: no mutex, no beat counting, every beat of every
  frame through the kernel, packets back to back.
- **The beat carries `tuser`:** `bus_beat { data; keep; user: wire[128] }`. NetFPGA's metadata (length in bits
  [15:0], source port [23:16], destination ports [31:24]) is on the first beat. The output queues route by the
  destination bits, so a kernel must pass them through; they use the length only for byte counters. A kernel that
  changes the length updates it in `tuser` as well as in the IPv4 and UDP headers.
- **The headers are a `seq`:** `seq { h0; h1; body: stream }` with views of beats 0 and 1 (Ethernet, IPv4 with
  IHL = 5, UDP, the padding) in the prelude, and `tuser` in h0's view.
- **Byte order of header fields:** after `from_bus` a multi-byte field reads as a big-endian number, network order.
  That is the prelude's convention for now; it does not settle `type-system.md` §10 item 20 for the language.
- A kernel whose output length follows from the input header alone writes the new header before the body: MD5
  always gives 16 bytes, AES-CTR keeps the length. The IPv4 checksum is recomputed (or patched, RFC 1624); the UDP
  checksum is set to 0, which IPv4 allows.

- **One beat type for whole frames:** `axi_beat` carries `user` too, and `from_bus` / `to_bus` pass it, so the
  header views, the `seq` and the body share one type (decided 2026-12-30, over a separate `frame_beat`). A kernel
  that builds an `axi_beat` itself passes `user` on.
- **The IPv4 checksum is updated, not recomputed** (RFC 1624: ~(~old + ~old_field + new_field)). The checksum is in
  beat 0 but the header it covers ends in beat 1 (the destination address ends at byte 33), so a kernel writing beat 0
  cannot have seen all of it. An update needs only the old checksum and the old and new field, all in beat 0, which
  covers MD5 (total length only). A kernel changing the addresses would need more.

**Steps,** each checked in simulation before the board:
1. The shell (`packet_processor`, `tuser` through `gapl_stream_wrapper` and the core), `user` in `bus_beat`, and a
   whole-frame mode in `sim-kernel-test` and the Verilator `stream_test` (frames built as `hw-test` builds them,
   `tuser` on the first beat). The first kernel is `direct/passthrough`, every frame unchanged, which tests the shell
   with no kernel logic to suspect. `hw-test` and the Vivado simulation already send padded whole frames.
2. The prelude: views of beats 0 and 1, the frame as a `seq`, the IPv4 checksum.
3. crc32 and aes-ctr: the header beats pass through, the payload as now.
4. MD5: the new lengths and checksum in the header, then the digest (an 80-byte frame).
5. All four on the board. Then CMS and bloom (one result per packet).

Step 1, done (2026-12-30; passthrough passed on the board the same day):
- `packet_processor` (gapl_direct) is the kernel alone; `gapl_stream_wrapper.v` passes `tuser` both ways
  (`packet_in_axis_*` / `packet_out_axis_*`); the prelude's `bus_beat` has `user`, which `from_bus` drops and
  `to_bus` zeroes.
- `wholeFrames=true` in a kernel's `test.properties` switches both harnesses to whole frames: `sim-kernel-test
  --whole-frames` (`UdpFrame`, pinned by `UdpFrameTest`) and `kernel_test -F` (`udp_frame`), byte-identical. The
  Vivado simulation (`run.py`) already sent whole frames.
- `direct/passthrough` passes in simengine (per packet and one engine, back-pressure seeds 1 to 3) and Verilator
  (seeds none, 1 to 3), with payloads of 1 to 100 bytes, so frames ending in short beats, and in the Vivado
  simulation of the whole switch (`runSimulation`, run on the FPGA machine), the first check of the packaged core's
  new `tuser` ports.
- Every other direct kernel still expects the body alone. They pass their simulations, which give them the body,
  but on the board they would see the headers and zero `tuser`, so the output queues would drop everything:
  `makeSynthShell` refuses to build one (`-PallowBodyOnlyKernel=true` overrides) until step 3 ports it.

Step 2, done (2026-12-30; the view-based passthrough passed on the board the same day): `netfpga/kernels/prelude/frame.gapl`.
- `udp_frame of axi_beat seq { h0: frame_beat0; h1: frame_beat1; body: stream(axi_beat) }`, every field of both
  header beats named, `tuser` split into length, source and destination on h0.
- A kernel's ports are `infinite(bus_frame)`, the same frame over `bus_beat` with the base itself as the header
  stages; its ports are those of `infinite(stream(bus_beat))`, so the shell and the harnesses do not change.
  `frames_from_bus` / `frames_to_bus` convert stage by stage with `map_stages`. A channel of `stream(axi_beat)`
  does not connect to one of `udp_frame`; there is no conversion between a stream and a `seq` over the same base,
  hence the bus-side `seq`. `project` and `overlay` take a view by name, not a parameter, so the converters are
  one function per view.
- `ipv4_checksum_update`, RFC 1624's equation 3, with the end-around carries written out (`add` is n bits).
- `FrameTest` (sim-kernel-test): `frame-fields.gapl` rewrites the MACs, TTL, identification, checksum (two
  updates), UDP ports and `tuser`, against frames built in Kotlin with the checksum recomputed from scratch, under
  back-pressure. Swapping two fields' offsets or dropping the checksum's carry fails it.
- `direct/passthrough` now goes through the views (`frames_from_bus => frames_to_bus`): simengine and Verilator
  (seeds none, 1 to 3), still one beat a cycle.
- `axi_beat` has `user`, so each body-only kernel's beat function passes it on (`md5-stream`'s result beat, built
  from state alone, gives zero).

Step 3 (2026-12-30): crc32 and aes-ctr take whole frames. aes-ctr (`retimed`) passed on the board (2026-12-31).
crc32 missed timing badly on the board (wns -7.198 ns, tns -1098, so about a 17 ns path at a 10 ns clock;
variation not recorded, presumably `collapse-xor`) and has not been tested otherwise. It may predate stage 2: no
crc32 bitstream had been timed before. Not investigated yet; the model predicts 2.6 ns, so the model or the
collapse-xor pass is badly wrong about it. Deferred by the author (2026-12-31), to come back to: an accurate timing
model is not pressing. The routed report from the failed build (`netfpga/build/reports/direct/crc32/<variation>/` on
the FPGA machine) should show the path.
- Each is `frames_from_bus => map_stages(..., stage) => frames_to_bus`, the stage function running the old
  pipeline on the body and passing the header stages through. `test.properties` adds `wholeFrames=true`; the
  vectors stay the originals' payloads (`ValidationTest` now compares the vectors, not the whole file).
- crc32: simengine, and Verilator on both variations under back-pressure, 19 beats in 19 cycles. The stage muxes
  take its predicted critical path from 1.1 to 2.6 ns (collapse-xor).
- aes-ctr: the IV is the payload's first 16 bytes, at beat 2, so the per-packet scan and cipher are unchanged.
  `ctr_cipher` now gives a payload beat zero `tuser` instead of carrying 128 bits through the AES pipeline.
  `retimed` retimes to 7.5 ns, the cross-island workaround that passed on the board. Its islands time as before
  (`ctr_step` 1.5 ns, `ctr_cipher` 5.2 ns by the model).
- **`map_stages` stalls between frames when a stage has latency.** It hands a stage's output on only while its
  output tracker is on that stage, so the next frame's header waits for this frame's body to leave the pipeline,
  which then runs empty: retimed aes-ctr took 66 cycles for 39 beats (9 frames, 3 cycles each, the AES latency).
  The workaround is a one-item `buffer` on each header stage: 42 cycles. A deeper buffer adds latency to the header
  path (depth 4: 46), and the unretimed variation, whose body has no latency, loses a cycle a frame to it (48 for
  39); that variation is simulation-only. *TODO:* `map_stages` should buffer each stage's output itself, sized by
  island retiming to the slowest stage's latency, as `map_lifecycles` sizes its queue.
- The timing report ran out of memory on aes-ctr (8 GB heap), in its loop search: it kept a path for every pair of
  registers in a loop's component, and the stage machinery puts thousands of registers in one. It now keeps the
  reported cycle's paths only, and stops a path walk at a repeated node (a loop between whole nodes that no single
  bit follows sent it round forever). Verilog unchanged. The build does not ask for the report.

Step 4, done (2026-12-31; `retimed` passed on the board the same day): `md5-stream` takes whole frames and gives back its payload's digest.
- Every output frame is 80 bytes (a 16-byte payload). The length does not depend on the input, so the headers are
  rewritten as they pass: `frame_beat0_for_payload` / `frame_beat1_for_payload` (prelude) set the IPv4 total length
  and update the checksum from the old one, set the UDP length and a zero UDP checksum, and set `tuser`'s length.
  For CMS and bloom too. The payload is the old fold, then `md5_finish` (its keep now 16 bytes), as a one-beat
  stream (`to_stream`).
- The vectors are the original's digests without its 16 zero bytes (checked against `hashlib`); in
  `ValidationTest` md5-stream moved from the rewrites to the applications with their own vectors.
- `popcount32_step`'s port `bit`, a SystemVerilog keyword the compiler writes out as is, is renamed so Verilator
  takes it. *TODO:* the compiler should escape Verilog keywords.
- simengine, and Verilator under back-pressure: `unretimed` (one-cycle MD5, simulation only) 18 beats in 18
  cycles; `retimed` (new, 7.5 ns as aes-ctr) 740 cycles. The fold's step is a loop through a whole MD5 block, which
  island retiming stalls each beat for, so it runs at roughly one beat per 40 cycles: MD5's known throughput cliff
  (aspirational ISSUE 9), correct but slow.
- Not ported: `md5` (per beat) and `md5-stream-simple`; still body-only.

Step 5, CMS and bloom, done in simulation (2026-12-31). Both are per-beat scans that keep the length (one output beat
per input beat: the sketch so far, or whether the item was already present), not one result per packet as this plan
first said, so they port as aes-ctr did: headers through, the scan on the payload, the original's vectors.
- Each hashes its beat with MD5 rounds, about 185 ns unretimed, inside the scan's step: a loop, which island
  retiming would stall every beat for. The hashing now runs in a `map` ahead of the scan (`cms_hash`,
  `bloom_hash`, from the originals' own functions) and the step only updates the sketch or filter (0.8 and 4.3 ns).
  A one-item `buffer` between them registers the path from the hash's last stage into the step.
- `retimed` variations (new, 7.5 ns). The `map_stages` stall is worse here: the hash pipeline is about 40 cycles,
  so 3 frames of 10 beats took 127 cycles, 85 with one-item header buffers (only one frame can get ahead), and 49
  with 64-deep `buffer_ram`s on the header stages, the pipeline's latency and no more. The TODO above, for
  `map_stages` to buffer for itself, would size this from the latency.
- simengine, and Verilator: `retimed` under seeds none and 1 to 3, `unretimed` (simulation only) none and 1.

**Done when** the hook is gone and passthrough, crc32, aes-ctr and MD5 pass on the board as whole frames.

**Deferred: the cross-island timing gap** (found by stage 1's first build, `direct/aes-ctr/retimed`, which missed 10
ns by 1.4 ns). Island retiming fits each island to the clock as if its inputs came from registers, so a
combinational island feeding another island (`ctr_step` into `ctr_cipher`) makes a path nothing checks; the timing
report misses it too, treating calls as opaque. The model predicts the path (11.9 ns) close to Vivado (11.4 ns). The
author wants to rethink the retiming strategy as a whole first. Meanwhile the workaround is to retime tighter, so
each cipher stage leaves room for the step: `retimingClockPeriod=7.5` for `direct/aes-ctr/retimed`, made on the
FPGA machine (about 9.7 ns by the model, latency 3).

### Stage 3 — new applications the language can now express

These are new applications, not ports; each picked for what it proves:

- **MD5 over full-size packets, in lanes.** `split_lifecycles` across c lanes, each lane starting with a
  `buffer_ram` of about two packets, then the per-packet digest; `join_lifecycles` back in order. It proves
  `map_channels` / lane sharing and `buffer_ram` on the board, and it is the first application whose throughput is
  worth measuring at line rate, which needs the traffic generator at rate rather than `hw-test`'s one packet at a
  time.
  - Started as `direct/md5-stream-lanes` (2027-01-02), md5-stream with its payloads over 4 lanes, in simulation.
    `retimed` keeps one `md5_fold_step` for all four, so lane sharing works with the loop nested (the lane is
    `buffer_ram` then `per_packet`, which holds the `fold_with_last`). md5-stream's vectors, in Verilator: 740
    cycles for md5-stream, 219 here; each frame still takes a beat per ~41 cycles, but up to four go at once.
  - The lane buffers are what make it overlap. Without them it took 443 cycles: `split_lifecycles` holds the input
    until the current lane has taken a whole payload, and a lane takes a beat only on its turn, so one long payload
    held every frame behind it. With a 64-beat `buffer_ram` per lane (more than a full-size frame), the input is
    taken a beat per cycle.
  - The header stages use 64-deep `buffer_ram`s too, as CMS and bloom do, for the `map_stages` stall.
  - The step's slots are mostly idle: its period is max(c, L + 1) = 41, so 4 lanes use 4 of every 41 cycles. More
    lanes cost a buffer and a fold state each and no more step; 4 is for the first board run.
  - simengine, and Verilator: `retimed` under seeds none and 1 to 3, `unretimed` none and 1. Not yet on the board,
    and `hw-test` sends one packet at a time, so the board run checks correctness, not the gain.
- **An L4 load balancer** (applications.md #4): rewrite the destination IP and port from a hash of the 5-tuple, and
  patch the IPv4 checksum incrementally. Header-only and length-preserving, so it exercises the `seq` header path
  without a payload kernel.
- **Token-bucket policer and HyperLogLog** (#6, #7): state across the whole run (`scan` over `infinite`), with no
  payload work.
- Later, once the gaps close: the match-action classifier (needs a control plane, which GAPL lacks) and header
  rewriting that changes the header's own length (the rate-relationship gap).

## Open questions for the author

1. ~~**One subproject with a second NetFPGA project, or a new subproject?**~~ One subproject (decided 2026-12-18).
2. ~~**Must the wrapped applications stay buildable for the board?**~~ Yes, as the comparison baseline (agreed with
   the plan, 2026-12-18).
3. **The clock target for the board builds.** `clockPeriodNs` defaults to 10 ns, and the whole datapath runs on that
   clock, not just the kernel. Moving to 5 ns (the SUME reference design's 200 MHz) is what would make retiming
   visible on the board.
4. ~~**Stage 1 or straight to stage 2?**~~ Stage 1 first; it passed on the board (2026-12-30). Stage 1 is the smaller step and isolates the handshake from the header work. If
   the board setup is slow to iterate on, going straight to stage 2 saves one round of `packet_processor` changes.
