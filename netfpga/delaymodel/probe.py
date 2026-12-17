#!/usr/bin/env python3
"""The delay-model probe (brainstorming/claude/timing-optimizations.md, "the delay model, remeasured and composed per
path"). See README.md here for the method and how to run it.

  probe.py generate DIR          writes DIR/probes.gapl and DIR/top.v (the Verilog top instantiating every probe)
  probe.py mark DIR/probes.v     marks the compiled probes' flip-flops dont_touch, in place
  probe.py yaml OUT MARGIN RESULTS...  writes the delay model OUT from Vivado result files, with MARGIN (README.md)
"""
import math
import random
import re
import sys

WIDTHS = [4, 8, 16, 32, 64]
COUNTS = [2, 4, 16, 64, 256]           # mux inputs, demux outputs
PRIORITIES = [2, 4, 8, 16]             # priority conditions
LOOKUPS = [2, 4, 6, 8]                 # selector bits of a mux over literals (a lookup table)

# GAPL primitive -> the delay model's key
BINARY = {"add": "addition", "subtract": "subtraction", "multiply": "multiplication",
          "left_shift": "leftShift", "right_shift": "rightShift"}
COMPARISONS = {"equals": "equals", "not_equals": "notEquals", "less_than": "lessThan",
               "greater_than": "greaterThan", "less_than_equals": "lessThanEquals",
               "greater_than_equals": "greaterThanEquals"}
BITWISE = {"bitwise_and": "bitwiseAnd", "bitwise_or": "bitwiseOr", "bitwise_xor": "bitwiseXor"}
LOGICAL = {"and": "logicalAnd", "or": "logicalOr"}


class Probe:
    """One GAPL function: every input through a register, the operator, the result through a register."""

    def __init__(self, name, key, size, inputs, output, body):
        self.name, self.key, self.size = name, key, size
        self.inputs = inputs          # [(port, gapl type, bits, or [(Verilog port, bits)] for a record's fields)]
        self.output = output          # (gapl type, bits)
        self.body = body              # GAPL from the registered inputs r_<port> to `result`

    def gapl(self):
        ports = ", ".join(f"{p}: {t}" for p, t, _ in self.inputs)
        lines = [f"function {self.name}() {ports} => o: {self.output[0]} {{"]
        for p, t, _ in self.inputs:
            lines.append(f"    {p} => register({t}) => declare r_{p}: {t};")
        lines.append(f"    {self.body} => declare result: {self.output[0]};")
        lines.append(f"    result => register({self.output[0]}) => o;")
        lines.append("}")
        return "\n".join(lines)


def probes():
    out = [Probe("p_identity", None, 1, [("a", "wire[8]", 8)], ("wire[8]", 8), "r_a")]
    for w in WIDTHS:
        ab = [("a", f"wire[{w}]", w), ("b", f"wire[{w}]", w)]
        for op, key in BINARY.items():
            if op == "multiply" and w > 32:
                continue
            out.append(Probe(f"p_{op}_{w}", key, w, ab, (f"wire[{w}]", w), f"r_a, r_b => {op}({w})"))
        for op, key in COMPARISONS.items():
            out.append(Probe(f"p_{op}_{w}", key, w, ab, ("wire", 1), f"r_a, r_b => {op}({w})"))
        # (a + b) + c, fused into one three-operand add by --multi-operand-add
        out.append(Probe(f"p_multi_add_{w}", "multiAddition", w, ab + [("c", f"wire[{w}]", w)], (f"wire[{w}]", w),
                         f"r_a, r_b => add({w}) => declare s: wire[{w}];\n    s, r_c => add({w})"))
    for w in [8, 32]:
        ab = [("a", f"wire[{w}]", w), ("b", f"wire[{w}]", w)]
        for op, key in BITWISE.items():
            out.append(Probe(f"p_{op}_{w}", key, w, ab, (f"wire[{w}]", w), f"r_a, r_b => {op}({w})"))
        out.append(Probe(f"p_bitwise_not_{w}", "bitwiseNot", w, ab[:1], (f"wire[{w}]", w), f"r_a => bitwise_not({w})"))
    for op, key in LOGICAL.items():
        out.append(Probe(f"p_{op}", key, 1, [("a", "wire", 1), ("b", "wire", 1)], ("wire", 1), f"r_a, r_b => {op}()"))
    out.append(Probe("p_not", "logicalNot", 1, [("a", "wire", 1)], ("wire", 1), "r_a => not()"))
    for n in COUNTS:
        s = max(1, math.ceil(math.log2(n)))
        out.append(Probe(f"p_mux_{n}", "mux", n, [("s", f"wire[{s}]", s), ("i", f"wire[8][{n}]", 8 * n)],
                         ("wire[8]", 8), f"r_s, r_i => mux(wire[8], {n}, {s})"))
        out.append(Probe(f"p_demux_{n}", "demux", n, [("s", f"wire[{s}]", s), ("i", "wire[8]", 8)],
                         (f"wire[8][{n}]", 8 * n), f"r_s, r_i => demux(wire[8], {n}, {s})"))
    table = random.Random(5381)
    for s in LOOKUPS:
        n = 2 ** s
        literals = "\n    ".join(f"literal(8, {table.randrange(256)}) => table[{k}];" for k in range(n))
        out.append(Probe(f"p_lookup_{s}", "lookup", s, [("s", f"wire[{s}]", s)], ("wire[8]", 8),
                         f"declare table: wire[8][{n}];\n    {literals}\n    r_s, table => mux(wire[8], {n}, {s})"))
    for w in [8, 32]:
        for op in ["left_shift", "right_shift"]:
            out.append(Probe(f"p_constant_{op}_{w}", "constantShift", w, [("a", f"wire[{w}]", w)], (f"wire[{w}]", w),
                             f"r_a, literal({w}, 3) => {op}({w})"))
    for n in PRIORITIES:
        out.append(Probe(f"p_priority_{n}", "priority", n,
                         [("c", f"conditional(wire[8])[{n}]", [("c$condition", n), ("c$value", 8 * n)]),
                          ("d", "wire[8]", 8)],
                         ("wire[8]", 8), f"r_c, r_d => priority(wire[8], {n})"))
    return out


def top(ps):
    ports, body = ["input wire clock", "input wire reset", "input wire enable"], []
    for p in ps:
        conns = [".clock(clock)", ".reset(reset)", ".enable(enable)"]
        for port, _, bits in p.inputs:
            for verilog, width in (bits if isinstance(bits, list) else [(port, bits)]):
                wire = f"{p.name}_{verilog.replace('$', '_')}"
                ports.append(f"input wire [{width - 1}:0] {wire}")
                conns.append(f".{verilog}({wire})")
        ports.append(f"output wire [{p.output[1] - 1}:0] {p.name}_o")
        conns.append(f".o({p.name}_o)")
        body.append(f"    {p.name} u_{p.name} ({', '.join(conns)});")
    return "module probes_top (\n    " + ",\n    ".join(ports) + "\n);\n" + "\n".join(body) + "\nendmodule\n"


def generate(directory):
    ps = probes()
    with open(f"{directory}/probes.gapl", "w") as f:
        f.write("// Generated by netfpga/delaymodel/probe.py - one function per operator and size.\n\n")
        f.write("\n\n".join(p.gapl() for p in ps) + "\n")
    with open(f"{directory}/top.v", "w") as f:
        f.write(top(ps))
    with open(f"{directory}/probes.txt", "w") as f:
        f.write("\n".join(p.name for p in ps) + "\n")


def mark(path):
    """Keep every flip-flop a fabric flip-flop: a DSP would otherwise absorb a multiply's registers."""
    text = open(path).read()
    text = re.sub(r"^(\s*)reg (\[[^\]]*\] )?(\S*\$next\$input_register;)", r'\1(* dont_touch = "true" *) reg \2\3',
                  text, flags=re.M)
    open(path, "w").write(text)


def needed(results):
    """probe -> the clock period (ps) its register-to-register path needed, the best of every run: what Vivado achieves
    when it has to. Under a loose constraint it places lazily (a 256-output demux: 7.9 ns at 10, 4.6 at 2.5)."""
    best = {}
    for path in results:
        for line in open(path):
            name, requirement, slack = line.split()[:3]
            ps = round((float(requirement) - float(slack)) * 1000)
            best[name] = min(best.get(name, ps), ps)
    return best


def ns(ps):
    return f"{ps / 1000:.3f}".rstrip("0").rstrip(".") if ps else "0"


def yaml(out, margin, results):
    period = needed(results)
    overhead = period.pop("p_identity")
    by_key = {}
    for p in probes():
        if p.key is not None and p.name in period:
            by_key.setdefault(p.key, []).append((p.size, max(0, period[p.name] - overhead)))
    lines = [
        "# GAPL delay model for the NetFPGA SUME (Virtex-7 xc7vx690t-3), generated by netfpga/delaymodel/probe.py from",
        "# out-of-context place-and-route runs of its probes - see netfpga/delaymodel/README.md. Do not edit by hand.",
        "#",
        "# Each operator's delay is the clock period its probe needed (register, operator, register) less what a bare",
        "# register-to-register path needed: its logic and one net. That bare path is `registerOverhead` (clock-to-out,",
        "# one net, setup, clock skew and uncertainty), paid once per path. A size is the operand width; for a mux its",
        "# inputs, a demux its outputs, a priority its conditions. `lookup` is a mux whose data inputs are all literals",
        "# (a lookup table), by selector bits; `constantShift` a shift by a literal amount (wiring). A slice's value is",
        "# its largest size's, and never below a smaller size's; `default` (beyond the last slice) is the largest size",
        "# measured. Values are the best over every run; `margin` comes from calibrating against real designs",
        "# (README.md, \"Calibrating the margin\"; brainstorming/claude/timing-optimizations.md records it).",
        "",
        f"registerOverhead: {ns(overhead)}",
        f"margin: {margin}",
        "",
    ]
    for key, points in by_key.items():
        merged = {}                                         # several probes of one size (left and right shifts): the worst
        for size, delay in points:
            merged[size] = max(merged.get(size, 0), delay)
        points = sorted(merged.items())
        lines.append(f"{key}:")
        if len(points) == 1:
            lines.append(f"  default: {ns(points[0][1])}")
        else:
            lines.append("  widths:")
            low, running = 1, 0
            for size, delay in points[:-1]:
                running = max(running, delay)
                lines += [f"    - index: {low}", f"      until: {size + 1}", f"      delay: {ns(running)}"]
                low = size + 1
            lines.append(f"  default: {ns(max(running, points[-1][1]))}")
        lines.append("")
    lines += ["# Wiring, and constants", "literal:", "  default: 0", "", "default: 0", ""]
    open(out, "w").write("\n".join(lines))


if __name__ == "__main__":
    command, *args = sys.argv[1:]
    {"generate": lambda: generate(*args), "mark": lambda: mark(*args),
     "yaml": lambda: yaml(args[0], args[1], args[2:])}[command]()
