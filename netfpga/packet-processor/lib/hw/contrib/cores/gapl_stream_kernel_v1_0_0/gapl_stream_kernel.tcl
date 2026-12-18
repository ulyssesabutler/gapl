# GAPL stream kernel IP packaging script
#
# Packages gapl_stream_wrapper.v (the direct kernels' AXI-Stream boundary, which only renames ports - see
# projects/gapl_direct/hw/hdl/gapl_stream_wrapper.v) together with the currently installed GAPLprocessor.v as one
# Vivado IP-XACT core. The direct project's counterpart of gapl_kernel_v1_0_0/gapl_kernel.tcl, and instantiated the
# same way (synthesis checkpoint left enabled, see that file), but self-contained: the wrapper uses no utility
# modules and no subcores.

set design     gapl_stream_kernel
set top        gapl_stream_wrapper
set device     xc7vx690t-3-ffg1761
set proj_dir   ./ip_proj
set ip_version 1.00
set lib_name   GAPL

create_project -name ${design} -force -dir "./${proj_dir}" -part ${device} -ip
set_property source_mgmt_mode All [current_project]
set_property top ${top} [current_fileset]
set_property ip_repo_paths $::env(SUME_FOLDER)/lib/hw/ [current_fileset]
puts "Creating GAPL Stream Kernel IP"

update_ip_catalog

read_verilog "./hdl/GAPLprocessor.v"
read_verilog "./hdl/gapl_stream_wrapper.v"
update_compile_order -fileset sources_1
update_compile_order -fileset sim_1

ipx::package_project
set_property name ${design} [ipx::current_core]
set_property library ${lib_name} [ipx::current_core]
set_property vendor_display_name {GAPL} [ipx::current_core]
set_property vendor {GAPL} [ipx::current_core]
set_property supported_families {{virtex7} {Production}} [ipx::current_core]
set_property taxonomy {{/GAPL}} [ipx::current_core]
set_property version ${ip_version} [ipx::current_core]
set_property display_name ${design} [ipx::current_core]
set_property description {Compiled @ready_valid GAPL kernel, its ports renamed to AXI-Stream} [ipx::current_core]

ipx::infer_user_parameters [ipx::current_core]

ipx::check_integrity [ipx::current_core]
ipx::save_core [ipx::current_core]
update_ip_catalog
close_project

file delete -force ${proj_dir}
