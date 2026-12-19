package itch;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Hand-computed expectations. No market data, external test framework or -ea needed. */
public final class BookTest {
    private static final int STOCK = 65535;
    private static final long TICKER = 0x5445535420202020L; // "TEST    "
    private static final ItchBook book = new ItchBook();
    private static final Digest quote = new Digest();

    private static ByteBuffer frame(char type, int length) {
        return ByteBuffer.allocate(length + 2).putShort((short) length).put((byte) type)
                .putShort((short) STOCK).putLong(0); // tracking number, timestamp
    }

    private static byte[] add(char type, long id, char side, int size, int price) {
        return frame(type, type == 'A' ? 36 : 40).putLong(id).put((byte) side).putInt(size)
                .putLong(TICKER).putInt(price).array();
    }

    private static void reject(byte[] raw) {
        try {
            book.replay(raw, quote);
            throw new AssertionError("accepted invalid message");
        } catch (IllegalArgumentException expected) {
            // Expected input rejection, not an array bounds error.
        }
    }

    private static void check(byte[] raw, long bid, long bidSize, long ask, long askSize) {
        long before = quote.updates;
        book.replay(raw, quote);
        if (quote.updates != before + 1 || quote.stock != STOCK || quote.bid != bid
                || quote.bidSize != bidSize || quote.ask != ask || quote.askSize != askSize)
            throw new AssertionError("wrong quote after " + (char) raw[2]);
    }

    private static void fragmented(byte[] directory, byte[] order) throws IOException {
        byte[] data = ByteBuffer.allocate(directory.length + order.length).put(directory).put(order).array();
        for (int n = 1; n <= data.length; n++) {
            int chunk = n;
            var stream = new ByteArrayInputStream(data) {
                @Override
                public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(len, chunk));
                }
            };
            var digest = new Digest();
            if (ReplayFile.replay(stream, digest) != 2 || digest.updates != 1
                    || digest.bid != 100 || digest.bidSize != 50) throw new AssertionError("chunk " + n);
        }
        for (int length : new int[]{1, directory.length + 1, data.length - 1}) {
            try {
                ReplayFile.replay(new ByteArrayInputStream(data, 0, length), new Digest());
                throw new AssertionError("accepted truncated file");
            } catch (EOFException expected) {
                // The trailing short frame must never be silently dropped.
            }
        }
    }

    public static void main(String[] args) throws IOException {
        byte[] directory = frame('R', 39).putLong(TICKER).array();
        byte[] order = add('A', 1, 'B', 50, 100);
        fragmented(directory, order);
        reject(order); // no directory yet
        book.replay(directory, quote);
        check(order, 100, 50, 0, 0);
        check(add('F', 2, 'B', 60, 100), 100, 110, 0, 0);
        check(add('A', 3, 'S', 80, 103), 100, 110, 103, 80);
        check(add('A', 4, 'S', 70, 102), 100, 110, 102, 70);
        book.replay(directory, quote); // metadata refresh must preserve orders
        book.replay(frame('P', 44).array(), quote); // hidden trade
        if (quote.updates != 4) throw new AssertionError("non-book message emitted a quote");
        reject(frame('R', 39).putLong(123).array());
        reject(order); // duplicate
        reject(frame('X', 23).putLong(1).putInt(51).array());
        reject(frame('U', 35).putLong(1).putLong(2).putInt(5).putInt(101).array());
        check(frame('X', 23).putLong(1).putInt(10).array(), 100, 100, 102, 70);
        check(frame('C', 36).putLong(4).putInt(20).putLong(42).put((byte) 'Y')
                .putInt(101).array(), 100, 100, 102, 50);
        check(frame('E', 31).putLong(4).putInt(50).array(), 100, 100, 103, 80);
        check(frame('U', 35).putLong(3).putLong(5).putInt(55).putInt(104).array(),
                100, 100, 104, 55);
        reject(frame('D', 19).putLong(3).array());
        check(frame('D', 19).putLong(5).array(), 100, 100, 0, 0);
        check(add('A', -1L, 'S', -1, -1), 100, 100, 4294967295L, 4294967295L);
        check(add('A', -2L, 'S', 1, -1), 100, 100, 4294967295L, 4294967296L);
        reject(new byte[]{0});
        reject(Arrays.copyOf(order, order.length - 1));
        reject(frame('D', 18).array());
        reject(frame('?', 11).array());
        reject(add('A', 6, 'Z', 100, 100));
        reject(add('A', 6, 'B', 0, 100));
        reject(add('A', 6, 'B', 100, 0));
        // Force level-array expansion, hash-table growth and deep level reappearance.
        for (int i = 1; i <= 20_000; i++)
            check(add('A', 10L + i, 'B', 1, 100 + i), 100 + i, 1, 4294967295L, 4294967296L);
        for (int i = 20_000; i > 0; i--)
            check(frame('D', 19).putLong(10L + i).array(), 99 + i, i == 1 ? 100 : 1, 4294967295L, 4294967296L);
        if (book.openOrders() != 4) throw new AssertionError("open count");
        // Equal low bits and equal folded hashes must still compare full 64-bit IDs.
        long alias = 1L << 32;
        check(add('A', alias, 'B', 10, 100), 100, 110, 4294967295L, 4294967296L);
        check(frame('D', 19).putLong(1).array(), 100, 70, 4294967295L, 4294967296L);
        check(frame('D', 19).putLong(alias).array(), 100, 60, 4294967295L, 4294967296L);
        System.out.println("BookTest passed, checked " + quote.updates + " quotes");
    }
}
