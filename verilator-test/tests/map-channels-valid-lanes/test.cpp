#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// Stage 2d, step 4 (see test.gapl): one harness for the unretimed and the retimed design, so it is
// latency-insensitive. The design is @valid(*), chosen 4 when retimed, so every lane's items go in at least 4 cycles
// apart, with random extra gaps chosen per lane - each item lands at any phase of its lane's turns. @valid cannot
// refuse, so each is taken as it is offered. Each output must carry exactly what a software model of its lane
// computes from those items, in order.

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

// One input lane: its data, `last` and valid ports; its items and when the next may go in.
struct In { SData* data; CData* last; CData* valid; std::vector<Beat> items; size_t sent = 0; int next = 0; };
// One output: data, valid, and `last` (null for none); what it must carry.
struct Out { std::string name; SData* data; CData* valid; CData* last; std::vector<Beat> want; size_t got = 0; };

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    const int spacing = 4;
    std::mt19937 rng(616161);
    std::uniform_int_distribution<int> word(0, 65535), extra(0, 3);
    std::bernoulli_distribution ends(0.25);
    const int items = 150;

    std::vector<In> ins = {
        {&top->i__0240, &top->i__0240__024__024last, &top->i__0240__024__024valid},
        {&top->i__0241, &top->i__0241__024__024last, &top->i__0241__024__024valid},
        {&top->i__0242, &top->i__0242__024__024last, &top->i__0242__024__024valid},
        {&top->i__0243, &top->i__0243__024__024last, &top->i__0243__024__024valid},
    };
    std::vector<Out> outs = {
        {"o[0]", &top->o__0240, &top->o__0240__024__024valid, nullptr},
        {"o[1]", &top->o__0241, &top->o__0241__024__024valid, nullptr},
        {"o[2]", &top->o__0242, &top->o__0242__024__024valid, nullptr},
        {"o[3]", &top->o__0243, &top->o__0243__024__024valid, nullptr},
        {"s[0]", &top->s__0240, &top->s__0240__024__024valid, &top->s__0240__024__024last},
        {"s[1]", &top->s__0241, &top->s__0241__024__024valid, &top->s__0241__024__024last},
        {"f[0]", &top->f__0240, &top->f__0240__024__024valid, nullptr},
        {"f[1]", &top->f__0241, &top->f__0241__024__024valid, nullptr},
    };

    // Inputs, fixed up front, and what each output must carry.
    for (In& in : ins)
        for (int n = 0; n < items; ++n) in.items.push_back({static_cast<w16>(word(rng)), ends(rng)});
    for (int k = 0; k < 4; ++k) {                                     // fold(deep_mix)
        w16 a = 0;
        for (const Beat& b : ins[k].items) {
            a = mix(b.data, a);
            if (b.last) { outs[k].want.push_back({a, false}); a = 0; }
        }
    }
    for (int k = 0; k < 2; ++k) {                                     // scan(deep_sum) over i[2], i[3]
        w16 s = 0;
        for (const Beat& b : ins[2 + k].items) {
            w16 t = b.data + s, u = t + b.data, v = u + s;
            outs[4 + k].want.push_back({b.last ? v : u, b.last});
            if (b.last) outs[6 + k].want.push_back({v, false});
            s = b.last ? 0 : v;
        }
    }

    top->reset = 1;
    top->enable = 1;
    top->island__024__024enable = 1;   // a stateful @valid function's freeze input: never frozen here
    for (In& in : ins) *in.valid = 0;
    tick(top);
    top->reset = 0;
    for (In& in : ins) in.next = extra(rng);

    bool all_ok = true;
    auto fail = [&](int t, const std::string& what) {
        if (all_ok) std::cerr << "FAIL cycle " << t << ": " << what << std::endl;
        all_ok = false;
    };
    auto done = [&]() { for (Out& out : outs) if (out.got != out.want.size()) return false; return true; };

    for (int t = 0; t < 50000 && !done(); ++t) {
        for (In& in : ins) {
            bool offer = in.sent < in.items.size() && t >= in.next;
            const Beat& b = in.items[in.sent < in.items.size() ? in.sent : 0];
            *in.data = b.data; *in.last = b.last; *in.valid = offer;
            if (offer) { ++in.sent; in.next = t + spacing + extra(rng); }
        }
        top->eval();

        for (Out& out : outs) {
            if (!*out.valid) continue;
            if (out.got >= out.want.size()) { fail(t, out.name + " produced more items than it should"); continue; }
            const Beat& w = out.want[out.got];
            if (*out.data != w.data || (out.last && bool(*out.last) != w.last))
                fail(t, out.name + "[" + std::to_string(out.got) + "]=" + std::to_string(*out.data) + " expected " + std::to_string(w.data));
            ++out.got;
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
