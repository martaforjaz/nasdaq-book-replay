package itch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** One shot = one entire session prefix, including the creation of the empty book. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 2)
@Measurement(iterations = 3)
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
public class Bench {
    @Param({"01302019", "01302020"})
    public String date;

    @Param({"reference", "mixed", "locality"})
    public String engine;

    private byte[] raw;
    private long expected;

    @Setup(Level.Trial)
    public void load() throws Exception {
        raw = Files.readAllBytes(Path.of(System.getenv("ITCH_DIR"), date + ".itch"));
        expected = switch (date) {
            case "01302019" -> 0x313f80159e52a095L;
            case "01302020" -> 0x80d86cc360d5179cL;
            default -> throw new IllegalArgumentException(date);
        };
    }

    @Benchmark
    public long replay() {
        var sink = new Digest();
        switch (engine) {
            case "reference" -> new ReferenceBook().replay(raw, sink);
            case "mixed" -> new ItchBook(false).replay(raw, sink);
            case "locality" -> new ItchBook().replay(raw, sink);
            default -> throw new IllegalArgumentException(engine);
        }
        if (sink.value != expected) throw new AssertionError("quote digest mismatch");
        return sink.value;
    }
}
