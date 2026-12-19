#include "scenarios.hpp"

using namespace scenarios;

int main(int argc, char** argv) try {
    check(argc == 2, "check quotes.csv");
    auto tape = load_tape(argv[1]);
    constexpr u32 paths = 257; // crosses two full 128-thread blocks plus one lane
    Output expected(paths), result(paths);
    cpu<1>(tape, paths, expected, 1);
    cpu<3>(tape, paths, result, 2);
    compare(expected, result.results.data(), result.features.data());
    cpu<9>(tape, paths, result, 2);
    compare(expected, result.results.data(), result.features.data());
    for (u32 i = 0; i < paths; ++i) {
        auto f = expected.features[i];
        std::cout << i << ',' << f.squared_changes << ',' << f.imbalance_q1024 << ',' << f.micro_shift;
        for (int arm = 0; arm < arms; arm++) {
            auto r = expected.results[arm * paths + i];
            std::cout << ',' << r.cost << ',' << r.impact << ',' << r.terminal_shares << ',' << r.filled;
        }
        std::cout << '\n';
    }
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}
