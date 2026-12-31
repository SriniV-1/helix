package dev.srini.helix.engine;

import dev.srini.helix.io.ItchWriter;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for the shard-worker termination race.
 *
 * <p>A worker's main loop exits as soon as it observes {@code done}. The reader sets that flag only
 * after writing every message, so a worker that stops at that moment can leave an unread backlog in
 * its ring: those messages are dropped silently and the rebuilt books are wrong. The drain loop that
 * runs after {@code done} is observed is what prevents it.
 *
 * <p>Timing alone does not reproduce this reliably. With the production loop, which drains
 * everything available in a single {@code read}, a throttled four-shard replay of 500,000 messages
 * loses messages in only 5-15% of runs, median zero. A test built on a throttle would therefore pass
 * most of the time with the bug present. This test instead pins the ordering the race depends on:
 * the ring holds a backlog at the moment {@code done} is already visible, which is the exact state
 * the drain exists to handle, so removing the drain fails it every time.
 */
class ShardWorkerShutdownTest {

    private static final ByteOrder BE = ByteOrder.BIG_ENDIAN;
    private static final int RING_CAPACITY = 1 << 16;
    private static final int PRODUCTION_RING_CAPACITY = 1 << 22;
    private static final int FULL_RING_MESSAGES = 87_381;

    private static byte[] capture(Path dir, int count) throws IOException {
        final Path file = dir.resolve("capture.itch");
        try (ItchWriter writer = new ItchWriter(file)) {
            for (int i = 0; i < count; i++) {
                writer.addOrder(1, i, i, (byte) 'B', 100, 0x4141414141414141L, 10_000 + i);
            }
        }
        return Files.readAllBytes(file);
    }

    /** Writes frames until the ring refuses one; returns how many it accepted. */
    private static int fillToCapacity(OneToOneRingBuffer ring, byte[] bytes) {
        final UnsafeBuffer src = new UnsafeBuffer(bytes);
        int offset = 0;
        int written = 0;
        while (offset + 2 <= bytes.length) {
            final int len = src.getShort(offset, BE) & 0xFFFF;
            if (len == 0 || offset + 2 + len > bytes.length || !ring.write(1, src, offset + 2, len)) {
                break;
            }
            offset += 2 + len;
            written++;
        }
        return written;
    }

    private static int fill(OneToOneRingBuffer ring, byte[] bytes) {
        final UnsafeBuffer src = new UnsafeBuffer(bytes);
        int offset = 0;
        int written = 0;
        while (offset + 2 <= bytes.length) {
            final int len = src.getShort(offset, BE) & 0xFFFF;
            if (len == 0 || offset + 2 + len > bytes.length) {
                break;
            }
            assertTrue(ring.write(1, src, offset + 2, len), "ring too small for the test capture");
            offset += 2 + len;
            written++;
        }
        return written;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 97, 500})
    void aWorkerThatObservesDoneStillDrainsItsRing(int messages, @TempDir Path dir) throws IOException {
        final OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
                ByteBuffer.allocateDirect(RING_CAPACITY + RingBufferDescriptor.TRAILER_LENGTH)));
        assertEquals(messages, fill(ring, capture(dir, messages)));

        final ShardedReplay.Worker worker = new ShardedReplay.Worker(ring);
        worker.done = true;
        worker.run();

        assertEquals(messages, worker.books.messages(),
                "messages left in the ring when done was observed must still be processed");
    }

    /**
     * The worst case the drain has to cover, at the ring size the replay actually runs with: a shard
     * whose ring is full when the reader stops. That occupancy is how many messages one shard could
     * lose without the drain, so it is pinned here rather than left to a one-off measurement.
     */
    @Test
    void aFullProductionSizedRingIsDrainedCompletely(@TempDir Path dir) throws IOException {
        final OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
                ByteBuffer.allocateDirect(PRODUCTION_RING_CAPACITY + RingBufferDescriptor.TRAILER_LENGTH)));
        final int backlog = fillToCapacity(ring, capture(dir, FULL_RING_MESSAGES + 1_000));
        assertEquals(FULL_RING_MESSAGES, backlog,
                "a full 4 MiB shard ring holds this many add-order messages");

        final ShardedReplay.Worker worker = new ShardedReplay.Worker(ring);
        worker.done = true;
        worker.run();

        assertEquals(backlog, worker.books.messages(),
                "a full ring at shutdown must be drained, not dropped");
    }

    @Test
    void drainCrossesPaddingAtTheEndOfTheRing(@TempDir Path dir) throws IOException {
        // 21 add records at 48 bytes each leave just 16 bytes of tail space.
        // Drain those records, then enqueue one more. The next contiguous
        // read sees only padding and returns 0, with the add waiting at index 0.
        final OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
                ByteBuffer.allocateDirect(1024 + RingBufferDescriptor.TRAILER_LENGTH)));
        assertEquals(21, fill(ring, capture(dir, 21)));
        assertEquals(21, ring.read((type, buffer, offset, length) -> {}));
        assertEquals(1, fill(ring, capture(dir, 1)));

        final ShardedReplay.Worker worker = new ShardedReplay.Worker(ring);
        worker.done = true;
        worker.run();

        assertEquals(1, worker.books.messages());
        assertEquals(100, worker.books.bookIfPresent(1).sharesAt((byte) 'B', 10_000));
        assertEquals(ring.producerPosition(), ring.consumerPosition());
    }
}
