#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// Stage 2d, step 4 (see test.gapl): one harness for the unretimed and the retimed design, so it is
// latency-insensitive. Every lane's items are fixed up front and offered with random gaps, each held until taken;
// every output raises ready at random. Each output must carry exactly what a software model of its lane computes,
// in order, and hold an offered item until it is taken - so a lane whose turn was given to another, or whose result
// waited while the shared step moved on, shows up as a wrong or dropped item.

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

typedef uint16_t w16;
struct Beat { w16 data; bool last; };

static w16 mix(w16 b, w16 a) { w16 t = b + a; w16 u = t + b; return u ^ a; }   // deep_mix

// One input lane: its data, `last` and valid ports, and the ready it reads back.
struct In { SData* data; CData* last; CData* valid; CData* ready; std::vector<Beat> items; size_t sent = 0; bool have = false; };
// One output: data, valid, ready, and `last` (null for none); what it must carry.
struct Out {
    std::string name; SData* data; CData* valid; CData* ready; CData* last; std::vector<Beat> want;
    size_t got = 0; bool held = false; w16 heldData = 0; bool r = false;
};

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    std::mt19937 rng(515151);
    std::uniform_int_distribution<int> word(0, 65535);
    std::bernoulli_distribution offer(0.7), ends(0.25), ready(0.6);
    const int items = 150;

    std::vector<In> ins = {
        {&top->i__0240, &top->i__0240__024__024last, &top->i__0240__024__024valid, &top->i__0240__024__024ready},
        {&top->i__0241, &top->i__0241__024__024last, &top->i__0241__024__024valid, &top->i__0241__024__024ready},
        {&top->i__0242, &top->i__0242__024__024last, &top->i__0242__024__024valid, &top->i__0242__024__024ready},
        {&top->j__0240, &top->j__0240__024__024last, &top->j__0240__024__024valid, &top->j__0240__024__024ready},
        {&top->j__0241, &top->j__0241__024__024last, &top->j__0241__024__024valid, &top->j__0241__024__024ready},
    };
    std::vector<Out> outs = {
        {"o[0]", &top->o__0240, &top->o__0240__024__024valid, &top->o__0240__024__024ready, nullptr},
        {"o[1]", &top->o__0241, &top->o__0241__024__024valid, &top->o__0241__024__024ready, nullptr},
        {"o[2]", &top->o__0242, &top->o__0242__024__024valid, &top->o__0242__024__024ready, nullptr},
        {"s[0]", &top->s__0240, &top->s__0240__024__024valid, &top->s__0240__024__024ready, &top->s__0240__024__024last},
        {"s[1]", &top->s__0241, &top->s__0241__024__024valid, &top->s__0241__024__024ready, &top->s__0241__024__024last},
        {"f[0]", &top->f__0240, &top->f__0240__024__024valid, &top->f__0240__024__024ready, nullptr},
        {"f[1]", &top->f__0241, &top->f__0241__024__024valid, &top->f__0241__024__024ready, nullptr},
    };

    // Inputs, fixed up front, and what each output must carry.
    for (In& in : ins)
        for (int n = 0; n < items; ++n) in.items.push_back({static_cast<w16>(word(rng)), ends(rng)});
    for (int k = 0; k < 3; ++k) {                                     // fold(deep_mix)
        w16 a = 0;
        for (const Beat& b : ins[k].items) {
            a = mix(b.data, a);
            if (b.last) { outs[k].want.push_back({a, false}); a = 0; }
        }
    }
    for (int k = 0; k < 2; ++k) {                                     // scan(deep_sum): per beat, and final
        w16 s = 0;
        for (const Beat& b : ins[3 + k].items) {
            w16 t = b.data + s, u = t + b.data, v = u + s;
            outs[3 + k].want.push_back({b.last ? v : u, b.last});
            if (b.last) outs[5 + k].want.push_back({v, false});
            s = b.last ? 0 : v;
        }
    }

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
            *in.data = b.data; *in.last = b.last; *in.valid = in.have;
        }
        for (Out& out : outs) { out.r = ready(rng); *out.ready = out.r; }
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

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
