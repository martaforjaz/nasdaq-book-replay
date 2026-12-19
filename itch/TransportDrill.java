package itch;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Repacketize real archive frames into synthetic MoldUDP64 datagrams and inject transport faults. */
public final class TransportDrill {
    private static final String SESSION = "TESTITCH01";
    private static final byte[] ID = SESSION.getBytes(StandardCharsets.US_ASCII);
    private static final int BATCH = 20, GROUP = 100;

    private static final class Packet {
        final byte[] raw = new byte[1450];
        final ByteBuffer header = ByteBuffer.wrap(raw);
        int length;

        void fill(DataInputStream input, long first) throws IOException {
            header.clear().put(ID).putLong(first).putShort((short) BATCH);
            length = 20;
            for (int i = 0; i < BATCH; i++) {
                int n = input.readUnsignedShort();
                if (n < 11 || n > raw.length - length - 2) throw new IOException("unexpected ITCH frame");
                header.putShort(length, (short) n);
                input.readFully(raw, length + 2, n);
                length += n + 2;
            }
        }
    }

    private final Recovery.State received = new Recovery.State();
    private final MoldReceiver receiver = new MoldReceiver(SESSION, 1, (packet, offset) -> {
        int end = received.book.accept(packet, offset, received.quote);
        received.frames++;
        received.offset += end - offset;
    });
    private int requests, dropped, reordered, duplicated;

    private void deliver(Packet packet) {
        if (receiver.accept(packet.raw, packet.length) != null) throw new AssertionError("unexpected gap");
    }

    private void gap(Packet later, Packet missing, int remaining) {
        long before = receiver.nextSequence();
        byte[] request = receiver.accept(later.raw, later.length);
        if (request == null || request.length != 20 || !Arrays.equals(request, 0, 10, ID, 0, 10)
                || ByteBuffer.wrap(request).getLong(10) != missing.header.getLong(10)
                || Short.toUnsignedInt(ByteBuffer.wrap(request).getShort(18)) != BATCH * remaining
                || before != receiver.nextSequence()) throw new AssertionError("incorrect re-request");
        requests++;
    }

    private void inject(Packet[] group, int at, int mode) {
        for (int i = 0; i < at; i++) deliver(group[i]);
        if (mode == 0) {
            deliver(group[at]);
            deliver(group[at]);
            duplicated++;
            at++;
        } else {
            int count = mode == 3 ? 3 : 1;
            if (mode == 1) reordered++;
            else dropped += count;
            Packet future = group[at + count];
            for (int i = 0; i < count; i++) {
                gap(future, group[at], count - i);
                // A delayed packet (mode 1), or one packet from a simulated recovery server.
                deliver(group[at++]);
            }
        }
        for (int i = at; i < group.length; i++) deliver(group[i]);
    }

    private void run(Path file) throws IOException {
        var fresh = new Recovery.State();
        try (var input = Files.newInputStream(file)) {
            var end = ReplayFile.read(input, fresh.book, fresh.quote, Long.MAX_VALUE);
            fresh.frames = end.frames();
            fresh.offset = end.bytes();
        }
        if (fresh.frames == 0 || fresh.frames % (BATCH * GROUP) != 0)
            throw new IllegalArgumentException("drill requires complete groups of 2,000 frames");
        Packet[] group = new Packet[GROUP];
        Arrays.setAll(group, i -> new Packet());
        Random random = new Random(20261219);
        long first = 1;
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 128 * 1024))) {
            for (int g = 0; first <= fresh.frames; g++) {
                for (Packet packet : group) {
                    packet.fill(input, first);
                    first += BATCH;
                }
                inject(group, random.nextInt(GROUP - 3), g % 4);
            }
            if (input.read() != -1) throw new AssertionError("unconsumed bytes");
        }
        byte[] end = ByteBuffer.allocate(20).put(ID).putLong(first).putShort((short) 0xffff).array();
        if (receiver.accept(end, end.length) != null || !receiver.ended()
                || receiver.skippedMessages() != (long) BATCH * duplicated)
            throw new AssertionError("incorrect session ending or duplicate count");
        int levels = RecoveryDrill.verify(fresh, received);
        System.out.printf("%s frames=%d packets=%d dropped=%d reordered_pairs=%d duplicates=%d%n",
                file.getFileName(), fresh.frames, fresh.frames / BATCH, dropped, reordered, duplicated);
        System.out.printf("requests=%d retransmitted_frames=%d skipped_duplicates=%d final_orders=%d "
                        + "final_levels=%d digest=%016x mismatches=0%n",
                requests, dropped * BATCH, receiver.skippedMessages(), received.book.openOrders(),
                levels, received.quote.value);
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) throw new IllegalArgumentException("supply extracted sample files");
        for (String arg : args) new TransportDrill().run(Path.of(arg));
    }
}
