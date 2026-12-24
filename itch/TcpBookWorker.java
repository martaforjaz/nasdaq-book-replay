package itch;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HexFormat;

/** A disposable, single-writer book process. No access to the archived input or reference. */
final class TcpBookWorker {
    static final int BLOCK = 512, REQUEST = BLOCK * 64, REPLY = BLOCK * 36;
    static final int HALT = 73;

    public static void main(String[] args) throws Exception {
        if (!Boolean.getBoolean("itch.disposableWorker")) throw new IllegalStateException("benchmark child only");
        int port = Integer.parseInt(args[0]);
        Path dir = Path.of(args[1]);
        byte[] identity = HexFormat.of().parseHex(args[2]);
        long length = Long.parseLong(args[3]);
        int resume = Integer.parseInt(args[4]), dieAt = Integer.parseInt(args[5]);
        var snapshots = new java.util.HashSet<Long>();
        for (int i = 6; i < args.length; i++) snapshots.add(Long.parseLong(args[i]));
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(60000);
            var input = new DataInputStream(socket.getInputStream());
            var output = new DataOutputStream(socket.getOutputStream());
            Recovery.State s = resume == 0 ? new Recovery.State()
                    : Checkpoint.load(dir.resolve(Checkpoint.name(resume)), identity, length, resume);
            output.writeInt((int) s.frames);
            byte[] raw = new byte[REQUEST];
            var reply = ByteBuffer.allocate(REPLY + 8);
            while (true) {
                int first = input.readInt();
                if (first == -1) {
                    if (s.offset != length) throw new IOException("truncated shard");
                    Checkpoint.write(dir, s, identity, length, () -> {});
                    return;
                }
                int count = input.readInt(), bytes = input.readInt();
                if (count <= 0 || count > BLOCK || bytes < count * 13 || bytes > raw.length)
                    throw new IOException("bad request");
                input.readFully(raw, 0, bytes);
                reply.clear().position(8);
                // The cursor is the acknowledgement. Never apply a partial, duplicate or gapped batch.
                if (s.frames == first) {
                    int at = 0;
                    for (int i = 0; i < count; i++) {
                        Digest q = s.quote;
                        long before = q.updates;
                        at = s.book.accept(raw, at, q);
                        if (++s.frames == dieAt) Runtime.getRuntime().halt(HALT);
                        if (q.updates != before) {
                            reply.putShort((short) i).putShort((short) q.stock).putLong(q.bid)
                                 .putLong(q.bidSize).putLong(q.ask).putLong(q.askSize);
                        }
                    }
                    if (at != bytes) throw new IOException("unexpected frame boundary");
                    s.offset += bytes;
                    if (snapshots.contains(s.frames)) Checkpoint.write(dir, s, identity, length, () -> {});
                }
                reply.putInt(0, (int) s.frames).putInt(4, reply.position() - 8);
                output.write(reply.array(), 0, reply.position());
            }
        }
    }
}
