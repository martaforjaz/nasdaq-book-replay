package itch;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/** Bounded input buffer. Accept complete uncompressed prefixes or full Nasdaq gzip files. */
public final class ReplayFile {
    static long replay(InputStream input, ItchBook.Quotes sink) throws IOException {
        return read(input, new ItchBook(), sink, Long.MAX_VALUE).frames();
    }

    record Progress(long frames, long bytes) {}

    /** A checkpoint must use consumed bytes, never the position of a read-ahead buffer. */
    static Progress read(InputStream input, ItchBook book, ItchBook.Quotes sink, long maxFrames) throws IOException {
        if (maxFrames < 0) throw new IllegalArgumentException("negative frame limit");
        if (maxFrames == 0) return new Progress(0, 0);
        byte[] bytes = new byte[128 * 1024];
        long frames = 0, consumed = 0;
        int carry = 0;
        while (true) {
            int read = input.read(bytes, carry, bytes.length - carry);
            if (read < 0) {
                if (carry != 0) throw new EOFException("truncated frame after " + frames + " messages");
                return new Progress(frames, consumed);
            }
            int pos = 0, limit = carry + read;
            while (limit - pos >= 2) {
                int payload = (bytes[pos] & 255) << 8 | (bytes[pos + 1] & 255);
                if (payload + 2 > limit - pos) break;
                pos = book.accept(bytes, pos, sink);
                if (++frames == maxFrames) return new Progress(frames, consumed + pos);
            }
            consumed += pos;
            carry = limit - pos;
            if (carry > 0) System.arraycopy(bytes, pos, bytes, 0, carry);
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) throw new IllegalArgumentException("supply .itch or .gz files");
        for (String name : args) {
            Path file = Path.of(name);
            var digest = new Digest();
            long frames, start = System.nanoTime();
            try (var source = Files.newInputStream(file);
                 var stream = name.endsWith(".gz") ? new GZIPInputStream(source, 64 * 1024) : source) {
                frames = replay(stream, digest);
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            System.out.printf(Locale.ROOT, "%s frames=%d updates=%d digest=%016x elapsed_s=%.3f frames/s=%.0f%n",
                    file.getFileName(), frames, digest.updates, digest.value, seconds, frames / seconds);
        }
    }
}
