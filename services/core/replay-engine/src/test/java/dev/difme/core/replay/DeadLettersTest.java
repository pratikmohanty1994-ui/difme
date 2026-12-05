package dev.difme.core.replay;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** DLQ inspect and replay against Kafka's own mock clients. */
class DeadLettersTest {
    static final String DLQ = "projection-svc.payments.dlq";
    static final String RETRY = "projection-svc.payments.retry_1000";

    /** The DLQ's partition 0: retained from offset 10 (older records expired), offsets 10..14. */
    final List<ConsumerRecord<String, String>> partition0 = new ArrayList<>();
    MockProducer<String, String> producer;
    DeadLetters letters;

    /** A fresh consumer per call (like the service), fed the retained records once a partition is assigned. */
    final class Dlq extends MockConsumer<String, String> {
        Dlq() {
            super("earliest");
            updatePartitions(DLQ, List.of(new PartitionInfo(DLQ, 0, null, null, null), new PartitionInfo(DLQ, 1, null, null, null)));
            TopicPartition p0 = new TopicPartition(DLQ, 0), p1 = new TopicPartition(DLQ, 1);
            updateBeginningOffsets(Map.of(p0, 10L, p1, 0L));
            updateEndOffsets(Map.of(p0, 15L, p1, 0L));
        }

        @Override
        public synchronized void assign(Collection<TopicPartition> partitions) {
            super.assign(partitions);
            if (partitions.contains(new TopicPartition(DLQ, 0))) partition0.forEach(this::addRecord);
        }
    }

    static ConsumerRecord<String, String> letter(long offset, String paymentId, boolean retryable) {
        RecordHeaders h = new RecordHeaders();
        h.add("ce_type", "dev.difme.payments.PaymentCompleted.v1".getBytes(StandardCharsets.UTF_8));
        h.add("ce_id", ("evt-" + offset).getBytes(StandardCharsets.UTF_8));
        h.add("delayed-retry-count", "3".getBytes(StandardCharsets.UTF_8));
        h.add("delayed-retry-first-processing-timestamp", "1700000000000".getBytes(StandardCharsets.UTF_8));
        h.add("dead-letter-reason", (retryable ? "connection refused" : "Unrecognized field").getBytes(StandardCharsets.UTF_8));
        h.add("dead-letter-topic", "payments.events.v1".getBytes(StandardCharsets.UTF_8));
        if (!retryable) h.add("dead-letter-retryable", "false".getBytes(StandardCharsets.UTF_8));
        return new ConsumerRecord<>(DLQ, 0, offset, 1_700_000_000_000L + offset, TimestampType.CREATE_TIME, -1, -1, paymentId,
                "{\"paymentId\":\"" + paymentId + "\"}", h, Optional.empty());
    }

    @BeforeEach
    void setUp() {
        for (long o = 10; o < 15; o++) partition0.add(letter(o, "p-" + o, o != 12));   // 12 is poison
        producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        letters = new DeadLetters(Map.of(DLQ, RETRY), Dlq::new, producer);
    }

    @Test
    void queuesShowDepthPerPartition() {
        var q = letters.queues();
        assertEquals(1, q.size());
        assertEquals(RETRY, q.getFirst().replayTo());
        assertEquals(Map.of(0, 5L, 1, 0L), q.getFirst().depthByPartition());
    }

    @Test
    void listShowsTheFailureHeadersFromTheOldestRetained() {
        var page = letters.list(DLQ, 0, 0, 3);   // offset 0 has expired: starts at 10
        assertEquals(List.of(10L, 11L, 12L), page.stream().map(DeadLetters.Letter::offset).toList());
        assertEquals("connection refused", page.getFirst().headers().get("dead-letter-reason"));
        assertEquals("false", page.get(2).headers().get("dead-letter-retryable"));
        assertEquals("p-10", page.getFirst().key());
    }

    @Test
    void replayGoesToTheConsumersRetryTopicWithAFreshLadder() {
        var r = letters.replay(DLQ, 0, 10, 14, false);
        assertEquals(RETRY, r.replayTo());
        assertEquals(4, r.replayed());
        assertEquals(1, r.refusedPoison(), "the undecodable record is held back");
        List<ProducerRecord<String, String>> sent = producer.history();
        assertEquals(List.of("p-10", "p-11", "p-13", "p-14"), sent.stream().map(ProducerRecord::key).toList(), "in order, poison skipped");
        ProducerRecord<String, String> first = sent.getFirst();
        assertEquals(RETRY, first.topic());
        assertEquals("{\"paymentId\":\"p-10\"}", first.value());
        assertNotNull(first.headers().lastHeader("ce_type"), "CloudEvents headers kept (the consumer decodes with them)");
        assertNotNull(first.headers().lastHeader("ce_id"), "event id kept (the consumer's inbox dedupes by it)");
        for (var h : first.headers()) {
            assertFalse(h.key().startsWith("dead-letter-") || h.key().startsWith("delayed-retry-"), "stale ladder header " + h.key());
        }
        assertEquals(DLQ + "/0/10", new String(first.headers().lastHeader("dlq-replayed-from").value(), StandardCharsets.UTF_8));
    }

    @Test
    void poisonNeedsForce() {
        var refused = assertThrows(DeadLetters.Refused.class, () -> letters.replay(DLQ, 0, 12, 12, false));
        assertEquals(409, refused.status);
        assertTrue(producer.history().isEmpty());
        var forced = letters.replay(DLQ, 0, 12, 12, true);
        assertEquals(1, forced.replayed());
        assertEquals("p-12", producer.history().getFirst().key());
    }

    @Test
    void badRequestsAreRefused() {
        assertEquals(404, assertThrows(DeadLetters.Refused.class, () -> letters.replay("payments.events.v1", 0, 10, 10, false)).status,
                "only configured DLQs: no replaying arbitrary topics");
        assertEquals(404, assertThrows(DeadLetters.Refused.class, () -> letters.replay(DLQ, 0, 3, 4, false)).status, "expired offsets");
        assertEquals(400, assertThrows(DeadLetters.Refused.class, () -> letters.replay(DLQ, 0, 14, 10, false)).status);
        assertEquals(400, assertThrows(DeadLetters.Refused.class, () -> letters.replay(DLQ, 0, 0, 5_000, false)).status);
        assertEquals(400, assertThrows(DeadLetters.Refused.class, () -> letters.list(DLQ, 0, 0, 0)).status);
        assertEquals(404, assertThrows(DeadLetters.Refused.class, () -> letters.replay(DLQ, 1, 0, 0, false)).status, "empty partition");
        assertTrue(producer.history().isEmpty());
    }

    @Test
    void mappingParses() {
        assertEquals(Map.of("a.dlq", "a.retry_1000", "b.dlq", "b.retry_1000"), DeadLetters.parse("a.dlq=a.retry_1000, b.dlq=b.retry_1000"));
        assertThrows(IllegalArgumentException.class, () -> DeadLetters.parse("a.dlq"));
    }
}
