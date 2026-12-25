package dev.difme.core.rehydration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import dev.difme.grpc.payments.v1.RehydrateResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;

/**
 * One account's events out of every partition of the payment topic, a page at a time. A payment's events share a
 * partition (their key is its id), and an account's payments are spread over all of them, so the whole topic after the
 * phone's positions is read: a page ends after so many events or so much time, and says how far it came.
 */
final class MissedEvents {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMPLETED = "dev.difme.payments.PaymentCompleted.v1";

    /** @param next per partition, the offset after the last record read, the account's own or not */
    record Page(List<RehydrateResponse> events, Map<Integer, Long> next, boolean complete) {}

    private MissedEvents() {}

    /**
     * @param positions where the phone got to; a partition without one is read from {@code since}, when the phone was
     *     registered: what was paid before that is not its business
     */
    static Page read(Consumer<byte[], byte[]> consumer, String topic, String account, Map<Integer, Long> positions, Instant since,
                     int maxEvents, Duration budget) {
        List<TopicPartition> partitions = consumer.partitionsFor(topic).stream().map(p -> new TopicPartition(topic, p.partition())).toList();
        if (partitions.isEmpty()) throw new IllegalStateException("no topic " + topic);
        consumer.assign(partitions);
        Map<TopicPartition, Long> end = consumer.endOffsets(partitions), begin = consumer.beginningOffsets(partitions);
        Map<Integer, Long> next = new TreeMap<>();
        Map<TopicPartition, Long> unknown = new HashMap<>();
        for (TopicPartition p : partitions) {
            Long at = positions.get(p.partition());
            // past the end: the topic was made anew since
            if (at == null || at < 0 || at > end.get(p)) unknown.put(p, since.toEpochMilli());
            else next.put(p.partition(), Math.max(at, begin.get(p)));
        }
        if (!unknown.isEmpty()) {
            Map<TopicPartition, OffsetAndTimestamp> first = consumer.offsetsForTimes(unknown);
            for (TopicPartition p : unknown.keySet()) next.put(p.partition(), first.get(p) == null ? end.get(p) : first.get(p).offset());
        }
        for (TopicPartition p : partitions) consumer.seek(p, next.get(p.partition()));

        List<RehydrateResponse> events = new ArrayList<>();
        long deadline = System.nanoTime() + budget.toNanos();
        while (partitions.stream().anyMatch(p -> next.get(p.partition()) < end.get(p))) {
            if (System.nanoTime() - deadline >= 0) return new Page(events, next, false);
            for (ConsumerRecord<byte[], byte[]> r : consumer.poll(Duration.ofMillis(200))) {
                if (events.size() == maxEvents) return new Page(events, next, false);
                next.put(r.partition(), r.offset() + 1);
                String type = header(r, "ce_type");
                byte[] data = visible(r.value(), type, account);
                if (data == null) continue;
                events.add(RehydrateResponse.newBuilder().setEventId(header(r, "ce_id")).setEventType(type)
                        .setPartition(r.partition()).setOffset(r.offset()).setCloudevent(ByteString.copyFrom(data)).build());
            }
            // the last offsets of a partition need not be records
            for (TopicPartition p : partitions) next.merge(p.partition(), consumer.position(p), Math::max);
        }
        return new Page(events, next, true);
    }

    /**
     * What the account may see of a payment event, or null when it is none of its business: the payer every event of the
     * payment, the payee only that the money came. Risk scores and the reasons for a refusal stay in the bank.
     */
    static byte[] visible(byte[] event, String type, String account) {
        if (event == null || account == null || account.isBlank()) return null;
        try {
            JsonNode e = JSON.readTree(event);
            if (!(e instanceof ObjectNode o)) return null;
            boolean payer = account.equals(o.path("debitAccountId").asText());
            if (!payer && !(COMPLETED.equals(type) && account.equals(o.path("creditAccountId").asText()))) return null;
            return JSON.writeValueAsBytes(o.retain(List.of("paymentId", "occurredAt", "idempotencyKey", "debitAccountId", "creditAccountId", "amount")));
        } catch (IOException notJson) {
            return null;
        }
    }

    private static String header(ConsumerRecord<byte[], byte[]> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? "" : new String(h.value(), StandardCharsets.UTF_8);
    }
}
