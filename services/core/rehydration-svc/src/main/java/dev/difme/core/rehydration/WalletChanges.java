package dev.difme.core.rehydration;

import dev.difme.grpc.payments.v1.RehydrateRequest;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Puts what a phone changed in its wallet on crdt.deltas.v1, one account per partition, and waits until the brokers have it. */
@ApplicationScoped
public class WalletChanges {
    @ConfigProperty(name = "difme.kafka.bootstrap") String bootstrap;
    @ConfigProperty(name = "difme.rehydration.deltas-topic") String topic;
    Producer<byte[], byte[]> producer;

    /** @throws IllegalStateException when they are not known to be stored: the phone keeps them and sends them again */
    void forward(RehydrateRequest r) {
        if (r.getAutomergeChanges().isEmpty()) return;
        try {
            producer().send(new ProducerRecord<>(topic, r.getClientId().getBytes(StandardCharsets.UTF_8), r.toByteArray())).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("wallet changes not stored", e);
        }
    }

    private synchronized Producer<byte[], byte[]> producer() {
        if (producer == null) {
            producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap, "enable.idempotence", "true", "max.block.ms", "5000",
                    "delivery.timeout.ms", "9000", "request.timeout.ms", "4000", "buffer.memory", "4194304"), new ByteArraySerializer(), new ByteArraySerializer());
        }
        return producer;
    }

    @PreDestroy
    void close() {
        if (producer != null) producer.close();
    }
}
