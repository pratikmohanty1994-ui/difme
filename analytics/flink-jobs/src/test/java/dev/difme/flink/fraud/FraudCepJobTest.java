package dev.difme.flink.fraud;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.flink.util.Collector;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

/** ADR-017: a poison record becomes a dead letter with the standard headers instead of failing the job. */
class FraudCepJobTest {
    static ConsumerRecord<byte[], byte[]> record(String value) {
        var r = new ConsumerRecord<byte[], byte[]>("payments.events.v1", 2, 41L, "k".getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8));
        r.headers().add("ce_type", "dev.difme.payments.PaymentInitiated.v1".getBytes(StandardCharsets.UTF_8));
        r.headers().add("ce_id", "e-1".getBytes(StandardCharsets.UTF_8));
        return r;
    }

    static List<FraudCepJob.In> decode(ConsumerRecord<byte[], byte[]> r) {
        List<FraudCepJob.In> out = new ArrayList<>();
        new FraudCepJob.PaymentDeserializer().deserialize(r, new Collector<>() {
            public void collect(FraudCepJob.In in) { out.add(in); }
            public void close() {}
        });
        return out;
    }

    @Test
    void aGoodPaymentIsDecoded() {
        var out = decode(record("{\"paymentId\":\"p1\",\"debitAccountId\":\"a1\",\"amount\":{\"amountMinor\":500},\"occurredAt\":\"2026-12-06T00:00:00Z\"}"));
        assertEquals(1, out.size());
        assertEquals(new FraudCepJob.Payment("p1", "a1", 500, 1_796_515_200_000L), out.get(0).payment());
        assertNull(out.get(0).dead());
    }

    @Test
    void poisonGoesToTheDeadLetterTopicWithItsHeaders() {
        for (String bad : List.of("not json", "{\"paymentId\":\"p1\"}", "{\"paymentId\":\"p1\",\"debitAccountId\":\"a1\",\"amount\":{\"amountMinor\":5},\"occurredAt\":\"yesterday\"}")) {
            var out = decode(record(bad));
            assertEquals(1, out.size(), bad);
            var d = out.get(0).dead();
            assertNotNull(d, bad);
            assertNull(out.get(0).payment());
            var p = new FraudCepJob.DeadLetterSerializer(FraudCepJob.DLQ_TOPIC).serialize(d, null, null);
            assertEquals("fraud-cep.payments.dlq", p.topic());
            assertArrayEquals(bad.getBytes(StandardCharsets.UTF_8), p.value());
            assertEquals("payments.events.v1", h(p, "dead-letter-topic"));
            assertEquals("2", h(p, "dead-letter-partition"));
            assertEquals("41", h(p, "dead-letter-offset"));
            assertEquals("false", h(p, "dead-letter-retryable"));
            assertEquals("e-1", h(p, "ce_id"), "the original headers stay (the inbox dedupes by ce_id)");
            assertFalse(h(p, "dead-letter-reason").isEmpty());
        }
    }

    @Test
    void otherEventTypesAreSkipped() {
        var r = new ConsumerRecord<byte[], byte[]>("payments.events.v1", 0, 1L, null, "x".getBytes(StandardCharsets.UTF_8));
        r.headers().add("ce_type", "dev.difme.payments.PaymentCompleted.v1".getBytes(StandardCharsets.UTF_8));
        assertTrue(decode(r).isEmpty());
    }

    static String h(org.apache.kafka.clients.producer.ProducerRecord<byte[], byte[]> p, String k) {
        var x = p.headers().lastHeader(k);
        return x == null ? null : new String(x.value(), StandardCharsets.UTF_8);
    }
}
