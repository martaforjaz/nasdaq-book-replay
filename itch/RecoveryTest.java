package itch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.zip.CRC32C;

/** Entirely offline regression tests with generated ITCH messages. */
public final class RecoveryTest {
    private static final long TICKER = 0x5445535420202020L;
    private static final int COUNT = 6004;
    private static final int EARLY = 2230, LATE = 5371;

    private static ByteBuffer frame(char type, int length) {
        return ByteBuffer.allocate(length + 2).putShort((short) length).put((byte) type)
                .putShort((short) 65535).putLong(0);
    }

    private static byte[] add(long id, char side, int price) {
        return frame('A', 36).putLong(id).put((byte) side).putInt(-1).putLong(TICKER).putInt(price).array();
    }

    private static byte[] log() {
        var out = new ByteArrayOutputStream();
        out.writeBytes(frame('R', 39).putLong(TICKER).array());
        out.writeBytes(add(-1L, 'B', 500));
        out.writeBytes(add(Long.MIN_VALUE, 'B', 500));
        out.writeBytes(add(-2L, 'S', -1));
        for (int i = 1; i <= 3000; i++) {
            out.writeBytes(add(i, 'B', 501 + i));
            out.writeBytes(frame('D', 19).putLong(i).array());
        }
        return out.toByteArray();
    }

    @FunctionalInterface
    private interface Attempt { void run() throws IOException; }

    private static void reject(Class<? extends Exception> type, Attempt task) throws IOException {
        try {
            task.run();
            throw new AssertionError("expected " + type);
        } catch (IOException | RuntimeException error) {
            if (!type.isInstance(error)) throw error;
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("recovery invariant");
    }

    private static String digest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void snapshot(Path base) throws Exception {
        byte[] bytes = log();
        String sha = digest(bytes);
        Path raw = Files.write(base.resolve("source.itch"), bytes);
        Path store = base.resolve("snapshots");
        Path first, last;
        Recovery.State expected;
        try (var original = new Recovery(raw, sha, store, Long.MAX_VALUE)) {
            original.advance(EARLY);
            first = original.save();
            original.advance(LATE);
            last = original.save();
            original.advance(COUNT - 1L);
            reject(IllegalStateException.class, () -> original.save(() -> {
                throw new IllegalStateException("injected pre-rename failure");
            }));
            check(!Files.exists(store.resolve(Checkpoint.name(COUNT - 1L))));
            original.advance(Long.MAX_VALUE);
            expected = original.state();
            check(original.orders() == 3 && expected.quote.bidSize == 8_589_934_590L);
        }
        byte[] canonical = Files.readAllBytes(last);
        Files.copy(last, store.resolve(".pending-ignored.tmp"));
        try (var resumed = new Recovery(raw, sha, store, Long.MAX_VALUE)) {
            check(resumed.restoredFrames() == LATE && resumed.rejectedSnapshots() == 0);
            check(Arrays.equals(canonical, Files.readAllBytes(resumed.save())));
            reject(IllegalArgumentException.class, () -> resumed.advance(LATE - 1L));
            resumed.advance(Long.MAX_VALUE);
            RecoveryDrill.verify(expected, resumed.state());
        }
        try (var earlier = new Recovery(raw, sha, store, LATE - 1L)) {
            check(earlier.restoredFrames() == EARLY);
            earlier.advance(LATE);
            check(Arrays.equals(canonical, Files.readAllBytes(earlier.save())));
            earlier.advance(Long.MAX_VALUE);
            RecoveryDrill.verify(expected, earlier.state());
        }
        byte[] bitFlip = canonical.clone();
        bitFlip[bitFlip.length / 2] ^= 1;
        byte[] version = canonical.clone();
        ByteBuffer.wrap(version).putInt(4, 2);
        CRC32C crc = new CRC32C();
        crc.update(version, 0, version.length - 4);
        ByteBuffer.wrap(version).putInt(version.length - 4, (int) crc.getValue());
        for (byte[] bad : new byte[][]{bitFlip, version, new byte[0], Arrays.copyOf(canonical, 130),
                Arrays.copyOf(canonical, canonical.length - 1), Files.readAllBytes(first)}) {
            Files.write(last, bad);
            try (var retry = new Recovery(raw, sha, store, Long.MAX_VALUE)) {
                check(retry.restoredFrames() == EARLY && retry.rejectedSnapshots() == 1);
                retry.advance(Long.MAX_VALUE);
                RecoveryDrill.verify(expected, retry.state());
            }
        }
        Files.write(first, new byte[1]);
        try (var cold = new Recovery(raw, sha, store, Long.MAX_VALUE)) {
            check(cold.restoredFrames() == 0 && cold.rejectedSnapshots() == 2);
            cold.advance(Long.MAX_VALUE);
            RecoveryDrill.verify(expected, cold.state());
        }
        Files.write(last, canonical);
        bytes[8] ^= 1; // Same size, changed archive. Never accept it under the old identity.
        Files.write(raw, bytes);
        reject(IOException.class, () -> new Recovery(raw, sha, store, COUNT).close());
        try (var foreign = new Recovery(raw, digest(bytes), store, COUNT)) {
            check(foreign.restoredFrames() == 0 && foreign.rejectedSnapshots() == 2);
            reject(IOException.class, () -> foreign.advance(COUNT + 1L));
            reject(IllegalStateException.class, foreign::save);
            reject(IllegalStateException.class, () -> foreign.advance(COUNT));
        }
        byte[] shortFile = Arrays.copyOf(bytes, bytes.length - 1);
        Files.write(raw, shortFile);
        try (var truncated = new Recovery(raw, digest(shortFile), base.resolve("empty"), COUNT)) {
            reject(IOException.class, () -> truncated.advance(Long.MAX_VALUE));
            reject(IllegalStateException.class, truncated::save);
        }
    }

    private static byte[] packet(long first, int count, int messages) {
        var buffer = ByteBuffer.allocate(20 + messages * 14);
        buffer.put("DEMO123456".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putLong(first).putShort((short) count);
        for (int i = 0; i < messages; i++) buffer.put(frame('S', 12).put((byte) 'O').array());
        return buffer.array();
    }

    private static void transport() throws IOException {
        int[] processed = {0};
        var gate = new MoldReceiver("DEMO123456", 1, (p, off) -> processed[0]++);
        check(gate.accept(packet(1, 3, 3), 62) == null);
        check(gate.accept(packet(2, 4, 4), 76) == null); // overlap, then new suffix
        check(gate.accept(packet(1, 3, 3), 62) == null);
        check(gate.nextSequence() == 6 && processed[0] == 5 && gate.skippedMessages() == 5);
        check(gate.accept(packet(6, 0, 0), 20) == null);
        check(Arrays.equals(gate.accept(packet(9, 0, 0), 20), packet(6, 3, 0)));
        check(Arrays.equals(gate.accept(packet(100000, 0, 0), 20), packet(6, 65534, 0)));
        check(Arrays.equals(gate.accept(packet(8, 65535, 0), 20), packet(6, 2, 0)));
        check(!gate.ended());
        byte[] foreign = packet(6, 1, 1);
        foreign[0] = 'Z';
        reject(IllegalArgumentException.class, () -> gate.accept(foreign, foreign.length));
        reject(IllegalArgumentException.class, () -> gate.accept(packet(6, 2, 2), 47));
        reject(IllegalArgumentException.class, () -> gate.accept(packet(6, 1, 2), 48));
        reject(IllegalArgumentException.class, () -> gate.accept(packet(6, 1, 1), 19));
        reject(IllegalArgumentException.class, () -> gate.accept(packet(Long.MAX_VALUE, 1, 1), 34));
        check(processed[0] == 5 && gate.nextSequence() == 6);
        gate.accept(packet(6, 2, 2), 48);
        gate.accept(packet(8, 65535, 0), 20);
        gate.accept(packet(8, 65535, 0), 20);
        check(gate.ended() && processed[0] == 7);
        reject(IllegalStateException.class, () -> gate.accept(packet(8, 1, 1), 34));
        var broken = new MoldReceiver("DEMO123456", 1, (p, off) -> {
            throw new IllegalArgumentException("invalid business message");
        });
        reject(IllegalArgumentException.class, () -> broken.accept(packet(1, 1, 1), 34));
        reject(IllegalStateException.class, () -> broken.accept(packet(1, 1, 1), 34));
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("itch-regression-");
        try {
            snapshot(base);
            transport();
            System.out.println("RecoveryTest passed");
        } finally {
            try (var files = Files.walk(base)) {
                for (Path entry : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(entry);
            }
        }
    }
}
