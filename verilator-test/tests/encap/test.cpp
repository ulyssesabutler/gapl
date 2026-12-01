#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <vector>

// Layer 2, stage 3e.3: splice and trim_last (see test.gapl). Header frames (1 or 2 beats), payload frames (1 to 4
// beats) and frames to decapsulate (1 to 5 beats) arrive on independent channels with random gaps, every last beat
// holding a random number of bytes. `framed` must be each header's first 14 bytes followed by its payload,
// `payload` each frame past byte 14 - both worked out on lanes, then with an all-empty last beat removed. Random
// backpressure on both outputs. Verilator encodes '$' as __024 and carries a 256-bit port as eight 32-bit words.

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

struct Beat {
    std::vector<int> bytes;
    std::vector<int> keep;
    bool last;
    bool operator==(const Beat& o) const { return bytes == o.bytes && keep == o.keep && last == o.last; }
};

struct Source {
    std::vector<Beat> beats;
    size_t index = 0;
    bool holding = false;
    bool offer(std::mt19937& rng) {
        if (!holding) holding = index < beats.size() && std::bernoulli_distribution(0.7)(rng);
        return holding;
    }
    Beat current() const { return index < beats.size() ? beats[index] : Beat{std::vector<int>(32, 0), std::vector<int>(32, 0), false}; }
    void taken() { ++index; holding = false; }
};

static std::vector<Beat> frame(std::mt19937& rng, int length) {
    int valid = 1 + (int) (rng() % 32);
    std::vector<Beat> f;
    for (int k = 0; k < length; ++k) {
        Beat b{{}, {}, k == length - 1};
        for (int l = 0; l < 32; ++l) { b.bytes.push_back((int) (rng() % 256)); b.keep.push_back(k < length - 1 || l < valid); }
        f.push_back(b);
    }
    return f;
}

// Lanes into beats, zero-filled; then an empty last beat dropped, never a lifecycle's only one.
static std::vector<Beat> beats(std::vector<int> bytes, std::vector<int> keep) {
    int count = (int) (bytes.size() + 31) / 32;
    bytes.resize(count * 32, 0);
    keep.resize(count * 32, 0);
    std::vector<Beat> out;
    for (int k = 0; k < count; ++k) {
        out.push_back(Beat{std::vector<int>(bytes.begin() + 32 * k, bytes.begin() + 32 * k + 32),
                           std::vector<int>(keep.begin() + 32 * k, keep.begin() + 32 * k + 32), k == count - 1});
    }
    bool empty = true;
    for (int b : out.back().keep) if (b) empty = false;
    if (out.size() > 1 && empty) { out.pop_back(); out.back().last = true; }
    return out;
}

static void drive(uint32_t* data, uint32_t& keep, const Beat& b) {
    for (int w = 0; w < 8; ++w) {
        uint32_t word = 0;
        for (int k = 0; k < 4; ++k) word |= uint32_t(b.bytes[4 * w + k]) << (8 * k);
        data[w] = word;
    }
    keep = 0;
    for (int l = 0; l < 32; ++l) if (b.keep[l]) keep |= 1u << l;
}

static Beat read(const uint32_t* data, uint32_t keep, bool last) {
    Beat b{{}, {}, last};
    for (int l = 0; l < 32; ++l) { b.bytes.push_back((data[l / 4] >> (8 * (l % 4))) & 0xFF); b.keep.push_back((keep >> l) & 1); }
    return b;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::bernoulli_distribution ready(0.6);

    Source h, p, i;
    std::vector<Beat> framed, stripped;
    for (int n = 0; n < 15; ++n) {
        auto hf = frame(rng, 1 + (int) (rng() % 2)), pf = frame(rng, 1 + (int) (rng() % 4)), f = frame(rng, 1 + (int) (rng() % 5));
        h.beats.insert(h.beats.end(), hf.begin(), hf.end());
        p.beats.insert(p.beats.end(), pf.begin(), pf.end());
        i.beats.insert(i.beats.end(), f.begin(), f.end());
        std::vector<int> bytes, keep;
        for (int l = 0; l < 14; ++l) { bytes.push_back(hf[0].bytes[l]); keep.push_back(hf[0].keep[l]); }
        for (auto& b : pf) { bytes.insert(bytes.end(), b.bytes.begin(), b.bytes.end()); keep.insert(keep.end(), b.keep.begin(), b.keep.end()); }
        for (auto& b : beats(bytes, keep)) framed.push_back(b);
        bytes.clear(); keep.clear();
        for (auto& b : f) { bytes.insert(bytes.end(), b.bytes.begin(), b.bytes.end()); keep.insert(keep.end(), b.keep.begin(), b.keep.end()); }
        bytes.erase(bytes.begin(), bytes.begin() + 14);
        keep.erase(keep.begin(), keep.begin() + 14);
        bytes.resize(f.size() * 32, 0);
        keep.resize(f.size() * 32 - 14, 0);
        for (auto& b : beats(bytes, keep)) stripped.push_back(b);
    }

    top->reset = 1;
    top->enable = 1;
    top->h__024__024valid = 0; top->p__024__024valid = 0; top->i__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotFramed, gotStripped;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotFramed.size() >= framed.size() && gotStripped.size() >= stripped.size()) break;
        bool hV = h.offer(rng), pV = p.offer(rng), iV = i.offer(rng);
        uint32_t keep;
        drive(top->h__024data, keep, h.current()); top->h__024keep = keep; top->h__024__024last = h.current().last; top->h__024__024valid = hV;
        drive(top->p__024data, keep, p.current()); top->p__024keep = keep; top->p__024__024last = p.current().last; top->p__024__024valid = pV;
        drive(top->i__024data, keep, i.current()); top->i__024keep = keep; top->i__024__024last = i.current().last; top->i__024__024valid = iV;
        bool fR = ready(rng), sR = ready(rng);
        top->framed__024__024ready = fR; top->payload__024__024ready = sR;
        top->eval();
        if (top->framed__024__024valid && fR) gotFramed.push_back(read(top->framed__024data, top->framed__024keep, top->framed__024__024last));
        if (top->payload__024__024valid && sR) gotStripped.push_back(read(top->payload__024data, top->payload__024keep, top->payload__024__024last));
        bool hT = hV && top->h__024__024ready, pT = pV && top->p__024__024ready, iT = iV && top->i__024__024ready;
        tick(top);
        if (hT) h.taken();
        if (pT) p.taken();
        if (iT) i.taken();
    }

    bool ok = true;
    if (!(gotFramed == framed)) { std::cerr << "FAIL seed " << seed << ": encapsulated differ (" << gotFramed.size() << " of " << framed.size() << ")" << std::endl; ok = false; }
    if (!(gotStripped == stripped)) { std::cerr << "FAIL seed " << seed << ": decapsulated differ (" << gotStripped.size() << " of " << stripped.size() << ")" << std::endl; ok = false; }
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
