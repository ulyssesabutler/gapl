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

- `packet_processor` in `gapl_direct` shrinks to the kernel. There is no beat counting and no padder, and `hw-test`
  sends ordinary UDP packets of any length.
- **The kernel's beat carries `tuser`:** `axi_beat { data; keep; user: wire[128] }`. NetFPGA's metadata
  (length, source and destination ports) lives on the first beat, so it is just a field of the first header stage's
  view. No "value held alongside a stream" is needed. A kernel that changes a packet's length updates the length in
  `tuser` as well as in the IPv4 and UDP headers.
- **The headers become a `seq`:** Ethernet, IPv4 (IHL = 5) and UDP as views in the prelude, the body a `stream`. Two
  facts make this work:
  - The body starts at byte 42, partway into beat 1, so a kernel that works on the payload realigns it with
    `drop_front` / `realign`, which exist now.
  - A kernel whose output length is known from the input header alone can write the new header before the body:
    MD5 always gives 16 bytes, and AES-CTR keeps the length. The IPv4 checksum is recomputed from the header (or
    patched, RFC 1624). The UDP checksum is set to 0, which IPv4 allows.
- **Applications:**
  - `layer2-crc32` and `layer2-aes-ctr` again, now length-correct by construction;
  - then `layer2-md5` and `layer2-md5-stream`: their output is shorter, and the header says so;
  - then CMS and bloom: one result beat per packet.
- **Test vectors become whole frames,** generated by a script from the existing payload vectors: headers built the
  same way `hw-test` builds them, so simulation and board agree. `test.properties` keeps payloads; the build expands
  them.
- **Done when** the padder and the hook are gone, and stage 1's two applications plus MD5 pass on the board with
  unpadded packets.

### Stage 3 — new applications the language can now express

These are new applications, not ports; each picked for what it proves:

- **MD5 over full-size packets, in lanes.** `split_lifecycles` across c lanes, each lane starting with a
  `buffer_ram` of about two packets, then the per-packet digest; `join_lifecycles` back in order. It proves
  `map_channels` / lane sharing and `buffer_ram` on the board, and it is the first application whose throughput is
  worth measuring at line rate, which needs the traffic generator at rate rather than `hw-test`'s one packet at a
  time.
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
4. **Stage 1 or straight to stage 2?** Stage 1 is the smaller step and isolates the handshake from the header work. If
   the board setup is slow to iterate on, going straight to stage 2 saves one round of `packet_processor` changes.
