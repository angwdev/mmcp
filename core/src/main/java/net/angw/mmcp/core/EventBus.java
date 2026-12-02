package net.angw.mmcp.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Sequence-numbered ring buffer of server events with long-poll. Readers keep their own cursor
 * ({@code after}); a cursor older than the buffer reports {@code dropped}.
 */
public final class EventBus {
    public record Event(long seq, long ts, String type, Map<String, Object> data) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", seq);
            m.put("ts", ts);
            m.put("type", type);
            m.putAll(data);
            return m;
        }
    }

    private final int capacity;
    private final LongSupplier clock;
    /** The newest {@code size} events, oldest at {@code head}. Their seqs are contiguous and end at nextSeq - 1. */
    private final Event[] ring;
    private int head;
    private int size;
    private long nextSeq = 1;
    private boolean closed;

    public EventBus(int capacity) {
        this(capacity, System::currentTimeMillis);
    }

    public EventBus(int capacity, LongSupplier clock) {
        this.capacity = capacity;
        this.clock = clock;
        this.ring = new Event[capacity];
    }

    public synchronized long publish(String type, Map<String, Object> data) {
        Event e = new Event(nextSeq++, clock.getAsLong(), type, data);
        ring[(head + size) % capacity] = e; // a full ring overwrites its oldest event
        if (size < capacity) size++;
        else head = (head + 1) % capacity;
        notifyAll();
        return e.seq;
    }

    public synchronized long lastSeq() {
        return nextSeq - 1;
    }

    public record Page(List<Event> events, long next, boolean dropped) {}

    /** Events with seq &gt; after, optionally filtered by type (null/empty = all), at most limit. */
    public synchronized Page poll(long after, Collection<String> types, int limit) {
        List<Event> out = new ArrayList<>();
        long first = nextSeq - size;
        boolean dropped = size > 0 && after < first - 1;
        long next = after;
        Set<String> filter = types == null || types.isEmpty() ? null : types instanceof Set<String> set ? set : Set.copyOf(types);
        // Starts at the reader's cursor: every waiter polls again on every event, so no scan from the oldest.
        for (long seq = Math.max(after + 1, first); seq < nextSeq; seq++) {
            Event e = ring[(int) ((head + (seq - first)) % capacity)];
            next = seq;
            if (filter != null && !matches(filter, e.type())) continue;
            out.add(e);
            if (out.size() >= limit) break;
        }
        if (out.size() < limit) next = Math.max(next, lastSeq());
        return new Page(out, next, dropped);
    }

    /** Like poll, but waits up to timeoutMs for at least one matching event. */
    public Page await(long after, Collection<String> types, int limit, long timeoutMs) throws InterruptedException {
        long until = clock.getAsLong() + timeoutMs;
        synchronized (this) {
            boolean dropped = false; // from the first poll: later ones start past the gap and would not report it
            while (true) {
                Page p = poll(after, types, limit);
                dropped |= p.dropped();
                if (dropped && !p.dropped()) p = new Page(p.events(), p.next(), true);
                if (!p.events().isEmpty() || closed) return p;
                after = p.next();
                long left = until - clock.getAsLong();
                if (left <= 0) return p;
                wait(Math.min(left, 1000));
            }
        }
    }

    public synchronized boolean closed() {
        return closed;
    }

    /** Wakes every waiter (shutdown). */
    public synchronized void close() {
        closed = true;
        notifyAll();
    }

    private static boolean matches(Set<String> filter, String type) {
        if (filter.contains(type)) return true;
        int dot = type.indexOf('.');
        return dot > 0 && filter.contains(type.substring(0, dot));
    }
}
