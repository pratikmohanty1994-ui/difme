package dev.difme.core.replay;

import io.micrometer.core.instrument.MeterRegistry;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * ADR-017 dead-letter tooling: {@code GET /v1/dlq} (queues and depth per partition), {@code GET /v1/dlq/{dlq}}
 * (inspect records with their failure headers), {@code POST /v1/dlq/{dlq}/replay} (send a range back through the
 * consumer's retry ladder). See {@link DeadLetters} for what a replay does and doesn't do.
 */
@Path("/v1/dlq")
@RunOnVirtualThread
// native image: the DLQ records go out inside Maps, so Jackson only finds them by reflection (a cluster run got
// "Jackson was unable to serialize type DeadLetters$Queue" and HTTP 500)
@io.quarkus.runtime.annotations.RegisterForReflection(targets = {DeadLetters.Queue.class, DeadLetters.Letter.class, DeadLetters.Replayed.class})
public class DlqResource {
    private static final Logger LOG = Logger.getLogger(DlqResource.class);

    public record ReplayRequest(Integer partition, Long fromOffset, Long toOffset, Boolean force) {}

    @Inject MeterRegistry metrics;
    @ConfigProperty(name = "difme.kafka.bootstrap") String bootstrap;
    @ConfigProperty(name = "difme.dlq.replay-to") String mapping;

    DeadLetters letters;
    private Producer<String, String> producer;

    @PostConstruct
    void init() {
        Properties pp = new Properties();
        pp.put("bootstrap.servers", bootstrap);
        pp.put("acks", "all");
        pp.put("enable.idempotence", "true");
        pp.put("client.id", "replay-engine-dlq");
        producer = new KafkaProducer<>(pp, new StringSerializer(), new StringSerializer());
        letters = new DeadLetters(DeadLetters.parse(mapping), () -> {
            Properties cp = new Properties();
            cp.put("bootstrap.servers", bootstrap);
            cp.put("enable.auto.commit", "false");
            cp.put("client.id", "replay-engine-dlq-reader");
            return new KafkaConsumer<>(cp, new StringDeserializer(), new StringDeserializer());
        }, producer);
    }

    @PreDestroy
    void close() {
        if (producer != null) producer.close();
    }

    @GET
    public Response queues() {
        return Response.ok(Map.of("queues", letters.queues())).build();
    }

    @GET
    @Path("/{dlq}")
    public Response list(@PathParam("dlq") String dlq, @QueryParam("partition") @DefaultValue("0") int partition,
                         @QueryParam("from") @DefaultValue("0") long from, @QueryParam("limit") @DefaultValue("50") int limit) {
        try {
            return Response.ok(Map.of("dlq", dlq, "partition", partition, "records", letters.list(dlq, partition, from, limit))).build();
        } catch (DeadLetters.Refused e) {
            return Response.status(e.status).entity(Map.of("error", e.getMessage())).build();
        }
    }

    @POST
    @Path("/{dlq}/replay")
    public Response replay(@PathParam("dlq") String dlq, ReplayRequest req) {
        if (req == null || req.partition() == null || req.fromOffset() == null) {
            return Response.status(400).entity(Map.of("error", "partition and fromOffset are required")).build();
        }
        long to = req.toOffset() == null ? req.fromOffset() : req.toOffset();
        try {
            DeadLetters.Replayed r = letters.replay(dlq, req.partition(), req.fromOffset(), to, Boolean.TRUE.equals(req.force()));
            metrics.counter("difme_dlq_replayed_total", "dlq", dlq).increment(r.replayed());
            LOG.infof("DLQ replay %s/%d %d..%d -> %s: %d replayed, %d poison held back (force=%s)", dlq, req.partition(),
                    req.fromOffset(), to, r.replayTo(), r.replayed(), r.refusedPoison(), Boolean.TRUE.equals(req.force()));
            return Response.accepted(r).build();
        } catch (DeadLetters.Refused e) {
            return Response.status(e.status).entity(Map.of("error", e.getMessage())).build();
        }
    }
}
