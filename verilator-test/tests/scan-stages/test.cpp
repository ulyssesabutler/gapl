#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3d.5: scan_stages (see test.gapl). Packets of two header beats and a body of 1 to 6 beats, and
// one seed per packet on t, arrive independently with random gaps; o and finals see random ready. The state starts
// at the packet's seed, h0 xors itself in, h1 adds itself, and the body's own scan - seeded with what the headers
// left - runs a sum over it, handing its final state back as the packet's. Every output must equal the model's,
// and every seed must be consumed exactly once per packet. Verilator encodes '$' as __024.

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

struct Source {
    std::vector<Beat> beats;
    size_t index = 0;
    bool holding = false;
    bool offer(std::mt19937& rng) {
        if (!holding) holding = index < beats.size() && std::bernoulli_distribution(0.7)(rng);
        return holding;
    }
    Beat current() const { return index < beats.size() ? beats[index] : Beat(0, false); }
    void taken() { ++index; holding = false; }
};

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 6);
    std::bernoulli_distribution ready(0.6);

    Source i, t;
    std::vector<Beat> outs;
    std::vector<int> finals;
    for (int p = 0; p < 20; ++p) {
        int h0 = word(rng), h1 = word(rng), n = length(rng), s = word(rng);
        t.beats.push_back(Beat(s, false));
        i.beats.push_back(Beat(h0, false));
        i.beats.push_back(Beat(h1, false));
        outs.push_back(Beat(h0, false));
        outs.push_back(Beat(h1, false));
        int state = ((s ^ h0) + h1) & 0xFFFF;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            i.beats.push_back(Beat(v, k == n - 1));
            state = (state + v) & 0xFFFF;
            outs.push_back(Beat(state, k == n - 1));
        }
        finals.push_back(state);
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    top->t__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotOuts;
    std::vector<int> gotFinals;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotOuts.size() >= outs.size() && gotFinals.size() >= finals.size()) break;
        bool iValid = i.offer(rng), tValid = t.offer(rng);
        top->i__024data = i.current().first; top->i__024__024last = i.current().second; top->i__024__024valid = iValid;
        top->t__024data = t.current().first; top->t__024__024valid = tValid;
        bool oR = ready(rng), fR = ready(rng);
        top->o__024__024ready = oR; top->finals__024__024ready = fR;
        top->eval();
        if (top->o__024__024valid && oR) gotOuts.push_back(Beat(top->o__024data, top->o__024__024last));
        if (top->finals__024__024valid && fR) gotFinals.push_back(top->finals__024data);
        bool iTaken = iValid && top->i__024__024ready;
        bool tTaken = tValid && top->t__024__024ready;
        tick(top);
        if (iTaken) i.taken();
        if (tTaken) t.taken();
    }

    bool ok = true;
    if (gotOuts != outs) { std::cerr << "FAIL seed " << seed << ": o differs (" << gotOuts.size() << " of " << outs.size() << ")" << std::endl; ok = false; }
    if (gotFinals != finals) { std::cerr << "FAIL seed " << seed << ": finals differ (" << gotFinals.size() << " of " << finals.size() << ")" << std::endl; ok = false; }
    if (t.index != t.beats.size()) { std::cerr << "FAIL seed " << seed << ": seeds not consumed once per packet" << std::endl; ok = false; }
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
