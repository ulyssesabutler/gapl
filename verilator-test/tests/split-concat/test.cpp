#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <utility>
#include <vector>

// Layer 2, stage 3e.1: split, concat, to_stream and buffer under @ready_valid (see test.gapl). Packets of two
// header beats and a body of 1 to 6 beats arrive with random gaps and are forked three ways: decapsulated (the
// bodies alone, last kept), round-tripped (split, h1's bytes swapped, concatenated again), and keyed (h0 and h1
// split apart, then joined, h0 waiting in a one-item buffer, each key a one-beat stream). Separately, headers and
// bodies arriving on three independent channels are concatenated into packets. Every output sees random ready and
// must equal the model's. Verilator encodes '$' as __024.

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

static std::vector<int> packet(std::mt19937& rng) {
    std::uniform_int_distribution<int> word(0, 65535);
    std::uniform_int_distribution<int> length(1, 6);
    std::vector<int> p = {word(rng), word(rng)};
    for (int k = 0, n = length(rng); k < n; ++k) p.push_back(word(rng));
    return p;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::bernoulli_distribution ready(0.6);

    Source i, x, y, z;
    std::vector<Beat> outs, bodies, keys, ws;
    for (int n = 0; n < 20; ++n) {
        std::vector<int> p = packet(rng);
        for (size_t k = 0; k < p.size(); ++k) i.beats.push_back(Beat(p[k], k == p.size() - 1));
        outs.push_back(Beat(p[0], false));
        outs.push_back(Beat(((p[1] & 0xFF) << 8) | (p[1] >> 8), false));
        for (size_t k = 2; k < p.size(); ++k) {
            outs.push_back(Beat(p[k], k == p.size() - 1));
            bodies.push_back(Beat(p[k], k == p.size() - 1));
        }
        keys.push_back(Beat((p[0] & 0xFF) | ((p[1] & 0xFF) << 8), true));

        std::vector<int> q = packet(rng);
        x.beats.push_back(Beat(q[0], false));
        y.beats.push_back(Beat(q[1], false));
        for (size_t k = 2; k < q.size(); ++k) z.beats.push_back(Beat(q[k], k == q.size() - 1));
        for (size_t k = 0; k < q.size(); ++k) ws.push_back(Beat(q[k], k == q.size() - 1));
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0; top->x__024__024valid = 0; top->y__024__024valid = 0; top->z__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotOuts, gotBodies, gotKeys, gotWs;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotOuts.size() >= outs.size() && gotBodies.size() >= bodies.size() && gotKeys.size() >= keys.size() && gotWs.size() >= ws.size()) break;
        bool iV = i.offer(rng), xV = x.offer(rng), yV = y.offer(rng), zV = z.offer(rng);
        top->i__024data = i.current().first; top->i__024__024last = i.current().second; top->i__024__024valid = iV;
        top->x__024kind = x.current().first & 0xFF; top->x__024len = x.current().first >> 8; top->x__024__024valid = xV;
        top->y__024a = y.current().first & 0xFF; top->y__024b = y.current().first >> 8; top->y__024__024valid = yV;
        top->z__024data = z.current().first; top->z__024__024last = z.current().second; top->z__024__024valid = zV;
        bool oR = ready(rng), bR = ready(rng), kR = ready(rng), wR = ready(rng);
        top->o__024__024ready = oR; top->bodies__024__024ready = bR; top->keys__024__024ready = kR; top->w__024__024ready = wR;
        top->eval();

        if (top->o__024__024valid && oR) gotOuts.push_back(Beat(top->o__024data, top->o__024__024last));
        if (top->bodies__024__024valid && bR) gotBodies.push_back(Beat(top->bodies__024data, top->bodies__024__024last));
        if (top->keys__024__024valid && kR) gotKeys.push_back(Beat(top->keys__024data, top->keys__024__024last));
        if (top->w__024__024valid && wR) gotWs.push_back(Beat(top->w__024data, top->w__024__024last));
        bool iT = iV && top->i__024__024ready, xT = xV && top->x__024__024ready;
        bool yT = yV && top->y__024__024ready, zT = zV && top->z__024__024ready;

        tick(top);
        if (iT) i.taken();
        if (xT) x.taken();
        if (yT) y.taken();
        if (zT) z.taken();
    }

    bool ok = true;
    if (gotOuts != outs) { std::cerr << "FAIL seed " << seed << ": round trip differs (" << gotOuts.size() << " of " << outs.size() << ")" << std::endl; ok = false; }
    if (gotBodies != bodies) { std::cerr << "FAIL seed " << seed << ": bodies differ (" << gotBodies.size() << " of " << bodies.size() << ")" << std::endl; ok = false; }
    if (gotKeys != keys) { std::cerr << "FAIL seed " << seed << ": keys differ (" << gotKeys.size() << " of " << keys.size() << ")" << std::endl; ok = false; }
    if (gotWs != ws) { std::cerr << "FAIL seed " << seed << ": encapsulated differ (" << gotWs.size() << " of " << ws.size() << ")" << std::endl; ok = false; }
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
