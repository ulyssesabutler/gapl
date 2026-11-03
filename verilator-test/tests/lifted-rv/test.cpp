#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3c.3: a @valid per-packet function lifted over a @ready_valid channel (coercion C, marked on
// map_lifecycles' argument; see test.gapl). A source of packets with random gaps that holds each beat until
// accepted, and an output whose ready drops at random. The callee holds a fold, so this checks the freeze: a beat
// the island refuses must not advance the callee's state. One value per packet, in order.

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

static int rotl1(int x) { return ((x << 1) | (x >> 15)) & 0xFFFF; }

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 8);
    std::bernoulli_distribution offer(0.7), ready(0.5);

    std::vector<std::pair<int, bool>> beats;
    std::vector<int> expected;
    for (int p = 0; p < 25; ++p) {
        int n = length(rng), a = 0;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            beats.push_back(std::make_pair(v, k == n - 1));
            a = rotl1(a) ^ v;
        }
        expected.push_back(a);
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<int> got;
    size_t index = 0;
    bool holding = false;
    for (int cycle = 0; cycle < 10000 && got.size() < expected.size(); ++cycle) {
        if (!holding) holding = index < beats.size() && offer(rng);
        std::pair<int, bool> b = index < beats.size() ? beats[index] : std::make_pair(0, false);
        top->i = b.first; top->i__024__024last = b.second; top->i__024__024valid = holding;
        bool r = ready(rng);
        top->o__024__024ready = r;
        top->eval();
        if (top->o__024__024valid && r) got.push_back(top->o);
        bool taken = holding && top->i__024__024ready;
        tick(top);
        if (taken) { ++index; holding = false; }
    }

    bool ok = got == expected;
    if (!ok) std::cerr << "FAIL seed " << seed << ": received " << got.size() << " of " << expected.size() << " (or values differ)" << std::endl;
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
