package dev.difme.core.rehydration;

import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.PaymentDeviceService;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.RehydrateResponse;
import dev.difme.grpc.payments.v1.RehydrationService;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.grpc.GrpcClient;
import io.quarkus.grpc.GrpcService;
import io.quarkus.redis.datasource.RedisDataSource;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * PDF §7.3: a phone that was offline sends up what changed in its wallet and gets the payment events its account missed.
 *
 * <p>The hub relays the call for anyone who reaches it, so the request is signed by the phone and core says whether that
 * phone is registered for the account (core.payment_device) before anything is read or stored. The positions in a request
 * are what the phone has applied and kept; only those are stored here, and never where an answer that may not have
 * arrived ended. They are used when a phone comes without its own (its wallet was opened anew).
 */
@GrpcService
public class RehydrationGrpcService implements RehydrationService {
    private static final Logger LOG = Logger.getLogger(RehydrationGrpcService.class);
    private static final int MAX_EVENTS = 200, MAX_CHANGES = 48 * 1024;
    private static final Duration BUDGET = Duration.ofSeconds(5);

    @Inject RedisDataSource redis;
    @Inject MeterRegistry metrics;
    @Inject WalletChanges changes;
    @GrpcClient("core") PaymentDeviceService devices;
    @ConfigProperty(name = "difme.kafka.bootstrap") String bootstrap;
    @ConfigProperty(name = "difme.rehydration.topic") String topic;
    /** Each reader holds fetched records in memory, and the pod has little. */
    private final Semaphore readers = new Semaphore(4);
    Supplier<Consumer<byte[], byte[]>> consumers = this::consumer;

    @Override
    public Multi<RehydrateResponse> rehydrate(Multi<RehydrateRequest> requests) {
        return requests.emitOn(Infrastructure.getDefaultWorkerPool())
                .onItem().transformToMultiAndConcatenate(req -> Multi.createFrom().iterable(handle(req)));
    }

    List<RehydrateResponse> handle(RehydrateRequest req) {
        Timer.Sample t = Timer.start(metrics);
        if (req.getAutomergeChanges().size() > MAX_CHANGES || req.getPositionsCount() > 1000)
            throw Status.INVALID_ARGUMENT.withDescription("too much in one request").asRuntimeException();
        long registered = devices.checkCatchUp(CheckCatchUpRequest.newBuilder().setRequest(req).build())
                .await().atMost(Duration.ofSeconds(5)).getRegisteredAtMs();   // refusals pass through to the caller
        if (!readers.tryAcquire()) throw Status.UNAVAILABLE.withDescription("busy").asRuntimeException();
        try (Consumer<byte[], byte[]> consumer = consumers.get()) {
            changes.forward(req);
            MissedEvents.Page page = MissedEvents.read(consumer, topic, req.getClientId(), confirmed(req), Instant.ofEpochMilli(registered), MAX_EVENTS, BUDGET);
            List<RehydrateResponse> out = new ArrayList<>(page.events());
            out.add(RehydrateResponse.newBuilder().putAllPositions(page.next()).setSnapshotComplete(page.complete()).build());
            t.stop(Timer.builder("difme_rehydration_seconds").publishPercentileHistogram().register(metrics));
            return out;
        } catch (StatusRuntimeException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warnf("catch-up of %s failed: %s", req.getClientId(), e.toString());
            throw Status.UNAVAILABLE.withDescription("try again").asRuntimeException();
        } finally {
            readers.release();
        }
    }

    /** Stores what the phone says it has applied; returns that, and for a phone without positions what it said before. */
    private Map<Integer, Long> confirmed(RehydrateRequest req) {
        String key = "rehydrate:confirmed:" + req.getClientId() + ":" + req.getDeviceId();
        if (!req.getPositionsMap().isEmpty()) {
            Map<String, String> save = new HashMap<>();
            req.getPositionsMap().forEach((p, o) -> save.put(p.toString(), o.toString()));
            redis.hash(String.class).hset(key, save);
            return req.getPositionsMap();
        }
        Map<Integer, Long> before = new HashMap<>();
        redis.hash(String.class).hgetall(key).forEach((p, o) -> before.put(Integer.valueOf(p), Long.valueOf(o)));
        return before;
    }

    private Consumer<byte[], byte[]> consumer() {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "enable.auto.commit", "false", "allow.auto.create.topics", "false",
                "default.api.timeout.ms", "5000", "request.timeout.ms", "4000", "fetch.max.bytes", "4194304", "max.partition.fetch.bytes", "524288"),
                new ByteArrayDeserializer(), new ByteArrayDeserializer());
    }
}
