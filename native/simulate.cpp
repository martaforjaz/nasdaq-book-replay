#include "scenarios.hpp"
#include <omp.h>

using namespace scenarios;

// Generate the same path diagnostics and policy tables on a CPU-only workstation.
int main(int argc, char** argv) try {
    check(argc == 5, "simulate quotes.csv output-prefix paths threads");
    auto tape = load_tape(argv[1]);
    int paths = std::stoi(argv[3]), threads = std::stoi(argv[4]);
    check(paths > 0 && paths <= 1'048'576 && threads > 0 && threads <= 64, "invalid paths or threads");
    omp_set_dynamic(0);
    Output output(paths);
    cpu<9>(tape, paths, output, threads);
    for (const auto& result : output.results)
        check(result.filled == shares && result.impact >= 0, "invalid fill");
    summarize(output, argv[2]);
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}
