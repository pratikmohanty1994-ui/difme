package dev.difme.core.ratelimit;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class OutboxTest {
    final Map<String, Long> store = new HashMap<>();
    final AtomicLong now = new AtomicLong();
    final AtomicBoolean cut = new AtomicBoolean();
    final List<List<Outbox.Slot>> sent = new ArrayList<>();
    final Outbox box = new Outbox(
            keys -> keys.stream().filter(store::containsKey).map(k -> new Outbox.Slot(k, store.get(k), 0)).toList(),
            s -> { if (cut.get()) throw new java.io.IOException("cut"); sent.add(s); }, now::get);

    void count(String k) { store.merge(k, 1L, Long::sum); box.changed(k, now.get() + 2000); }

    @Test void manyChangesAreOneMessage() throws Exception {
        for (int i = 0; i < 40; i++) count("a");
        assertFalse(box.flush());
        assertEquals(List.of(List.of(new Outbox.Slot("a", 40, 0))), sent);
        assertFalse(box.flush());
        assertEquals(1, sent.size(), "nothing new, nothing sent");
    }

    @Test void whatACutHeldBackIsSentWithItsLatestValue() throws Exception {
        count("a");
        cut.set(true);
        assertThrows(java.io.IOException.class, box::flush);
        count("a");
        cut.set(false);
        box.flush();
        assertEquals(List.of(List.of(new Outbox.Slot("a", 2, 0))), sent);
    }

    @Test void aLongCutKeepsOnlyWhatStillCounts() throws Exception {
        cut.set(true);
        for (int i = 0; i < 5000; i++) {
            count("k" + i);
            now.incrementAndGet();
            assertThrows(java.io.IOException.class, box::flush);
        }
        assertTrue(box.waiting() <= 2000, box.waiting() + " waiting");
    }

    @Test void largeAmountsGoInBatchesAndGoneCountersAreForgotten() throws Exception {
        for (int i = 0; i < 1201; i++) count("k" + i);
        store.remove("k7");
        while (box.flush()) { }
        assertEquals(3, sent.size());
        assertEquals(1200, sent.stream().flatMap(List::stream).map(Outbox.Slot::key).distinct().count());
        assertEquals(0, box.waiting());
    }

    @Test void peersAreNamedOnceAndNeverOurselves() {
        assertEquals("http://b:8084/v1/slots", Replication.parse("region-a", "region-b=http://b:8084, region-c=http://c:8084").get("region-b").toString());
        for (String bad : List.of("region-a=http://a", "region-b=http://b,region-b=http://c", "region-b", "region-b=ftp://b", "region-b=http://b/x", "region-b=http://u@b"))
            assertThrows(IllegalArgumentException.class, () -> Replication.parse("region-a", bad), bad);
    }
}
