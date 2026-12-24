# Nasdaq order book replay, fault recovery and CUDA simulation

I reconstructed the displayed order book from **24 million binary Nasdaq messages** across two dates, starting each session empty. Both indexed implementations agreed with a separately written Java reference on all **22,427,038 order updates**. Each passed **371,773,845 price and share checks** across the best ten occupied levels on each side.

I then tested whether a consumer could still receive every quote exactly once after a worker failed. In [loopback TCP trials](itch/TCP.md) with gaps, duplicates and an abrupt JVM restart, **all 22,427,038 quotes matched, with no missing or duplicate deliveries**. More frequent checkpoints reduced p99 latency during faults by **80.3% and 29.5%** on the two dates. The extra writes nearly doubled p99 on the clean 2019 feed.

The [binary replay](itch/ItchBook.java) tracks individual orders at every price. The [earlier experiment](#earlier-fixed-depth-experiment) tests packed arrays against published ten-level snapshots. They measure different workloads.

## C++20 replay and parallel execution scenarios

The [C++20 implementation](native/book.hpp) processed **18.11 and 35.11 million binary messages per second** on the two Nasdaq prefixes, respectively 1.58× and 1.32× the Java 21 rates measured in the same container. All **22,427,038 emitted quotes** matched Java exactly. All final open orders and price levels matched as well. The 2019 C++ p99 improved slightly, while p99.9 increased. [Paired tests and timings](native/README.md#replaying-the-same-bytes-in-java-and-c)

The [CUDA C++ simulator](native/README.md#cuda-vs-cpu) resamples historical AAPL quotes and evaluates three execution schedules across three liquidity settings. At **131,072 simulated paths per date**, a fused kernel on an RTX 5090 achieved **59× and 67×** the rate of the same calculation on eight OpenMP threads, including transfers and synchronization. All policy costs, fills and market features matched the CPU exactly. These are simulation timings. Sequential feed replay and quote extraction run separately on the CPU.

## Restart and transport failures

Two Java workers split the same historical feed by stock. The supervisor verifies quotes against a separate TreeMap implementation, restarts the failed worker and suppresses previously delivered quotes during replay. Every final order and price level matched the reference. The publisher offers 1.5 million frames per second throughout the test. This measures recovery on one machine with the supervisor still running.

| Nasdaq feed | Clean p99, 1 → 4 checkpoints | Fault p99, 1 → 4 checkpoints | Fault p99 reduction |
| --- | ---: | ---: | ---: |
| 2019, including the open | 15.99 → 30.05 ms | 523.68 → 103.17 ms | 80.3% |
| 2020, premarket | 35.36 → 30.91 ms | 272.01 → 191.79 ms | 29.5% |

Values are medians of three trials per setting, measured from actual burst release to verified delivery. They include queueing, checkpoint pauses and replay. Both policies used the same failure point. The four-checkpoint runs followed the single-checkpoint runs. [Read the method and raw results](itch/TCP.md#results) or run `python itch/tcp_report.py` to verify all 24 archived trials without downloading market data.

**36 fresh JVM runs, zero final state differences.** The [recovery drill](itch/RECOVERY.md) terminated a writer during checkpoint publication on each archive. On the 18-million-message sample, restoring the last valid checkpoint cut median launch-to-ready time from **2.85 s to 0.91 s**. After a deliberate corruption of that checkpoint, the reader fell back to an older one and recovered in **2.16 s**. All times include JVM startup and a full archive integrity check.

| Archive | Full replay | Restore at 95% | Corrupt latest, restore at 50% | Peak working set, full → 95% |
| --- | ---: | ---: | ---: | ---: |
| 2019 | 2,852 ms | 908 ms | 2,163 ms | 181 → 252 MiB |
| 2020 | 607 ms | 343 ms | 481 ms | 56 → 58 MiB |

The [offline transport drill](itch/TransportDrill.java) wrapped the original ITCH messages in simulated MoldUDP64 packets. It recovered **240,000 missing messages** after dropping 12,000 packets, skipped 3,000 duplicate packets and handled 3,000 reversed pairs. Both final books matched uninterrupted replay order by order and level by level. [Method, raw measurements and limitations](itch/RECOVERY.md)

## Nasdaq TotalView-ITCH 5.0

The [streaming reader](itch/ReplayFile.java) accepts plain or gzip files. Its 128 KiB input buffer handles messages split across reads. Memory for the book grows with the orders and price levels retained. A quote callback publishes the best displayed bid and ask with quantities after each order update.

| Session prefix, Eastern time | Messages | Order updates | Symbols with updates | Peak open orders | Price and quantity checks per indexed variant |
| --- | ---: | ---: | ---: | ---: | ---: |
| Jan 30, 2019 through 09:34:41 | 18,000,000 | 16,674,160 | 8,693 | 1,511,469 | 289,370,893 |
| Jan 30, 2020 through 07:23:09 | 6,000,000 | 5,752,878 | 2,976 | 16,032 | 82,402,952 |

Both prefixes start at the beginning of the [Nasdaq sample files](https://emi.nasdaq.com/ITCH/Nasdaq%20ITCH/). Only the first spans the regular market open. The second covers premarket activity. Both include the full stream of symbols in the selected interval. No snapshot supplies missing prices.

### What the audit checks

The [reference](itch/ReferenceBook.java) decodes sequential fields with ByteBuffer and uses immutable order records, a HashMap and two TreeMaps per stock. The optimized decoder uses big-endian field offsets, an order index with recycled nodes and sorted primitive arrays for aggregate depth. Shares and prices use integer arithmetic. The array's best level sits at the end to avoid shifting deeper levels on a best-price insertion.

The [lockstep audit](itch/Audit.java) checks message boundaries, open order count, each emitted quote, depth and the best ten prices and quantities on both sides of the affected symbol. At the end it compares every open order and every occupied level. It stops on the first difference. See [counts by message type and quote digests](itch/audit.txt).

Both implementations follow the same [ITCH 5.0 specification](https://www.nasdaqtrader.com/content/technicalsupport/specifications/dataproducts/NQTVITCHspecification.pdf). Agreement can miss shared interpretation errors. [Hand-computed examples](itch/BookTest.java) separately test execution at a different print price, replacement, partial cancellation, repeated directory records, hash collisions, unsigned quantities, 20,000 levels, fragmented reads and malformed input.

Scope covers visible adds, executions, cancellations, deletions and replacements (A, F, E, C, X, D, U). Non-displayed trades, cross prints and administrative messages do not change this displayed book. The book assumes ordered input and does not reconstruct queue position. The optional [MoldUDP64 receiver](itch/MoldReceiver.java) checks packet sequence before handing off frames.

### Throughput, allocation and latency

The **mixed** index scatters order IDs across buckets with multiplicative hashing. The **locality** variant keeps nearby IDs close by folding the 64-bit ID and masking the low bits. Both compare the full ID and handle collisions with chains. Locality depends on the ID distribution and may degrade for patterned IDs. The reference uses a different decoder and different collections, so the comparison between the two index variants isolates the hashing change.

| Prefix | Engine | Million frames/s | Allocated B/frame | p95 ns | p99 ns | p99.9 ns |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 2019 | Reference | 2.629 | 183.598 | 1,300 | 2,500 | 6,400 |
| 2019 | Mixed | 6.049 | 6.709 | 500 | 800 | 1,300 |
| 2019 | Locality | **10.159** | 6.709 | 600 | 900 | 2,200 |
| 2020 | Reference | 8.345 | 188.566 | 400 | 700 | 1,500 |
| 2020 | Mixed | **19.690** | 0.824 | 100 | 200 | 400 |
| 2020 | Locality | 19.525 | 0.824 | 100 | 200 | 400 |

The default locality index processed **3.86×** and **2.34×** the reference rate, with **96.3%** and **99.6%** fewer bytes allocated per message. On the busier 2019 prefix the locality change alone raised median throughput by 67.9% over mixed hashing, with a trade-off in tail latency. The mixed index had the lower measured p99 and p99.9. In 2020 the two indexed rates differed by less than 1%, well within the observed variation.

JMH 1.37 on OpenJDK 21.0.13.1, Windows 11, Intel Core Ultra 9 285, one worker and a 2 GiB heap. One invocation builds an empty book, decodes all in-memory binary frames, updates the book and consumes a digest of every emitted quote. The digest must match the audit. Disk reads, gzip decompression, network, audit and per-message timers are excluded.

Rates and allocated bytes per frame are medians of six measurements per configuration, two JVM forks with two warmups and three measured passes each. Allocation includes initial capacity and growth, measured with JMH's GC profiler. It differs from peak retained memory. [Raw rounds](itch/jmh.csv) include elapsed seconds and allocated bytes for every pass. Results reflect a shared workstation with variable load.

Per-frame latency comes from [separate runs](itch/latencies.txt) with a timer around each decoder call, including ignored messages. Each engine warms up twice and runs three times in rotating order. Reported percentiles are medians of pass percentiles. The Windows timer pair alone measured 100 ns at p99. Values near this floor have limited resolution. These are service times within a single replay thread, excluding arrival queues and network latency.

The [file reader](itch/stream.txt) also reproduced both digests using a 512 MiB heap. A single pass including file reads processed 7.50 and 11.59 million frames/s in date order. Those runs used local uncompressed files and may have benefited from the OS file cache. A separate [Java Flight Recorder profile](itch/profile.txt) of the 2019 locality run found 40 of 117 execution samples in price search and 39 in order lookup. The short profile suggests where to investigate further.

### Reproduce the binary replay

From the repository root with JDK 21 on PATH, run the deterministic tests without downloading market data.

    javac -Xlint:all -d build/classes Replay.java itch/BookTest.java itch/Audit.java itch/Probe.java itch/Recovery.java itch/RecoveryDrill.java itch/RecoveryTest.java itch/TransportDrill.java itch/TcpReplay.java itch/TcpBookWorker.java itch/TcpReplayTest.java
    java -cp build/classes itch.BookTest
    java -cp build/classes itch.RecoveryTest
    java -cp build/classes itch.TcpReplayTest
    java "-Ditch.fifths=true" -cp build/classes itch.TcpReplayTest

Python 3.10+ downloads and checksums 400 MiB of compressed ranges from Nasdaq. Allow about 1.2 GiB of disk for compressed and extracted samples. The downloader uses the standard library. Each output file ends on a complete message boundary.

    python itch/samples.py build/data
    java -Xmx3g -cp build/classes itch.Audit build/data/01302019.itch build/data/01302020.itch
    java -Xmx512m -cp build/classes itch.ReplayFile build/data/01302019.itch build/data/01302020.itch

The benchmark script verifies pinned JMH dependencies from Maven Central and writes jmh.json and jmh.csv in the sample folder. The two latency probes and Java Flight Recorder run separately.

    python itch/benchmark.py build/data
    java -Xms2g -Xmx2g -cp build/classes itch.Probe build/data/01302019.itch
    java -Xms2g -Xmx2g -cp build/classes itch.Probe build/data/01302020.itch
    java -Xms2g -Xmx2g -cp build/classes itch.Probe build/data/01302019.itch build/book.jfr
    jfr view hot-methods build/book.jfr

## Earlier fixed-depth experiment

Packing each price and quantity into one 64-bit level increased median throughput by 9.4% on Intel and 20.5% on Apple versus separate integer arrays. The packed implementation won in all six JVM processes for each stock. Both versions matched all ten reference levels on each side after every event.

### Packed levels versus separate arrays

| Session | Events | Separate arrays (million events/s) | Packed levels (million events/s) | Gain range by process | Median p99, both |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Intel trials](packed-INTC.txt) | 624,039 | 90.03 | 98.52 | 5.0–15.4% | 100 ns |
| [Apple trials](packed-AAPL.txt) | 400,390 | 44.36 | 53.44 | 16.3–23.7% | 100 ns |

Rates are medians of six process medians per stock. Each process compared both representations over nine measured rounds after warmup. The starting order alternated across processes. Packed levels use one array copy to shift adjacent prices and quantities together.

To repeat the comparison after compiling, run this PowerShell loop with the ZIP files listed below.

    foreach ($fork in 0..5) {
        $symbols = if ($fork % 2) { 'AAPL','INTC' } else { 'INTC','AAPL' }
        foreach ($symbol in $symbols) {
            java -Xms512m -Xmx512m Replay "${symbol}10.zip" packed ($fork % 2)
        }
    }

### Earlier TreeMap comparisons

A fixed-depth order book built with sorted primitive arrays processed 1.70× as many events per second as a TreeMap on Intel and 2.19× as many on Apple. Both implementations matched all ten published prices and quantities on each side after every replayed event.

### Benchmark results

Median of nine trials per implementation, using LOBSTER Nasdaq samples from June 21, 2012.

| Symbol | Events | TreeMap events/s | Array events/s | Median p99, both | Events with a depth mismatch, either engine |
| --- | ---: | ---: | ---: | ---: | ---: |
| [INTC](arrays-INTC.txt) | 624,039 | 49,526,119 | 84,210,107 | 100 ns | 0 |
| [AAPL](arrays-AAPL.txt) | 400,390 | 19,906,728 | 43,585,082 | 100 ns | 0 |

An earlier [Intel experiment](results.txt) cached the best quote in the tree. The cached version processed 45.39 million events/s against 47.09 million for its paired baseline, with a median p99 of 100 ns for both.

### What the fixed-depth benchmark measures

Each trial replays identical predecoded events on one thread. The tree reads its best entry on each side after every update. The array implementation keeps prices and quantities in best-to-worst order and shifts adjacent entries when a level appears or disappears. Prices use integer units throughout.

The first snapshot initializes both books. The validator then compares each quote and all ten levels per side with the published snapshot. When a removal exposes the previously hidden eleventh level, the reference supplies its price and quantity. This occurred on 1,645 Intel events and 104,562 Apple events. Those newly supplied values have no independent check.

Four warmup rounds precede nine measured rounds with alternating execution order. Separate passes measure throughput and individual event latency. Results cover in-memory updates and quote retrieval, excluding CSV decoding, validation, disk and network. Per-event timings include timer overhead. The earlier TreeMap comparisons used one JVM process per symbol. All experiments used one trading session per symbol.

### Reproduce the fixed-depth experiment

Download the original [Intel ZIP](https://php.lobsterdata.com/info/sample/LOBSTER_SampleFile_INTC_2012-06-21_10.zip) and [Apple ZIP](https://php.lobsterdata.com/info/sample/LOBSTER_SampleFile_AAPL_2012-06-21_10.zip), and save them under the filenames below. From the repository root, using JDK 21:

    javac Replay.java
    java -Xms512m -Xmx512m Replay INTC10.zip arrays
    java -Xms512m -Xmx512m Replay AAPL10.zip arrays

Omit the arrays argument to reproduce the cached-tree comparison.
