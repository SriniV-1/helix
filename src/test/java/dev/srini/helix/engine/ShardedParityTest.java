package dev.srini.helix.engine;

import dev.srini.helix.book.OrderBook;
import dev.srini.helix.engine.ReferenceBook.Fill;
import dev.srini.helix.engine.ReferenceBook.Order;
import dev.srini.helix.io.ItchWriter;
import dev.srini.helix.io.SyntheticCapture;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ShardedParityTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void independentReplay(int shards, @TempDir Path dir) throws Exception {
        for (int hot : new int[] {0, 90}) {
            long seed = 1009L + hot;
            Path path = dir.resolve("input.itch");
            SyntheticCapture.generate(path, 16, 12_011, seed, hot);
            var model = compare(Files.readAllBytes(path), shards, 1021, "seed-" + seed);
            assertEquals(16, model.size());
            if (hot == 90) {
                assertTrue(model.get(1).messages > 10_000);
            }
        }
    }

    @Test
    void samePriceReplacementLosesPriorityAndPartialFillsDoNot(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("fifo.itch");
        try (ItchWriter w = new ItchWriter(path)) {
            w.addOrder(1, 1, 1, (byte) 'B', 500, 65, 10100);
            w.addOrder(1, 2, 2, (byte) 'B', 300, 65, 10100);
            w.addOrder(2, 3, 3, (byte) 'S', 400, 66, 10400);
            w.orderReplace(1, 4, 1, 4, 200, 10100);
            w.orderExecuted(1, 5, 2, 100, 901);
            w.orderCancel(1, 6, 4, 50);
            w.orderDelete(2, 7, 3);
            w.orderExecuted(1, 8, 2, 200, 902);
        }
        compare(Files.readAllBytes(path), 2, 2, "fifo");
    }

    private static Map<Integer, ReferenceBook> compare(byte[] bytes, int shards, int interval, String label)
            throws Exception {
        var expected = new HashMap<Integer, ReferenceBook>();
        var trades = new ArrayList<Map<Integer, List<Fill>>>();
        for (int i = 0; i < shards; i++) {
            trades.add(new HashMap<>());
        }
        ByteBuffer input = ByteBuffer.wrap(bytes);
        UnsafeBuffer source = new UnsafeBuffer(bytes);
        int count = 0;
        try {
            // Small rings force many wraps. Each fill ledger has just one writer.
            var pipeline = new ShardedReplay.Pipeline(shards, 4096, i ->
                    (locate, ref, shares, price, match) -> trades.get(i)
                            .computeIfAbsent(locate, ignored -> new ArrayList<>())
                            .add(new Fill(ref, shares, price, match)));
            try (pipeline) {
                while (input.hasRemaining()) {
                    int length = Short.toUnsignedInt(input.getShort());
                    int start = input.position();
                    ByteBuffer frame = input.slice(start, length);
                    input.position(start + length);
                    count++;
                    if (frame.get(0) != 'S') {
                        int locate = Short.toUnsignedInt(frame.getShort(1));
                        expected.computeIfAbsent(locate, ignored -> new ReferenceBook()).accept(frame);
                    }
                    pipeline.send(source, start, length);
                    if (count % interval == 0 && input.hasRemaining()) {
                        pipeline.awaitIdle();
                        check(expected, trades, pipeline, count);
                    }
                }
                // Deliberately omit the last barrier. Closing must drain the final burst.
            }
            check(expected, trades, pipeline, count);
        } catch (AssertionError | RuntimeException failure) {
            Path dir = Files.createDirectories(Path.of("build", "replay-failures"));
            Path fixture = dir.resolve(label + "-" + shards + "shards-" + count + ".itch");
            Files.write(fixture, Arrays.copyOf(bytes, input.position()));
            throw new AssertionError("replay diverged at frame " + count + ", prefix saved to " + fixture, failure);
        }
        return expected;
    }

    private static void check(Map<Integer, ReferenceBook> expected, List<Map<Integer, List<Fill>>> trades,
                              ShardedReplay.Pipeline pipeline, int count) {
        pipeline.verifyCount(count);
        int instruments = 0;
        for (var worker : pipeline.workers) {
            instruments += worker.books.instrumentCount();
        }
        assertEquals(expected.size(), instruments, "unexpected or duplicated books");
        expected.forEach((locate, model) -> {
            int owner = locate % pipeline.workers.length;
            String context = "frame " + count + ", locate " + locate;
            OrderBook book = pipeline.workers[owner].books.bookIfPresent(locate);
            assertNotNull(book, context);
            assertEquals(model.live.size(), book.openOrders(), context);
            assertEquals(model.fills, trades.get(owner).getOrDefault(locate, List.of()), context);
            checkSide(model, book, (byte) 'B', context);
            checkSide(model, book, (byte) 'S', context);
        });
    }

    private static void checkSide(ReferenceBook model, OrderBook book, byte side, String context) {
        var levels = model.levels(side);
        var actual = book.topLevels(side, Integer.MAX_VALUE);
        assertEquals(levels.size(), actual.size(), context);
        int best = levels.isEmpty() ? -1 : levels.keySet().iterator().next();
        assertEquals(best, side == 'B' ? book.bestBid() : book.bestAsk(), context);
        int i = 0;
        for (Map.Entry<Integer, List<Order>> entry : levels.entrySet()) {
            int price = entry.getKey();
            List<Order> orders = entry.getValue();
            int[] row = actual.get(i++);
            assertEquals(price, row[0], context);
            assertEquals(orders.stream().mapToInt(Order::shares).sum(), row[1], context);
            assertEquals(orders.size(), row[2], context);
            var fifo = orders.stream().map(o -> new OrderBook.RestingOrder(o.ref(), o.shares())).toList();
            assertEquals(fifo, book.fifoAt(side, price), context + ", price " + price);
        }
    }
}
