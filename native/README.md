# C++20 order book and CUDA scenario engine

The single-writer decoder follows the order of a Nasdaq message stream. The GPU operates on many independent **simulated execution paths** from the resulting quote history. The timings below distinguish the two workloads.

## Replaying the same bytes in Java and C++

[C++ source](book.hpp) · [Java source](../itch/ItchBook.java) · [Parity stream](../itch/NativeParity.java) · [Comparisons](results/native-parity.txt) · [Throughput](results/cpu.csv) · [Latency](results/cpu-latency.csv)

The C++ decoder reads big-endian fields with unaligned-safe loads, indexes orders by full 64-bit ID and recycles slots. Indices stay valid as the contiguous order pool grows. The best bid and ask sit at the ends of sorted vectors. Inserting at an existing best level takes a direct comparison. Other prices use binary search, with linear movement when a level appears or disappears.

In a separate validation pass, Java streams the exact message number, stock ID, bid, ask and both share counts after each update into the C++ checker. The checker also compares all final live orders, directory entries and occupied price levels. This avoids relying on a checksum alone.

| Archive prefix | Frames | Quotes matched | Final orders matched | Final levels matched | Differences |
| --- | ---: | ---: | ---: | ---: | ---: |
| Jan 30, 2019 | 18,000,000 | 16,674,160 | 1,511,464 | 638,420 | 0 |
| Jan 30, 2020 | 6,000,000 | 5,752,878 | 15,943 | 11,895 | 0 |

The [earlier Java audit](../README.md#what-the-audit-checks) compared the indexed engine with an independent TreeMap decoder. These checks establish agreement on the selected prefixes. They cannot rule out a shared misinterpretation of the ITCH specification.

| Archive | Engine | Million frames/s | p95 | p99 | p99.9 |
| --- | --- | ---: | ---: | ---: | ---: |
| 2019 | Java | 11.468 | 332 ns | 507 ns | 808 ns |
| 2019 | C++ | **18.110** | 309 ns | 483 ns | 964 ns |
| 2020 | Java | 26.657 | 101 ns | 197 ns | 468 ns |
| 2020 | C++ | **35.113** | 76 ns | 164 ns | 352 ns |

C++ processed **1.58×** and **1.32×** the Java rate. In 2019 C++ had a lower median p99 but a higher p99.9. An [earlier throughput run](results/pilot-throughput.csv) before adding the separate latency probe measured speedups of 1.61× and 1.33×. Both runs use the same archives. Different compilers, runtime behavior and memory layouts all contribute to the measured difference.

The [paired harness](compare.py) ran GCC 13.3 at -O3 with native CPU instructions and Temurin 21.0.13.1 in the same Linux container on an Intel Core Ultra 9 285. Both engines use one replay thread and the same raw inputs. A measured pass starts with an empty book, decodes every frame and consumes a common rolling quote digest. File reads, parity streaming and destruction of the finished book fall outside the timer. Java uses a 2 GiB heap. Process order reverses between the two repetitions. Each process runs two warmups and three measured passes. Rates are medians of the six individual rates. These measurements are separate from the earlier Windows JMH study.

Per-frame p99 uses a separate histogram with one clock pair per frame, two warmup passes and three measured passes in a fresh process. Times include administrative frames and timer overhead. Each p99 is the median of the three pass percentiles. A timer-pair baseline is included in the latency CSV. All results reflect a shared workstation.

## Resampling real quotes

The [exporter](replay.cpp) selects changed, uncrossed, two-sided AAPL quotes while replaying the complete prefix for every symbol. One input comprises 18,421 best-quote observations from 09:30 to about 09:34:41 ET in 2019. The other comprises 2,087 observations during the 2020 premarket, from 04:00 through 07:23 ET. Median displayed ask size was 200 and 100 shares respectively. The samples cover different times of day.

The [simulator](simulation.hpp) draws eight blocks of 16 consecutive midpoint changes and matching spreads and sizes, with replacement. Blocks may overlap. A step advances by one quote update, so elapsed time varies. Summing changes from a zero arrival midpoint avoids introducing a price jump between blocks. The [lowbias32](https://github.com/skeeto/hash-prospector#two-round-functions) integer mixer maps the path and block counter to a deterministic starting point with seed 20261219. All policies and liquidity settings use the same path. The larger runs include the paths in the smaller runs.

Each path supplies three diagnostics.

- Top-level imbalance is (bid shares − ask shares) divided by their sum, in signed units of 1/1024.
- The microprice proxy weights the ask by bid size and the bid by ask size. The reported difference from the midpoint is half the spread times imbalance, truncated to a half ITCH price unit.
- Volatility is summarized by the root mean square of midpoint changes per step. The adaptive schedule uses a trailing exponential average of absolute changes with weight 1/8 on the latest observation.

Each policy buys 1,024 hypothetical shares. The **uniform** policy targets eight shares per event and carries any shortfall forward. The **depth** policy requests 10% of displayed ask size rounded up, capped at 16 shares. The **adaptive** policy starts at eight, adds or removes four when the microprice deviates from the midpoint by more than one eighth of the full spread, and adds two when recent absolute movement exceeds one quarter of that spread. Decisions use the current and prior observations.

For each policy we test half, original and double displayed ask liquidity, floored at one share. This scales the simulated execution capacity, leaving the market signals unchanged. A regular fill is capped at one quarter of available depth, rounded down with a minimum of one. The final event fills any outstanding quantity. Reported terminal shares include the regular last slice.

For a fill of q shares against depth D, the illustrative temporary impact per share is one cent times q/D rounded up to the nearest $0.00005. A quarter of this impulse carries into the next event and prior residual impact decays by 1/8. The cost in dollars is the sum of fill quantities times the difference from the arrival midpoint, including half-spread, temporary impact and residual impact. Negative cost means the simulated price move more than offset those charges. [2019 policy results](results/AAPL2019-costs.csv) · [2020 policy results](results/AAPL2020-costs.csv)

| Input and policy | Mean cost at observed depth | p95 cost at observed depth | Mean cost at half depth | Mean impact charge at half depth |
| --- | ---: | ---: | ---: | ---: |
| 2019 uniform | $19.62 | $86.52 | $21.29 | $3.55 |
| 2019 depth | $21.94 | $77.09 | $22.39 | $2.75 |
| 2019 adaptive | $23.20 | $97.01 | $32.92 | $16.60 |
| 2020 uniform | $150.09 | $556.27 | $163.89 | $19.46 |
| 2020 depth | $156.00 | $575.93 | $325.95 | $184.38 |
| 2020 adaptive | $170.01 | $650.75 | $287.96 | $149.73 |

The half-depth 2020 case exposes a weakness of the depth policy. It left an average of 410 shares for the final event, compared with 68 at observed depth. The forced fill and the chosen impact penalty explain much of the simulated cost increase.

These are stress tests of computation. The paths reuse short historical sequences. Fill rules, replenishment and impact coefficients are illustrative. The simulator assumes liquidity can be reused at later observations, ignores queue priority and fees, and does not feed orders back into the market. It does not measure realized trading performance.

## CUDA vs CPU

The design follows the path-parallel decomposition in [NVIDIA's simulation example](https://developer.nvidia.com/blog/gpu-accelerate-algorithmic-trading-simulations-by-over-100x-with-numba/). Each CUDA thread advances sequentially through a path. The [CUDA C++ benchmark](benchmark.cu) evaluates three decompositions. Width 1 uses one thread for each policy and liquidity combination. Width 3 reuses market features across three policies. Width 9 fuses all nine combinations, trading fewer repeated calculations for more registers. Neighboring threads write adjacent path results. The CPU uses the same fused nine-way implementation with one thread and with OpenMP.

### Measured performance

Median milliseconds per batch on a GeForce RTX 5090 and an Intel Core Ultra 9 285. The CPU columns use one and eight OpenMP threads respectively. CUDA columns include host-to-device and device-to-host copies, the kernel and synchronization. [2019 measurements](results/AAPL2019-timings.csv) · [2020 measurements](results/AAPL2020-timings.csv)

| Tape | Paths | CPU 1 | CPU 8 | CUDA width 1 | CUDA width 3 | CUDA width 9 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 2019 | 4,096 | 16.923 | 2.429 | 0.285 | **0.274** | 0.352 |
| 2019 | 32,768 | 133.150 | 18.637 | 0.706 | **0.438** | 0.486 |
| 2019 | 131,072 | 537.190 | 70.106 | 1.977 | 1.282 | **1.183** |
| 2020 | 4,096 | 17.387 | 2.392 | 0.356 | **0.299** | 0.342 |
| 2020 | 32,768 | 138.798 | 19.881 | 0.447 | **0.428** | 0.483 |
| 2020 | 131,072 | 555.868 | 74.385 | 1.203 | **1.080** | 1.109 |

At 131,072 paths, each run evaluates **1,179,648 policy and liquidity combinations**. Each combination takes 128 quote steps. Comparing the same nine-way fusion on both backends, CUDA achieved **59.24×** and **67.10×** the eight-thread CPU rate. All three GPU variants agreed exactly with the CPU on every output in every measured run. The speedups apply to simulation after quote extraction. The ordered ITCH replay runs on the CPU.

Width 3 had the lowest median wall time in five of six measurements. Width 9 uses 72 registers per thread versus 40 for width 3 and 35 for width 1. At 128 threads per block the CUDA occupancy API reports theoretical occupancy limits of 58.3%, 100% and 100% respectively. These are resource limits. Actual occupancy was not measured. [2019 resource report](results/AAPL2019-profile.txt) · [2020 resource report](results/AAPL2020-profile.txt)

At the largest size, width 9 reduced kernel time from 1.271 to 0.368 ms on 2019 and from 0.468 to 0.379 ms on 2020 relative to width 1. Downloading the 20 MiB output from the width 9 kernel took 0.723 and 0.623 ms respectively, longer than either kernel. This limits the benefit from further kernel tuning when callers need every result. Timings come from one shared workstation. Small differences between variants may reflect run-to-run variation.

The [timing protocol](https://docs.nvidia.com/cuda/cuda-c-best-practices-guide/) uses 128 threads per block, pinned buffers, one nonblocking stream and CUDA events to separate upload, kernel and download. Wall time includes all three and a stream synchronization. Each run uploads the tape again and returns **every** result and feature vector to the host, 160 bytes per path. Device allocation, CSV loading, pinned buffer preparation, validation and summary statistics are excluded. The CPU starts with the tape in memory and writes the same full outputs. Both backends include block sampling, feature calculations and strategy execution. After warmup, each of the five methods occupies every timing position once. Medians are over five passes.

The [CPU checker](check.cpp) compares the three decompositions. An [independent Python implementation](check.py) uses arbitrary-precision integers on 257 paths for each input, including a synthetic stress case. Every CUDA pass compares each strategy's completion quantity, terminal fill, cost and impact, and every path's three feature sums with the CPU. Output buffers are poisoned before each kernel to catch skipped writes. Monetary arithmetic uses $0.00005 units. Bounds on midpoint changes, spread, share sizes and horizon keep costs within signed 32-bit range. Squared changes use 64-bit accumulation. Out-of-range tapes are rejected.

## Reproduce

From the repository root on Linux with GCC 13, Java 21 and Python 3.11 or newer, build and run the offline test.

    mkdir -p build/classes build/results
    javac -d build/classes itch/NativeParity.java
    g++ -std=c++20 -O3 -march=native -Wall -Wextra -Werror native/replay.cpp -o build/replay
    g++ -std=c++20 -O3 -march=native -Wall -Wextra -Werror -fopenmp native/check.cpp -o build/scenario_check
    python3 native/check.py

These commands obtain the [pinned Nasdaq inputs](../itch/samples.py), verify parity, benchmark CPU replay and generate the two AAPL tapes locally.

    python3 itch/samples.py build/data
    python3 native/compare.py build/data
    build/replay quotes build/data/01302019.itch AAPL 34200000000000 build/AAPL2019.csv
    build/replay quotes build/data/01302020.itch AAPL 0 build/AAPL2020.csv
    python3 native/check.py build/AAPL2019.csv build/AAPL2020.csv

The execution scenarios also run on a CPU without a CUDA toolkit. These commands generate the same policy cost tables with two OpenMP threads.

    g++ -std=c++20 -O3 -march=native -fopenmp native/simulate.cpp -o build/simulate
    build/simulate build/AAPL2019.csv build/results/AAPL2019 131072 2
    build/simulate build/AAPL2020.csv build/results/AAPL2020 131072 2

On the measured GPU with CUDA Toolkit 12.8.1, compile the benchmark and run both dates. Adjust the architecture to match other devices. The optional smoke test uses 257 paths to exercise a partially filled thread block.

    nvcc -std=c++20 -O3 -arch=sm_120 -Xcompiler=-fopenmp,-march=native -Xptxas=-v native/benchmark.cu -o build/scenario_bench
    build/scenario_bench build/AAPL2019.csv build/smoke 8 smoke
    build/scenario_bench build/AAPL2019.csv build/results/AAPL2019 8
    build/scenario_bench build/AAPL2020.csv build/results/AAPL2020 8
    python3 native/report.py build/results

To validate the archived result tables without the data, compiler or GPU, run `python3 native/report.py`.
