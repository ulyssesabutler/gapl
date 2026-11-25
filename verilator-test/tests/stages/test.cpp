#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3d.4: map_stages under @ready_valid (see test.gapl). Packets of two header beats and a body of 1
// to 6 beats arrive with random gaps, forked to two map_stages - one rewriting each stage in kind (a bumped field,
// swapped bytes, a running sum over the body, the body's last kept), one keeping the headers and folding the body
// into a single beat - with random ready on both outputs. Both must equal the model's. Verilator encodes '$' as
// __024.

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

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 6);
    std::bernoulli_distribution offer(0.7);
    std::bernoulli_distribution ready(0.6);

    std::vector<Beat> beats, rewritten;
    std::vector<int> summaries;
    for (int p = 0; p < 20; ++p) {
        int h0 = word(rng), h1 = word(rng), n = length(rng);
        beats.push_back(Beat(h0, false));
        beats.push_back(Beat(h1, false));
        rewritten.push_back(Beat((h0 & 0xFF00) | ((h0 + 1) & 0xFF), false));
        rewritten.push_back(Beat(((h1 & 0xFF) << 8) | (h1 >> 8), false));
        int sum = 0;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            beats.push_back(Beat(v, k == n - 1));
            sum = (sum + v) & 0xFFFF;
            rewritten.push_back(Beat(sum, k == n - 1));
        }
        summaries.push_back(h0);
        summaries.push_back(h1);
        summaries.push_back(sum);
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotRewritten;
    std::vector<int> gotSummaries;
    size_t next = 0;
    bool holding = false;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotRewritten.size() >= rewritten.size() && gotSummaries.size() >= summaries.size()) break;
        if (!holding) holding = next < beats.size() && offer(rng);
        Beat beat = next < beats.size() ? beats[next] : Beat(0, false);
        top->i__024data = beat.first; top->i__024__024last = beat.second; top->i__024__024valid = holding;
        bool oR = ready(rng), sR = ready(rng);
        top->o__024__024ready = oR; top->s__024__024ready = sR;
        top->eval();
        if (top->o__024__024valid && oR) gotRewritten.push_back(Beat(top->o__024data, top->o__024__024last));
        if (top->s__024__024valid && sR) gotSummaries.push_back(top->s__024data);
        bool taken = holding && top->i__024__024ready;
        tick(top);
        if (taken) { ++next; holding = false; }
    }

    bool ok = true;
    if (gotRewritten != rewritten) { std::cerr << "FAIL seed " << seed << ": rewritten differs (" << gotRewritten.size() << " of " << rewritten.size() << ")" << std::endl; ok = false; }
    if (gotSummaries != summaries) { std::cerr << "FAIL seed " << seed << ": summaries differ (" << gotSummaries.size() << " of " << summaries.size() << ")" << std::endl; ok = false; }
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
