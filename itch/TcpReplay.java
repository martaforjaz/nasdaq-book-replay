package itch;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

import static itch.TcpBookWorker.*;

/**
 * Local TCP drill. A producer and quote verifier share one JVM and monotonic clock.
 * Only the child processes own the streaming books. Each stock stays on one connection.
 */
public final class TcpReplay {
    static final int BURST = 4096;
    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    /** Precompute exact expected quotes off the clock, with the separate TreeMap implementation. */
    static final class Feed {
        final byte[] raw;
        final String id;
        final int frames, quotes;
        final int[] offsets;
        final long[] expected;
        final boolean[] emitted;
        final ReferenceBook reference = new ReferenceBook();

        Feed(Path file) throws Exception {
            raw = Files.readAllBytes(file);
            id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            ByteBuffer src = ByteBuffer.wrap(raw);
            int count = 0;
            for (int pos = 0; pos < raw.length; count++) pos += 2 + Short.toUnsignedInt(src.getShort(pos));
            frames = count;
            offsets = new int[frames + 1];
            expected = new long[Math.multiplyExact(4, frames)];
            emitted = new boolean[frames];
            Digest q = new Digest();
            for (int g = 0; g < frames; g++) {
                long before = q.updates;
                reference.accept(src, q);
                offsets[g + 1] = src.position();
                if (before != q.updates) {
                    emitted[g] = true;
                    require(q.stock == locate(g), "stock mismatch");
                    expected[g * 4] = q.bid;
                    expected[g * 4 + 1] = q.bidSize;
                    expected[g * 4 + 2] = q.ask;
                    expected[g * 4 + 3] = q.askSize;
                }
            }
            quotes = Math.toIntExact(q.updates);
        }

        int locate(int g) {
            int at = offsets[g] + 3;
            return (raw[at] & 255) << 8 | (raw[at + 1] & 255);
        }

        void check(int g, int position, ByteBuffer result) {
            if (Short.toUnsignedInt(result.getShort()) != position ||
                    Short.toUnsignedInt(result.getShort()) != locate(g))
                throw new AssertionError("quote missing, duplicated or out of order at " + g);
            for (int i = 0; i < 4; i++)
                if (result.getLong() != expected[g * 4 + i]) throw new AssertionError("wrong quote at " + g);
        }

        void verifyFinal(Shard[] routes) throws Exception {
            long orders = 0;
            for (Shard route : routes) {
                int size = route.ids.length;
                var s = Checkpoint.load(route.dir.resolve(Checkpoint.name(size)), route.identity, route.length, size);
                require(s.offset == route.length && s.quote.updates == route.delivered, "final cursor");
                s.book.visitOrders(o -> {
                    var ref = reference.orders.get(o.id);
                    require(ref != null && ref.locate() == o.locate && ref.shares() == o.quantity
                           && o.key == (ref.buy() ? ref.price() : -ref.price()), "order mismatch");
                });
                orders += s.book.openOrders();
                for (int i = 0; i < 65536; i++) {
                    var ref = i % routes.length == route.number ? reference.stocks[i] : null;
                    var got = s.book.stock(i);
                    if (ref == null && got == null) continue;
                    require(ref != null && got != null && ref.ticker == got.symbol, "directory mismatch");
                    levels(got.bids, ref.bids);
                    levels(got.asks, ref.asks);
                }
            }
            require(orders == reference.orders.size(), "final order count");
        }

        static void levels(ItchBook.Levels got, TreeMap<Long, Long> ref) {
            require(got.depth() == ref.size(), "final depth");
            int i = 0;
            for (var e : ref.entrySet()) {
                require(e.getKey() == got.price(i) && e.getValue() == got.size(i), "final level");
                i++;
            }
        }
    }

    /** Publish arrays of original message IDs independently of worker progress. */
    static final class Clock {
        final long[] released;
        final long[] latency;
        final long[] transfer;
        final int rate;
        final CountDownLatch ready;
        volatile int available;
        volatile boolean cancelled;
        long start;
        Clock(int frames, int shards, int rate) {
            released = new long[(frames + BURST - 1) / BURST];
            latency = new long[frames];
            transfer = new long[frames];
            ready = new CountDownLatch(shards);
            this.rate = rate;
        }
        void publish(Shard[] routes) throws Exception {
            require(ready.await(40, TimeUnit.SECONDS), "worker startup timeout");
            start = System.nanoTime();
            for (int i = 0; i < released.length; i++) {
                int first = i * BURST;
                long deadline = start + (rate == 0 ? 0 : first * 1_000_000_000L / rate);
                long wait;
                while ((wait = deadline - System.nanoTime()) > 0) LockSupport.parkNanos(wait);
                released[i] = System.nanoTime();
                available = Math.min(first + BURST, latency.length);
                for (Shard route : routes) LockSupport.unpark(route.thread);
            }
        }
    }

    static final class Shard implements Callable<Void> {
        final Feed feed;
        final Clock clock;
        final int number, checkpoint, crash, gapEvery;
        final int[] snapshots;
        final int[] ids;
        final long length;
        final Path dir;
        final byte[] identity;
        final ByteBuffer request = ByteBuffer.allocate(REQUEST + 12), response = ByteBuffer.allocate(REPLY);
        final boolean faults;
        Thread thread;
        int committed, delivered, duplicates, gaps, gapFrames, replayed, suppressed, restarts;
        long end, reconnectNs, resumedNs, failedAt, sent, caughtUpNs;
        Process child;
        Socket socket;
        ServerSocket listener;
        DataInputStream in;
        DataOutputStream out;

        Shard(Feed feed, Clock clock, int shard, int shards, Path root, boolean faults) throws Exception {
            this.feed = feed;
            this.clock = clock;
            this.number = shard;
            this.faults = faults;
            dir = Files.createDirectory(root.resolve("shard-" + number));
            int count = 0;
            long bytes = 0;
            var sha = MessageDigest.getInstance("SHA-256");
            for (int g = 0; g < feed.frames; g++) if (feed.locate(g) % shards == number) {
                count++;
                int n = feed.offsets[g + 1] - feed.offsets[g];
                sha.update(feed.raw, feed.offsets[g], n);
                bytes += n;
            }
            identity = sha.digest();
            ids = new int[count];
            for (int g = 0, i = 0; g < feed.frames; g++) if (feed.locate(g) % shards == number) ids[i++] = g;
            length = bytes;
            require(count >= 40 * BLOCK, "need at least 20480 frames per shard");
            crash = count / 2 / BLOCK * BLOCK;
            snapshots = new int[Boolean.getBoolean("itch.fifths") ? 4 : 1];
            for (int i = 0; i < snapshots.length; i++) {
                int divisor = snapshots.length == 1 ? 3 : 5;
                snapshots[i] = (int) ((long) count * (i + 1) / divisor / BLOCK * BLOCK);
            }
            checkpoint = Arrays.stream(snapshots).filter(cursor -> cursor < crash).max().orElseThrow();
            gapEvery = Math.max(2, count / BLOCK / 10) * BLOCK;
        }

        void connect(boolean resume) throws Exception {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var launch = new ProcessBuilder(java, "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC", "-Xmx1500m",
                    "-Ditch.disposableWorker=true", "-cp", System.getProperty("java.class.path"),
                    TcpBookWorker.class.getName(), Integer.toString(listener.getLocalPort()), dir.toString(),
                    HexFormat.of().formatHex(identity), Long.toString(length),
                    Integer.toString(resume ? checkpoint : 0),
                    Integer.toString(faults && number == 0 && !resume ? crash + BLOCK / 2 : -1));
            for (int cursor : snapshots) launch.command().add(Integer.toString(cursor));
            child = launch.inheritIO().start();
            socket = listener.accept();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(60000);
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
            require(in.readInt() == (resume ? checkpoint : 0), "wrong checkpoint");
        }

        void awaitInput(int next) {
            while (clock.available <= ids[next - 1]) {
                require(!clock.cancelled, "publisher cancelled");
                LockSupport.parkNanos(1_000_000);
            }
        }

        // Send one contiguous sequence range of the shard. Only the supervisor reorders on retry.
        int send(int from, int to) throws IOException {
            awaitInput(to);
            request.clear().position(12);
            for (int i = from; i < to; i++) {
                int g = ids[i];
                request.put(feed.raw, feed.offsets[g], feed.offsets[g + 1] - feed.offsets[g]);
            }
            request.putInt(0, from).putInt(4, to - from).putInt(8, request.position() - 12);
            sent = System.nanoTime();
            out.write(request.array(), 0, request.position());
            int next = in.readInt(), bytes = in.readInt();
            require(bytes >= 0 && bytes <= REPLY && bytes % 36 == 0, "invalid quote response");
            response.clear().limit(bytes);
            in.readFully(response.array(), 0, bytes);
            return next;
        }

        void consume(int from, int to) throws IOException {
            require(send(from, to) == to, "out of sync");
            require(from <= committed, "unrecovered gap");
            for (int i = from; i < to; i++) {
                int g = ids[i];
                if (i < committed) replayed++;
                if (feed.emitted[g]) {
                    feed.check(g, i - from, response);
                    if (i < committed) {
                        suppressed++;
                    } else {
                        require(clock.latency[g] == 0, "duplicate visible quote");
                        long verified = System.nanoTime();
                        clock.latency[g] = verified - clock.released[g / BURST];
                        clock.transfer[g] = verified - sent;
                        delivered++;
                    }
                }
            }
            require(!response.hasRemaining(), "unexpected quote");
            committed = Math.max(to, committed);
        }

        void challenge(int from, int to) throws IOException {
            int first = from + 16;
            int cursor = send(first, to);
            require(cursor == from && !response.hasRemaining(), "gap not detected");
            gaps++;
            gapFrames += first - cursor;
            // Retransmit from the requested cursor. Resubmit the accepted batch to test duplicate rejection.
            consume(cursor, to);
            require(send(from, to) == to && !response.hasRemaining(), "duplicate applied");
            duplicates += to - from;
        }

        void restart(int from, int to) throws Exception {
            awaitInput(to);
            failedAt = System.nanoTime();
            try {
                consume(from, to);
                throw new AssertionError("missing worker fault");
            } catch (EOFException | SocketException expected) {
                require(child.waitFor(20, TimeUnit.SECONDS) && child.exitValue() == HALT, "unexpected child failure");
            }
            socket.close();
            connect(true);
            reconnectNs = System.nanoTime() - failedAt;
            restarts++;
            // Revalidate quotes after the durable cursor, suppressing every previously committed result.
            for (int at = checkpoint; at < to; at += BLOCK) consume(at, at + BLOCK);
            resumedNs = System.nanoTime() - failedAt;
        }

        @Override public Void call() throws Exception {
            thread = Thread.currentThread();
            try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                listener = server;
                server.setSoTimeout(30000);
                connect(false);
                clock.ready.countDown();
                while (committed < ids.length) {
                    int from = committed, to = Math.min(ids.length, from + BLOCK);
                    if (faults && number == 0 && from == crash) restart(from, to);
                    else if (faults && from > 0 && from % gapEvery == 0 && to - from == BLOCK) challenge(from, to);
                    else consume(from, to);
                    if (restarts > 0 && caughtUpNs == 0 && (committed == ids.length ||
                            ids[Math.min(committed + BLOCK, ids.length) - 1] >= clock.available))
                        caughtUpNs = System.nanoTime() - failedAt;
                }
                end = System.nanoTime();
                out.writeInt(-1);
                require(child.waitFor(60, TimeUnit.SECONDS) && child.exitValue() == 0, "final snapshot");
                return null;
            } finally {
                if (socket != null) socket.close();
                if (child != null && child.isAlive()) child.destroyForcibly();
            }
        }
    }
    private static double percentile(long[] sorted, int size, double p) {
        return sorted[(int)Math.ceil(size * p) - 1] / 1e6;
    }

    static void trial(Feed feed, int shards, int rate, boolean faults, int repeat) throws Exception {
        Clock clock = new Clock(feed.frames, shards, rate);
        Path root = Files.createTempDirectory("itch-stream-");
        Shard[] routes = new Shard[shards];
        try (var pool = Executors.newFixedThreadPool(shards)) {
            List<Future<Void>> results = new ArrayList<>();
            for (int i = 0; i < shards; i++) {
                routes[i] = new Shard(feed, clock, i, shards, root, faults);
                results.add(pool.submit(routes[i]));
            }
            try {
                clock.publish(routes);
                for (var result : results) result.get(180, TimeUnit.SECONDS);
            } finally {
                clock.cancelled = true;
            }
        }
        feed.verifyFinal(routes);
        int delivered = 0, gaps = 0, omitted = 0, dup = 0, replayed = 0, suppressed = 0, restarts = 0;
        long end = 0;
        for (Shard s : routes) {
            delivered += s.delivered;
            gaps += s.gaps;
            omitted += s.gapFrames;
            dup += s.duplicates;
            replayed += s.replayed;
            suppressed += s.suppressed;
            restarts += s.restarts;
            end = Math.max(end, s.end);
            require(s.committed == s.ids.length, "unprocessed frames");
            for (int cursor : s.snapshots) Files.delete(s.dir.resolve(Checkpoint.name(cursor)));
            Files.delete(s.dir.resolve(Checkpoint.name(s.ids.length)));
            Files.delete(s.dir);
        }
        Files.delete(root);
        require(delivered == feed.quotes, "incomplete output");
        require(!faults || (gaps > 0 && dup > 0 && restarts == 1 && replayed > 0 && suppressed > 0),
                "fault coverage");
        long[] lat = clock.latency;
        int n = 0;
        for (int i = 0; i < feed.frames; i++) {
            require(feed.emitted[i] == (lat[i] > 0), "output coverage");
            if (lat[i] > 0) {
                clock.transfer[n] = clock.transfer[i];
                lat[n++] = lat[i];
            }
        }
        Arrays.sort(lat, 0, n);
        Arrays.sort(clock.transfer, 0, n);
        double seconds = (end - clock.start) / 1e9;
        System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%d,%d,%d,%d,%.6f,%.0f,%.0f,%.4f,%.4f,%.4f,%.4f,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%d,0,0,0,%.4f,%.4f,%.3f%n",
                feed.id, repeat, shards, faults ? "faults" : "clean", rate, BURST, feed.frames, delivered,
                seconds, feed.frames / seconds, delivered / seconds, percentile(lat,n,.50), percentile(lat,n,.99),
                percentile(lat,n,.999), lat[n-1] / 1e6, gaps, omitted, dup, restarts, replayed, suppressed,
                routes[0].reconnectNs / 1e6, routes[0].resumedNs / 1e6, feed.reference.orders.size(),
                percentile(clock.transfer,n,.99), percentile(clock.transfer,n,.999), routes[0].caughtUpNs / 1e6);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4)
            throw new IllegalArgumentException("input.itch targetFramesPerSecond trials mode[paired|clean|faults|single]");
        Feed feed = new Feed(Path.of(args[0]));
        int rate = Integer.parseInt(args[1]), repeats = Integer.parseInt(args[2]);
        String mode = args[3];
        require(rate >= 0 && repeats > 0 && Set.of("paired","clean","faults","single").contains(mode), "bad options");
        System.out.println("archive_sha256,trial,shards,mode,offered_fps,burst,frames,quotes,elapsed_s,frames_s,quotes_s,p50_ms,p99_ms,p999_ms,max_ms,gaps,omitted_frames,duplicate_frames,restarts,replayed_frames,suppressed_quotes,reconnected_ms,resumed_ms,open_orders,quote_differences,visible_duplicates,missing_quotes,send_p99_ms,send_p999_ms,caught_up_ms");
        for (int i = 1; i <= repeats; i++) {
            if (mode.equals("paired")) {
                trial(feed, 2, rate, i%2 == 0, i);
                trial(feed, 2, rate, i%2 != 0, i);
            } else trial(feed, mode.equals("single") ? 1 : 2, rate, mode.equals("faults"), i);
        }
    }
}
