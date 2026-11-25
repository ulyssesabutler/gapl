#include "Vtest.h"
#include <verilated.h>
#include <array>
#include <cstdint>
#include <iostream>
#include <random>
#include <tuple>
#include <vector>

// Layer 2's 3d exit test: the fixed Ethernet + IPv4 header parser (see test.gapl). Frames of 3 to 8 random 256-bit
// beats arrive with random gaps; o and keys see random ready. Every frame must come out unchanged - data, keep and
// last - and every frame must yield its five-tuple, read from the bit offsets the views name. Verilator encodes '$'
// as __024 and carries a 256-bit port as eight 32-bit words, least significant first.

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

using Data = std::array<uint32_t, 8>;
struct Beat {
    Data data;
    uint32_t keep;
    bool last;
    bool operator==(const Beat& o) const { return data == o.data && keep == o.keep && last == o.last; }
};
using Key = std::tuple<uint64_t, uint64_t, uint64_t, uint64_t, uint64_t>; // src_ip, dst_ip, src_port, dst_port, protocol

// `width` (at most 32) bits of a beat from bit `from`.
static uint64_t bits(const Data& d, int from, int width) {
    uint64_t value = 0;
    for (int b = 0; b < width; ++b) {
        int at = from + b;
        if ((d[at / 32] >> (at % 32)) & 1u) value |= uint64_t(1) << b;
    }
    return value;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<uint32_t> word(0, 0xFFFFFFFFu);
    std::uniform_int_distribution<int> length(3, 8);
    std::bernoulli_distribution offer(0.7);
    std::bernoulli_distribution ready(0.6);

    std::vector<Beat> beats;
    std::vector<Key> keys;
    for (int f = 0; f < 12; ++f) {
        int n = length(rng);
        std::vector<Data> frame;
        for (int k = 0; k < n; ++k) {
            Data d;
            for (auto& w : d) w = word(rng);
            frame.push_back(d);
            beats.push_back(Beat{d, word(rng), k == n - 1});
        }
        keys.push_back(Key(bits(frame[0], 208, 32), (bits(frame[0], 240, 16) << 16) | bits(frame[1], 0, 16),
                           bits(frame[1], 16, 16), bits(frame[1], 32, 16), bits(frame[0], 184, 8)));
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotBeats;
    std::vector<Key> gotKeys;
    size_t next = 0;
    bool holding = false;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotBeats.size() >= beats.size() && gotKeys.size() >= keys.size()) break;
        if (!holding) holding = next < beats.size() && offer(rng);
        Beat beat = next < beats.size() ? beats[next] : Beat{Data{}, 0, false};
        for (int w = 0; w < 8; ++w) top->i__024data[w] = beat.data[w];
        top->i__024keep = beat.keep; top->i__024__024last = beat.last; top->i__024__024valid = holding;
        bool oR = ready(rng), kR = ready(rng);
        top->o__024__024ready = oR; top->keys__024__024ready = kR;
        top->eval();
        if (top->o__024__024valid && oR) {
            Data d;
            for (int w = 0; w < 8; ++w) d[w] = top->o__024data[w];
            gotBeats.push_back(Beat{d, top->o__024keep, (bool) top->o__024__024last});
        }
        if (top->keys__024__024valid && kR) {
            gotKeys.push_back(Key(top->keys__024src_ip, top->keys__024dst_ip, top->keys__024src_port,
                                  top->keys__024dst_port, top->keys__024protocol));
        }
        bool taken = holding && top->i__024__024ready;
        tick(top);
        if (taken) { ++next; holding = false; }
    }

    bool ok = true;
    if (!(gotBeats == beats)) { std::cerr << "FAIL seed " << seed << ": frames differ (" << gotBeats.size() << " of " << beats.size() << ")" << std::endl; ok = false; }
    if (gotKeys != keys) { std::cerr << "FAIL seed " << seed << ": keys differ (" << gotKeys.size() << " of " << keys.size() << ")" << std::endl; ok = false; }
    top->final();
    delete top;
    return ok;
}

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    bool ok = true;
    for (unsigned seed = 1; seed <= 3; ++seed) ok = run(seed) && ok;
    return ok ? 0 : 1;
}
