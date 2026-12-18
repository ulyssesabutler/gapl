#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// buffer_ram(D, n) (see test.gapl): one harness for the unretimed and the retimed design, so it is latency-insensitive.
// Every input's items are fixed up front and offered with random gaps, each held until taken; every output raises
// ready at random, in long spells of heavy back-pressure so the buffers fill. Each output must carry exactly its
// input's items - plus one, for p - in order, `last` included, and hold an offered item until it is taken. Then a
// run with no gaps and no back-pressure: the buffers of three or more items must pass one item a cycle.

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

typedef uint8_t w8;
struct Beat { w8 data; bool last; };

// One input: its data, `last` (null for none) and valid ports, and the ready it reads back.
struct In { CData* data; CData* last; CData* valid; CData* ready; std::vector<Beat> items; size_t sent = 0; bool have = false; };
// One output: data, valid, ready, and `last` (null for none); what it must carry.
struct Out {
    std::string name; CData* data; CData* valid; CData* ready; CData* last; std::vector<Beat> want;
    size_t got = 0; bool held = false; w8 heldData = 0; bool r = false;
};

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    std::mt19937 rng(424242);
    std::uniform_int_distribution<int> byte(0, 255), length(1, 6);
    std::bernoulli_distribution offer(0.7), readyHeavy(0.15), readyLight(0.9);
    const int items = 600;

    std::vector<In> ins = {
        {&top->i, &top->i__024__024last, &top->i__024__024valid, &top->i__024__024ready},
        {&top->j, nullptr, &top->j__024__024valid, &top->j__024__024ready},
        {&top->k, nullptr, &top->k__024__024valid, &top->k__024__024ready},
    };
    std::vector<Out> outs = {
        {"o", &top->o, &top->o__024__024valid, &top->o__024__024ready, &top->o__024__024last},
        {"p", &top->p, &top->p__024__024valid, &top->p__024__024ready, nullptr},
        {"q", &top->q, &top->q__024__024valid, &top->q__024__024ready, nullptr},
    };

    int left = 0;
    for (int n = 0; n < items; ++n) {
        if (left == 0) left = length(rng);
        --left;
        ins[0].items.push_back({static_cast<w8>(byte(rng)), left == 0 || n == items - 1});
        ins[1].items.push_back({static_cast<w8>(byte(rng)), false});
        ins[2].items.push_back({static_cast<w8>(byte(rng)), false});
    }
    outs[0].want = ins[0].items;
    for (const Beat& b : ins[1].items) outs[1].want.push_back({static_cast<w8>(b.data + 1), false});
    outs[2].want = ins[2].items;

    top->reset = 1;
    top->enable = 1;
    for (In& in : ins) *in.valid = 0;
    for (Out& out : outs) *out.ready = 0;
    tick(top);
    top->reset = 0;

    bool all_ok = true;
    auto fail = [&](int t, const std::string& what) {
        if (all_ok) std::cerr << "FAIL cycle " << t << ": " << what << std::endl;
        all_ok = false;
    };
    auto done = [&]() { for (Out& out : outs) if (out.got != out.want.size()) return false; return true; };

    for (int t = 0; t < 50000 && !done(); ++t) {
        for (In& in : ins) {
            if (!in.have && in.sent < in.items.size() && offer(rng)) in.have = true;
            const Beat& b = in.items[in.sent < in.items.size() ? in.sent : 0];
            *in.data = b.data; *in.valid = in.have;
            if (in.last) *in.last = b.last;
        }
        bool heavy = (t / 80) % 2 == 0;
        for (Out& out : outs) { out.r = heavy ? readyHeavy(rng) : readyLight(rng); *out.ready = out.r; }
        top->eval();

        for (Out& out : outs)
            if (out.held && !(*out.valid && *out.data == out.heldData)) fail(t, out.name + " dropped or changed an item before it was taken");
        for (In& in : ins)
            if (in.have && *in.ready) { in.have = false; ++in.sent; }
        for (Out& out : outs) {
            if (*out.valid && out.r) {
                if (out.got >= out.want.size()) fail(t, out.name + " produced more items than it should");
                else {
                    const Beat& w = out.want[out.got];
                    if (*out.data != w.data || (out.last && bool(*out.last) != w.last))
                        fail(t, out.name + "[" + std::to_string(out.got) + "]=" + std::to_string(*out.data) + " expected " + std::to_string(w.data));
                    ++out.got;
                }
            }
            out.held = *out.valid && !out.r;
            out.heldData = *out.data;
        }
        tick(top);
    }

    for (Out& out : outs)
        if (out.got != out.want.size()) {
            std::cerr << "FAIL: " << out.name << " received " << out.got << "/" << out.want.size() << std::endl;
            all_ok = false;
        }

    // Full rate: every input always offering, every output always ready. o (64 items) and q (5 then 3) must pass
    // one item a cycle, after a few cycles to fill.
    const int burst = 400;
    int gotO = 0, gotQ = 0, cycles = 0;
    *ins[1].valid = 0;
    for (Out& out : outs) *out.ready = 1;
    while ((gotO < burst || gotQ < burst) && cycles < 4 * burst) {
        *ins[0].data = byte(rng); *ins[0].last = 1; *ins[0].valid = 1;
        *ins[2].data = byte(rng); *ins[2].valid = 1;
        top->eval();
        if (*outs[0].valid) ++gotO;
        if (*outs[2].valid) ++gotQ;
        tick(top);
        ++cycles;
    }
    if (cycles > burst + 8) {
        std::cerr << "FAIL: " << burst << " items at full rate took " << cycles << " cycles" << std::endl;
        all_ok = false;
    }

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
