#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <string>
#include <vector>

// Stage 2d, step 1 (see test.gapl): one harness for the unretimed and the retimed design, so it is
// latency-insensitive. Sources offer items with random gaps and hold each until it is taken; sinks raise ready at
// random. Every item must come out once, in order: o = chain(i) with i's `last`; s and d from each joined (x, y).
// While a sink holds ready low its valid must stay up and its data unchanged.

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
    top->i__024__024valid = 0;
    top->x__024__024valid = 0;
    top->y__024__024valid = 0;
    top->o__024__024ready = 0;
    top->s__024__024ready = 0;
    top->d__024__024ready = 0;
    tick(top);
    top->reset = 0;

    std::mt19937 rng(97531);
    std::uniform_int_distribution<int> word(0, 65535);
    std::bernoulli_distribution offer(0.7), ends(0.25), ready(0.6);

    // Every source's items, fixed up front: what each output must carry follows from them alone. (Unretimed, an
    // island with two outputs may deliver one before its inputs are taken, so expectations cannot wait for that.)
    const int items = 300;
    std::vector<Beat> I(items);
    std::vector<uint16_t> X(items), Y(items);
    for (int k = 0; k < items; ++k) {
        I[k] = {static_cast<uint16_t>(word(rng)), ends(rng)};
        X[k] = static_cast<uint16_t>(word(rng));
        Y[k] = static_cast<uint16_t>(word(rng));
    }
    int sentI = 0, sentX = 0, sentY = 0, gotO = 0, gotS = 0, gotD = 0;
    bool haveI = false, haveX = false, haveY = false;
    bool all_ok = true;
    // What each sink saw last cycle, to check an offered item is held while not taken.
    bool heldO = false, heldS = false, heldD = false;
    uint16_t lastO = 0, lastS = 0, lastD = 0;

    auto fail = [&](int t, const std::string& what) {
        if (all_ok) std::cerr << "FAIL cycle " << t << ": " << what << std::endl;
        all_ok = false;
    };

    for (int t = 0; t < 20000 && (gotO < items || gotS < items || gotD < items); ++t) {
        if (!haveI && sentI < items && offer(rng)) haveI = true;
        if (!haveX && sentX < items && offer(rng)) haveX = true;
        if (!haveY && sentY < items && offer(rng)) haveY = true;
        Beat curI = I[sentI < items ? sentI : 0];
        top->i = curI.data; top->i__024__024last = curI.last; top->i__024__024valid = haveI;
        top->x = X[sentX < items ? sentX : 0]; top->x__024__024valid = haveX;
        top->y = Y[sentY < items ? sentY : 0]; top->y__024__024valid = haveY;
        bool readyO = ready(rng), readyS = ready(rng), readyD = ready(rng);
        top->o__024__024ready = readyO;
        top->s__024__024ready = readyS;
        top->d__024__024ready = readyD;
        top->eval();

        if (heldO && !(top->o__024__024valid && top->o == lastO)) fail(t, "o dropped or changed an item before it was taken");
        if (heldS && !(top->s__024__024valid && top->s == lastS)) fail(t, "s dropped or changed an item before it was taken");
        if (heldD && !(top->d__024__024valid && top->d == lastD)) fail(t, "d dropped or changed an item before it was taken");

        // Inputs taken this cycle. x and y are joined: both are taken together.
        if (haveI && top->i__024__024ready) { haveI = false; ++sentI; }
        bool tookX = haveX && top->x__024__024ready, tookY = haveY && top->y__024__024ready;
        if (tookX != tookY) fail(t, "x and y taken separately");
        if (tookX && tookY) { haveX = haveY = false; ++sentX; ++sentY; }

        // Outputs taken this cycle, checked against the item they must be.
        if (top->o__024__024valid && readyO) {
            if (gotO >= items) fail(t, "o produced more items than were sent");
            else {
                uint16_t want = chain(I[gotO].data);
                if (top->o != want || top->o__024__024last != I[gotO].last)
                    fail(t, "o=" + std::to_string(top->o) + " last=" + std::to_string(top->o__024__024last) +
                            " expected " + std::to_string(want) + " last=" + std::to_string(I[gotO].last));
                ++gotO;
            }
        }
        if (top->s__024__024valid && readyS) {
            if (gotS >= items) fail(t, "s produced more items than were sent");
            else {
                uint16_t sum = static_cast<uint16_t>(X[gotS] + Y[gotS]);
                uint16_t want = static_cast<uint16_t>(static_cast<uint16_t>(sum + X[gotS]) + Y[gotS]);
                if (top->s != want) fail(t, "s=" + std::to_string(top->s) + " expected " + std::to_string(want));
                ++gotS;
            }
        }
        if (top->d__024__024valid && readyD) {
            if (gotD >= items) fail(t, "d produced more items than were sent");
            else {
                uint16_t want = static_cast<uint16_t>(X[gotD] ^ Y[gotD]);
                if (top->d != want) fail(t, "d=" + std::to_string(top->d) + " expected " + std::to_string(want));
                ++gotD;
            }
        }
        // An output may run ahead of its inputs by at most the item they are offering.
        if (gotO > sentI + 1 || gotS > sentX + 1 || gotD > sentX + 1) fail(t, "an output ran ahead of its inputs");
        heldO = top->o__024__024valid && !readyO; lastO = top->o;
        heldS = top->s__024__024valid && !readyS; lastS = top->s;
        heldD = top->d__024__024valid && !readyD; lastD = top->d;
        tick(top);
    }

    if (gotO != items || gotS != items || gotD != items) {
        std::cerr << "FAIL: received o=" << gotO << " s=" << gotS << " d=" << gotD << " of " << items << std::endl;
        all_ok = false;
    }

    top->final();
    delete top;
    return all_ok ? 0 : 1;
}
