/* PACKET PROCESSOR (gapl_direct)
 * ==============================
 * Between the switch's output port lookup and its output queues: the GAPL kernel, and nothing else (2e, stage 2;
 * brainstorming/claude/netfpga-integration.md). Every beat of every frame, headers and tuser included, goes through
 * the kernel, frames back to back: the kernel is @ready_valid, so it takes back-pressure itself, and there is no
 * mutual exclusion, beat counting or bypass of the header beats as in stage 1 (or in gapl_wrapped's
 * packet_processor). The kernel must pass beat 0's tuser on: the output queues route by its destination-port bits.
 */
module packet_processor
#(
    parameter TDATA_WIDTH             = 256,
    parameter TUSER_WIDTH             = 128,

    localparam TKEEP_WIDTH            = TDATA_WIDTH / 8
)
(
    // Global Ports
    input  wire                axis_aclk,
    input  wire                axis_resetn,

    // Module input
    input  wire [TDATA_WIDTH - 1:0] packet_in_axis_tdata,
    input  wire [TKEEP_WIDTH - 1:0] packet_in_axis_tkeep,
    input  wire [TUSER_WIDTH - 1:0] packet_in_axis_tuser,
    input  wire                     packet_in_axis_tvalid,
    output wire                     packet_in_axis_tready,
    input  wire                     packet_in_axis_tlast,

    // Module output
    output wire [TDATA_WIDTH - 1:0] packet_out_axis_tdata,
    output wire [TKEEP_WIDTH - 1:0] packet_out_axis_tkeep,
    output wire [TUSER_WIDTH - 1:0] packet_out_axis_tuser,
    output wire                     packet_out_axis_tvalid,
    input  wire                     packet_out_axis_tready,
    output wire                     packet_out_axis_tlast
);

    // GAPL: instantiates the gapl_stream_kernel IP (lib/hw/contrib/cores/gapl_stream_kernel_v1_0_0/), not the
    // raw gapl_stream_wrapper module directly - create_ip's -module_name can't reuse "gapl_stream_wrapper" since
    // that's already the packaged IP's own internal top-level module name (Vivado rejects it as
    // reserved). See create_project.tcl's create_ip call for this IP.
    //
    // No #(.TDATA_WIDTH(...)) override here: packaged Vivado IPs aren't meant to be instantiated
    // with Verilog-style parameter overrides in RTL (the auto-generated stub doesn't even declare
    // a parameter list). IP parameter values are configured on the .xci itself instead. Moot here anyway -
    // TDATA_WIDTH is 256 and TUSER_WIDTH 128 everywhere in this design, the IP's packaged defaults.
    gapl_kernel_ip gapl
    (
        .axis_aclk(axis_aclk),
        .axis_resetn(axis_resetn),

        .packet_in_axis_tdata(packet_in_axis_tdata),
        .packet_in_axis_tkeep(packet_in_axis_tkeep),
        .packet_in_axis_tuser(packet_in_axis_tuser),
        .packet_in_axis_tvalid(packet_in_axis_tvalid),
        .packet_in_axis_tready(packet_in_axis_tready),
        .packet_in_axis_tlast(packet_in_axis_tlast),

        .packet_out_axis_tdata(packet_out_axis_tdata),
        .packet_out_axis_tkeep(packet_out_axis_tkeep),
        .packet_out_axis_tuser(packet_out_axis_tuser),
        .packet_out_axis_tvalid(packet_out_axis_tvalid),
        .packet_out_axis_tready(packet_out_axis_tready),
        .packet_out_axis_tlast(packet_out_axis_tlast)
    );

endmodule
