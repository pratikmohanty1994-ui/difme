package dev.difme.vc.mandate;

import dev.difme.vc.store.Db;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;

/**
 * Sends {@code vc_outbox} to Kafka (mandates.status.v1, api/asyncapi/difme.asyncapi.yaml): the audit trail of who
 * registered, signed and killed which mandate. {@link Mandates} writes a row in the transaction that changes the
 * mandate; the row is deleted once the broker has the event. A crash in between sends it again with the same
 * {@code ce_id}, on which consumers drop duplicates. One thread, oldest first, so a mandate's events keep their order.
 */
public final class StatusRelay {
    static final int BATCH = 100;
    static final String SOURCE = "/difme/vc-mandate-svc";

    /** The broker. {@code send} returns once the event is acknowledged, or throws. */
    public interface Sink extends AutoCloseable {
        void send(String topic, String key, String payload, Map<String, String> headers) throws Exception;

        @Override
        default void close() {}
    }

    private record Row(String id, String topic, String key, String type, String payload, Instant at) {}

    private final Db db;
    private final Sink sink;

    public StatusRelay(Db db, Sink sink) {
        this.db = db;
        this.sink = sink;
    }

    /** Sends every waiting event; how many went out. Stops at the first the broker does not take (thrown). */
    public int runOnce() throws Exception {
        int sent = 0;
        for (List<Row> rows; !(rows = waiting()).isEmpty(); ) {
            for (Row r : rows) {
                sink.send(r.topic(), r.key(), r.payload(), headers(r));
                db.tx(c -> {
                    try (PreparedStatement p = c.prepareStatement("DELETE FROM vc_outbox WHERE id = ?")) {
                        p.setString(1, r.id());
                        return p.executeUpdate();
                    }
                });
                sent++;
            }
        }
        return sent;
    }

    private List<Row> waiting() {
        return db.tx(c -> {
            List<Row> out = new ArrayList<>();
            // ids are UUIDv7: their order is the order the events happened in
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT id, aggregate_type, aggregate_id, type, payload, event_timestamp FROM vc_outbox ORDER BY id LIMIT " + BATCH);
                 ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    out.add(new Row(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getTimestamp(6).toInstant()));
                }
            }
            return out;
        });
    }

    private static Map<String, String> headers(Row r) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("ce_specversion", "1.0");
        h.put("ce_id", r.id());
        h.put("ce_source", SOURCE);
        h.put("ce_type", r.type());
        h.put("ce_time", r.at().toString());
        h.put("ce_traceparent", traceparent());
        h.put("ce_eventtimestamp", r.at().toString());
        h.put("content-type", "application/json");
        return h;
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /** W3C Trace Context: a fresh trace for each event (the AsyncAPI trait requires one). */
    private static String traceparent() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        String h = HexFormat.of().formatHex(b);
        return "00-" + h.substring(0, 32) + "-" + h.substring(32) + "-01";
    }

    /** Idempotent, acks=all, waits for the acknowledgement. The producer is made on the first send, so the service
     *  starts without a broker and its events wait in the outbox. Used by one thread. */
    public static Sink kafka(String bootstrap) {
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap);
        p.put("enable.idempotence", "true");
        p.put("acks", "all");
        p.put("max.block.ms", "10000");
        p.put("delivery.timeout.ms", "30000");
        p.put("request.timeout.ms", "10000");
        p.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        p.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        return new Sink() {
            private KafkaProducer<String, String> producer;

            @Override
            public synchronized void send(String topic, String key, String payload, Map<String, String> headers) throws Exception {
                if (producer == null) producer = new KafkaProducer<>(p);
                ProducerRecord<String, String> rec = new ProducerRecord<>(topic, key, payload);
                headers.forEach((name, v) -> rec.headers().add(name, v.getBytes(StandardCharsets.UTF_8)));
                producer.send(rec).get(40, TimeUnit.SECONDS);
            }

            @Override
            public synchronized void close() {
                if (producer != null) producer.close(java.time.Duration.ofSeconds(2));
            }
        };
    }
}
