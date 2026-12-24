# Replaying Nasdaq data over TCP while a book process restarts

Can a quote consumer keep receiving correct prices and quantities if one book process exits during a burst? This drill tests the same archived messages under two conditions. The control writes checkpoints and stays online. The fault run also receives sequence gaps and duplicate requests, then loses one worker halfway through an update batch. Both runs continue publishing incoming work on the original schedule.

## Method

1. [TcpReplay](TcpReplay.java) precomputes expected quotes from the original binary stream with the separate [TreeMap decoder](ReferenceBook.java). It routes every frame by Nasdaq stock locate modulo two. Each symbol stays on one worker and retains its original order. The two streams need no global merge. Offline preprocessing also computes a SHA-256 identifier for each shard and an index of its original frame offsets.
2. A publisher releases bursts of 4,096 frames at a target rate of 1.5 million input frames/s, roughly one burst every 2.73 ms. It advances a shared cursor over the immutable replay log independently of either worker. A stalled worker builds a backlog while the other continues. The two client threads wait for a full local batch of 512 messages or the final partial batch. Each sends one request at a time on its own loopback TCP connection with TCP_NODELAY.
3. Two [worker JVMs](TcpBookWorker.java) each maintain one single-writer book. They acknowledge the next expected sequence number and return the stock, bid and ask prices and quantities for every order update, tagged by its position in the batch. No worker needs to load the archived data or the reference. The initial design saves a synchronous checkpoint one third of the way through each stream. The follow-up saves four, at 20%, 40%, 60% and 80%. All cursors round down to a batch boundary.
4. The supervisor validates every quote in sequence against the precomputed answers, including repeated output during recovery. A per-shard high-water mark suppresses replays. The verifier rejects a gap, late duplicate, wrong price, wrong size or unexpected quote. After streaming it compares every outstanding order and occupied price level against the original reference. Failed validations abort instead of recording a successful row.

### Fault schedule

The sender deliberately skips 16 messages at the start of approximately every tenth of each shard. This is an application-level omission, since TCP already provides ordered delivery. The worker rejects the sequence jump and returns its cursor, causing a resend from the missing sequence. The sender then duplicates the entire corrected 512-frame batch. The worker replies with the unchanged cursor and no quotes. Faults occur only on full batches, and a restart takes priority if scheduled at the same point.

At 50% of shard 0, the worker halts abruptly after processing 256 frames inside a 512-frame batch, before returning a reply. The supervisor checks the child exit status, starts a fresh JVM, reconnects, restores the earlier checkpoint and replays from its cursor. It compares the regenerated quotes and forwards only previously unseen results. Neither the publisher nor shard 1 restarts.

### Timing

* The main percentiles use actual burst release to the first verified delivery of each quote, including queueing, batching, request construction, TCP in both directions, book updates, checkpoint pauses, restart delays, replay and verification. The same JVM records both timestamps with System.nanoTime. The time before a late publisher release is outside this metric. The workload is paced independently of the original historical timestamps.
* The secondary send percentiles start just before the successful TCP write and end at verification. They exclude time waiting for release, a batch, an earlier failed request or a replacement worker. They cannot measure recovery impact on their own.
* Throughput counts original input frames divided by time from the publisher start until both final reply batches have been verified. Retransmissions add time but no credit. Each trial uses fresh worker processes. Initial worker startup, source indexing, loading the archive, constructing the reference, and the final snapshot comparison are outside the timed path. The first timed updates include worker warm-up. Each shard starts saving a final snapshot after its own last reply, which can overlap a slower peer.
* Recovery starts just before sending the interrupted batch. Reconnection ends when the fresh JVM acknowledges its checkpoint. Resumption ends at verification of the first new batch beyond the consumer cursor. Catch-up ends when fewer than one full batch of published messages remains for that shard or the stream finishes.
* Each row summarizes the nearest-rank percentiles across all delivered quotes. Tables report the median of three trial statistics, without pooling. A shared Windows host runs OpenJDK 21.0.13.1 with serial GC, two active processor slots for the supervisor and one per worker. There are three main supervisor tasks and two single-threaded book loops, with additional JVM runtime threads. Results vary with scheduling, storage, other workloads and JIT compilation.

## Results

See the original [2019 rows](tcp-2019.csv) and [2020 rows](tcp-2020.csv) and the four-checkpoint [2019 rows](tcp-fifths-2019.csv) and [2020 rows](tcp-fifths-2020.csv). Both archives begin at session start and cover all symbols. The 2019 prefix includes the regular open. The 2020 prefix covers premarket only. Each condition runs three times on the same data, alternating whether the clean or fault run goes first. The four-checkpoint series was run after the initial series on a shared machine, so this is a follow-up comparison, not a randomized comparison of checkpoint policies.

| Archive | Snapshots | Condition | Input frames/s | Quotes/s | p50 ms | p99 ms | p99.9 ms |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 2019 | 1 | Clean | 1,498,863 | 1,388,460 | 2.51 | 15.99 | 53.80 |
| 2019 | 1 | Faults | 1,498,862 | 1,388,459 | 2.76 | 523.68 | 674.65 |
| 2019 | 4 | Clean | 1,498,394 | 1,388,026 | 2.17 | 30.05 | 80.94 |
| 2019 | 4 | Faults | 1,498,910 | 1,388,504 | 2.17 | 103.17 | 285.95 |
| 2020 | 1 | Clean | 1,495,346 | 1,433,757 | 2.29 | 35.36 | 60.81 |
| 2020 | 1 | Faults | 1,496,850 | 1,435,199 | 2.36 | 272.01 | 312.98 |
| 2020 | 4 | Clean | 1,498,556 | 1,436,834 | 2.09 | 30.91 | 57.67 |
| 2020 | 4 | Faults | 1,497,124 | 1,435,462 | 2.14 | 191.79 | 239.07 |

The supervisor delivered exactly 16,674,160 verified quotes from 18 million 2019 frames and 5,752,878 from 6 million 2020 frames in each run. No run showed a missing, duplicated or mismatched quote. Final state matched on all 1,511,464 open orders in 2019 and 15,943 in 2020. These totals are distinct observations from two prefixes, not multiplied by the number of trials.

| Archive | Snapshots | Gaps | Initially omitted | Duplicate frames sent | Replayed frames | Replayed quotes suppressed | Reconnect ms | Resume ms | Catch up ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2019 | 1 | 20 | 320 | 10,240 | 1,530,880 | 1,526,530 | 138.09 | 682.81 | 905.93 |
| 2019 | 4 | 20 | 320 | 10,240 | 918,528 | 915,734 | 103.43 | 296.33 | 350.13 |
| 2020 | 1 | 19 | 304 | 9,728 | 591,360 | 591,120 | 131.97 | 314.06 | 408.54 |
| 2020 | 4 | 19 | 304 | 9,728 | 354,816 | 354,654 | 118.50 | 236.12 | 302.85 |

Replayed frames count previously acknowledged frames the new process must rebuild. The 256 frames processed in the interrupted batch did not reach the supervisor and are excluded from this count. The 2019 baseline makes the queueing penalty especially visible. The p99 from the successful socket write to verification was just 0.52 ms even with faults, while p99 from initial release reached 523.68 ms.

Four checkpoints reduced the number of acknowledged frames to replay by 40% on both dates. Under the fixed failure schedule, release-to-verification p99 fell in all six comparisons, by 80.3% at the 2019 median and 29.5% at the 2020 median. Catch-up time fell by 61.4% and 25.9%, respectively. Each comparison uses the same crash point. A failure just before a scheduled checkpoint could yield different savings.

The additional writes have a cost. In all three clean 2019 runs, p99 rose with four checkpoints, from 15.99 to 30.05 ms at the median. In 2020 the median fell but only one of the three clean pairs improved. A team prioritizing normal tail latency would have a reason to retain the single checkpoint or test asynchronous snapshot publication. The near-identical rates reflect the fixed offered load and available catch-up time.

## Reproduce

Use JDK 21 and Python 3.10 or newer. Commands assume the repository root. The smoke test uses a tiny generated two-symbol feed and disposable Java processes. The full benchmark needs loopback TCP, local temporary storage that supports atomic moves, and room for the precomputed quotes and latency samples. Allow around 10 GiB of available RAM and 2 GiB of disk space.

    javac -Xlint:all -d build/tcp itch/TcpReplay.java itch/TcpBookWorker.java itch/TcpReplayTest.java
    java -cp build/tcp itch.TcpReplayTest
    java "-Ditch.fifths=true" -cp build/tcp itch.TcpReplayTest
    python itch/samples.py build/data
    java -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Xmx6g -cp build/tcp itch.TcpReplay build/data/01302020.itch 1500000 3 paired > build/tcp-2020.csv
    java -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Xmx6g -cp build/tcp itch.TcpReplay build/data/01302019.itch 1500000 3 paired > build/tcp-2019.csv
    java -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Xmx6g -Ditch.fifths=true -cp build/tcp itch.TcpReplay build/data/01302020.itch 1500000 3 paired > build/tcp-fifths-2020.csv
    java -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Xmx6g -Ditch.fifths=true -cp build/tcp itch.TcpReplay build/data/01302019.itch 1500000 3 paired > build/tcp-fifths-2019.csv
    python itch/tcp_report.py build/tcp-2020.csv build/tcp-2019.csv build/tcp-fifths-2020.csv build/tcp-fifths-2019.csv

Run only the checks on the archived rows with Python.

    python itch/tcp_report.py

The executable also accepts clean or faults for individual scenarios and single for a one-worker control. Rate 0 publishes the whole archive as fast as possible. That setting is useful for a throughput stress test, where release-to-validation time will also reflect the large initial backlog.

## Limits

The source and verifier share a process and retain the full input and delivery cursors in memory. This measures recovery of a book worker on one machine. It cannot establish durability if the supervisor fails, delivery guarantees to an external database, performance over a physical network, or production trading latency. The comparison measures a specific workload at a fixed offered rate. It does not establish peak throughput. The reference and tested decoder may share an interpretation error. Sequence gaps, duplicate requests and the restart occur together in fault mode, so the test cannot isolate each cost.
