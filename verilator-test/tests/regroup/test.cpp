#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <vector>

// Layer 2, stage 3e.4: regroup, gathering and scattering (see test.gapl). Lifecycles of 1 to 7 two-byte beats are
// gathered in threes (the last group zero-filled) and, separately, gathered and scattered back (padded to a
// multiple of three beats); lifecycles of 1 to 5 random 256-bit beats are gathered in pairs into 512-bit blocks.
// Random gaps on both inputs, random backpressure on every output. Verilator encodes '$' as __024; a beat wider than
// 64 bits is an array of 32-bit words, least significant first.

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

// A beat as 32-bit words, least significant first, and its last flag.
struct Beat {
    std::vector<uint32_t> words;
    bool last;
    bool operator==(const Beat& o) const { return words == o.words && last == o.last; }
};

struct Source {
    std::vector<Beat> beats;
    size_t index = 0;
    bool holding = false;
    bool offer(std::mt19937& rng) {
        if (!holding) holding = index < beats.size() && std::bernoulli_distribution(0.7)(rng);
        return holding;
    }
    bool has() const { return index < beats.size(); }
    void taken() { ++index; holding = false; }
};

// Lifecycles gathered k beats of `width` bits to one: a group is its beats side by side, the first lowest.
static std::vector<Beat> gathered(const std::vector<std::vector<std::vector<uint32_t>>>& lifecycles, int width, int k) {
    std::vector<Beat> out;
    int outWords = (width * k + 31) / 32;
    for (auto& l : lifecycles) {
        for (size_t g = 0; g < l.size(); g += k) {
            Beat b{std::vector<uint32_t>(outWords, 0), g + k >= l.size()};
            for (int s = 0; s < k && g + s < l.size(); ++s)
                for (int bit = 0; bit < width; ++bit)
                    if ((l[g + s][bit / 32] >> (bit % 32)) & 1u) { int at = s * width + bit; b.words[at / 32] |= 1u << (at % 32); }
            out.push_back(b);
        }
    }
    return out;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::bernoulli_distribution ready(0.6);

    std::vector<std::vector<std::vector<uint32_t>>> small, wide;
    Source i, j;
    std::vector<Beat> back;
    for (int n = 0; n < 15; ++n) {
        std::vector<std::vector<uint32_t>> l;
        int length = 1 + (int) (rng() % 7);
        for (int k = 0; k < length; ++k) {
            l.push_back({rng() & 0xFFFFu});
            i.beats.push_back(Beat{l.back(), k == length - 1});
        }
        int padded = length + (3 - length % 3) % 3;
        for (int k = 0; k < padded; ++k) back.push_back(Beat{{k < length ? l[k][0] : 0u}, k == padded - 1});
        small.push_back(l);
    }
    for (int n = 0; n < 10; ++n) {
        std::vector<std::vector<uint32_t>> l;
        int length = 1 + (int) (rng() % 5);
        for (int k = 0; k < length; ++k) {
            std::vector<uint32_t> w(8);
            for (auto& x : w) x = rng();
            l.push_back(w);
            j.beats.push_back(Beat{w, k == length - 1});
        }
        wide.push_back(l);
    }
    std::vector<Beat> blocks = gathered(small, 16, 3), md5Blocks = gathered(wide, 256, 2);

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    top->j__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotBlocks, gotBack, gotMd5;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotBlocks.size() >= blocks.size() && gotBack.size() >= back.size() && gotMd5.size() >= md5Blocks.size()) break;
        bool iV = i.offer(rng), jV = j.offer(rng);
        top->i = i.has() ? i.beats[i.index].words[0] : 0; top->i__024__024last = i.has() && i.beats[i.index].last; top->i__024__024valid = iV;
        for (int w = 0; w < 8; ++w) top->j[w] = j.has() ? j.beats[j.index].words[w] : 0;
        top->j__024__024last = j.has() && j.beats[j.index].last; top->j__024__024valid = jV;
        bool bR = ready(rng), kR = ready(rng), mR = ready(rng);
        top->blocks__024__024ready = bR; top->back__024__024ready = kR; top->md5_blocks__024__024ready = mR;
        top->eval();

        if (top->blocks__024__024valid && bR) {
            uint64_t v = top->blocks;
            gotBlocks.push_back(Beat{{(uint32_t) v, (uint32_t) (v >> 32)}, (bool) top->blocks__024__024last});
        }
        if (top->back__024__024valid && kR) gotBack.push_back(Beat{{(uint32_t) top->back}, (bool) top->back__024__024last});
        if (top->md5_blocks__024__024valid && mR) {
            Beat b{std::vector<uint32_t>(16), (bool) top->md5_blocks__024__024last};
            for (int w = 0; w < 16; ++w) b.words[w] = top->md5_blocks[w];
            gotMd5.push_back(b);
        }
        bool iT = iV && top->i__024__024ready, jT = jV && top->j__024__024ready;
        tick(top);
        if (iT) i.taken();
        if (jT) j.taken();
    }

    bool ok = true;
    if (!(gotBlocks == blocks)) { std::cerr << "FAIL seed " << seed << ": blocks differ (" << gotBlocks.size() << " of " << blocks.size() << ")" << std::endl; ok = false; }
    if (!(gotBack == back)) { std::cerr << "FAIL seed " << seed << ": back differs (" << gotBack.size() << " of " << back.size() << ")" << std::endl; ok = false; }
    if (!(gotMd5 == md5Blocks)) { std::cerr << "FAIL seed " << seed << ": md5 blocks differ (" << gotMd5.size() << " of " << md5Blocks.size() << ")" << std::endl; ok = false; }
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
