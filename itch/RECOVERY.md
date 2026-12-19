# Recovery from a stopped writer, corrupt checkpoints and missing packets

The input is an immutable, uncompressed Nasdaq ITCH archive. Two independent drills ask whether a restart or a transport fault changes the final displayed book. All [36 restart runs](recovery.csv) and both [transport runs](transport.txt) matched uninterrupted replay.

## Checkpoint design

The design draws on [Aeron's snapshot and log recovery model](https://aeron.io/docs/cluster-quickstart/high-availability/) and the [exchange-core Java matching engine](https://github.com/exchange-core/exchange-core), which supports snapshots and disk journals. Here the immutable ITCH file is the replay log. The implementation uses only the JDK and runs on one machine.

1. [Recovery](Recovery.java) checks the entire archive against a trusted SHA-256 digest. A changed archive stops recovery. Its open file handle stays in use for replay.
2. The single writer pauses between messages. [Checkpoint](Checkpoint.java) records the archive digest and length, consumed byte offset, frame count, rolling quote digest, last quote, stock directory and all open orders. The offset excludes any prefetched bytes. Sorting by order ID makes the encoding independent of hash bucket layout.
3. The writer appends a CRC32C, forces the temporary file to storage, closes it and publishes it with an atomic rename in the same directory. A reader ignores unpublished temporary files. The platform must support atomic moves.
4. The reader checks the latest eligible generation first. It validates the checksum, version, source, cursor and record counts, then reconstructs aggregate levels from the orders. If that fails, it tries earlier snapshots and finally replays the verified archive from the beginning.

This design assumes a trusted directory, a single writer and an immutable archive. CRC32C detects accidental damage. It provides no protection against a malicious writer. The test covers abrupt process exit on a local filesystem. It does not establish durability across a power loss or filesystem failure. Snapshot publication is synchronous and the codec limits each snapshot to 128 MiB. Retention and cleanup of old generations are left to the operator.

## Measured restart cost

The [Python harness](recovery_bench.py) starts a [disposable writer JVM](RecoveryDrill.java) per archive. Each writes checkpoints after 50% and 95% of the messages. At 99% the child halts after forcing a third file and before its rename. The harness checks that two published files and one pending file remain. The corruption scenario flips one byte in a private copy of the 95% checkpoint.

Each date uses six repetitions per mode, one for every permutation of the three modes. Each trial starts a fresh JVM. A timer in the parent starts before process creation and stops when it receives the ready line. This includes JVM startup, the SHA-256 pass, any snapshot validation and reconstruction, replay to the end of the archive, and the digest check. The [CSV](recovery.csv) also records Java-only elapsed time. The post-run exact comparison is excluded from both timers.

| Archive and mode | Frames replayed | Median launch to ready | Observed range | Median peak process working set |
| --- | ---: | ---: | ---: | ---: |
| 2019 full | 18,000,000 | 2,852 ms | 2,178–3,499 ms | 181.4 MiB |
| 2019 latest | 900,000 | 908 ms | 777–1,238 ms | 252.1 MiB |
| 2019 fallback | 9,000,000 | 2,163 ms | 1,776–2,817 ms | 216.2 MiB |
| 2020 full | 6,000,000 | 607 ms | 546–969 ms | 56.1 MiB |
| 2020 latest | 300,000 | 343 ms | 238–406 ms | 58.3 MiB |
| 2020 fallback | 3,000,000 | 481 ms | 439–662 ms | 57.7 MiB |

The latest valid checkpoint recovered faster than a full replay in all 12 paired rounds. The fallback won 10 of 12. The larger 2019 book shows the cost of reading a snapshot while rebuilding over 1.5 million live orders. Median peak working set rose by about 71 MiB. Its [95% checkpoint](saves.csv) occupied 33,208,170 bytes and took 204 ms to write in one observed run. Write times are single observations and are excluded from restart measurements.

The worker verifies the earlier independent audit's quote digest before announcing readiness. It then builds a second book from byte zero and compares the exact cursor, last quote, digest, directory, all open order IDs, symbols, sides, prices, shares and every occupied price level. The two strategies share the book implementation. This isolates recovery faults. The [separate reference audit](Audit.java) checks the decoder and book logic.

Measurements used OpenJDK 21.0.13.1 on Windows 11 with an Intel Core Ultra 9 285. Each worker used a 32 MiB initial heap, a 512 MiB maximum heap and two active JVM processors. The replay loop used a single thread. Windows peak working set was sampled with psutil 7.2.2 while the worker waited for the verification command. The shared machine and OS file cache can affect timing. A fresh JVM does not imply a cold disk cache.

## Missing and duplicate messages

The plain ITCH archive contains no MoldUDP64 sequence numbers. The [drill](TransportDrill.java) wraps the original payloads in synthetic packets, 20 messages per packet, with a session ID and a sequence number for the first message. The [Nasdaq MoldUDP64 specification, pages 3–6](https://www.nasdaqtrader.com/content/technicalsupport/specifications/dataproducts/moldudp64.pdf) defines the downstream header, heartbeat, end marker and retransmission request.

The [receiver](MoldReceiver.java) checks the entire frame layout before delivery, rejects other sessions, suppresses already delivered sequences and returns a 20-byte request for missing messages. A caller retains the future packet until the gap closes. If only part of a burst is retransmitted, retrying the held packet requests the remaining gap. The drill uses positive signed 64-bit sequence numbers and checks for overflow. A business-level decoder failure stops that receiver.

Each group of 100 packets uses one fault at a seeded position. The modes rotate across duplication, reversal of an adjacent pair, one dropped packet and a three-packet drop. The harness supplies lost messages from the source and resubmits delayed packets. It checks the session, starting sequence and count on every request.

| Archive | Synthetic packets | Dropped packets | Reversed pairs | Duplicate packets | Missing messages recovered | Duplicate messages suppressed |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 2019 | 900,000 | 9,000 | 2,250 | 2,250 | 180,000 | 45,000 |
| 2020 | 300,000 | 3,000 | 750 | 750 | 60,000 | 15,000 |

These [results](transport.txt) cover offline transport faults. They do not measure a live exchange feed, UDP latency, server availability or the effects of network congestion. The two drills run separately and make no guarantee about external consumers receiving a quote exactly once.

## Reproduce

Run from the repository root with JDK 21 and Python 3.10+. The first two tests need no data or network access. Expected warnings identify deliberately corrupted snapshots.

    javac -Xlint:all -d build/classes Replay.java itch/BookTest.java itch/Audit.java itch/Probe.java itch/Recovery.java itch/RecoveryDrill.java itch/RecoveryTest.java itch/TransportDrill.java
    java -cp build/classes itch.BookTest
    java -cp build/classes itch.RecoveryTest

Use the [original samples](samples.py). The restart harness writes CSVs under build/recovery. Install psutil for the Windows memory column. Other platforms or runs without psutil leave that field empty.

    python itch/samples.py build/data
    python itch/recovery_bench.py build/data
    java -Xmx512m -XX:ActiveProcessorCount=2 -cp build/classes itch.TransportDrill build/data/01302019.itch build/data/01302020.itch

To save a checkpoint and resume it manually, use the SHA-256 for the extracted 2020 sample and a directory dedicated to that archive.

    java -cp build/classes itch.Recovery build/data/01302020.itch 6833296c1f9b51ffcbe38cbf396d536e55a047ca43671f07d14d1f27d61831cd build/checkpoints20 5700000
    java -cp build/classes itch.Recovery build/data/01302020.itch 6833296c1f9b51ffcbe38cbf396d536e55a047ca43671f07d14d1f27d61831cd build/checkpoints20
