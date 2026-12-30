/* GAPL STREAM WRAPPER
 * ===================
 * The direct kernels' boundary (netfpga/kernels/direct/): AXI-Stream names on the outside, the compiled @ready_valid
 * kernel's ports on the inside, and nothing else. Unlike gapl_wrapped's gapl_wrapper.v there is no padder, mutual
 * exclusion, controller or byte reversal: the kernel takes back-pressure itself (o$$ready), never needs freezing, and
 * reads the bus's byte order through its prelude (netfpga/kernels/prelude/beat.gapl).
 *
 * The kernel takes every beat of every frame, headers included, with tuser (2e, stage 2: the prelude's bus_beat has
 * data, keep and user). It must be stream to stream, `infinite(stream(bus_beat)) => infinite(stream(bus_beat))`, so
 * that it has i$$last and o$$last. The kernel's top is still called packet_body_processor, a name from when it saw
 * only the body.
 *
 * Packaged, with the kernel, as the gapl_stream_kernel IP (lib/hw/contrib/cores/gapl_stream_kernel_v1_0_0/), whose
 * instance packet_processor.v calls gapl_kernel_ip.
 */
module gapl_stream_wrapper
#(
    parameter TDATA_WIDTH = 256,
    parameter TUSER_WIDTH = 128,
    // A parameter, not a localparam: Vivado's IP packager leaves localparams out of its port-width model (see
    // gapl_wrapped's gapl_wrapper.v).
    parameter TKEEP_WIDTH = TDATA_WIDTH / 8
) (
    // Global Ports
    input  wire                     axis_aclk,
    input  wire                     axis_resetn,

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

    packet_body_processor gapl_processor
    (
        .clock(axis_aclk),
        .reset(!axis_resetn),
        .enable(1'b1),

        .i$data(packet_in_axis_tdata),
        .i$keep(packet_in_axis_tkeep),
        .i$user(packet_in_axis_tuser),
        .i$$valid(packet_in_axis_tvalid),
        .i$$last(packet_in_axis_tlast),
        .i$$ready(packet_in_axis_tready),

        .o$data(packet_out_axis_tdata),
        .o$keep(packet_out_axis_tkeep),
        .o$user(packet_out_axis_tuser),
        .o$$valid(packet_out_axis_tvalid),
        .o$$last(packet_out_axis_tlast),
        .o$$ready(packet_out_axis_tready)
    );

endmodule
