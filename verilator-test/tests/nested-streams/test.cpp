#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <tuple>
#include <utility>
#include <vector>

// Layer 2, stage 3c.3: map_lifecycles over a nested stream under @valid (see test.gapl). Packets of 1 to 4 groups
// of 1 to 4 words, with random gaps and junk on idle cycles. i$$last is the packet's flag (depth 0), i$$last1 the
// group's (depth 1). The lifted scan must reset per group and carry both flags; the lifted fold must emit once per
// group with the packet flag on the packet's final group. Verilator encodes '$' as __024.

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

using Beat = std::tuple<int, bool, bool>;  // value, packet last, group last
using Check = std::pair<int, bool>;        // value, packet last

static int rotl1(int x) { return ((x << 1) | (x >> 15)) & 0xFFFF; }

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> count(1, 4);
    std::bernoulli_distribution validNow(0.6), coin(0.5);

    std::vector<Beat> beats, sums;
    std::vector<Check> checks;
    for (int p = 0; p < 15; ++p) {
        int groups = count(rng);
        for (int g = 0; g < groups; ++g) {
            int n = count(rng), s = 0, a = 0;
            for (int k = 0; k < n; ++k) {
                int v = word(rng);
                bool groupLast = k == n - 1;
                bool packetLast = groupLast && g == groups - 1;
                beats.push_back(Beat(v, packetLast, groupLast));
                s = (s + v) & 0xFFFF;
                sums.push_back(Beat(groupLast ? s ^ 0xFFFF : s, packetLast, groupLast));
                a = rotl1(a) ^ v;
            }
            checks.push_back(Check(a, g == groups - 1));
        }
    }

    top->reset = 1;
    top->enable = 1;
    top->island__024__024enable = 1;    // the top level is never frozen
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotSums;
    std::vector<Check> gotChecks;
    size_t index = 0;
    while (index < beats.size()) {
        bool valid = validNow(rng);
        Beat b = valid ? beats[index] : Beat(word(rng), coin(rng), coin(rng));   // junk when idle
        top->i = std::get<0>(b);
        top->i__024__024last = std::get<1>(b);
        top->i__024__024last1 = std::get<2>(b);
        top->i__024__024valid = valid;
        top->eval();
        if (top->sums__024__024valid) gotSums.push_back(Beat(top->sums, top->sums__024__024last, top->sums__024__024last1));
        if (top->checks__024__024valid) gotChecks.push_back(Check(top->checks, top->checks__024__024last));
        tick(top);
        if (valid) ++index;
    }

    bool ok = true;
    if (gotSums != sums) { std::cerr << "FAIL seed " << seed << ": sums differ (" << gotSums.size() << " of " << sums.size() << ")" << std::endl; ok = false; }
    if (gotChecks != checks) { std::cerr << "FAIL seed " << seed << ": checks differ (" << gotChecks.size() << " of " << checks.size() << ")" << std::endl; ok = false; }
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
