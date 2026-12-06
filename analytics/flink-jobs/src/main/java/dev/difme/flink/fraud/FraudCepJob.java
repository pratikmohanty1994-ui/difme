package dev.difme.flink.fraud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.serialization.SimpleStringSchema;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.util.ParameterTool;
import org.apache.flink.cep.CEP;
import org.apache.flink.cep.functions.PatternProcessFunction;
import org.apache.flink.cep.pattern.Pattern;
import org.apache.flink.cep.pattern.conditions.SimpleCondition;
import org.apache.flink.connector.base.DeliveryGuarantee;
import org.apache.flink.connector.kafka.sink.KafkaRecordSerializationSchema;
import org.apache.flink.connector.kafka.sink.KafkaSink;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.connector.kafka.source.reader.deserializer.KafkaRecordDeserializationSchema;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.metrics.Counter;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.util.OutputTag;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.Collector;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * PDF §7.4 L3 — Flink CEP fraud patterns on payments.events.v1 (CloudEvents, binary mode):
 *   velocity: ≥ 5 payments from one debit account within 60 s → HARD_BLOCK alert
 *   amount:   single payment above the large-amount threshold → REVIEW_QUEUE alert
 * Alerts go to fraud.alerts.v1 (api/avro/FraudAlert.avsc shape, JSON-encoded).
 *
 * <p>ADR-017: a record that cannot be decoded (a poison message) no longer fails the job (which would restart onto the
 * same record forever): it goes to {@code fraud-cep.payments.dlq} with the original headers plus the standard
 * {@code dead-letter-*} headers ({@code dead-letter-retryable=false}), and is counted ({@code difme_dlq}, alerted).
 */
public final class FraudCepJob {
    public record Payment(String paymentId, String debitAccountId, long amountMinor, long eventTimeMs) implements Serializable {}

    public record Header(String key, byte[] value) implements Serializable {}

    /** A record that could not be decoded, with where it came from and why. */
    public record DeadLetter(String topic, int partition, long offset, long timestampMs, String reason, String cause, byte[] key, byte[] value,
                             List<Header> headers) implements Serializable {}

    /** What the source reads: a payment, or a dead letter (exactly one is set). */
    public record In(Payment payment, DeadLetter dead) implements Serializable {}

    static final String DLQ_TOPIC = "fraud-cep.payments.dlq";
    static final String REPLAY_TOPIC = "fraud-cep.payments.replay";
    static final OutputTag<DeadLetter> DLQ = new OutputTag<>("dlq", TypeInformation.of(DeadLetter.class)) {};

    private static final ObjectMapper JSON = new ObjectMapper();

    private FraudCepJob() {}

    public static void main(String[] args) throws Exception {
        ParameterTool p = ParameterTool.fromArgs(args);
        String bootstrap = p.get("kafka-bootstrap", "difme-kafka-bootstrap.streaming.svc:9092");
        long largeAmount = p.getLong("large-amount-minor", 50_000_000L);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.enableCheckpointing(10_000);

        KafkaSource<In> source = KafkaSource.<In>builder()
                .setBootstrapServers(bootstrap).setTopics("payments.events.v1", REPLAY_TOPIC)   // replays from the DLQ reach only this job (ADR-017).setGroupId("fraud-cep")
                .setStartingOffsets(OffsetsInitializer.earliest())   // resumes from checkpointed offsets after the first start
                .setDeserializer(new PaymentDeserializer()).build();

        SingleOutputStreamOperator<Payment> payments = env.fromSource(source,
                WatermarkStrategy.<In>forBoundedOutOfOrderness(Duration.ofSeconds(5))
                        .withTimestampAssigner((e, ts) -> e.payment() != null ? e.payment().eventTimeMs() : ts),
                "payments").process(new Split()).name("decode");
        payments.getSideOutput(DLQ).sinkTo(KafkaSink.<DeadLetter>builder().setBootstrapServers(bootstrap)
                .setRecordSerializer(new DeadLetterSerializer(DLQ_TOPIC))
                .setDeliveryGuarantee(DeliveryGuarantee.EXACTLY_ONCE).setTransactionalIdPrefix("fraud-cep-dlq").build()).name("dlq");

        Pattern<Payment, ?> velocity = Pattern.<Payment>begin("burst").where(SimpleCondition.of(x -> true))
                .times(5).within(Duration.ofSeconds(60));

        DataStream<String> velocityAlerts = CEP.pattern(payments.keyBy(Payment::debitAccountId), velocity)
                .process(new PatternProcessFunction<Payment, String>() {
                    @Override
                    public void processMatch(Map<String, List<Payment>> match, Context ctx, Collector<String> out) {
                        List<Payment> burst = match.get("burst");
                        Payment last = burst.get(burst.size() - 1);
                        out.collect(alert(last.paymentId(), "L3_CEP", "HARD_BLOCK", 1.0, "velocity:5-in-60s:" + last.debitAccountId()));
                    }
                });

        DataStream<String> amountAlerts = payments.filter(x -> x.amountMinor() > largeAmount)
                .map(x -> alert(x.paymentId(), "L3_CEP", "REVIEW_QUEUE", 0.7, "amount>" + largeAmount));

        velocityAlerts.union(amountAlerts).sinkTo(KafkaSink.<String>builder().setBootstrapServers(bootstrap)
                .setRecordSerializer(KafkaRecordSerializationSchema.builder().setTopic("fraud.alerts.v1")
                        .setValueSerializationSchema(new SimpleStringSchema()).build())
                .setDeliveryGuarantee(DeliveryGuarantee.EXACTLY_ONCE).setTransactionalIdPrefix("fraud-cep").build());
        env.execute("fraud-cep");
    }

    static String alert(String paymentId, String layer, String action, double score, String rule) {
        return "{\"paymentId\":\"" + paymentId + "\",\"layer\":\"" + layer + "\",\"action\":\"" + action
                + "\",\"score\":" + score + ",\"rule\":\"" + rule + "\"}";
    }

    /**
     * Keeps only PaymentInitiated CloudEvents; reads the domain fields from the JSON payload. A record it cannot decode
     * becomes a dead letter instead of an exception (which would fail the job on every restart).
     */
    static final class PaymentDeserializer implements KafkaRecordDeserializationSchema<In> {
        @Override
        public void deserialize(ConsumerRecord<byte[], byte[]> r, Collector<In> out) {
            var type = r.headers().lastHeader("ce_type");
            if (type == null || !new String(type.value(), StandardCharsets.UTF_8).endsWith("PaymentInitiated.v1")) return;
            try {
                JsonNode n = JSON.readTree(r.value());
                String id = n.path("paymentId").asText(""), account = n.path("debitAccountId").asText("");
                if (id.isEmpty() || account.isEmpty() || !n.path("amount").path("amountMinor").canConvertToLong()) {
                    throw new IllegalArgumentException("PaymentInitiated without paymentId, debitAccountId or amount.amountMinor");
                }
                out.collect(new In(new Payment(id, account, n.path("amount").path("amountMinor").asLong(),
                        Instant.parse(n.path("occurredAt").asText()).toEpochMilli()), null));
            } catch (Exception e) {   // poison: not JSON, missing fields, a bad timestamp
                List<Header> headers = new java.util.ArrayList<>();
                r.headers().forEach(h -> headers.add(new Header(h.key(), h.value())));
                out.collect(new In(null, new DeadLetter(r.topic(), r.partition(), r.offset(), r.timestamp(), String.valueOf(e.getMessage()),
                        e.getClass().getName(), r.key(), r.value(), List.copyOf(headers))));
            }
        }

        @Override
        public TypeInformation<In> getProducedType() {
            return TypeInformation.of(In.class);
        }
    }

    /** Payments go on; dead letters go to the side output and are counted (difme_dlq). */
    static final class Split extends ProcessFunction<In, Payment> {
        private transient Counter dlq;

        @Override
        public void open(OpenContext ctx) {
            dlq = getRuntimeContext().getMetricGroup().counter("difme_dlq");
        }

        @Override
        public void processElement(In in, Context ctx, Collector<Payment> out) {
            if (in.payment() != null) {
                out.collect(in.payment());
                return;
            }
            if (dlq != null) dlq.inc();
            ctx.output(DLQ, in.dead());
        }
    }

    /** The dead letter as the original key and value, its headers plus ADR-017's dead-letter-* headers (not retryable). */
    static final class DeadLetterSerializer implements KafkaRecordSerializationSchema<DeadLetter> {
        private final String topic;

        DeadLetterSerializer(String topic) { this.topic = topic; }

        @Override
        public ProducerRecord<byte[], byte[]> serialize(DeadLetter d, KafkaSinkContext ctx, Long timestamp) {
            List<org.apache.kafka.common.header.Header> h = new java.util.ArrayList<>();
            for (Header x : d.headers()) {
                if (!x.key().startsWith("dead-letter-")) h.add(new RecordHeader(x.key(), x.value()));
            }
            h.add(header("dead-letter-reason", d.reason()));
            h.add(header("dead-letter-cause", d.cause()));
            h.add(header("dead-letter-topic", d.topic()));
            h.add(header("dead-letter-partition", Integer.toString(d.partition())));
            h.add(header("dead-letter-offset", Long.toString(d.offset())));
            h.add(header("dead-letter-retryable", "false"));
            return new ProducerRecord<>(topic, null, d.timestampMs() >= 0 ? d.timestampMs() : null, d.key(), d.value(), h);
        }

        private static RecordHeader header(String k, String v) {
            return new RecordHeader(k, String.valueOf(v).getBytes(StandardCharsets.UTF_8));
        }
    }
}
