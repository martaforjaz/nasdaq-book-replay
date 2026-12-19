#pragma once

#include "simulation.hpp"
#include <algorithm>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace scenarios {
inline void check(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

inline std::vector<Event> load_tape(const std::string& path) {
    std::ifstream input(path);
    std::string line;
    std::getline(input, line);
    check(line == "ns,bid,ask,bid_shares,ask_shares", "invalid tape header");
    std::vector<Event> events;
    long long previous = 0, previous_time = 0;
    while (std::getline(input, line)) {
        std::replace(line.begin(), line.end(), ',', ' ');
        std::istringstream row(line);
        long long ns, bid, ask, bids, asks;
        check(bool(row >> ns >> bid >> ask >> bids >> asks) && (row >> std::ws).eof(), "invalid event");
        check(ns >= previous_time && ns < 86400000000000LL && bid > 0 && ask > bid && ask <= 0xffffffffLL
              && (ask - bid) <= 16384 && bids > 0 && asks > 0 && bids <= 32767 && asks <= 32767,
              "outside validated timestamp, spread or depth range");
        if (previous) {
            long long delta = bid + ask - previous;
            check(std::abs(delta) <= 8192, "outside validated midpoint range");
            events.push_back({int(delta), int(ask - bid), int(bids), int(asks)});
        }
        previous_time = ns;
        previous = bid + ask;
    }
    check(events.size() >= block_steps && events.size() < 0xffffffffULL, "invalid event count");
    return events;
}

struct Output {
    std::vector<Result> results;
    std::vector<Features> features;
    explicit Output(u32 n) : results(arms * n), features(n) {}
};

template <int Width>
inline void cpu(const std::vector<Event>& tape, u32 paths, Output& out, int threads) {
#ifdef _OPENMP
#pragma omp parallel for num_threads(threads) schedule(static) if(threads > 1)
#else
    check(threads == 1, "parallel CPU runs require OpenMP");
#endif
    for (u32 i = 0; i < paths; ++i)
        for (int first = 0; first < arms; first += Width)
            simulate<Width>(tape.data(), u32(tape.size()), i, paths, first, out.results.data(), out.features.data());
}

inline void compare(const Output& expected, const Result* results, const Features* features) {
    for (std::size_t i = 0; i < expected.results.size(); ++i) {
        if (results[i] != expected.results[i] || results[i].filled != shares || results[i].impact < 0)
            throw std::runtime_error("incorrect policy result " + std::to_string(i));
    }
    for (std::size_t i = 0; i < expected.features.size(); ++i) {
        if (features[i] != expected.features[i] || features[i].squared_changes < 0)
            throw std::runtime_error("incorrect path features " + std::to_string(i));
    }
}

inline void summarize(const Output& out, const std::string& prefix) {
    u32 paths = u32(out.features.size());
    std::ofstream costs(prefix + "-costs.csv");
    check(costs.good(), "cannot open costs file");
    costs << "liquidity,strategy,paths,mean_cost_usd,p95_cost_usd,mean_impact_usd,mean_final_shares\n";
    const char* names[] = {"uniform", "depth", "adaptive"};
    const char* regimes[] = {"half", "actual", "double"};
    for (int arm = 0; arm < arms; arm++) {
        std::vector<int> distribution;
        double sum = 0, impact = 0, terminal = 0;
        for (u32 i = 0; i < paths; i++) {
            auto result = out.results[arm * paths + i];
            distribution.push_back(result.cost);
            sum += result.cost;
            impact += result.impact;
            terminal += result.terminal_shares;
        }
        std::sort(distribution.begin(), distribution.end());
        costs << std::fixed << std::setprecision(5) << regimes[arm / 3] << ',' << names[arm % 3] << ','
              << paths << ',' << sum / paths / 20000 << ',' << distribution[(95ULL * paths + 99) / 100 - 1]
                 / 20000.0 << ',' << impact / paths / 20000 << ',' << terminal / paths << '\n';
    }
    double rms = 0, imbalance = 0, micro = 0;
    for (auto f : out.features) {
        rms += std::sqrt(double(f.squared_changes) / steps) / 20000;
        imbalance += f.imbalance_q1024 / (1024.0 * steps);
        micro += f.micro_shift / (20000.0 * steps);
    }
    std::cout << "paths=" << paths << " mean_step_rms_usd=" << rms / paths
              << " mean_imbalance=" << imbalance / paths << " mean_micro_shift_usd=" << micro / paths << '\n';
}
} // namespace scenarios
