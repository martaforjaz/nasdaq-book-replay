package itch;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32C;

/** Big-endian format, deterministic ordering independent of the hash table layout. */
final class Checkpoint {
    private static final int MAGIC = 0x49544348, VERSION = 1;
    private static final int FIXED = 128; // 124 header + 4 trailer
    private static final int MAX_SIZE = 128 * 1024 * 1024;

    static String name(long frames) { return String.format(Locale.ROOT, "%019d.snap", frames); }

    private static int size(int stocks, int orders) throws IOException {
        long bytes = FIXED + 10L * stocks + 22L * orders;
        if (stocks < 0 || stocks > 65536 || orders < 0 || bytes > MAX_SIZE)
            throw new IOException("snapshot outside size limits");
        return (int) bytes;
    }

    private static int checksum(byte[] raw) {
        var crc = new CRC32C();
        crc.update(raw, 0, raw.length - 4);
        return (int) crc.getValue();
    }

    private static ByteBuffer encode(Recovery.State state, byte[] source, long length) throws IOException {
        ItchBook book = state.book;
        Digest quote = state.quote;
        int stocks = 0;
        for (int i = 0; i < 65536; i++) if (book.stock(i) != null) stocks++;
        var out = ByteBuffer.allocate(size(stocks, book.openOrders()));
        out.putInt(MAGIC).putInt(VERSION).put(source).putLong(length)
                .putLong(state.frames).putLong(state.offset).putLong(quote.updates).putLong(quote.value)
                .putInt(quote.stock).putLong(quote.bid).putLong(quote.bidSize).putLong(quote.ask)
                .putLong(quote.askSize).putInt(stocks).putInt(book.openOrders());
        for (int i = 0; i < 65536; i++) {
            var stock = book.stock(i);
            if (stock != null) out.putShort((short) i).putLong(stock.symbol);
        }
        long[] ids = new long[book.openOrders()];
        int[] cursor = {0};
        book.visitOrders(order -> ids[cursor[0]++] = order.id);
        Arrays.sort(ids);
        for (long id : ids) {
            var order = book.find(id);
            out.putLong(id).putShort((short) order.locate).putLong(order.key).putInt((int) order.quantity);
        }
        out.putInt(checksum(out.array()));
        return out.flip();
    }

    static Path write(Path dir, Recovery.State state, byte[] source, long length,
                      Runnable beforePublish) throws IOException {
        ByteBuffer data = encode(state, source, length);
        Path staging = Files.createTempFile(dir, ".pending-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(staging, StandardOpenOption.WRITE)) {
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            }
            beforePublish.run();
            return Files.move(staging, dir.resolve(name(state.frames)),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    static Recovery.State load(Path file, byte[] source, long length, long cursor) throws IOException {
        long bytes = Files.size(file);
        if (bytes < FIXED || bytes > MAX_SIZE) throw new IOException("invalid snapshot length");
        byte[] raw = Files.readAllBytes(file);
        var in = ByteBuffer.wrap(raw);
        if (raw.length != bytes || checksum(raw) != in.getInt(raw.length - 4))
            throw new IOException("snapshot CRC32C mismatch");
        if (in.getInt() != MAGIC || in.getInt() != VERSION) throw new IOException("unsupported format");
        byte[] recordedSource = new byte[32];
        in.get(recordedSource);
        if (!Arrays.equals(source, recordedSource)) throw new IOException("foreign log");
        var state = new Recovery.State();
        Digest quote = state.quote;
        long archivedLength = in.getLong();
        state.frames = in.getLong();
        state.offset = in.getLong();
        quote.updates = in.getLong();
        quote.value = in.getLong();
        quote.stock = in.getInt();
        quote.bid = in.getLong();
        quote.bidSize = in.getLong();
        quote.ask = in.getLong();
        quote.askSize = in.getLong();
        int stocks = in.getInt(), orders = in.getInt();
        if (archivedLength != length || state.frames != cursor || state.offset < 0 || state.offset > length
                || state.frames > state.offset / 13 || quote.updates < 0 || quote.updates > cursor
                || orders > quote.updates || size(stocks, orders) != bytes)
            throw new IOException("invalid cursor or record count");
        for (int i = 0; i < stocks; i++) state.book.restoreSymbol(Short.toUnsignedInt(in.getShort()), in.getLong());
        for (int i = 0; i < orders; i++) {
            long id = in.getLong();
            state.book.restoreOrder(Short.toUnsignedInt(in.getShort()), id, in.getLong(),
                    Integer.toUnsignedLong(in.getInt()));
        }
        return state;
    }
}
