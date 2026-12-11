# Nasdaq order book replay in Java 21

Packing each price and quantity into one 64-bit level increased median throughput by 9.4% on Intel and 20.5% on Apple versus separate integer arrays. The packed implementation won in all six JVM processes for each stock. Both versions matched all ten reference levels on each side after every event.

## Packed levels versus separate arrays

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

## Earlier TreeMap comparisons

A fixed-depth order book built with sorted primitive arrays processed 1.70× as many events per second as a TreeMap on Intel and 2.19× as many on Apple. Both implementations matched all ten published prices and quantities on each side after every replayed event.

## Benchmark results

Median of nine trials per implementation, using LOBSTER Nasdaq samples from June 21, 2012.

| Symbol | Events | TreeMap events/s | Array events/s | Median p99, both | Events with a depth mismatch, either engine |
| --- | ---: | ---: | ---: | ---: | ---: |
| [INTC](arrays-INTC.txt) | 624,039 | 49,526,119 | 84,210,107 | 100 ns | 0 |
| [AAPL](arrays-AAPL.txt) | 400,390 | 19,906,728 | 43,585,082 | 100 ns | 0 |

An earlier [Intel experiment](results.txt) cached the best quote in the tree. The cached version processed 45.39 million events/s against 47.09 million for its paired baseline, with a median p99 of 100 ns for both.

## What the benchmark measures

Each trial replays identical predecoded events on one thread. The tree reads its best entry on each side after every update. The array implementation keeps prices and quantities in best-to-worst order and shifts adjacent entries when a level appears or disappears. Prices use integer units throughout.

The first snapshot initializes both books. The validator then compares each quote and all ten levels per side with the published snapshot. When a removal exposes the previously hidden eleventh level, the reference supplies its price and quantity. This occurred on 1,645 Intel events and 104,562 Apple events. Those newly supplied values have no independent check.

Four warmup rounds precede nine measured rounds with alternating execution order. Separate passes measure throughput and individual event latency. Results cover in-memory updates and quote retrieval, excluding CSV decoding, validation, disk and network. Per-event timings include timer overhead. The earlier TreeMap comparisons used one JVM process per symbol. All experiments used one trading session per symbol.

## Reproduce

Download the original [Intel ZIP](https://php.lobsterdata.com/info/sample/LOBSTER_SampleFile_INTC_2012-06-21_10.zip) and [Apple ZIP](https://php.lobsterdata.com/info/sample/LOBSTER_SampleFile_AAPL_2012-06-21_10.zip), and save them under the filenames below. From the repository root, using JDK 21:

    javac Replay.java
    java -Xms512m -Xmx512m Replay INTC10.zip arrays
    java -Xms512m -Xmx512m Replay AAPL10.zip arrays

Omit the arrays argument to reproduce the cached-tree comparison.
