package dev.srini.helix.engine;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Intentionally independent of the ITCH parser, book classes and pooled queues. */
final class ReferenceBook {
    record Order(long ref, byte side, int price, int shares) {}
    record Fill(long ref, int shares, int price, long match) {}

    final Map<Long, Order> live = new LinkedHashMap<>();
    final List<Fill> fills = new ArrayList<>();
    int messages;

    // LinkedHashMap retains global arrival order. Filtering by side and price
    // preserves FIFO without maintaining mutable level queues or aggregates.
    Map<Integer, List<Order>> levels(byte side) {
        TreeMap<Integer, List<Order>> result = new TreeMap<>();
        for (Order order : live.values()) {
            if (order.side == side) {
                result.computeIfAbsent(order.price, ignored -> new ArrayList<>()).add(order);
            }
        }
        return side == 'B' ? result.descendingMap() : result;
    }

    // src begins at the message type. Read fields sequentially in wire order.
    void accept(ByteBuffer src) {
        messages++;
        final char type = (char) src.get();
        src.position(11);
        final long ref = src.getLong();
        if (type == 'A') {
            byte side = src.get();
            int shares = src.getInt();
            src.getLong(); // symbol
            add(new Order(ref, side, src.getInt(), shares));
            return;
        }
        Order order = live.get(ref);
        if (order == null) {
            throw new AssertionError(type + " targets missing ref " + ref + " at symbol event " + messages);
        }
        switch (type) {
            case 'D' -> live.remove(ref);
            case 'U' -> {
                live.remove(ref);
                long next = src.getLong();
                int shares = src.getInt();
                add(new Order(next, order.side, src.getInt(), shares));
            }
            case 'E', 'C', 'X' -> {
                int shares = src.getInt();
                int remaining = order.shares - shares;
                if (shares <= 0 || remaining < 0 || (type == 'X' && remaining == 0)) {
                    throw new AssertionError("invalid " + type + " quantity for ref " + ref);
                }
                if (type != 'X') {
                    long match = src.getLong();
                    int price = order.price;
                    if (type == 'C') {
                        src.get(); // printable
                        price = src.getInt();
                    }
                    fills.add(new Fill(ref, shares, price, match));
                }
                if (remaining == 0) {
                    live.remove(ref);
                } else {
                    live.put(ref, new Order(ref, order.side, order.price, remaining));
                }
            }
            default -> throw new AssertionError("unexpected type " + type);
        }
    }

    private void add(Order order) {
        if (order.shares <= 0 || live.putIfAbsent(order.ref, order) != null) {
            throw new AssertionError("invalid add " + order);
        }
    }
}
