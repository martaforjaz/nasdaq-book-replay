package itch;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Independently decode the same length-prefixed feed with sequential ByteBuffer reads.
 * Immutable order records and sorted maps are deliberately separate from the fast path.
 */
final class ReferenceBook {
    record Order(int locate, boolean buy, long price, long shares) {}

    static final class Stock {
        final TreeMap<Long, Long> bids = new TreeMap<>(java.util.Comparator.reverseOrder());
        final TreeMap<Long, Long> asks = new TreeMap<>();
        final long ticker;

        Stock(long ticker) {
            this.ticker = ticker;
        }

        void adjust(Order order, long delta) {
            var map = order.buy ? bids : asks;
            long volume = Math.addExact(map.getOrDefault(order.price, 0L), delta);
            if (volume < 0) throw new IllegalStateException("negative aggregate");
            if (volume == 0) map.remove(order.price);
            else map.put(order.price, volume);
        }
    }

    final Map<Long, Order> orders = new HashMap<>();
    final Stock[] stocks = new Stock[65536];

    private void insert(long id, Order order) {
        if (order.price == 0 || order.shares == 0 || orders.putIfAbsent(id, order) != null)
            throw new IllegalStateException("invalid add " + id);
        stocks[order.locate].adjust(order, order.shares);
    }

    private static long uint(ByteBuffer buffer) {
        return Integer.toUnsignedLong(buffer.getInt());
    }

    void accept(ByteBuffer buffer, ItchBook.Quotes quotes) {
        int n = Short.toUnsignedInt(buffer.getShort());
        int end = buffer.position() + n;
        char type = (char) buffer.get();
        int locate = Short.toUnsignedInt(buffer.getShort());
        buffer.getLong(); // tracking number + timestamp
        Stock stock = stocks[locate];
        if (type == 'R') {
            long symbol = buffer.getLong();
            if (stock == null) stocks[locate] = new Stock(symbol);
            else if (stock.ticker != symbol) throw new IllegalStateException("directory conflict");
        } else if (type == 'A' || type == 'F') {
            long id = buffer.getLong();
            boolean buy = buffer.get() == 'B';
            long shares = uint(buffer);
            if (buffer.getLong() != stock.ticker) throw new IllegalStateException("invalid ticker");
            insert(id, new Order(locate, buy, uint(buffer), shares));
        } else if (type == 'D' || type == 'U' || type == 'E' || type == 'C' || type == 'X') {
            long id = buffer.getLong();
            Order order = orders.remove(id);
            if (order == null || order.locate != locate) throw new IllegalStateException("missing order " + id);
            long amount = type == 'D' || type == 'U' ? order.shares : uint(buffer);
            if (amount <= 0 || amount > order.shares) throw new IllegalStateException("invalid share count");
            stock.adjust(order, -amount);
            if (order.shares > amount)
                orders.put(id, new Order(locate, order.buy, order.price, order.shares - amount));
            if (type == 'U') {
                long next = buffer.getLong();
                long shares = uint(buffer);
                insert(next, new Order(locate, order.buy, uint(buffer), shares));
            }
        } else {
            buffer.position(end);
            return;
        }
        buffer.position(end);
        if (type == 'R') return;
        var bid = stock.bids.firstEntry();
        var ask = stock.asks.firstEntry();
        quotes.update(locate, bid == null ? 0 : bid.getKey(), bid == null ? 0 : bid.getValue(),
                ask == null ? 0 : ask.getKey(), ask == null ? 0 : ask.getValue());
    }

    void replay(byte[] raw, ItchBook.Quotes quotes) {
        ByteBuffer buffer = ByteBuffer.wrap(raw);
        while (buffer.hasRemaining()) accept(buffer, quotes);
    }
}
