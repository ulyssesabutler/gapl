#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <vector>

// Layer 2's 3e exit test: split -> transform -> recombine (see test.gapl). Frames of 3 to 6 beats, each last beat
// holding a random number of bytes, arrive with random gaps; the output sees random ready. Each frame must come back
// the same shape - same beats, same keep, last in the same place - with every lane from byte 42 on XORed with its
// keystream byte: payload beat j is XORed with a 32-bit state repeated across it, starting at 12345 each frame and
// stepping by 0x9E3779B9. Verilator encodes '$' as __024 and carries a 256-bit port as eight 32-bit words.

static vluint64_t sim_time = 0;
double sc_time_stamp() { return sim_time; }

static void tick(Vtest* top) {
    top->clock = 0;
    top->eval();
    ++sim_time;
    top->clock = 1;
    top->eval();
    ++sim_time;
}

struct Beat {
    std::vector<int> bytes;
    std::vector<int> keep;
    bool last;
    bool operator==(const Beat& o) const { return bytes == o.bytes && keep == o.keep && last == o.last; }
};

static int keystreamByte(int payloadLane) {
    uint32_t state = 12345u + (uint32_t) (payloadLane / 32) * 0x9E3779B9u;
    return (state >> (8 * (payloadLane % 4))) & 0xFF;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::bernoulli_distribution offer(0.7), ready(0.6);

    std::vector<Beat> beats, expected;
    for (int f = 0; f < 12; ++f) {
        int length = 3 + (int) (rng() % 4), valid = 1 + (int) (rng() % 32);
        for (int k = 0; k < length; ++k) {
            Beat b{{}, {}, k == length - 1}, e{{}, {}, k == length - 1};
            for (int l = 0; l < 32; ++l) {
                int byte = (int) (rng() % 256), lane = 32 * k + l;
                b.bytes.push_back(byte);
                b.keep.push_back(k < length - 1 || l < valid);
                e.bytes.push_back(lane < 42 ? byte : byte ^ keystreamByte(lane - 42));
                e.keep.push_back(b.keep.back());
            }
            beats.push_back(b);
            expected.push_back(e);
        }
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> got;
    size_t next = 0;
    bool holding = false;
    for (int cycle = 0; cycle < 20000 && got.size() < expected.size(); ++cycle) {
        if (!holding) holding = next < beats.size() && offer(rng);
        Beat b = next < beats.size() ? beats[next] : Beat{std::vector<int>(32, 0), std::vector<int>(32, 0), false};
        for (int w = 0; w < 8; ++w) {
            uint32_t word = 0;
            for (int k = 0; k < 4; ++k) word |= uint32_t(b.bytes[4 * w + k]) << (8 * k);
            top->i__024data[w] = word;
        }
        uint32_t keep = 0;
        for (int l = 0; l < 32; ++l) if (b.keep[l]) keep |= 1u << l;
        top->i__024keep = keep; top->i__024__024last = b.last; top->i__024__024valid = holding;
        bool oR = ready(rng);
        top->o__024__024ready = oR;
        top->eval();
        if (top->o__024__024valid && oR) {
            Beat o{{}, {}, (bool) top->o__024__024last};
            for (int l = 0; l < 32; ++l) {
                o.bytes.push_back((top->o__024data[l / 4] >> (8 * (l % 4))) & 0xFF);
                o.keep.push_back((top->o__024keep >> l) & 1);
            }
            got.push_back(o);
        }
        bool taken = holding && top->i__024__024ready;
        tick(top);
        if (taken) { ++next; holding = false; }
    }

    bool ok = got == expected;
    if (!ok) std::cerr << "FAIL seed " << seed << ": frames differ (" << got.size() << " of " << expected.size() << ")" << std::endl;
    top->final();
    delete top;
    return ok;
}

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    bool ok = true;
    for (unsigned seed = 1; seed <= 5; ++seed) ok = run(seed) && ok;
    return ok ? 0 : 1;
}
