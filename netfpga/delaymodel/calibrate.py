#!/usr/bin/env python3
"""Calibrating the delay model against a real design (README.md, "Calibrating the margin").

  calibrate.py wrap DESIGN.v TOP OUT.v   writes OUT.v: module calibrate_top, TOP with a register on every port, so
                                         an out-of-context run times the paths into and out of it as the model does
"""
import re
import sys


def wrap(design, top, out):
    text = open(design).read()
    match = re.search(r"^module " + re.escape(top) + r"\s*\((.*?)\);", text, re.M | re.S)
    if not match:
        sys.exit(f"no module {top} in {design}")
    ports = re.findall(r"(input|output) wire (?:\[(\d+):0\] )?(\S+?),?\s*$", match.group(1), re.M)
    lines = ["module calibrate_top (", "    input wire clock,"]
    regs, conns = [], []
    inner = [(d, int(h) + 1 if h else 1, n) for d, h, n in ports if n not in ("clock", "reset", "enable")]
    for direction, bits, name in inner:
        safe = name.replace("$", "_")
        lines.append(f"    {direction} wire [{bits - 1}:0] p_{safe},")
        regs.append(f"    (* dont_touch = \"true\" *) reg [{bits - 1}:0] r_{safe};")
        if direction == "input":
            regs.append(f"    always @(posedge clock) r_{safe} <= p_{safe};")
            conns.append(f".{name}(r_{safe})")
        else:
            regs.append(f"    wire [{bits - 1}:0] w_{safe};")
            regs.append(f"    always @(posedge clock) r_{safe} <= w_{safe};")
            regs.append(f"    assign p_{safe} = r_{safe};")
            conns.append(f".{name}(w_{safe})")
    lines[-1] = lines[-1].rstrip(",")
    lines.append(");")
    lines += regs
    lines.append(f"    {top} u_top (.clock(clock), .reset(1'b0), .enable(1'b1), {', '.join(conns)});")
    lines.append("endmodule")
    open(out, "w").write("\n".join(lines) + "\n")


if __name__ == "__main__":
    command, *args = sys.argv[1:]
    {"wrap": lambda: wrap(*args)}[command]()
