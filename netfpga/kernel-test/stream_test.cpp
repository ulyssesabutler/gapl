// Verilator harness for the direct kernels (netfpga/kernels/direct/): a @ready_valid packet_body_processor whose
// handshake ports go straight onto the AXI-Stream bus (project gapl_direct). test.cpp is the wrapped kernels'.
//
// What differs from test.cpp, as on the bus:
// - the ports are i$data / i$keep with i$$valid, i$$last, i$$ready, and o$data / o$keep with o$$valid, o$$last,
//   o$$ready;
// - a packet is laid out as the bus delivers it: 32 bytes a beat from the front, byte k of a beat in data bits 8k to
//   8k + 7, keep's low bits set for the bytes present, a short beat last (sim-kernel-test --bus-order);
// - every packet goes through one instance, back to back, reset once at the start, as in hardware;
// - with -s <seed>, the input offers its next beat only some cycles (holding it, once offered, until taken) and the
//   output's ready is random, a beat counting only when valid and ready are both high.
//
// Same -i / -o vectors and the same check as test.cpp, including its padding of a packet that comes out short.

#include "Vpacket_body_processor.h"
#include "util/options.h"
#include "util/hex.h"
#include <verilated.h>
#include <verilated_vcd_c.h>

#include <array>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <random>
#include <sstream>
#include <string>
#include <vector>

using Wire256 = std::array<uint32_t, 8>;

struct Beat {
    Wire256  data{};
    uint32_t keep = 0;
    bool     last = false;
};

static VerilatedVcdC* waveform = nullptr;
static vluint64_t sim_time = 0;
double sc_time_stamp() { return sim_time; }

static constexpr size_t kBeatBytes = 32;

std::vector<Beat> hex_to_bus_beats(const std::string& hex)
{
    const std::vector<uint8_t> bytes = string_to_hex(hex);
    std::vector<Beat> beats;
    for (size_t offset = 0; offset < bytes.size(); offset += kBeatBytes) {
        const size_t count = std::min(kBeatBytes, bytes.size() - offset);
        Beat beat;
        for (size_t k = 0; k < count; ++k)
            beat.data[k / 4] |= static_cast<uint32_t>(bytes[offset + k]) << (8 * (k % 4));
        beat.keep = count == kBeatBytes ? 0xFFFFFFFFu : (1u << count) - 1u;
        beat.last = offset + count == bytes.size();
        beats.push_back(beat);
    }
    return beats;
}

// A beat's 32 bytes in wire order, byte 0 first.
std::string bus_data_to_string(const Wire256& data)
{
    std::ostringstream out;
    for (size_t k = 0; k < kBeatBytes; ++k)
        out << std::hex << std::setw(2) << std::setfill('0') << ((data[k / 4] >> (8 * (k % 4))) & 0xFF);
    return out.str();
}

static void print_beat(const char* what, size_t packet, size_t index, size_t cycle, const Beat& beat)
{
    std::cout << "Packet " << packet << ' ' << what << " beat " << index << ":\n"
              << "  Clock Cycle: " << cycle << '\n'
              << "  Data:        " << bus_data_to_string(beat.data) << '\n'
              << "  Keep:        " << std::hex << beat.keep << std::dec << '\n'
              << "  Last:        " << (beat.last ? "true" : "false") << std::endl;
}

// Settle the combinational outputs for the inputs just driven, without a clock edge.
static void settle(Vpacket_body_processor* top)
{
    top->eval();
}

static void tick(Vpacket_body_processor* top)
{
    top->clock = 1;
    top->eval();
    if (waveform) waveform->dump(sim_time);
    ++sim_time;

    top->clock = 0;
    top->eval();
    if (waveform) waveform->dump(sim_time);
    ++sim_time;
}

static void drive(Vpacket_body_processor* top, const Beat* beat, bool output_ready)
{
    for (int w = 0; w < 8; ++w) top->i__024data[w] = beat ? beat->data[w] : 0;
    top->i__024keep = beat ? beat->keep : 0;
    top->i__024__024valid = beat != nullptr;
    top->i__024__024last = beat ? beat->last : false;
    top->o__024__024ready = output_ready;
}

static Beat read_output(Vpacket_body_processor* top)
{
    Beat beat;
    for (int w = 0; w < 8; ++w) beat.data[w] = top->o__024data[w];
    beat.keep = top->o__024keep;
    beat.last = top->o__024__024last;
    return beat;
}

std::vector<std::vector<Beat>> simulate(
    Vpacket_body_processor* top,
    const std::vector<std::vector<Beat>>& packets,
    int seed,
    size_t max_idle_cycles = 1000
) {
    std::mt19937 random(seed < 0 ? 0 : static_cast<unsigned>(seed));
    std::uniform_real_distribution<double> uniform(0.0, 1.0);
    const bool traffic = seed >= 0;

    struct Input { size_t packet, index; const Beat* beat; };
    std::vector<Input> inputs;
    for (size_t p = 0; p < packets.size(); ++p)
        for (size_t k = 0; k < packets[p].size(); ++k) inputs.push_back({p, k, &packets[p][k]});

    top->enable = 1;
    top->reset = 1;
    drive(top, nullptr, false);
    tick(top);
    tick(top);
    top->reset = 0;

    std::vector<std::vector<Beat>> outputs(1);
    size_t next = 0, cycle = 0, idle_left = max_idle_cycles;
    bool offering = false;

    while (outputs.size() <= packets.size() && idle_left > 0) {
        if (!offering) offering = !traffic || uniform(random) < 0.7;
        const Input* driven = next < inputs.size() && offering ? &inputs[next] : nullptr;
        const bool output_ready = !traffic || uniform(random) < 0.6;

        drive(top, driven ? driven->beat : nullptr, output_ready);
        settle(top);
        const bool taken = driven && top->i__024__024ready;
        const bool emitted = top->o__024__024valid && output_ready;
        const Beat out = read_output(top);

        tick(top);
        ++cycle;

        if (taken) {
            print_beat("Input", driven->packet, driven->index, cycle, *driven->beat);
            ++next;
            offering = false;
        }
        if (emitted) {
            print_beat("Output", outputs.size() - 1, outputs.back().size(), cycle, out);
            outputs.back().push_back(out);
            if (out.last) outputs.emplace_back();
            idle_left = max_idle_cycles;
        } else if (next >= inputs.size()) {
            --idle_left;
        }
    }

    outputs.pop_back();
    if (outputs.size() < packets.size()) {
        std::cerr << "simulate: timeout waiting for the last output beat of packet " << outputs.size() << " after "
                  << max_idle_cycles << " idle cycles (cycle " << cycle << ")" << std::endl;
        std::exit(EXIT_FAILURE);
    }
    std::cout << "Finished simulation after " << cycle << " clock cycles" << std::endl;
    return outputs;
}

// As test.cpp's check_simulation_success: a packet that comes out short is padded with zero beats, keep all ones, its
// last moved to the end, so a kernel that emits one result beat per packet meets the original vectors.
bool check(const std::vector<std::vector<Beat>>& expected, std::vector<std::vector<Beat>> actual)
{
    bool success = true;
    for (size_t p = 0; p < expected.size(); ++p) {
        auto& out = actual[p];
        if (out.size() < expected[p].size()) {
            for (auto& beat : out) beat.last = false;
            Beat pad;
            pad.keep = 0xFFFFFFFFu;
            out.resize(expected[p].size(), pad);
            out.back().last = true;
        }
        if (out.size() != expected[p].size()) {
            std::cerr << "Test Error: packet " << p << " beat-count mismatch\n"
                      << "  Expected beats: " << expected[p].size() << '\n'
                      << "  Actual beats:   " << out.size() << std::endl;
            success = false;
            continue;
        }
        for (size_t i = 0; i < out.size(); ++i) {
            const Beat& exp = expected[p][i];
            const Beat& act = out[i];
            if (exp.data == act.data && exp.keep == act.keep && exp.last == act.last) {
                std::cerr << "Test Success: match at packet " << p << ", output " << i << '\n'
                          << "  Data: " << bus_data_to_string(act.data) << std::endl;
            } else {
                std::cerr << "Test Error: mismatch at packet " << p << ", output " << i << '\n'
                          << "  Expected data: " << bus_data_to_string(exp.data) << '\n'
                          << "  Actual data:   " << bus_data_to_string(act.data) << '\n'
                          << "  Expected keep: " << std::hex << exp.keep << std::dec << '\n'
                          << "  Actual keep:   " << std::hex << act.keep << std::dec << '\n'
                          << "  Expected last: " << (exp.last ? "true" : "false") << '\n'
                          << "  Actual last:   " << (act.last ? "true" : "false") << std::endl;
                success = false;
            }
        }
    }
    return success;
}

int main(int argc, char** argv)
{
    Verilated::commandArgs(argc, argv);
    options opts = get_options(argc, argv);
    std::cout << "Using parameters..." << std::endl;
    print_options(opts);
    std::cout << "  Beats:                   as on the bus, every packet back to back" << std::endl;

    if (opts.inputs.size() != opts.expected_outputs.size()) {
        std::cerr << "every -i needs one -o" << std::endl;
        return 1;
    }

    auto* top = new Vpacket_body_processor();
    if (!opts.waveform_path.empty()) {
        Verilated::traceEverOn(true);
        waveform = new VerilatedVcdC;
        top->trace(waveform, 99);
        waveform->open(opts.waveform_path.c_str());
    }

    std::vector<std::vector<Beat>> inputs, expected;
    for (const auto& hex : opts.inputs) inputs.push_back(hex_to_bus_beats(hex));
    for (const auto& hex : opts.expected_outputs) expected.push_back(hex_to_bus_beats(hex));

    const auto outputs = simulate(top, inputs, opts.seed);
    top->final();
    if (waveform) {
        waveform->close();
        delete waveform;
    }
    delete top;

    return check(expected, outputs) ? 0 : 1;
}
