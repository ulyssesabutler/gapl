# The delay-model probe's Vivado run (see README.md): synthesise, place and route every probe at once, out of context,
# on the NetFPGA SUME's part, then report each probe's worst register-to-register path.
#
#   vivado -mode batch -source probe.tcl -tclargs DIR PERIOD_NS OUT
#
# DIR holds probes.v (marked), top.v and probes.txt; OUT gets one line per probe: name, requirement, slack,
# datapath delay (ns) and logic levels. The clock period a path needs is requirement - slack.

lassign $argv dir period out
set part xc7vx690tffg1761-3

read_verilog [list $dir/probes.v $dir/top.v]
set xdc $dir/clock-$period.xdc
set f [open $xdc w]
puts $f "create_clock -period $period -name clock \[get_ports clock\]"
puts $f "set_property HD.CLK_SRC BUFGCTRL_X0Y0 \[get_ports clock\]"
close $f
read_xdc -mode out_of_context $xdc

synth_design -mode out_of_context -top probes_top -part $part
opt_design
place_design
phys_opt_design
route_design

set results [open $out w]
foreach name [split [string trim [read [open $dir/probes.txt]]] "\n"] {
    set regs [get_cells -hierarchical -filter "NAME =~ u_$name/* && IS_SEQUENTIAL"]
    set path [get_timing_paths -setup -from $regs -to $regs -max_paths 1 -nworst 1]
    if {[llength $path] == 0} {
        puts "WARNING: no register-to-register path in $name"
        continue
    }
    puts $results [format "%s %s %s %s %s" $name [get_property REQUIREMENT $path] [get_property SLACK $path] \
        [get_property DATAPATH_DELAY $path] [get_property LOGIC_LEVELS $path]]
}
close $results

report_timing -from [get_cells -hierarchical -filter "NAME =~ u_p_identity/* && IS_SEQUENTIAL"] \
    -to [get_cells -hierarchical -filter "NAME =~ u_p_identity/* && IS_SEQUENTIAL"] -file $out.identity.rpt
report_utilization -file $out.utilization.rpt
