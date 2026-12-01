#include "Vtest.h"
#include <verilated.h>
#include <cstdint>
#include <iostream>
#include <random>
#include <vector>

// Layer 2, stage 3e.2: zip, take_front and drop_front, keep-agnostic (see test.gapl). Frames of 3 to 6 beats - 32
// random bytes each, the last with a random number of them marked in keep - are decapsulated at byte 14 (data and
// keep realigned separately and zipped back) and cut to their first 14 bytes; independently, lifecycles of 4-byte
// vectors are shifted by one element. Every output is the shifted lanes, zero-filled past the end. Random gaps and
// backpressure throughout. Verilator encodes '$' as __024 and carries a 256-bit port as eight 32-bit words.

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
    std::vector<int> bytes;   // lanes
    std::vector<int> keep;    // lanes, 0 or 1
    bool last;
    bool operator==(const Beat& o) const { return bytes == o.bytes && keep == o.keep && last == o.last; }
};

template <typename T>
struct Source {
    std::vector<T> items;
    size_t index = 0;
    bool holding = false;
    bool offer(std::mt19937& rng) {
        if (!holding) holding = index < items.size() && std::bernoulli_distribution(0.7)(rng);
        return holding;
    }
    bool has() const { return index < items.size(); }
    void taken() { ++index; holding = false; }
};

// A frame's lanes shifted down by `drop`, cut to `beats` beats of `width`, zero-filled past the end.
static std::vector<std::vector<int>> realigned(const std::vector<int>& lanes, int width, int drop, int beats) {
    std::vector<std::vector<int>> out(beats, std::vector<int>(width, 0));
    for (int k = 0; k < beats * width; ++k) {
        size_t from = k + drop;
        if (from < lanes.size()) out[k / width][k % width] = lanes[from];
    }
    return out;
}

static bool run(unsigned seed) {
    Vtest* top = new Vtest();
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> byte(0, 255);
    std::bernoulli_distribution ready(0.6);

    Source<Beat> i, v;
    std::vector<Beat> payloads, headers, vectors;
    for (int f = 0; f < 12; ++f) {
        int length = 3 + (int) (rng() % 4), valid = 1 + (int) (rng() % 32);
        std::vector<int> data, keep;
        for (int k = 0; k < length; ++k) {
            Beat b{{}, {}, k == length - 1};
            for (int l = 0; l < 32; ++l) { b.bytes.push_back(byte(rng)); b.keep.push_back(k < length - 1 || l < valid); }
            data.insert(data.end(), b.bytes.begin(), b.bytes.end());
            keep.insert(keep.end(), b.keep.begin(), b.keep.end());
            i.items.push_back(b);
        }
        auto d = realigned(data, 32, 14, length), kk = realigned(keep, 32, 14, length);
        for (int k = 0; k < length; ++k) payloads.push_back(Beat{d[k], kk[k], k == length - 1});
        auto hd = realigned(data, 32, 0, 1), hk = realigned(keep, 32, 0, 1);
        for (int l = 14; l < 32; ++l) { hd[0][l] = 0; hk[0][l] = 0; }
        headers.push_back(Beat{hd[0], hk[0], true});
    }
    for (int n = 0; n < 15; ++n) {
        int length = 1 + (int) (rng() % 4);
        std::vector<int> lanes;
        for (int k = 0; k < length; ++k) {
            Beat b{{}, {}, k == length - 1};
            for (int l = 0; l < 4; ++l) b.bytes.push_back(byte(rng));
            lanes.insert(lanes.end(), b.bytes.begin(), b.bytes.end());
            v.items.push_back(b);
        }
        auto s = realigned(lanes, 4, 1, length);
        for (int k = 0; k < length; ++k) vectors.push_back(Beat{s[k], {}, k == length - 1});
    }

    top->reset = 1;
    top->enable = 1;
    top->i__024__024valid = 0;
    top->v__024__024valid = 0;
    tick(top);
    top->reset = 0;
    tick(top);

    std::vector<Beat> gotPayloads, gotHeaders, gotVectors;
    for (int cycle = 0; cycle < 20000; ++cycle) {
        if (gotPayloads.size() >= payloads.size() && gotHeaders.size() >= headers.size() && gotVectors.size() >= vectors.size()) break;
        bool iV = i.offer(rng), vV = v.offer(rng);
        Beat ib = i.has() ? i.items[i.index] : Beat{std::vector<int>(32, 0), std::vector<int>(32, 0), false};
        for (int w = 0; w < 8; ++w) {
            uint32_t word = 0;
            for (int b = 0; b < 4; ++b) word |= uint32_t(ib.bytes[4 * w + b]) << (8 * b);
            top->i__024data[w] = word;
        }
        uint32_t keep = 0;
        for (int l = 0; l < 32; ++l) if (ib.keep[l]) keep |= 1u << l;
        top->i__024keep = keep; top->i__024__024last = ib.last; top->i__024__024valid = iV;
        Beat vb = v.has() ? v.items[v.index] : Beat{std::vector<int>(4, 0), {}, false};
        uint32_t vw = 0;
        for (int b = 0; b < 4; ++b) vw |= uint32_t(vb.bytes[b]) << (8 * b);
        top->v = vw; top->v__024__024last = vb.last; top->v__024__024valid = vV;
        bool pR = ready(rng), hR = ready(rng), wR = ready(rng);
        top->payload__024__024ready = pR; top->header__024__024ready = hR; top->w__024__024ready = wR;
        top->eval();

        auto read = [](const uint32_t* words, uint32_t keepWord, bool last) {
            Beat b{{}, {}, last};
            for (int l = 0; l < 32; ++l) { b.bytes.push_back((words[l / 4] >> (8 * (l % 4))) & 0xFF); b.keep.push_back((keepWord >> l) & 1); }
            return b;
        };
        if (top->payload__024__024valid && pR) gotPayloads.push_back(read(top->payload__024data, top->payload__024keep, top->payload__024__024last));
        if (top->header__024__024valid && hR) gotHeaders.push_back(read(top->header__024data, top->header__024keep, top->header__024__024last));
        if (top->w__024__024valid && wR) {
            Beat b{{}, {}, (bool) top->w__024__024last};
            for (int l = 0; l < 4; ++l) b.bytes.push_back((top->w >> (8 * l)) & 0xFF);
            gotVectors.push_back(b);
        }
        bool iT = iV && top->i__024__024ready, vT = vV && top->v__024__024ready;
        tick(top);
        if (iT) i.taken();
        if (vT) v.taken();
    }

    bool ok = true;
    if (!(gotPayloads == payloads)) { std::cerr << "FAIL seed " << seed << ": payloads differ (" << gotPayloads.size() << " of " << payloads.size() << ")" << std::endl; ok = false; }
    if (!(gotHeaders == headers)) { std::cerr << "FAIL seed " << seed << ": headers differ (" << gotHeaders.size() << " of " << headers.size() << ")" << std::endl; ok = false; }
    if (!(gotVectors == vectors)) { std::cerr << "FAIL seed " << seed << ": byte vectors differ (" << gotVectors.size() << " of " << vectors.size() << ")" << std::endl; ok = false; }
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
