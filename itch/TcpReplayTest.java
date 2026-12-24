package itch;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;

/** Two test symbols, alternating adds and deletes. No external market data required. */
public final class TcpReplayTest {
    private static void header(DataOutputStream out, int size, int kind, int locate) throws IOException {
        out.writeShort(size);
        out.writeByte(kind);
        out.writeShort(locate);
        out.writeLong(0);
    }

    public static void main(String[] args) throws Exception {
        var file = Files.createTempFile("test-feed-", ".itch");
        try {
            try (var out = new DataOutputStream(Files.newOutputStream(file))) {
                for (int locate = 1; locate <= 2; locate++) {
                    header(out, 39, 'R', locate);
                    out.writeLong(locate);
                    out.write(new byte[20]);
                }
                for (int id = 0; id < 32768; id++) {
                    int locate = 1 + id % 2;
                    header(out, 36, 'A', locate);
                    out.writeLong(id + 1);
                    out.writeByte('B');
                    out.writeInt(100);
                    out.writeLong(locate);
                    out.writeInt(10000 + id);
                    header(out, 19, 'D', locate);
                    out.writeLong(id + 1);
                }
            }
            var feed = new TcpReplay.Feed(file);
            if (feed.quotes != 65536 || !feed.reference.orders.isEmpty()) throw new AssertionError("count");
            for (int id = 0; id < 32768; id++) {
                int start = (2 + 2 * id) * 4;
                if (feed.expected[start] != 10000 + id || feed.expected[start+1] != 100)
                    throw new AssertionError("bid");
                for (int field = 2; field < 8; field++) {
                    if (feed.expected[start + field] != 0) throw new AssertionError("unexpected level");
                }
            }
            TcpReplay.trial(feed, 2, 0, false, 1);
            TcpReplay.trial(feed, 2, 0, true, 1);
        } finally {
            Files.delete(file);
        }
    }
}
