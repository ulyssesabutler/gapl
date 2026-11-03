#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3c.2: scan and fold under @valid (see test.gapl). Packets of 1 to 8 beats with random gaps, and
// junk on the data and last inputs during idle cycles; with no ready, every output beat is taken the cycle it is
// valid. The scan must reset at every packet and carry last; the fold must emit exactly once per packet.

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

using Beat = std::pair<int, bool>; // value, last

static int rotl1(int x) { return ((x << 1) | (x >> 15)) & 0xFFFF; }

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 8);
    std::bernoulli_distribution validNow(0.6), coin(0.5);

    std::vector<Beat> beats, sums;
    std::vector<int> checks;
    for (int p = 0; p < 20; ++p) {
        int n = length(rng), s = 0, a = 0;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            bool last = k == n - 1;
            beats.push_back(Beat(v, last));
            s = (s + v) & 0xFFFF;
            sums.push_back(Beat(last ? s ^ 0xFFFF : s, last));
            a = rotl1(a) ^ v;
        }
        checks.push_back(a);
    }

    top->reset = 1;
    top->enable = 1;
    top->island__024__024enable = 1;    // the top level is never frozen
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotSums;
    std::vector<int> gotChecks;
    size_t index = 0;
    while (index < beats.size()) {
        bool valid = validNow(rng);
        Beat b = valid ? beats[index] : Beat(word(rng), coin(rng));    // junk when idle
        top->i = b.first; top->i__024__024last = b.second; top->i__024__024valid = valid;
        top->eval();
        if (top->sums__024__024valid) gotSums.push_back(Beat(top->sums, top->sums__024__024last));
        if (top->check__024__024valid) gotChecks.push_back(top->check);
        tick(top);
        if (valid) ++index;
    }

    bool ok = true;
    if (gotSums != sums) { std::cerr << "FAIL seed " << seed << ": sums differ (" << gotSums.size() << " of " << sums.size() << ")" << std::endl; ok = false; }
    if (gotChecks != checks) { std::cerr << "FAIL seed " << seed << ": check differs (" << gotChecks.size() << " of " << checks.size() << ")" << std::endl; ok = false; }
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
