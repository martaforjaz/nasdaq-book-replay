package itch;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** One session of length-prefixed Nasdaq TotalView-ITCH 5.0. Single writer, displayed orders only. */
public final class ItchBook {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);

    /** Prices in ten-thousandths of a dollar. A missing side has zero price and quantity. */
    @FunctionalInterface
    public interface Quotes {
        void update(int locate, long bid, long bidSize, long ask, long askSize);
    }

    // Signed price keeps both sides ordered worst to best, with the best at the end.
    // Use longs for aggregate shares: many unsigned 32-bit orders can occupy a level.
    static final class Levels {
        private long[] keys = new long[8];
        private long[] sizes = new long[8];
        private int count;

        void change(long key, long delta) {
            int i = count > 0 && keys[count - 1] == key ? count - 1 : Arrays.binarySearch(keys, 0, count, key);
            if (i >= 0) {
                long remaining = Math.addExact(sizes[i], delta);
                if (remaining < 0) throw new IllegalStateException("negative depth");
                sizes[i] = remaining;
                if (remaining == 0) {
                    count--;
                    move(i + 1, i, count - i);
                }
                return;
            }
            if (delta <= 0) throw new IllegalStateException("missing level");
            if (count == keys.length) {
                keys = Arrays.copyOf(keys, count * 2);
                sizes = Arrays.copyOf(sizes, count * 2);
            }
            int at = -i - 1;
            move(at, at + 1, count - at);
            keys[at] = key;
            sizes[at] = delta;
            count++;
        }

        private void move(int from, int to, int n) {
            if (n == 0) return;
            System.arraycopy(keys, from, keys, to, n);
            System.arraycopy(sizes, from, sizes, to, n);
        }

        int depth() { return count; }
        long price(int rank) { return Math.abs(keys[count - 1 - rank]); }
        long size(int rank) { return sizes[count - 1 - rank]; }
        long best() { return count == 0 ? 0 : price(0); }
        long bestSize() { return count == 0 ? 0 : size(0); }
    }

    static final class Stock {
        final Levels bids = new Levels();
        final Levels asks = new Levels();
        long symbol;

        void adjust(long key, long delta) {
            (key > 0 ? bids : asks).change(key, delta);
        }
    }

    // Chained hash index. A removed node is reused on the next add, even on a different stock.
    static final class Order {
        long id, key, quantity;
        int locate;
        Order next;
    }

    private Order[] buckets = new Order[1 << 14];
    private Order free;
    private int open;
    private final Stock[] stocks = new Stock[1 << 16];
    private final boolean preserveLocality;

    public ItchBook() { this(true); }

    ItchBook(boolean preserveLocality) {
        this.preserveLocality = preserveLocality;
    }

    int openOrders() { return open; }
    Stock stock(int locate) { return stocks[locate]; }

    // Snapshot helpers run on the book's writer thread between messages.
    void visitOrders(java.util.function.Consumer<Order> visitor) {
        for (Order head : buckets)
            for (Order p = head; p != null; p = p.next) visitor.accept(p);
    }

    void restoreSymbol(int locate, long ticker) {
        if (stocks[locate] != null) throw new IllegalArgumentException("duplicate symbol");
        stocks[locate] = new Stock();
        stocks[locate].symbol = ticker;
    }

    void restoreOrder(int locate, long id, long key, long shares) {
        if (stocks[locate] == null || key < -0xffff_ffffL || key > 0xffff_ffffL)
            throw new IllegalArgumentException("invalid checkpoint order");
        add(locate, id, key, shares);
    }

    private int bucket(long id) {
        // Sequential references can share cache lines. Never use the bucket itself as an ID.
        if (preserveLocality) return Long.hashCode(id) & (buckets.length - 1);
        int mixed = Long.hashCode(id) * 0x9e3779b9;
        return (mixed ^ (mixed >>> 16)) & (buckets.length - 1);
    }

    Order find(long id) {
        Order p = buckets[bucket(id)];
        while (p != null && p.id != id) p = p.next;
        return p;
    }

    private void grow() {
        Order[] old = buckets;
        buckets = new Order[old.length * 2];
        for (Order p : old) {
            while (p != null) {
                Order next = p.next;
                int slot = bucket(p.id);
                p.next = buckets[slot];
                buckets[slot] = p;
                p = next;
            }
        }
    }

    private void add(int locate, long id, long key, long quantity) {
        if (key == 0 || quantity == 0 || find(id) != null)
            throw new IllegalArgumentException("invalid or duplicate add " + id);
        if (open == buckets.length) grow();
        int slot = bucket(id);
        Order p = free;
        if (p == null) p = new Order();
        else free = p.next;
        p.id = id;
        p.locate = locate;
        p.key = key;
        p.quantity = quantity;
        p.next = buckets[slot];
        buckets[slot] = p;
        open++;
        stocks[locate].adjust(key, quantity);
    }

    /** Returns the old signed price, allowing a replace to inherit the side. */
    private long reduce(int locate, long id, long quantity) {
        int slot = bucket(id);
        Order prev = null;
        Order p = buckets[slot];
        while (p != null && p.id != id) {
            prev = p;
            p = p.next;
        }
        if (p == null || p.locate != locate) throw new IllegalArgumentException("unknown order " + id);
        if (quantity == -1) quantity = p.quantity;
        if (quantity <= 0 || quantity > p.quantity) throw new IllegalArgumentException("invalid reduction " + id);
        stocks[locate].adjust(p.key, -quantity);
        p.quantity -= quantity;
        if (p.quantity == 0) {
            if (prev == null) buckets[slot] = p.next;
            else prev.next = p.next;
            p.next = free;
            free = p;
            open--;
        }
        return p.key;
    }

    private static long u32(byte[] raw, int pos) {
        return Integer.toUnsignedLong((int) INT.get(raw, pos));
    }

    private static void length(int actual, int expected) {
        if (actual != expected) throw new IllegalArgumentException("incorrect ITCH payload length " + actual);
    }

    /** Decode one whole frame. Metadata/trades do not emit quotes. Abort the replay on corrupt input. */
    public int accept(byte[] raw, int offset, Quotes quotes) {
        if (offset < 0 || offset > raw.length - 2) throw new IllegalArgumentException("short header");
        int size = Short.toUnsignedInt((short) SHORT.get(raw, offset));
        int p = offset + 2;
        if (size < 11 || size > raw.length - p) throw new IllegalArgumentException("short frame at " + offset);
        int locate = Short.toUnsignedInt((short) SHORT.get(raw, p + 1));
        int end = p + size;
        Stock stock = stocks[locate];
        byte type = raw[p];
        switch (type) {
            case 'R' -> {
                length(size, 39);
                // Nasdaq may refresh directory metadata intraday. Keep existing orders.
                long symbol = (long) LONG.get(raw, p + 11);
                if (stock == null) stocks[locate] = stock = new Stock();
                else if (stock.symbol != symbol) throw new IllegalArgumentException("conflicting symbol");
                stock.symbol = symbol;
                return end;
            }
            case 'A', 'F' -> {
                length(size, type == 'A' ? 36 : 40);
                if (stock == null || stock.symbol != (long) LONG.get(raw, p + 24))
                    throw new IllegalArgumentException("stock directory mismatch " + locate);
                long price = u32(raw, p + 32);
                long key = switch (raw[p + 19]) {
                    case 'B' -> price;
                    case 'S' -> -price;
                    default -> throw new IllegalArgumentException("bad side");
                };
                add(locate, (long) LONG.get(raw, p + 11), key, u32(raw, p + 20));
            }
            case 'X', 'E', 'C' -> {
                length(size, type == 'X' ? 23 : type == 'E' ? 31 : 36);
                // A C message prints at a different price but removes from the resting price.
                reduce(locate, (long) LONG.get(raw, p + 11), u32(raw, p + 19));
            }
            case 'D' -> {
                length(size, 19);
                reduce(locate, (long) LONG.get(raw, p + 11), -1);
            }
            case 'U' -> {
                length(size, 35);
                long id = (long) LONG.get(raw, p + 11);
                long replacement = (long) LONG.get(raw, p + 19);
                long price = u32(raw, p + 31);
                long qty = u32(raw, p + 27);
                if (find(replacement) != null || price == 0 || qty == 0)
                    throw new IllegalArgumentException("invalid replacement " + replacement);
                long previous = reduce(locate, id, -1);
                add(locate, replacement, previous > 0 ? price : -price, qty);
            }
            case 'S', 'H', 'Y', 'L', 'V', 'W', 'K', 'J', 'h', 'P', 'Q', 'B', 'I', 'N', 'O' -> {
                return end;
            }
            default -> throw new IllegalArgumentException("unrecognized message " + (char) type);
        }
        quotes.update(locate, stock.bids.best(), stock.bids.bestSize(), stock.asks.best(), stock.asks.bestSize());
        return end;
    }

    public void replay(byte[] raw, Quotes quotes) {
        for (int pos = 0; pos < raw.length; ) pos = accept(raw, pos, quotes);
    }
}
