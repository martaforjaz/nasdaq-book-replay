package itch;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Emit a binary audit stream for native/replay.cpp or time the normal Java decoder. */
public final class NativeParity {
    private static final class Stream implements ItchBook.Quotes {
        final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(System.out, 256 * 1024));
        int frame;

        @Override
        public void update(int locate, long bid, long bids, long ask, long asks) {
            try {
                out.writeInt(frame);
                out.writeShort(locate);
                out.writeInt((int) bid);
                out.writeInt((int) ask);
                out.writeLong(bids);
                out.writeLong(asks);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        void levels(ItchBook.Levels side) throws IOException {
            out.writeInt(side.depth());
            for (int rank = 0; rank < side.depth(); rank++) {
                out.writeInt((int) side.price(rank));
                out.writeLong(side.size(rank));
            }
        }

        void finish(ItchBook book) throws IOException {
            out.writeInt(frame);
            out.writeInt(book.openOrders());
            book.visitOrders(order -> {
                try {
                    out.writeLong(order.id);
                    out.writeShort(order.locate);
                    out.writeBoolean(order.key > 0);
                    out.writeInt((int) Math.abs(order.key));
                    out.writeInt((int) order.quantity);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            for (int i = 0; i < 65536; i++) {
                var stock = book.stock(i);
                out.writeBoolean(stock != null);
                if (stock == null) continue;
                out.writeLong(stock.symbol);
                levels(stock.bids);
                levels(stock.asks);
            }
            out.flush();
            if (System.out.checkError()) throw new IOException("audit pipe closed");
        }
    }

    private static int percentile(int[] histogram, long count, int milli) {
        long target = (count * milli + 999) / 1000;
        for (int i = 0; i < 1_000_000; i++) if ((target -= histogram[i]) <= 0) return i;
        throw new IllegalStateException("latency exceeds histogram");
    }

    private static void tails(byte[] raw, int warmups, int rounds) {
        int[] clock = new int[1_000_001];
        for (int j = 0; j < 500000; j++) {
            long start = System.nanoTime();
            long ns = System.nanoTime() - start;
            clock[(int) Math.min(ns, 1_000_000)]++;
        }
        for (int i = -warmups; i < rounds; i++) {
            var book = new ItchBook();
            var sink = new Digest();
            int[] histogram = new int[1_000_001];
            int frames = 0;
            for (int pos = 0; pos < raw.length; ) {
                long start = System.nanoTime();
                pos = book.accept(raw, pos, sink);
                long ns = System.nanoTime() - start;
                histogram[(int) Math.min(ns, 1_000_000)]++;
                frames++;
            }
            if (i >= 0) System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%016x,%d%n", i + 1,
                    percentile(histogram, frames, 950), percentile(histogram, frames, 990),
                    percentile(histogram, frames, 999), percentile(clock, 500000, 990),
                    sink.updates, sink.value, book.openOrders());
        }
    }

    public static void main(String[] args) throws Exception {
        byte[] raw = Files.readAllBytes(Path.of(args[1]));
        if (args[0].equals("audit")) {
            var sink = new Stream();
            var book = new ItchBook();
            for (int pos = 0; pos < raw.length;) {
                sink.frame++;
                pos = book.accept(raw, pos, sink);
            }
            sink.finish(book);
            return;
        }
        if (args[0].equals("tail")) {
            tails(raw, Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            return;
        }
        if (!args[0].equals("bench")) throw new IllegalArgumentException("audit, tail or bench");
        int warmups = Integer.parseInt(args[2]), rounds = Integer.parseInt(args[3]);
        for (int i = -warmups; i < rounds; i++) {
            long start = System.nanoTime();
            var book = new ItchBook();
            var sink = new Digest();
            book.replay(raw, sink);
            long elapsed = System.nanoTime() - start;
            if (i >= 0) System.out.printf(Locale.ROOT, "%d,%d,%d,%016x,%d%n",
                    i + 1, elapsed, sink.updates, sink.value, book.openOrders());
        }
    }
}
