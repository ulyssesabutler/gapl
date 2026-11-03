#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3c.2: scan, fold and standing_scan under @ready_valid (see test.gapl). Two independent sources
// with random gaps — packets of 1 to 8 beats on i, single beats on j — and random ready on every output. Each
// output must receive exactly the model's sequence: per-packet running sums (last beat inverted, last on the right
// beat), one order-sensitive fold per packet, and a sum over j that never resets. Verilator encodes '$' as __024.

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

static int rotl1(int x) { return ((x << 1) | (x >> 15)) & 0xFFFF; }

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 8);
    std::bernoulli_distribution ready(0.6);

    Source i, j;
    std::vector<Beat> sums;
    std::vector<int> checks, totals;
    for (int p = 0; p < 20; ++p) {
        int n = length(rng), s = 0, a = 0;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            bool last = k == n - 1;
            i.beats.push_back(Beat(v, last));
            s = (s + v) & 0xFFFF;
            sums.push_back(Beat(last ? s ^ 0xFFFF : s, last));
            a = rotl1(a) ^ v;
        }
        checks.push_back(a);
    }
    int total = 0;
    for (int k = 0; k < 60; ++k) {
        int v = word(rng);
        j.beats.push_back(Beat(v, false));
        total = (total + v) & 0xFFFF;
        totals.push_back(total);
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    top->j__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotSums;
    std::vector<int> gotChecks, gotTotals;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotSums.size() >= sums.size() && gotChecks.size() >= checks.size() && gotTotals.size() >= totals.size()) break;
        bool iValid = i.offer(rng), jValid = j.offer(rng);
        top->i = i.current().first; top->i__024__024last = i.current().second; top->i__024__024valid = iValid;
        top->j = j.current().first; top->j__024__024valid = jValid;
        bool sR = ready(rng), cR = ready(rng), tR = ready(rng);
        top->sums__024__024ready = sR; top->check__024__024ready = cR; top->totals__024__024ready = tR;
        top->eval();

        if (top->sums__024__024valid && sR) gotSums.push_back(Beat(top->sums, top->sums__024__024last));
        if (top->check__024__024valid && cR) gotChecks.push_back(top->check);
        if (top->totals__024__024valid && tR) gotTotals.push_back(top->totals);
        bool iTaken = iValid && top->i__024__024ready;
        bool jTaken = jValid && top->j__024__024ready;

        tick(top);
        if (iTaken) i.taken();
        if (jTaken) j.taken();
    }

    bool ok = true;
    if (gotSums != sums) { std::cerr << "FAIL seed " << seed << ": sums differ (" << gotSums.size() << " of " << sums.size() << ")" << std::endl; ok = false; }
    if (gotChecks != checks) { std::cerr << "FAIL seed " << seed << ": check differs (" << gotChecks.size() << " of " << checks.size() << ")" << std::endl; ok = false; }
    if (gotTotals != totals) { std::cerr << "FAIL seed " << seed << ": totals differ (" << gotTotals.size() << " of " << totals.size() << ")" << std::endl; ok = false; }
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
