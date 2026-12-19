package itch;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Offline MoldUDP64 downstream packet gate for ITCH. The caller retains a packet
 * that exposed a gap and retries it after supplying the requested messages.
 * No sockets or implicit unbounded reordering queue.
 */
public final class MoldReceiver {
    private static final int HEADER = 20, END = 0xffff;
    private final byte[] session;
    private final Frame handler;
    private long next, skipped;
    private boolean ended, failed;

    @FunctionalInterface
    public interface Frame {
        /** Consume the length-prefixed ITCH frame synchronously. Do not retain the packet. */
        void consume(byte[] packet, int offset);
    }

    public MoldReceiver(String session, long firstSequence, Frame handler) {
        if (!session.matches("[A-Za-z0-9 ]{10}") || firstSequence <= 0)
            throw new IllegalArgumentException("expected ten ASCII session characters and a positive sequence");
        this.session = session.getBytes(StandardCharsets.US_ASCII);
        this.next = firstSequence;
        this.handler = java.util.Objects.requireNonNull(handler);
    }

    public long nextSequence() { return next; }
    public long skippedMessages() { return skipped; }
    public boolean ended() { return ended; }

    private static int frameEnd(byte[] packet, int pos, int length) {
        if (pos > length - 2) throw new IllegalArgumentException("short length prefix");
        int size = (packet[pos] & 255) << 8 | (packet[pos + 1] & 255);
        if (size < 11 || size > length - pos - 2) throw new IllegalArgumentException("short ITCH message");
        return pos + 2 + size;
    }

    /** Return a 20-byte retransmission request for a gap, or null for a consumed packet. */
    public byte[] accept(byte[] packet, int length) {
        if (failed) throw new IllegalStateException("discard failed receiver");
        if (length < HEADER || length > packet.length || length > 65535)
            throw new IllegalArgumentException("invalid datagram size");
        if (!Arrays.equals(session, 0, 10, packet, 0, 10)) throw new IllegalArgumentException("wrong session");
        ByteBuffer in = ByteBuffer.wrap(packet);
        long first = in.getLong(10);
        int count = Short.toUnsignedInt(in.getShort(18));
        int blocks = count == END ? 0 : count;
        if (first <= 0 || first > Long.MAX_VALUE - blocks) throw new IllegalArgumentException("sequence range");
        // Validate the entire envelope before handing off even the first message.
        int pos = HEADER;
        for (int i = 0; i < blocks; i++) pos = frameEnd(packet, pos, length);
        if (pos != length) throw new IllegalArgumentException("trailing packet bytes");
        if (ended && (first != next || count != END))
            throw new IllegalStateException("data after session end");
        if (first > next) {
            int missing = (int) Math.min(first - next, END - 1L);
            return ByteBuffer.allocate(HEADER).put(session).putLong(next).putShort((short) missing).array();
        }
        if (count == END && first == next) ended = true;
        pos = HEADER;
        for (int i = 0; i < blocks; i++) {
            int end = frameEnd(packet, pos, length);
            if (first + i < next) {
                skipped++;
            } else {
                failed = true; // a business-level decoder failure requires an explicit restart
                handler.consume(packet, pos);
                failed = false;
                next++;
            }
            pos = end;
        }
        return null;
    }
}
