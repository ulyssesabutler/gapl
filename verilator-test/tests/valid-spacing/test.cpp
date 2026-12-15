#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// Stage 2d, step 3 (see test.gapl): one harness for the unretimed and the retimed design, so it is
// latency-insensitive. The design is @valid(4), so items go in at least 4 cycles apart, with random extra gaps;
// @valid cannot refuse, so each is taken as it is offered. Each output must carry exactly what a software model of
// its combinator computes from those items, in order.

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

static w16 mix(w16 b, w16 a) { w16 t = b + a; w16 u = t + b; return u ^ a; }   // deep_mix_valid

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    const int spacing = 4;
    std::mt19937 rng(4242);
    std::uniform_int_distribution<int> word(0, 65535), extra(0, 3);
    std::bernoulli_distribution ends(0.25);

    const int items = 200;
    std::vector<Beat> I(items);
    for (Beat& b : I) b = {static_cast<w16>(word(rng)), ends(rng)};

    std::vector<Beat> sums;
    std::vector<w16> check;
    {
        w16 s = 0, a = 0;
        for (const Beat& b : I) {
            w16 t = b.data + s, u = t + b.data, v = u + s;            // scan(deep_sum)
            sums.push_back({b.last ? v : u, b.last});
            s = b.last ? 0 : v;
            a = mix(b.data, a);                                       // fold(deep_mix_valid)
            if (b.last) { check.push_back(a); a = 0; }
        }
    }

    top->reset = 1;
    top->enable = 1;
    top->island__024__024enable = 1;   // a stateful @valid function's freeze input: never frozen here
    top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;

    bool all_ok = true;
    auto fail = [&](int t, const std::string& what) {
        if (all_ok) std::cerr << "FAIL cycle " << t << ": " << what << std::endl;
        all_ok = false;
    };

    int sent = 0, wait = 0;
    size_t gotSums = 0, gotCheck = 0;
    for (int t = 0; t < 20000; ++t) {
        if (sent == items && gotSums == sums.size() && gotCheck == check.size()) break;
        bool offer = sent < items && wait == 0;
        top->i = offer ? I[sent].data : 0;
        top->i__024__024last = offer && I[sent].last;
        top->i__024__024valid = offer;
        top->eval();

        if (top->sums__024__024valid) {
            if (gotSums >= sums.size()) fail(t, "sums produced more items than it should");
            else {
                if (top->sums != sums[gotSums].data || bool(top->sums__024__024last) != sums[gotSums].last)
                    fail(t, "sums[" + std::to_string(gotSums) + "]=" + std::to_string(top->sums) + " expected " + std::to_string(sums[gotSums].data));
                ++gotSums;
            }
        }
        if (top->check__024__024valid) {
            if (gotCheck >= check.size()) fail(t, "check produced more items than it should");
            else {
                if (top->check != check[gotCheck])
                    fail(t, "check[" + std::to_string(gotCheck) + "]=" + std::to_string(top->check) + " expected " + std::to_string(check[gotCheck]));
                ++gotCheck;
            }
        }

        if (offer) { ++sent; wait = spacing - 1 + extra(rng); }
        else if (wait > 0) --wait;
        tick(top);
    }

    if (gotSums != sums.size() || gotCheck != check.size()) {
        std::cerr << "FAIL: received sums " << gotSums << "/" << sums.size() << ", check " << gotCheck << "/" << check.size() << std::endl;
        all_ok = false;
    }

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
