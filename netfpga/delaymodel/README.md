# The delay-model probe

Measures the delay model `netfpga/delay.yaml` on the NetFPGA SUME's part (Virtex-7 `xc7vx690tffg1761-3`). The design
behind it is `brainstorming/claude/timing-optimizations.md`, "the delay model, remeasured and composed per path".

## What it measures

`probe.py generate` writes one GAPL function per operator and size: each input through a register, the operator,
the result through a register. Sizes are operand widths 4-64 (multiply to 32), muxes of 2-256 inputs, demuxes of
2-256 outputs, priorities of 2-16 conditions, a three-operand add (fused by `--multi-operand-add`), the 1-bit logical
operators, and `p_identity`, a bare register-to-register path. `gapl --flatten none` compiles them as the compiler
emits them; `probe.py mark` keeps every flip-flop in the fabric (`dont_touch`), so a DSP cannot absorb a multiply's
registers and hide part of its path. `probe.tcl` synthesises, places and routes them all in one out-of-context run
and reports each probe's worst register-to-register path.

The clock period a path needs is its requirement less its slack - which counts clock-to-out, logic, nets, setup,
skew and uncertainty alike. So:

- `registerOverhead` is what `p_identity` needed: clock-to-out, one net, setup, skew and uncertainty.
- An operator's delay is what its probe needed less `registerOverhead`: its logic and one net. A chain of N operators
  then sums to clock-to-out, N times (logic + net), setup - one register overhead per path, as in the hardware.

Each value is the best over every run given to `probe.py yaml` - what Vivado achieves when it has to, since
timing-driven placement only works hard under a tight constraint (a 256-output demux: 7.9 ns at 10 ns, 4.6 at 2.5).

## Running it

```sh
cd netfpga/delaymodel
D=build; mkdir -p $D
python3 probe.py generate $D
printf 'addition:\n  default: 5\nmultiAddition:\n  default: 6\ndefault: 1\n' > $D/fuse.yaml   # lets the 3-operand add fuse
../../compiler/build/install/gapl/bin/gapl $D/probes.gapl --flatten none --multi-operand-add --delay-model $D/fuse.yaml -o $D/probes.v
python3 probe.py mark $D/probes.v
. /tools/Xilinx/Vivado/2020.1/settings64.sh
for p in 2.5 10; do (mkdir -p $D/run-$p && cd $D/run-$p && vivado -mode batch -nojournal -source ../../probe.tcl -tclargs .. $p ../results-$p.txt); done
python3 probe.py yaml ../delay.yaml MARGIN $D/results-*.txt
```

The committed model's runs are in `results/`, so it can be regenerated - say with another margin - without Vivado:
`python3 probe.py yaml ../delay.yaml 1.35 results/results-*.txt`.

Each run takes about three minutes and a few GB of memory.

## Calibrating the margin

A probe is placed alone, so its nets are as short as they get; in a real design routing is longer and congested
(80-90% of a critical path's delay on the SUME). `margin` makes up for it, once per path, and comes from real designs:
`calibrate.py wrap` puts a register on every port of a compiled kernel (an out-of-context run does not time paths to
ports), and `calibrate.tcl` places and routes it and reports the clock period its worst path needed. Compare that with
the timing report's critical path D (unretimed) or the retiming target (retimed): margin = (needed - registerOverhead)
/ D. Then check it: retime a kernel with the model to a target and confirm Vivado meets the target.

```sh
gapl ../src/aes/processor.gapl --retime ../delay.yaml --retiming-clock-period 4 -o $D/aes.v
python3 calibrate.py wrap $D/aes.v packet_body_processor $D/aes-wrap.v
(mkdir -p $D/cal && cd $D/cal && vivado -mode batch -nojournal -source ../../calibrate.tcl -tclargs ../aes.v ../aes-wrap.v 4 ../aes.txt)
```

`brainstorming/claude/timing-optimizations.md` records the calibration behind the committed margin.

## What it leaves out

- *Placement in a real design*: the margin, above.
- *What synthesis restructures.* A mux over literals (`lookup`, by selector bits) and a shift by a literal
  (`constantShift`) are measured as what they become; other operators on constants are priced as general ones, and
  `--propagate-constants` removes what it can first. Linear logic collapses far beyond any per-operator sum: Vivado
  maps CRC32's 288 chained XORs to 3 LUT levels (2.1 ns) where the model sums tens of ns (todo.md, "Collapse linear
  (XOR) logic before retiming"). The model is pessimistic there, never optimistic.
- *Sizes past the last measured*: priced as the largest measured (a 128-bit add as a 64-bit one).
