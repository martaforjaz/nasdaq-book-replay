package itch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Package-local worker launched by recovery_bench.py in a disposable JVM per trial. */
final class RecoveryDrill {
    private static int verifyLevels(ItchBook.Levels expected, ItchBook.Levels actual) {
        if (actual.depth() != expected.depth()) throw new AssertionError("wrong level count");
        for (int rank = 0; rank < expected.depth(); rank++) {
            if (expected.price(rank) != actual.price(rank) || expected.size(rank) != actual.size(rank))
                throw new AssertionError("wrong level at rank " + rank);
        }
        return expected.depth();
    }

    /** Compare actual orders and price levels, not just a rolling hash. */
    static int verify(Recovery.State expected, Recovery.State actual) {
        if (expected.offset != actual.offset || expected.frames != actual.frames
                || !expected.quote.agrees(actual.quote)
                || expected.book.openOrders() != actual.book.openOrders())
            throw new AssertionError("cursor, digest, quote or open count differs");
        expected.book.visitOrders(order -> {
            var got = actual.book.find(order.id);
            if (got == null || got.key != order.key || got.quantity != order.quantity || got.locate != order.locate)
                throw new AssertionError("wrong order " + order.id);
        });
        int levels = 0;
        for (int i = 0; i < 65536; i++) {
            var a = expected.book.stock(i);
            var b = actual.book.stock(i);
            if (a == null && b == null) continue;
            if (a == null || b == null || a.symbol != b.symbol) throw new AssertionError("directory " + i);
            levels += verifyLevels(a.bids, b.bids);
            levels += verifyLevels(a.asks, b.asks);
        }
        return levels;
    }

    private static void prepare(Path path, String sha, Path dir, long total) throws IOException {
        if (!Boolean.getBoolean("itch.disposableWorker")) throw new IllegalStateException("test subprocess only");
        try (var run = new Recovery(path, sha, dir, 0)) {
            for (int percent : new int[]{50, 95}) {
                run.advance(total * percent / 100);
                long start = System.nanoTime();
                Path snapshot = run.save();
                long elapsed = System.nanoTime() - start;
                System.out.printf(Locale.ROOT, "%d,%d,%d,%.3f%n", run.frames(), run.orders(), Files.size(snapshot),
                        elapsed / 1e6);
            }
            run.advance(total * 99 / 100);
            System.out.flush();
            // Abrupt exit in our child only, after the third file is forced but before publication.
            run.save(() -> Runtime.getRuntime().halt(73));
            throw new AssertionError("fault injection was skipped");
        }
    }

    public static void main(String[] args) throws IOException {
        Path path = Path.of(args[1]), dir = Path.of(args[3]);
        String sha = args[2];
        long total = Long.parseLong(args[4]);
        if ("prepare".equals(args[0])) {
            prepare(path, sha, dir, total);
            return;
        }
        if (!"run".equals(args[0])) throw new IllegalArgumentException("unknown mode");
        long start = System.nanoTime();
        try (var run = new Recovery(path, sha, dir, Long.MAX_VALUE)) {
            run.advance(Long.MAX_VALUE);
            long ready = System.nanoTime();
            if (run.frames() != total || run.quoteDigest() != Long.parseUnsignedLong(args[5], 16))
                throw new AssertionError("wrong message count or quote digest");
            System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%016x,%.3f%n", run.restoredFrames(),
                    run.rejectedSnapshots(), run.frames() - run.restoredFrames(), run.orders(),
                    run.quoteDigest(), (ready - start) / 1e6);
            System.out.flush();
            if (System.in.read() != 'V') throw new IOException("missing verification request");
            // A fresh streaming pass after timing and memory sampling, independent of the snapshot path.
            var expected = new Recovery.State();
            try (var stream = Files.newInputStream(path)) {
                var end = ReplayFile.read(stream, expected.book, expected.quote, Long.MAX_VALUE);
                expected.frames = end.frames();
                expected.offset = end.bytes();
            }
            System.out.println(verify(expected, run.state()));
        }
    }
}
