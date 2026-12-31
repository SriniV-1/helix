package dev.srini.helix.engine;

import dev.srini.helix.io.SyntheticCapture;
import dev.srini.helix.itch.ItchParser;
import org.agrona.concurrent.UnsafeBuffer;

import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Identical bytes per workload. Timings exclude disk I/O, pool prewarming and thread creation. */
public final class ReplayProfile {
    private static final int MESSAGES = 512_000;
    private static final int BURST = 512;
    private static final int SHARDS = 4;
    private static final int SYMBOLS = 128;
    private static final long SEED = 42L;
    private static final int WARMUP = 3;
    private static final int RUNS = 5;

    public static void main(String[] args) throws Exception {
        System.out.printf("jdk=%s os=%s arch=%s cpus=%d max_heap_bytes=%d%n",
                Runtime.version(), System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
        System.out.printf("seed=%d symbols=%d messages=%d shards=%d burst=%d warmup=%d runs=%d%n",
                SEED, SYMBOLS, MESSAGES, SHARDS, BURST, WARMUP, RUNS);
        Path tmp = Files.createTempFile("helix-profile", ".itch");
        try {
            for (int hot : new int[] {0, 90}) {
                SyntheticCapture.generate(tmp, SYMBOLS, MESSAGES, SEED, hot);
                UnsafeBuffer src = new UnsafeBuffer(Files.readAllBytes(tmp));
                int hotCount = 0;
                for (int offset = 0; offset < src.capacity();) {
                    if (src.getShort(offset + 3, ByteOrder.BIG_ENDIAN) == 1) {
                        hotCount++;
                    }
                    offset += 2 + length(src, offset);
                }
                System.out.printf("distribution=%s locate_1_frames=%d%n", hot == 0 ? "uniform" : "90pct-hot", hotCount);
                for (int run = 1 - WARMUP; run <= RUNS; run++) {
                    var counter = new AllocationProfile.CountingListener();
                    var parser = new ItchParser(counter);
                    long start = System.nanoTime();
                    AllocationProfile.decode(src, src.capacity(), parser);
                    long decode = System.nanoTime() - start;
                    if (counter.n != MESSAGES) {
                        throw new IllegalStateException("decoded " + counter.n + " messages");
                    }
                    long inline = ShardedReplay.singleThread(src, src.capacity());
                    long sharded = ShardedReplay.sharded(src, src.capacity(), SHARDS, MESSAGES);
                    long[] latencies = new long[MESSAGES / BURST];
                    long burstTime = bursts(src, latencies);
                    if (run > 0) {
                        Arrays.sort(latencies);
                        System.out.printf(Locale.ROOT,
                                "run=%d decode_msg_s=%.0f inline_rebuild_msg_s=%.0f sharded_msg_s=%.0f "
                                + "burst_msg_s=%.0f bursts=%d burst_p95_ns=%d burst_p99_ns=%d burst_max_ns=%d%n",
                                run, rate(decode), rate(inline), rate(sharded), rate(burstTime), latencies.length,
                                percentile(latencies, 95), percentile(latencies, 99), latencies[latencies.length - 1]);
                    }
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static int length(UnsafeBuffer src, int offset) {
        return Short.toUnsignedInt(src.getShort(offset, ByteOrder.BIG_ENDIAN));
    }

    private static double rate(long ns) {
        return MESSAGES * 1e9 / ns;
    }

    private static long percentile(long[] sorted, int pct) {
        return sorted[(sorted.length * pct + 99) / 100 - 1];
    }

    // Closed-loop burst completion, timed from first dispatch through the final
    // book update on every worker. No per-message latency inference.
    private static long bursts(UnsafeBuffer src, long[] latencies) throws InterruptedException {
        try (var pipeline = new ShardedReplay.Pipeline(SHARDS, ShardedReplay.RING_CAPACITY, null)) {
            int offset = 0;
            long start = System.nanoTime();
            for (int i = 0; i < latencies.length; i++) {
                long sent = System.nanoTime();
                for (int j = 0; j < BURST; j++) {
                    int len = length(src, offset);
                    pipeline.send(src, offset + 2, len);
                    offset += 2 + len;
                }
                pipeline.awaitIdle();
                latencies[i] = System.nanoTime() - sent;
            }
            long elapsed = System.nanoTime() - start;
            pipeline.verifyCount(MESSAGES);
            return elapsed;
        }
    }

    private ReplayProfile() {}
}
