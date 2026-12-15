#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// Stage 2d, step 2 (see test.gapl): one harness for the unretimed and the retimed design, so it is
// latency-insensitive. Every source's items are fixed up front and offered with random gaps, each held until taken;
// sinks raise ready at random. Each output must carry exactly what a software model of its combinator computes from
// those items, in order, and hold an offered item until it is taken.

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

static w16 chain(w16 i) { w16 a = i + i; w16 b = a + i; return b ^ a; }
static w16 mix(w16 b, w16 a) { w16 t = b + a; w16 u = t + b; return u ^ a; }   // deep_mix, deep_mix_valid

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    Vtest* top = new Vtest();

    std::mt19937 rng(424242);
    std::uniform_int_distribution<int> word(0, 65535);
    std::bernoulli_distribution offer(0.7), ends(0.25), ready(0.6);

    // Inputs, fixed up front.
    const int items = 200;
    std::vector<Beat> I(items), K(items);
    std::vector<w16> J(items);
    for (int n = 0; n < items; ++n) {
        I[n] = {static_cast<w16>(word(rng)), ends(rng)};
        J[n] = static_cast<w16>(word(rng));
        K[n] = {static_cast<w16>(word(rng)), ends(rng)};
    }

    // What each output must carry.
    std::vector<Beat> sums;
    std::vector<w16> check, totals, packets;
    {
        w16 s = 0, a = 0;
        for (const Beat& b : I) {
            w16 t = b.data + s, u = t + b.data, v = u + s;            // scan(deep_sum)
            sums.push_back({b.last ? v : u, b.last});
            s = b.last ? 0 : v;
            a = mix(b.data, a);                                       // fold(deep_mix)
            if (b.last) { check.push_back(a); a = 0; }
        }
        s = 0;
        for (w16 b : J) { w16 t = b + s; totals.push_back(t); s = t + s; }   // standing_scan(deep_total)
        a = 0;
        for (const Beat& b : K) {                                     // per_packet: map(chain), fold(deep_mix_valid)
            a = mix(chain(b.data), a);
            if (b.last) { packets.push_back(a); a = 0; }
        }
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0; top->j__024__024valid = 0; top->k__024__024valid = 0;
    top->sums__024__024ready = 0; top->check__024__024ready = 0; top->totals__024__024ready = 0; top->packets__024__024ready = 0;
    tick(top);
    top->reset = 0;

    bool all_ok = true;
    auto fail = [&](int t, const std::string& what) {
        if (all_ok) std::cerr << "FAIL cycle " << t << ": " << what << std::endl;
        all_ok = false;
    };

    int sentI = 0, sentJ = 0, sentK = 0;
    bool haveI = false, haveJ = false, haveK = false;
    size_t gotSums = 0, gotCheck = 0, gotTotals = 0, gotPackets = 0;
    bool held[4] = {false, false, false, false};
    w16 last[4] = {0, 0, 0, 0};

    for (int t = 0; t < 50000; ++t) {
        if (gotSums == sums.size() && gotCheck == check.size() && gotTotals == totals.size() && gotPackets == packets.size()) break;
        if (!haveI && sentI < items && offer(rng)) haveI = true;
        if (!haveJ && sentJ < items && offer(rng)) haveJ = true;
        if (!haveK && sentK < items && offer(rng)) haveK = true;
        Beat ci = I[sentI < items ? sentI : 0], ck = K[sentK < items ? sentK : 0];
        top->i = ci.data; top->i__024__024last = ci.last; top->i__024__024valid = haveI;
        top->j = J[sentJ < items ? sentJ : 0]; top->j__024__024valid = haveJ;
        top->k = ck.data; top->k__024__024last = ck.last; top->k__024__024valid = haveK;
        bool r[4] = {ready(rng), ready(rng), ready(rng), ready(rng)};
        top->sums__024__024ready = r[0]; top->check__024__024ready = r[1];
        top->totals__024__024ready = r[2]; top->packets__024__024ready = r[3];
        top->eval();

        bool valid[4] = {bool(top->sums__024__024valid), bool(top->check__024__024valid), bool(top->totals__024__024valid), bool(top->packets__024__024valid)};
        w16 data[4] = {top->sums, top->check, top->totals, top->packets};
        const char* names[4] = {"sums", "check", "totals", "packets"};
        for (int o = 0; o < 4; ++o)
            if (held[o] && !(valid[o] && data[o] == last[o])) fail(t, std::string(names[o]) + " dropped or changed an item before it was taken");

        if (haveI && top->i__024__024ready) { haveI = false; ++sentI; }
        if (haveJ && top->j__024__024ready) { haveJ = false; ++sentJ; }
        if (haveK && top->k__024__024ready) { haveK = false; ++sentK; }

        auto expect = [&](int o, size_t& got, size_t total, w16 want, int wantLast, int gotLast) {
            if (got >= total) { fail(t, std::string(names[o]) + " produced more items than it should"); return; }
            if (data[o] != want || (wantLast >= 0 && gotLast != wantLast))
                fail(t, std::string(names[o]) + "[" + std::to_string(got) + "]=" + std::to_string(data[o]) + " expected " + std::to_string(want));
            ++got;
        };
        if (valid[0] && r[0]) expect(0, gotSums, sums.size(), sums[gotSums < sums.size() ? gotSums : 0].data, sums[gotSums < sums.size() ? gotSums : 0].last, top->sums__024__024last);
        if (valid[1] && r[1]) expect(1, gotCheck, check.size(), check[gotCheck < check.size() ? gotCheck : 0], -1, 0);
        if (valid[2] && r[2]) expect(2, gotTotals, totals.size(), totals[gotTotals < totals.size() ? gotTotals : 0], -1, 0);
        if (valid[3] && r[3]) expect(3, gotPackets, packets.size(), packets[gotPackets < packets.size() ? gotPackets : 0], -1, 0);
        for (int o = 0; o < 4; ++o) { held[o] = valid[o] && !r[o]; last[o] = data[o]; }
        tick(top);
    }

    if (gotSums != sums.size() || gotCheck != check.size() || gotTotals != totals.size() || gotPackets != packets.size()) {
        std::cerr << "FAIL: received sums " << gotSums << "/" << sums.size() << ", check " << gotCheck << "/" << check.size()
                  << ", totals " << gotTotals << "/" << totals.size() << ", packets " << gotPackets << "/" << packets.size() << std::endl;
        all_ok = false;
    }

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
