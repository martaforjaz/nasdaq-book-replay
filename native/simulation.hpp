#pragma once

#include <cstdint>

#ifdef __CUDACC__
#define ITCH_HD __host__ __device__
#else
#define ITCH_HD
#endif

namespace scenarios {
using u32 = std::uint32_t;
constexpr int steps = 128, block_steps = 16, shares = 1024, arms = 9;
constexpr u32 seed = 20261219;

// Prices are measured in $0.00005. delta is twice the midpoint change,
// spread is twice the distance from the midpoint to the ask in ITCH units.
struct alignas(16) Event {
    int delta, spread, bids, asks;
};

struct alignas(16) Features {
    std::int64_t squared_changes;
    int imbalance_q1024, micro_shift;
    bool operator==(const Features&) const = default;
};

struct alignas(16) Result {
    int cost, impact, terminal_shares, filled;
    bool operator==(const Result&) const = default;
};
static_assert(sizeof(Event) == 16 && sizeof(Result) == 16 && sizeof(Features) == 16);

// Same counter and starting event for all strategies, on both host and device.
// Counter mixing follows lowbias32 from https://github.com/skeeto/hash-prospector
ITCH_HD inline u32 start_of_block(u32 path, u32 block, u32 count) {
    u32 x = (path * (steps / block_steps) + block) ^ seed;
    x ^= x >> 16;
    x *= 0x7feb352dU;
    x ^= x >> 15;
    x *= 0x846ca68bU;
    x ^= x >> 16;
    return u32((std::uint64_t(x) * (count - block_steps + 1)) >> 32);
}

ITCH_HD inline int smaller(int a, int b) { return a < b ? a : b; }
ITCH_HD inline int larger(int a, int b) { return a > b ? a : b; }

struct Position {
    int remaining = shares;
    int residual = 0, cost = 0, impact = 0, terminal = 0;

    ITCH_HD void trade(int strategy, int step, int depth, int mid, int spread, int adaptive) {
        if (!remaining) return;
        int requested;
        if (strategy == 0) {
            // Keep pace with a uniform cumulative schedule, carrying unfilled shares.
            requested = (step + 1) * (shares / steps) - (shares - remaining);
        } else if (strategy == 1) {
            requested = smaller(16, (depth + 9) / 10);
        } else {
            requested = adaptive;
        }
        int qty = smaller(remaining, smaller(requested, larger(1, depth / 4)));
        if (step + 1 == steps) {
            qty = remaining;
            terminal = qty;
        }
        // Hypothetical temporary impact of one cent per displayed ask consumed.
        const int temporary = (200 * qty + depth - 1) / depth;
        const int penalty = qty * (temporary + residual);
        cost += qty * (mid + spread) + penalty;
        impact += penalty;
        residual = (7 * residual) / 8 + temporary / 4;
        remaining -= qty;
    }
};

// Width 1 = independent arm, 3 = one liquidity level, 9 = all arms on one path.
// Output layout is [arm][path] to keep neighboring CUDA stores contiguous.
template <int Width>
ITCH_HD inline void simulate(const Event* events, u32 count, u32 path, u32 paths, int first_arm,
                             Result* results, Features* features) {
    static_assert(Width == 1 || Width == 3 || Width == 9);
    Position positions[Width];
    Features sums{};
    int mid = 0, volatility = 0;
    for (int block = 0; block < steps / block_steps; ++block) {
        u32 base = start_of_block(path, block, count);
        for (int j = 0; j < block_steps; ++j) {
            Event e = events[base + j];
            int step = block * block_steps + j;
            mid += e.delta;
            int difference = e.bids - e.asks, depth = e.bids + e.asks;
            int micro = e.spread * difference / depth;
            volatility = (7 * volatility + (e.delta < 0 ? -e.delta : e.delta)) / 8;
            int bias = 4 * micro > e.spread ? 4 : 4 * micro < -e.spread ? -4 : 0;
            int adaptive = shares / steps + bias + (volatility > e.spread / 2 ? 2 : 0);
            if (first_arm == 0) {
                sums.squared_changes += std::int64_t(e.delta) * e.delta;
                sums.imbalance_q1024 += 1024 * difference / depth;
                sums.micro_shift += micro;
            }
#ifdef __CUDA_ARCH__
#pragma unroll
#endif
            for (int k = 0; k < Width; k++) {
                int arm = first_arm + k;
                int liquidity = arm / 3;
                int ask_depth = liquidity == 0 ? larger(1, e.asks / 2) :
                                liquidity == 1 ? e.asks : 2 * e.asks;
                positions[k].trade(arm % 3, step, ask_depth, mid, e.spread, adaptive);
            }
        }
    }
    if (first_arm == 0) features[path] = sums;
#ifdef __CUDA_ARCH__
#pragma unroll
#endif
    for (int k = 0; k < Width; ++k) {
        auto& p = positions[k];
        results[(first_arm + k) * paths + path] = {p.cost, p.impact, p.terminal, shares - p.remaining};
    }
}
} // namespace scenarios
#undef ITCH_HD
