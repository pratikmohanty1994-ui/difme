package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.core.common.Uuid7;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

/** kyc.stepup.v1 on Kafka, keyed by application id; idempotent producer, waits for the ack (the activity retries). */
public final class StepUpPublisher implements Consumer<Map<String, Object>> {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final KafkaProducer<String, String> producer;
    private final String topic;

    public StepUpPublisher(String bootstrap, String topic) {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        this.producer = new KafkaProducer<>(p);
        this.topic = topic;
    }

    /** CloudEvents attributes (api/asyncapi). All come from the event, so an activity that is retried repeats its ce_id. */
    static Map<String, String> headers(Map<String, Object> event, String payload) {
        Instant at = Instant.parse(String.valueOf(event.get("at")));
        String hash = HexFormat.of().formatHex(KycActivitiesImpl.sha256(payload));
        UUID id = Uuid7.derived(at, Long.parseUnsignedLong(hash.substring(0, 16), 16));
        return Map.of("ce_specversion", "1.0", "ce_id", id.toString(), "ce_source", "/difme/saga-orchestrator",
                "ce_type", "dev.difme.kyc.stepup.v1", "ce_time", at.toString(), "ce_eventtimestamp", at.toString(),
                "ce_traceparent", "00-" + hash.substring(0, 32) + "-" + hash.substring(32, 48) + "-01", "content-type", "application/json");
    }

    @Override
    public void accept(Map<String, Object> event) {
        try {
            String payload = JSON.writeValueAsString(event);
            ProducerRecord<String, String> rec = new ProducerRecord<>(topic, String.valueOf(event.get("application_id")), payload);
            headers(event, payload).forEach((name, v) -> rec.headers().add(name, v.getBytes(StandardCharsets.UTF_8)));
            producer.send(rec).get();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("kyc.stepup.v1: " + e.getCause().getMessage(), e.getCause());
        }
    }
}
