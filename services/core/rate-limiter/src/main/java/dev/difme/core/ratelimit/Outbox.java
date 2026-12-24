package dev.difme.core.ratelimit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * What one other region has yet to hear of this region's counters. Only names of counters are kept: the values are read
 * when they are sent, so many changes cost one message, and a message lost, repeated or late does no harm, because the
 * receiver keeps the larger value of each slot. A counter that has expired is forgotten.
 */
final class Outbox {
    static final int BATCH = 500;

    /** This region's own slots of one counter. */
    public record Slot(String key, long p, long n) {}

    interface Peer { void send(List<Slot> slots) throws Exception; }

    private final Map<String, Long> changed = new ConcurrentHashMap<>();   // counter → when it expires
    private final Function<List<String>, List<Slot>> read;                 // leaves out counters that are gone
    private final Peer peer;
    private final LongSupplier clock;

    Outbox(Function<List<String>, List<Slot>> read, Peer peer, LongSupplier clock) {
        this.read = read;
        this.peer = peer;
        this.clock = clock;
    }

    void changed(String key, long expiresAt) { changed.merge(key, expiresAt, Math::max); }

    int waiting() { return changed.size(); }

    /** Sends one batch. Counters go back into the box if it fails. Returns whether more is waiting. */
    boolean flush() throws Exception {
        long now = clock.getAsLong();
        changed.values().removeIf(t -> t <= now);
        Map<String, Long> batch = new java.util.HashMap<>();
        for (String key : changed.keySet()) {
            if (batch.size() == BATCH) break;
            Long t = changed.remove(key);       // before reading: a change from now on is a new entry
            if (t != null) batch.put(key, t);
        }
        if (batch.isEmpty()) return false;
        try {
            List<Slot> slots = read.apply(new ArrayList<>(batch.keySet()));
            if (!slots.isEmpty()) peer.send(slots);
        } catch (Exception e) {
            batch.forEach(this::changed);
            throw e;
        }
        return !changed.isEmpty();
    }
}
