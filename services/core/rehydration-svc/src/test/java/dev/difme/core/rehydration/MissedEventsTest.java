package dev.difme.core.rehydration;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.core.rehydration.MissedEvents.Page;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;

class MissedEventsTest {
    static final String T = "payments.events.v1", INITIATED = "dev.difme.payments.PaymentInitiated.v1",
            COMPLETED = "dev.difme.payments.PaymentCompleted.v1", REJECTED = "dev.difme.payments.PaymentRejected.v1";

    /** Partitions 0 and 1; the offset of a record is its place in its partition, its time the same number. */
    static MockConsumer<byte[], byte[]> topic(List<List<String[]>> partitions) {
        var c = new MockConsumer<byte[], byte[]>("none") {
            @Override public synchronized Map<TopicPartition, OffsetAndTimestamp> offsetsForTimes(Map<TopicPartition, Long> times) {
                Map<TopicPartition, OffsetAndTimestamp> out = new HashMap<>();
                times.forEach((p, t) -> out.put(p, t < partitions.get(p.partition()).size() ? new OffsetAndTimestamp(t, t) : null));
                return out;
            }
        };
        List<PartitionInfo> infos = new ArrayList<>();
        for (int p = 0; p < partitions.size(); p++) infos.add(new PartitionInfo(T, p, null, null, null));
        c.updatePartitions(T, infos);
        Map<TopicPartition, Long> begin = new HashMap<>(), end = new HashMap<>();
        for (int p = 0; p < partitions.size(); p++) {
            begin.put(new TopicPartition(T, p), 0L);
            end.put(new TopicPartition(T, p), (long) partitions.get(p).size());
        }
        c.updateBeginningOffsets(begin);
        c.updateEndOffsets(end);
        c.schedulePollTask(() -> {
            for (int p = 0; p < partitions.size(); p++) {
                for (int o = (int) c.position(new TopicPartition(T, p)); o < partitions.get(p).size(); o++) {
                    String[] e = partitions.get(p).get(o);
                    var h = new RecordHeaders().add("ce_type", e[0].getBytes(StandardCharsets.UTF_8)).add("ce_id", (p + "-" + o).getBytes(StandardCharsets.UTF_8));
                    c.addRecord(new ConsumerRecord<>(T, p, o, o, TimestampType.CREATE_TIME, 0, 0, null, e[1].getBytes(StandardCharsets.UTF_8), h, Optional.empty()));
                }
            }
        });
        return c;
    }

    static String[] event(String type, String from, String to) {
        return new String[] {type, "{\"debitAccountId\":\"" + from + "\",\"creditAccountId\":\"" + to + "\",\"idempotencyKey\":\"k\",\"reason\":\"exceeds credits\",\"edgeFraudScore\":0.4}"};
    }

    static final List<List<String[]>> LOG = List.of(
            List.of(event(INITIATED, "a", "b"), event(INITIATED, "x", "y"), event(REJECTED, "a", "b")),
            List.of(event(INITIATED, "x", "a"), event(COMPLETED, "x", "a"), new String[] {"", "not json"}));

    private static Page read(Map<Integer, Long> positions, long since, int max) {
        return MissedEvents.read(topic(LOG), T, "a", positions, Instant.ofEpochMilli(since), max, Duration.ofSeconds(5));
    }

    private static List<String> ids(Page p) {
        return p.events().stream().map(e -> e.getEventId()).sorted().toList();
    }

    @Test
    void everyPartitionIsReadFromWhereThePhoneGotTo() {
        Page all = read(Map.of(), 0, 100);
        assertEquals(List.of("0-0", "0-2", "1-1"), ids(all));
        assertEquals(Map.of(0, 3L, 1, 3L), all.next());
        assertTrue(all.complete());

        Page rest = read(Map.of(0, 1L, 1, 2L), 0, 100);
        assertEquals(List.of("0-2"), ids(rest));
        assertEquals(REJECTED, rest.events().getFirst().getEventType());
        assertEquals(0, rest.events().getFirst().getPartition());

        Page none = read(all.next(), 0, 100);
        assertTrue(none.events().isEmpty() && none.complete());
        assertEquals(all.next(), none.next());
    }

    @Test
    void aPartitionThePhoneDoesNotKnowIsReadFromItsRegistration() {
        assertEquals(List.of("0-2", "1-1"), ids(read(Map.of(), 1, 100)));
        assertEquals(List.of(), ids(read(Map.of(), 99, 100)), "registered after the last event");
        assertEquals(List.of("0-2", "1-1"), ids(read(Map.of(0, 40L, 1, 0L), 1, 100)), "a position past the end is from another topic");
    }

    @Test
    void aFullPageSaysWhereItStoppedAndTheNextGoesOnFromThere() {
        Page p = read(Map.of(), 0, 1);
        List<String> seen = new ArrayList<>(ids(p));
        assertFalse(p.complete());
        for (int i = 0; !p.complete(); i++) {
            assertTrue(i < 5);
            p = read(p.next(), 0, 1);
            seen.addAll(ids(p));
        }
        assertEquals(List.of("0-0", "0-2", "1-1"), seen.stream().sorted().toList(), "each once");
        assertFalse(MissedEvents.read(topic(LOG), T, "a", Map.of(), Instant.EPOCH, 100, Duration.ZERO).complete(), "out of time");
    }

    private static String visible(String type, String account) {
        byte[] b = MissedEvents.visible(event(type, "a", "b")[1].getBytes(StandardCharsets.UTF_8), type, account);
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void thePayerSeesTheWholePaymentThePayeeOnlyThatTheMoneyCame() {
        assertEquals("{\"debitAccountId\":\"a\",\"creditAccountId\":\"b\",\"idempotencyKey\":\"k\"}", visible(REJECTED, "a"), "no reason, no score");
        assertNotNull(visible(COMPLETED, "b"));
        assertNull(visible(INITIATED, "b"));
        assertNull(visible(REJECTED, "b"));
        assertNull(visible(COMPLETED, "c"));
        assertNull(visible(COMPLETED, ""), "no account is not a wildcard");
        for (String bad : List.of("not json", "[]", "{}")) assertNull(MissedEvents.visible(bad.getBytes(StandardCharsets.UTF_8), COMPLETED, "a"));
        assertNull(MissedEvents.visible(null, COMPLETED, "a"));
    }
}
