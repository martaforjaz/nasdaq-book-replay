package itch;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;

/** Isolate per-message timing and flight recording from the JMH throughput runs. */
public final class Probe {
    private static final class Histogram {
        final int[] ns = new int[1_000_001];
        int n;

        void add(long duration) {
            ns[(int) Math.min(duration, ns.length - 1)]++;
            n++;
        }

        int percentile(double fraction) {
            int rank = (int) Math.ceil(fraction * n);
            for (int i = 0; i < ns.length - 1; i++) if ((rank -= ns[i]) <= 0) return i;
            throw new IllegalStateException("quantile exceeds histogram range");
        }
    }

    private static void timed(byte[] raw, String date, String engine) {
        var histogram = new Histogram();
        var sink = new Digest();
        if (!engine.equals("reference")) {
            var book = new ItchBook(engine.equals("locality"));
            for (int pos = 0; pos < raw.length; ) {
                long start = System.nanoTime();
                pos = book.accept(raw, pos, sink);
                histogram.add(System.nanoTime() - start);
            }
        } else {
            var book = new ReferenceBook();
            var buffer = ByteBuffer.wrap(raw);
            while (buffer.hasRemaining()) {
                long start = System.nanoTime();
                book.accept(buffer, sink);
                histogram.add(System.nanoTime() - start);
            }
        }
        System.out.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%016x%n", date,
                engine, histogram.n, histogram.percentile(0.95),
                histogram.percentile(0.99), histogram.percentile(0.999), sink.value);
    }

    public static void main(String[] args) throws Exception {
        byte[] raw = Files.readAllBytes(Path.of(args[0]));
        if (args.length == 2) {
            for (int i = 0; i < 2; i++) new ItchBook().replay(raw, new Digest());
            try (var recording = new Recording(Configuration.getConfiguration("profile"))) {
                recording.start();
                var sink = new Digest();
                new ItchBook().replay(raw, sink);
                recording.stop();
                recording.dump(Path.of(args[1]));
                System.out.printf("profile digest=%016x%n", sink.value);
            }
            return;
        }
        var timer = new Histogram();
        for (int i = 0; i < 500_000; i++) {
            long start = System.nanoTime();
            timer.add(System.nanoTime() - start);
        }
        System.out.printf("timer pair p99=%d ns%n", timer.percentile(0.99));
        for (int round = 0; round < 2; round++) {
            new ReferenceBook().replay(raw, new Digest());
            new ItchBook(false).replay(raw, new Digest());
            new ItchBook().replay(raw, new Digest());
        }
        System.out.println("file,engine,frames,p95_ns,p99_ns,p999_ns,quote_digest");
        String file = Path.of(args[0]).getFileName().toString();
        String[] engines = {"reference", "mixed", "locality"};
        for (int round = 0; round < engines.length; round++) {
            for (int i = 0; i < engines.length; i++) timed(raw, file, engines[(round + i) % engines.length]);
        }
    }
}
