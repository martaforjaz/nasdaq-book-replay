package itch;

/** Consume every quote, including both sizes, without allocating per update. */
final class Digest implements ItchBook.Quotes {
    int stock = -1;
    long bid, bidSize, ask, askSize, updates, value;

    @Override
    public void update(int locate, long b, long bq, long a, long aq) {
        stock = locate;
        bid = b;
        bidSize = bq;
        ask = a;
        askSize = aq;
        updates++;
        value = Long.rotateLeft(value ^ locate, 17) + 31 * b + bq;
        value = Long.rotateLeft(value, 13) + 31 * a + aq;
    }

    boolean agrees(Digest other) {
        return stock == other.stock && updates == other.updates && bid == other.bid
                && bidSize == other.bidSize && ask == other.ask && askSize == other.askSize
                && value == other.value;
    }
}
