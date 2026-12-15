#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <deque>
#include <iostream>
#include <random>

// Stage 2d, step 1 (see test.gapl): the same harness checks the unretimed and the retimed design, so it is
// latency-insensitive - under @valid a design's meaning is the sequence of beats on each output, not the cycle
// each arrives in. Every beat driven on `i` must come out of `o`, in order, as chain(data) with its `last`.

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

static uint16_t chain(uint16_t i) {
    uint16_t a = i + i;
    uint16_t b = a + i;
    uint16_t c = b + a;
    return c ^ b;
}

struct Beat { uint16_t data; bool last; };

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    top->reset = 1;
    top->enable = 1;
    top->i = 0;
    top->i__024__024valid = 0;
    top->i__024__024last = 0;
    tick(top);
    top->reset = 0;

    std::mt19937 rng(2468);
    std::uniform_int_distribution<int> word(0, 65535);
    std::bernoulli_distribution present(0.7);
    std::bernoulli_distribution ends(0.25);

    bool all_ok = true;
    std::deque<Beat> expected;
    int driven = 0, received = 0, constants = 0;

    const int cycles = 200, drain = 20;
    for (int t = 0; t < cycles + drain; ++t) {
        bool valid = t < cycles && present(rng);
        uint16_t data = static_cast<uint16_t>(word(rng));
        bool last = ends(rng);
        top->i = data;
        top->i__024__024valid = valid;
        top->i__024__024last = last;
        top->eval();
        if (valid) { expected.push_back({chain(data), last}); ++driven; }

        if (top->o__024__024valid) {
            if (expected.empty()) {
                std::cerr << "FAIL cycle " << t << ": o valid with no beat outstanding" << std::endl;
                all_ok = false;
            } else {
                Beat want = expected.front();
                expected.pop_front();
                if (top->o != want.data || top->o__024__024last != want.last) {
                    std::cerr << "FAIL cycle " << t << ": o=" << top->o << " last=" << int(top->o__024__024last)
                              << " expected o=" << want.data << " last=" << int(want.last) << std::endl;
                    all_ok = false;
                }
                ++received;
            }
        }
        if (top->p__024__024valid) {
            ++constants;
            if (top->p != 14) {
                std::cerr << "FAIL cycle " << t << ": p=" << top->p << " expected 14" << std::endl;
                all_ok = false;
            }
        }
        tick(top);
    }

    if (!expected.empty() || received != driven) {
        std::cerr << "FAIL: drove " << driven << " beats, received " << received << std::endl;
        all_ok = false;
    }
    if (constants < cycles) {
        std::cerr << "FAIL: p valid on only " << constants << " cycles" << std::endl;
        all_ok = false;
    }

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
