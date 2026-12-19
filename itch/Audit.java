package itch;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.TreeMap;

/** Lockstep audit. Stops at the first mismatch, with byte and message offsets. */
public final class Audit {
    private static int compare(ItchBook.Levels levels, ItchBook.Levels mixed,
                               TreeMap<Long, Long> expected, int limit) {
        if (levels.depth() != expected.size() || mixed.depth() != expected.size())
            throw new AssertionError("depth mismatch");
        int rank = 0;
        for (var entry : expected.entrySet()) {
            if (rank == limit) break;
            if (levels.price(rank) != entry.getKey() || levels.size(rank) != entry.getValue()
                    || mixed.price(rank) != entry.getKey() || mixed.size(rank) != entry.getValue())
                throw new AssertionError("mismatch at rank " + rank);
            rank++;
        }
        return rank;
    }

    private static void audit(Path path) throws Exception {
        byte[] raw = Files.readAllBytes(path);
        var indexed = new ItchBook();
        var mixed = new ItchBook(false);
        var reference = new ReferenceBook();
        var stream = ByteBuffer.wrap(raw);
        var a = new Digest();
        var b = new Digest();
        var c = new Digest();
        int[] types = new int[256], updates = new int[65536];
        String[] symbols = new String[65536];
        int frames = 0, peak = 0;
        long checks = 0, last = 0;
        for (int pos = 0; pos < raw.length; ) {
            try {
                int type = raw[pos + 2] & 255;
                types[type]++;
                frames++;
                last = stream.getLong(pos + 5) & 0xffff_ffff_ffffL;
                if (type == 'R') symbols[Short.toUnsignedInt(stream.getShort(pos + 3))] =
                        new String(raw, pos + 13, 8, StandardCharsets.US_ASCII).trim();
                a.stock = b.stock = c.stock = -1;
                int end = indexed.accept(raw, pos, a);
                int mixedEnd = mixed.accept(raw, pos, c);
                reference.accept(stream, b);
                if (end != stream.position() || end != mixedEnd || !a.agrees(b) || !c.agrees(b)
                        || indexed.openOrders() != reference.orders.size() || mixed.openOrders() != reference.orders.size())
                    throw new AssertionError("decoder, quote or order count mismatch");
                if (a.stock >= 0) {
                    var stock = indexed.stock(a.stock);
                    var expected = reference.stocks[a.stock];
                    checks += compare(stock.bids, mixed.stock(a.stock).bids, expected.bids, 10);
                    checks += compare(stock.asks, mixed.stock(a.stock).asks, expected.asks, 10);
                    updates[a.stock]++;
                    peak = Math.max(peak, indexed.openOrders());
                }
                pos = end;
            } catch (RuntimeException | AssertionError failure) {
                throw new IllegalStateException(path.getFileName() + ": frame " + frames + " at " + pos, failure);
            }
        }
        int depth = 0;
        for (int i = 0; i < symbols.length; i++) {
            if (symbols[i] == null) continue;
            var stock = indexed.stock(i);
            var expected = reference.stocks[i];
            depth += compare(stock.bids, mixed.stock(i).bids, expected.bids, Integer.MAX_VALUE);
            depth += compare(stock.asks, mixed.stock(i).asks, expected.asks, Integer.MAX_VALUE);
        }
        for (var book : new ItchBook[]{indexed, mixed}) {
            reference.orders.forEach((id, order) -> {
                var actual = book.find(id);
                if (actual == null || actual.locate != order.locate() || actual.quantity != order.shares()
                        || actual.key != (order.buy() ? order.price() : -order.price()))
                    throw new AssertionError("order mismatch " + id);
            });
        }
        System.out.printf("%s frames=%d bytes=%d through=%s ET%n", path.getFileName(), frames,
                raw.length, LocalTime.ofNanoOfDay(last));
        System.out.printf("book_updates=%d active_symbols=%d digest=%016x%n", a.updates,
                Arrays.stream(updates).filter(n -> n > 0).count(), a.value);
        System.out.printf("top10_price_quantity_checks=%d peak_orders=%d final_orders=%d final_levels=%d%n",
                checks, peak, indexed.openOrders(), depth);
        var counts = new java.util.StringJoiner(" ");
        for (int i = 0; i < types.length; i++) if (types[i] > 0) counts.add((char) i + "=" + types[i]);
        System.out.println(counts);
        for (String symbol : new String[]{"INTC", "AAPL", "MSFT", "AMZN"}) {
            int locate = Arrays.asList(symbols).indexOf(symbol);
            if (locate >= 0) System.out.printf("%s=%d ", symbol, updates[locate]);
        }
        System.out.println("mismatches=0");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("supply at least one .itch file");
        for (String path : args) audit(Path.of(path));
    }
}
