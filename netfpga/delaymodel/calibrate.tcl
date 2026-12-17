# Calibrating the delay model (README.md): place and route a real design, wrapped by calibrate.py, out of context on
# the SUME's part, and report the clock period its worst path needed.
#
#   vivado -mode batch -source calibrate.tcl -tclargs DESIGN.v WRAPPER.v PERIOD_NS OUT
#
# OUT gets: needed period (requirement - slack), datapath delay, logic delay, net delay, logic levels (ns).

lassign $argv design wrapper period out
set part xc7vx690tffg1761-3

read_verilog [list $design $wrapper]
set xdc [file rootname $out].xdc
set f [open $xdc w]
puts $f "create_clock -period $period -name clock \[get_ports clock\]"
puts $f "set_property HD.CLK_SRC BUFGCTRL_X0Y0 \[get_ports clock\]"
close $f
read_xdc -mode out_of_context $xdc

synth_design -mode out_of_context -top calibrate_top -part $part
opt_design
place_design
phys_opt_design
route_design

set path [get_timing_paths -setup -max_paths 1 -nworst 1]
proc property {name path} { if {[catch {get_property $name $path} value]} { return "?" } else { return $value } }
set f [open $out w]
puts $f [format "%.3f %s %s %s %s" [expr {[get_property REQUIREMENT $path] - [get_property SLACK $path]}] \
    [property DATAPATH_DELAY $path] [property DATAPATH_LOGIC_DELAY $path] \
    [property DATAPATH_NET_DELAY $path] [property LOGIC_LEVELS $path]]
close $f
puts "properties: [list_property $path]"
report_timing -max_paths 1 -file $out.rpt
report_utilization -file $out.utilization.rpt
