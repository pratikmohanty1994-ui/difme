package dev.difme.core.replay;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;

/**
 * Dead-letter queue inspection and replay (ADR-017). Each DLQ is configured with the retry topic its consumer reads
 * first ({@code projection-svc.payments.dlq → projection-svc.payments.retry_1000}). A replay writes the dead letter
 * there, not to the shared source topic, so only the consumer that failed sees it again, and other consumers of the
 * source topic get no duplicate. The {@code dead-letter-*} and {@code delayed-retry-*} headers are dropped, so the
 * record starts a fresh retry ladder (SmallRye keeps the ladder's count and first-processing time in those headers; an
 * old first-processing time would send it straight back to the DLQ). The consumer's inbox (claim by event id) makes a
 * replayed record that was in fact applied a no-op.
 *
 * <p>Records marked {@code dead-letter-retryable=false} (poison: they could not be decoded) are only replayed with
 * {@code force}, e.g. after a fix to the decoder is deployed.
 */
public final class DeadLetters {
    public static final int MAX_LIST = 200;
    public static final int MAX_REPLAY = 1000;
    static final int MAX_VALUE_CHARS = 8192;

    /** A DLQ and its depth per partition; {@code error} says why it could not be read (e.g. the topic is not there yet). */
    public record Queue(String dlq, String replayTo, Map<Integer, Long> depthByPartition, String error) {
        public Queue(String dlq, String replayTo, Map<Integer, Long> depthByPartition) { this(dlq, replayTo, depthByPartition, null); }
    }

    public record Letter(int partition, long offset, long timestamp, String key, Map<String, String> headers, String value,
                         boolean valueTruncated) {}

    public record Replayed(String dlq, String replayTo, int partition, long fromOffset, long toOffset, int replayed,
                           int refusedPoison) {}

    /** A request the caller got wrong (unknown queue, bad range, poison without force); {@code status} is the HTTP code. */
    public static final class Refused extends RuntimeException {
        public final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final Map<String, String> replayTo;
    private final Supplier<Consumer<String, String>> consumers;
    private final Producer<String, String> producer;

    /** {@code replayTo}: DLQ topic → the retry topic its consumer reads first. */
    public DeadLetters(Map<String, String> replayTo, Supplier<Consumer<String, String>> consumers, Producer<String, String> producer) {
        this.replayTo = Map.copyOf(replayTo);
        this.consumers = consumers;
        this.producer = producer;
    }

    /** Parses {@code dlq=target,dlq2=target2}. */
    public static Map<String, String> parse(String config) {
        Map<String, String> m = new LinkedHashMap<>();
        if (config == null || config.isBlank()) return m;
        for (String pair : config.split(",")) {
            String[] kv = pair.trim().split("=", 2);
            if (kv.length != 2 || kv[0].isBlank() || kv[1].isBlank()) throw new IllegalArgumentException("bad DLQ mapping: " + pair);
            m.put(kv[0].trim(), kv[1].trim());
        }
        return m;
    }

    public List<Queue> queues() {
        List<Queue> out = new ArrayList<>();
        try (Consumer<String, String> c = consumers.get()) {
            for (var e : replayTo.entrySet()) {
                // one queue that cannot be read (its topic not created yet, a broker timeout) must not hide the others:
                // cluster-verify 2026-12-05/06 got HTTP 500 for the whole list
                try {
                    var parts = c.partitionsFor(e.getKey(), java.time.Duration.ofSeconds(10));
                    if (parts == null || parts.isEmpty()) {
                        out.add(new Queue(e.getKey(), e.getValue(), Map.of(), "topic not found"));
                        continue;
                    }
                    List<TopicPartition> tps = parts.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
                    Map<TopicPartition, Long> begin = c.beginningOffsets(tps, java.time.Duration.ofSeconds(10));
                    Map<TopicPartition, Long> end = c.endOffsets(tps, java.time.Duration.ofSeconds(10));
                    Map<Integer, Long> depth = new LinkedHashMap<>();
                    for (TopicPartition tp : tps) depth.put(tp.partition(), end.get(tp) - begin.get(tp));
                    out.add(new Queue(e.getKey(), e.getValue(), depth));
                } catch (RuntimeException ex) {
                    out.add(new Queue(e.getKey(), e.getValue(), Map.of(), ex.getClass().getSimpleName() + ": " + ex.getMessage()));
                }
            }
        }
        return out;
    }

    /** Up to {@code limit} dead letters of one partition from {@code fromOffset} (the oldest retained when earlier). */
    public List<Letter> list(String dlq, int partition, long fromOffset, int limit) {
        target(dlq);
        if (limit < 1 || limit > MAX_LIST) throw new Refused(400, "limit must be 1.." + MAX_LIST);
        List<Letter> out = new ArrayList<>();
        try (Consumer<String, String> c = consumers.get()) {
            TopicPartition tp = new TopicPartition(dlq, partition);
            long end = seek(c, tp, fromOffset);
            while (out.size() < limit && c.position(tp) < end) {
                var batch = c.poll(Duration.ofMillis(500));
                if (batch.isEmpty()) break;
                for (ConsumerRecord<String, String> r : batch.records(tp)) {
                    if (out.size() == limit) break;
                    String v = r.value();
                    boolean cut = v != null && v.length() > MAX_VALUE_CHARS;
                    out.add(new Letter(r.partition(), r.offset(), r.timestamp(), r.key(), headers(r), cut ? v.substring(0, MAX_VALUE_CHARS) : v, cut));
                }
            }
        }
        return out;
    }

    /** Replays dead letters {@code fromOffset..toOffset} (inclusive) of one partition into the consumer's retry topic. */
    public Replayed replay(String dlq, int partition, long fromOffset, long toOffset, boolean force) {
        String to = target(dlq);
        if (toOffset < fromOffset) throw new Refused(400, "toOffset is before fromOffset");
        if (toOffset - fromOffset + 1 > MAX_REPLAY) throw new Refused(400, "at most " + MAX_REPLAY + " records per replay");
        List<ProducerRecord<String, String>> out = new ArrayList<>();
        int poison = 0;
        boolean seen = false;
        try (Consumer<String, String> c = consumers.get()) {
            TopicPartition tp = new TopicPartition(dlq, partition);
            long end = seek(c, tp, fromOffset);
            if (c.position(tp) > fromOffset) throw new Refused(404, "offset " + fromOffset + " is no longer retained");
            while (c.position(tp) < end && c.position(tp) <= toOffset) {
                var batch = c.poll(Duration.ofMillis(500));
                if (batch.isEmpty()) break;
                for (ConsumerRecord<String, String> r : batch.records(tp)) {
                    if (r.offset() > toOffset) break;
                    seen = true;
                    Header retryable = r.headers().lastHeader("dead-letter-retryable");
                    if (!force && retryable != null && "false".equals(new String(retryable.value(), StandardCharsets.UTF_8))) {
                        poison++;
                        continue;
                    }
                    RecordHeaders h = new RecordHeaders();
                    for (Header x : r.headers()) {
                        if (x.key().startsWith("dead-letter-") || x.key().startsWith("delayed-retry-")) continue;
                        h.add(x);
                    }
                    h.add("dlq-replayed-from", (dlq + "/" + r.partition() + "/" + r.offset()).getBytes(StandardCharsets.UTF_8));
                    out.add(new ProducerRecord<>(to, null, r.key(), r.value(), h));
                }
            }
        }
        if (!seen) throw new Refused(404, "no dead letters in " + dlq + "/" + partition + " at " + fromOffset + ".." + toOffset);
        if (out.isEmpty() && poison > 0) {
            throw new Refused(409, poison + " record(s) are poison (could not be decoded); replay them with force once the consumer is fixed");
        }
        try {
            for (ProducerRecord<String, String> r : out) producer.send(r).get();   // acknowledged one by one, in order
            producer.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while replaying", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("replay write failed: " + e.getCause().getMessage(), e.getCause());
        }
        return new Replayed(dlq, to, partition, fromOffset, toOffset, out.size(), poison);
    }

    private String target(String dlq) {
        String to = replayTo.get(dlq);
        if (to == null) throw new Refused(404, "unknown dead-letter queue " + dlq + " (configured: " + replayTo.keySet() + ")");
        return to;
    }

    /** Assigns and seeks (not before the oldest retained record); returns the partition's end offset. */
    private static long seek(Consumer<String, String> c, TopicPartition tp, long fromOffset) {
        if (fromOffset < 0) throw new Refused(400, "fromOffset must be ≥ 0");
        c.assign(List.of(tp));
        long begin = c.beginningOffsets(List.of(tp)).getOrDefault(tp, 0L);
        long end = c.endOffsets(List.of(tp)).getOrDefault(tp, 0L);
        c.seek(tp, Math.max(begin, fromOffset));
        return end;
    }

    private static Map<String, String> headers(ConsumerRecord<String, String> r) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Header h : r.headers()) m.put(h.key(), h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8));
        return m;
    }
}
