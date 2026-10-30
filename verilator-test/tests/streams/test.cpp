#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <map>
#include <random>
#include <string>
#include <utility>
#include <vector>

// Layer 2, stage 3b: stream channels end to end (see test.gapl). The input is a source of packets of random
// length (1 to 8 beats) that offers beats with random gaps and, once it asserts valid, holds the beat and its
// last until accepted; each output's ready drops at random. Every output must receive exactly the model's
// (value, last) sequence. Verilator encodes '$' as __024, so i$$last appears as i__024__024last.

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
    std::uniform_int_distribution<int> byte(0, 255);
    std::uniform_int_distribution<int> length(1, 8);
    std::bernoulli_distribution ready(0.6);

    Source source;
    for (int packet = 0; packet < 20; ++packet) {
        int n = length(rng);
        for (int k = 0; k < n; ++k) source.beats.push_back(Beat(byte(rng), k == n - 1));
    }
    std::map<std::string, std::vector<Beat>> expected, received;
    for (auto [value, last] : source.beats) {
        int m = (value + 1) & 0xFF;
        expected["a"].push_back(Beat((m + 1) & 0xFF, last));
        expected["b"].push_back(Beat(m ^ 0xFF, last));
        expected["c"].push_back(Beat(m, last));
        expected["d"].push_back(Beat(m, last));
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    auto done = [&]() {
        for (auto& [name, items] : expected) if (received[name].size() < items.size()) return false;
        return true;
    };

    for (int cycle = 0; cycle < 10000 && !done(); ++cycle) {
        bool valid = source.offer(rng);
        top->i = source.current().first;
        top->i__024__024last = source.current().second;
        top->i__024__024valid = valid;
        bool aR = ready(rng), bR = ready(rng), cR = ready(rng), dR = ready(rng);
        top->a__024__024ready = aR; top->b__024__024ready = bR;
        top->c__024__024ready = cR; top->d__024__024ready = dR;
        top->eval();

        if (top->a__024__024valid && aR) received["a"].push_back(Beat(top->a, top->a__024__024last));
        if (top->b__024__024valid && bR) received["b"].push_back(Beat(top->b, top->b__024__024last));
        if (top->c__024__024valid && cR) received["c"].push_back(Beat(top->c, top->c__024__024last));
        if (top->d__024__024valid && dR) received["d"].push_back(Beat(top->d, top->d__024__024last));
        bool taken = valid && top->i__024__024ready;

        tick(top);
        if (taken) source.taken();
    }

    bool ok = true;
    for (auto& [name, items] : expected) {
        if (received[name] != items) {
            std::cerr << "FAIL seed " << seed << ": output " << name << " received " << received[name].size()
                      << " beats, expected " << items.size() << " (or values / lasts differ)" << std::endl;
            ok = false;
        }
    }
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
