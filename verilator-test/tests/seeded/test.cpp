#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3d.1: seeds are channels, and scan emits its final state (see test.gapl). Five independent
// sources with random gaps — packets of 1 to 8 beats on i, one seed per packet on each of s and t, single beats on
// j, one seed ever on u — and random ready on every output. Each output must receive exactly the model's sequence:
// per-packet running sums from that packet's seed, the state at each packet's end, a fold from that packet's other
// seed, and a standing sum from u's one value. Verilator encodes '$' as __024.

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

    Source i, s, t, j, u;
    std::vector<Beat> sums;
    std::vector<int> finals, checks, totals;
    for (int p = 0; p < 20; ++p) {
        int n = length(rng);
        int sumSeed = word(rng), foldSeed = word(rng);
        s.beats.push_back(Beat(sumSeed, false));
        t.beats.push_back(Beat(foldSeed, false));
        int sum = sumSeed, a = foldSeed;
        for (int k = 0; k < n; ++k) {
            int v = word(rng);
            bool last = k == n - 1;
            i.beats.push_back(Beat(v, last));
            sum = (sum + v) & 0xFFFF;
            sums.push_back(Beat(last ? sum ^ 0xFFFF : sum, last));
            a = rotl1(a) ^ v;
        }
        finals.push_back(sum);
        checks.push_back(a);
    }
    int total = word(rng);
    u.beats.push_back(Beat(total, false));
    for (int k = 0; k < 60; ++k) {
        int v = word(rng);
        j.beats.push_back(Beat(v, false));
        total = (total + v) & 0xFFFF;
        totals.push_back(total);
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    top->s__024__024valid = 0;
    top->t__024__024valid = 0;
    top->j__024__024valid = 0;
    top->u__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotSums;
    std::vector<int> gotFinals, gotChecks, gotTotals;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotSums.size() >= sums.size() && gotFinals.size() >= finals.size() && gotChecks.size() >= checks.size() &&
            gotTotals.size() >= totals.size()) break;
        bool iValid = i.offer(rng), sValid = s.offer(rng), tValid = t.offer(rng), jValid = j.offer(rng), uValid = u.offer(rng);
        top->i = i.current().first; top->i__024__024last = i.current().second; top->i__024__024valid = iValid;
        top->s = s.current().first; top->s__024__024valid = sValid;
        top->t = t.current().first; top->t__024__024valid = tValid;
        top->j = j.current().first; top->j__024__024valid = jValid;
        top->u = u.current().first; top->u__024__024valid = uValid;
        bool sR = ready(rng), fR = ready(rng), cR = ready(rng), tR = ready(rng);
        top->sums__024__024ready = sR; top->finals__024__024ready = fR;
        top->check__024__024ready = cR; top->totals__024__024ready = tR;
        top->eval();

        if (top->sums__024__024valid && sR) gotSums.push_back(Beat(top->sums, top->sums__024__024last));
        if (top->finals__024__024valid && fR) gotFinals.push_back(top->finals);
        if (top->check__024__024valid && cR) gotChecks.push_back(top->check);
        if (top->totals__024__024valid && tR) gotTotals.push_back(top->totals);
        bool iTaken = iValid && top->i__024__024ready;
        bool sTaken = sValid && top->s__024__024ready;
        bool tTaken = tValid && top->t__024__024ready;
        bool jTaken = jValid && top->j__024__024ready;
        bool uTaken = uValid && top->u__024__024ready;

        tick(top);
        if (iTaken) i.taken();
        if (sTaken) s.taken();
        if (tTaken) t.taken();
        if (jTaken) j.taken();
        if (uTaken) u.taken();
    }

    bool ok = true;
    if (gotSums != sums) { std::cerr << "FAIL seed " << seed << ": sums differ (" << gotSums.size() << " of " << sums.size() << ")" << std::endl; ok = false; }
    if (gotFinals != finals) { std::cerr << "FAIL seed " << seed << ": finals differ (" << gotFinals.size() << " of " << finals.size() << ")" << std::endl; ok = false; }
    if (gotChecks != checks) { std::cerr << "FAIL seed " << seed << ": check differs (" << gotChecks.size() << " of " << checks.size() << ")" << std::endl; ok = false; }
    if (gotTotals != totals) { std::cerr << "FAIL seed " << seed << ": totals differ (" << gotTotals.size() << " of " << totals.size() << ")" << std::endl; ok = false; }
    if (s.index != s.beats.size() || t.index != t.beats.size()) { std::cerr << "FAIL seed " << seed << ": seeds not consumed once per packet" << std::endl; ok = false; }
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
