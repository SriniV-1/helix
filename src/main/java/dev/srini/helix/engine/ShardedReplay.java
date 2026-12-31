package dev.srini.helix.engine;

import dev.srini.helix.book.BookManager;
import dev.srini.helix.book.Pool;
import dev.srini.helix.itch.ItchParser;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntFunction;

/**
 * Multi-threaded replay that shards order books across worker threads by
 * stock-locate id.
 *
 * <p>Every ITCH message carries a stock-locate id in its header, and an
 * instrument's order lifecycle (add → execute/cancel/delete/replace) only ever
 * touches that instrument's book. So messages for a given instrument can be
 * routed to a single owning worker and applied in arrival order, while different
 * instruments proceed fully in parallel — no locks, no shared book state.
 *
 * <p>Pipeline: one reader thread walks the in-memory capture, reads the
 * 2-byte locate from each frame, and copies the raw message into the owning
 * shard's single-producer/single-consumer ring buffer (Agrona
 * {@link OneToOneRingBuffer}). Each worker drains its ring, decodes with its own
 * parser, and rebuilds its books. Decode work is thereby parallelized too; the
 * reader only routes.
 *
 * <p>Usage: {@code ShardedReplay <capture.itch> [maxShards]}
 */
public final class ShardedReplay {

    static final int RING_CAPACITY = 1 << 22;   // 4 MiB payload per shard
    private static final ByteOrder BE = ByteOrder.BIG_ENDIAN;
    private static final int WARMUP = 3;
    private static final int MEASURE = 5;

    public static void main(String[] args) throws Exception {
        final Path capture = Path.of(args.length > 0 ? args[0] : "captures/synthetic.itch");
        final int maxShards = args.length > 1 ? Integer.parseInt(args[1]) : 8;

        final byte[] bytes = Files.readAllBytes(capture);
        final UnsafeBuffer src = new UnsafeBuffer(bytes);
        final long size = bytes.length;
        final int totalMessages = countFrames(src, size);

        System.out.printf("capture   : %s (%,d bytes, %,d messages)%n", capture, size, totalMessages);
        System.out.printf("cores     : %d%n%n", Runtime.getRuntime().availableProcessors());
        System.out.printf("%-10s %14s %14s%n", "config", "msgs/sec", "vs 1-thread");

        final double single = bestRate(() -> singleThread(src, size), totalMessages);
        System.out.printf("%-10s %,14.0f %14s%n", "1 thread", single, "1.00x");

        for (int shards = 2; shards <= maxShards; shards <<= 1) {
            final int n = shards;
            final double rate = bestRate(() -> sharded(src, size, n, totalMessages), totalMessages);
            System.out.printf("%-10s %,14.0f %13.2fx%n", shards + " shards", rate, rate / single);
        }
    }

    // ------------------------------------------------------------------

    private interface Run {
        long elapsedNanos() throws Exception;
    }

    /** Warm up, then return the best (max) message rate over several measured runs. */
    private static double bestRate(Run run, int messages) throws Exception {
        for (int i = 0; i < WARMUP; i++) {
            run.elapsedNanos();
        }
        long best = Long.MAX_VALUE;
        for (int i = 0; i < MEASURE; i++) {
            best = Math.min(best, run.elapsedNanos());
        }
        return messages / (best / 1e9);
    }

    /** Baseline: decode and apply inline on the calling thread. */
    static long singleThread(UnsafeBuffer src, long size) {
        final BookManager books = new BookManager(new Pool(1 << 20, 1 << 16), 4096);
        final ItchParser parser = new ItchParser(books);
        final long start = System.nanoTime();
        int offset = 0;
        while (offset + 2 <= size) {
            final int len = src.getShort(offset, BE) & 0xFFFF;
            if (len == 0 || offset + 2 + len > size) {
                break;
            }
            parser.parse(src, offset + 2);
            offset += 2 + len;
        }
        return System.nanoTime() - start;
    }

    /** Sharded: route by locate to per-worker rings; workers decode + apply in parallel. */
    static long sharded(UnsafeBuffer src, long size, int shards, int expected)
            throws InterruptedException {
        final Pipeline pipeline = new Pipeline(shards, RING_CAPACITY, null);
        final long start = System.nanoTime();
        try (pipeline) {
            int offset = 0;
            while (offset + 2 <= size) {
                final int len = src.getShort(offset, BE) & 0xFFFF;
                if (len == 0 || offset + 2 + len > size) {
                    break;
                }
                pipeline.send(src, offset + 2, len);
                offset += 2 + len;
            }
        }
        final long elapsed = System.nanoTime() - start;
        pipeline.verifyCount(expected);
        return elapsed;
    }

    /** Single producer. The CLI, checkpoint tests and burst measurements use the same routing. */
    static final class Pipeline implements AutoCloseable {
        final Worker[] workers;
        private final Thread[] threads;

        Pipeline(int shards, int capacity, IntFunction<BookManager.FillListener> observers) {
            if (Integer.bitCount(shards) != 1 || shards <= 0) {
                throw new IllegalArgumentException("shard count must be a positive power of two");
            }
            workers = new Worker[shards];
            threads = new Thread[shards];
            for (int i = 0; i < shards; i++) {
                final UnsafeBuffer rb = new UnsafeBuffer(
                        ByteBuffer.allocateDirect(capacity + RingBufferDescriptor.TRAILER_LENGTH));
                workers[i] = new Worker(new OneToOneRingBuffer(rb),
                        observers == null ? null : observers.apply(i));
                threads[i] = new Thread(workers[i], "shard-" + i);
            }
            for (Thread thread : threads) {
                thread.start();
            }
        }

        void send(UnsafeBuffer src, int msgOffset, int len) {
            final int locate = src.getShort(msgOffset + 1, BE) & 0xFFFF;
            final Worker worker = workers[locate & (workers.length - 1)];
            while (!worker.ring.write(1, src, msgOffset, len)) {
                worker.checkFailure();
                Thread.onSpinWait();
            }
        }

        // Only the producer calls this. Agrona publishes the consumer position
        // after handling the batch. No new writes occur during inspection.
        void awaitIdle() {
            for (Worker worker : workers) {
                long target = worker.ring.producerPosition();
                while (worker.ring.consumerPosition() != target) {
                    worker.checkFailure();
                    Thread.onSpinWait();
                }
                worker.checkFailure();
            }
        }

        void verifyCount(long expected) {
            long processed = 0;
            for (Worker worker : workers) {
                processed += worker.books.messages();
            }
            if (processed != expected) {
                throw new IllegalStateException("sharded processed " + processed + " != " + expected);
            }
        }

        @Override
        public void close() throws InterruptedException {
            for (Worker worker : workers) {
                worker.done = true;
            }
            for (Thread thread : threads) {
                thread.join();
            }
            for (Worker worker : workers) {
                worker.checkFailure();
            }
        }
    }

    static final class Worker implements Runnable {
        final OneToOneRingBuffer ring;
        final BookManager books;
        private final MessageHandler handler;
        private volatile Throwable failure;
        volatile boolean done;

        Worker(OneToOneRingBuffer ring) {
            this(ring, null);
        }

        Worker(OneToOneRingBuffer ring, BookManager.FillListener fills) {
            this.ring = ring;
            books = new BookManager(new Pool(1 << 18, 1 << 14), 4096, fills);
            final ItchParser parser = new ItchParser(books);
            handler = (typeId, buffer, index, length) -> parser.parse(buffer, index);
        }

        void checkFailure() {
            if (failure != null) {
                throw new IllegalStateException("shard failed", failure);
            }
        }

        @Override
        public void run() {
            try {
                while (!done) {
                    if (ring.read(handler) == 0) {
                        Thread.onSpinWait();
                    }
                }
                // A read can consume only wrap padding and return zero even
                // when a message waits at index zero. The producer has stopped.
                final long end = ring.producerPosition();
                while (ring.consumerPosition() != end) {
                    ring.read(handler);
                }
            } catch (RuntimeException | Error ex) {
                failure = ex;
                throw ex;
            }
        }
    }

    private static int countFrames(UnsafeBuffer src, long size) {
        int count = 0;
        int offset = 0;
        while (offset + 2 <= size) {
            final int len = src.getShort(offset, BE) & 0xFFFF;
            if (len == 0 || offset + 2 + len > size) {
                break;
            }
            offset += 2 + len;
            count++;
        }
        return count;
    }

    private ShardedReplay() {
    }
}
