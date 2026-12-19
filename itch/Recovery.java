package itch;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

/** Resume one immutable, uncompressed, length-prefixed ITCH file. Single writer. */
public final class Recovery implements AutoCloseable {
    static final class State {
        final ItchBook book = new ItchBook();
        final Digest quote = new Digest();
        long frames, offset;
    }

    private final FileChannel input;
    private final Path store;
    private final byte[] source;
    private final long length;
    private State current = new State();
    private long restored;
    private int rejected;
    private boolean failed;

    /** Verify the archive against an expected digest before trusting even a valid checkpoint. */
    public Recovery(Path path, String expectedSha256, Path directory, long target) throws IOException {
        if (target < 0) throw new IllegalArgumentException("negative target");
        source = HexFormat.of().parseHex(expectedSha256);
        if (source.length != 32) throw new IllegalArgumentException("expected SHA-256");
        input = FileChannel.open(path);
        try {
            length = input.size();
            if (!MessageDigest.isEqual(source, hash(input))) throw new IOException("archive SHA-256 mismatch");
            store = Files.createDirectories(directory);
            try (var files = Files.list(store)) {
                var candidates = files.filter(f -> f.getFileName().toString().matches("[0-9]{19}\\.snap"))
                        .sorted(Comparator.reverseOrder()).toList();
                for (Path file : candidates) {
                    try {
                        long cursor = Long.parseLong(file.getFileName().toString().substring(0, 19));
                        if (cursor > target) continue;
                        current = Checkpoint.load(file, source, length, cursor);
                        restored = cursor;
                        break;
                    } catch (IOException | IllegalArgumentException bad) {
                        rejected++;
                        System.err.println("Skipping " + file.getFileName() + " (" + bad.getMessage() + ")");
                    }
                }
            }
        } catch (IOException | RuntimeException failure) {
            input.close();
            throw failure;
        }
    }

    static byte[] hash(FileChannel input) throws IOException {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            var buffer = ByteBuffer.allocate(256 * 1024);
            input.position(0);
            while (input.read(buffer) >= 0) {
                sha.update(buffer.flip());
                buffer.clear();
            }
            return sha.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public long restoredFrames() { return restored; }
    public int rejectedSnapshots() { return rejected; }
    public long frames() { return current.frames; }
    public long updates() { return current.quote.updates; }
    public int orders() { return current.book.openOrders(); }
    public long quoteDigest() { return current.quote.value; }
    State state() { return current; }

    public void advance(long target) throws IOException {
        if (failed) throw new IllegalStateException("discard failed replay");
        if (target < current.frames) throw new IllegalArgumentException("cannot rewind");
        failed = true;
        input.position(current.offset);
        var progress = ReplayFile.read(Channels.newInputStream(input), current.book, current.quote,
                target - current.frames);
        current.offset += progress.bytes();
        current.frames += progress.frames();
        if ((target != Long.MAX_VALUE && current.frames != target)
                || (target == Long.MAX_VALUE && current.offset != length) || input.size() != length)
            throw new EOFException("archive did not reach requested cursor");
        failed = false;
    }

    public Path save() throws IOException {
        return save(() -> {});
    }

    // Fault-injection hook used by the subprocess test after force(), before rename.
    Path save(Runnable beforePublish) throws IOException {
        if (failed) throw new IllegalStateException("cannot publish partial state");
        return Checkpoint.write(store, current, source, length, beforePublish);
    }

    @Override
    public void close() throws IOException { input.close(); }

    public static void main(String[] args) throws IOException {
        if (args.length != 3 && args.length != 4)
            throw new IllegalArgumentException("archive.itch expected-sha256 snapshot-directory [save-at-frame]");
        long target = args.length == 4 ? Long.parseLong(args[3]) : Long.MAX_VALUE;
        try (var run = new Recovery(Path.of(args[0]), args[1], Path.of(args[2]), target)) {
            run.advance(target);
            if (args.length == 4) System.out.println("published " + run.save().getFileName());
            System.out.printf("restored=%d rejected=%d frames=%d orders=%d updates=%d digest=%016x%n",
                    run.restoredFrames(), run.rejectedSnapshots(), run.frames(), run.orders(),
                    run.updates(), run.quoteDigest());
        }
    }
}
