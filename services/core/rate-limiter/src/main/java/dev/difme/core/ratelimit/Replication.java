package dev.difme.core.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.core.consistency.Consistency;
import dev.difme.core.consistency.ConsistencyProfile;
import io.quarkus.redis.datasource.RedisDataSource;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.mutiny.redis.client.Response;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The counters between regions (ADR-002). Every region tells each of the others the state of its own slots, a few times
 * a second and only for counters that changed; the receiver keeps the larger value per slot. While regions can't reach
 * each other each one goes on alone, and the limit can be exceeded by (regions - 1) times what was left of it.
 *
 * <p>Limiters talk to each other, not to each other's Valkey, so no database is open to another region. The route is
 * the service mesh's, which authenticates both ends. Without {@code difme.rate.peers} there is one region and none of
 * this runs.
 */
@Path("/v1/slots")
@jakarta.inject.Singleton
@io.quarkus.runtime.Startup
@RunOnVirtualThread
public class Replication {
    private static final Logger LOG = Logger.getLogger(Replication.class);
    private static final String READ = """
            local out = {}
            for _, k in ipairs(KEYS) do
              local v = redis.call('HMGET', k, 'P:' .. ARGV[1], 'N:' .. ARGV[1])
              out[#out + 1] = v[1] or '-1'
              out[#out + 1] = v[2] or '-1'
            end
            return out""";
    private static final String MERGE = """
            for i, k in ipairs(KEYS) do
              for j, f in ipairs({'P:', 'N:'}) do
                local v = tonumber(ARGV[1 + 2 * i + j - 1])
                if v > tonumber(redis.call('HGET', k, f .. ARGV[1]) or '0') then
                  redis.call('HSET', k, f .. ARGV[1], ARGV[1 + 2 * i + j - 1])
                end
              end
              if redis.call('EXISTS', k) == 1 then redis.call('EXPIRE', k, ARGV[2]) end
            end
            return 1""";

    public record Slots(String region, List<Outbox.Slot> slots) {}

    @Inject RedisDataSource redis;
    @Inject ObjectMapper json;
    @ConfigProperty(name = "difme.region") String region;
    @ConfigProperty(name = "difme.rate.window") Duration window;
    @ConfigProperty(name = "difme.rate.peers") Optional<String> peers;     // region-b=http://…,region-c=http://…
    @ConfigProperty(name = "difme.rate.replicate-every") Duration every;

    private final Map<String, Outbox> boxes = new LinkedHashMap<>();
    private final List<Thread> senders = new ArrayList<>();
    private HttpClient http;

    static Map<String, URI> parse(String own, String peers) {
        Map<String, URI> out = new LinkedHashMap<>();
        for (String s : peers.split(",")) {
            String[] kv = s.strip().split("=", 2);
            if (kv.length != 2 || !kv[0].matches("[a-z0-9-]{1,40}") || !kv[1].matches("https?://[^/?#@]+")) throw new IllegalArgumentException("difme.rate.peers: region=http(s)://host[:port], not " + s);
            if (kv[0].equals(own) || out.put(kv[0], URI.create(kv[1] + "/v1/slots")) != null) throw new IllegalArgumentException("difme.rate.peers: " + kv[0] + " is this region or named twice");
        }
        return out;
    }

    long ttlSeconds() { return Math.max(1, window.toSeconds()) * 2; }

    @PostConstruct
    void start() {
        if (peers.isEmpty() || peers.get().isBlank()) return;
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        parse(region, peers.get()).forEach((name, uri) -> {
            Outbox box = new Outbox(this::read, slots -> send(uri, slots), System::currentTimeMillis);
            boxes.put(name, box);
            senders.add(Thread.ofVirtual().name("rate-peer-" + name).start(() -> run(name, box)));
        });
    }

    @PreDestroy
    void stop() { senders.forEach(Thread::interrupt); }

    private void run(String name, Outbox box) {
        boolean reached = true;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                boolean more = box.flush();
                if (!reached) LOG.infof("rate counters reach %s again", name);
                reached = true;
                if (!more) Thread.sleep(every.toMillis());
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (reached) LOG.warnf("rate counters don't reach %s (%s): each region limits alone until they do", name, e);
                reached = false;
                try { Thread.sleep(Math.max(250, every.toMillis())); } catch (InterruptedException i) { return; }
            }
        }
    }

    /** Called after this region counted something. */
    void changed(String key) {
        long until = System.currentTimeMillis() + ttlSeconds() * 1000;
        for (Outbox b : boxes.values()) b.changed(key, until);
    }

    private static String[] args(String script, List<String> keys, String... argv) {
        List<String> a = new ArrayList<>(List.of(script, Integer.toString(keys.size())));
        a.addAll(keys);
        a.addAll(List.of(argv));
        return a.toArray(String[]::new);
    }

    private List<Outbox.Slot> read(List<String> keys) {
        Response r = redis.execute("EVAL", args(READ, keys, region));
        List<Outbox.Slot> out = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            long p = r.get(2 * i).toLong(), n = r.get(2 * i + 1).toLong();
            if (p >= 0 || n >= 0) out.add(new Outbox.Slot(keys.get(i), Math.max(0, p), Math.max(0, n)));
        }
        return out;
    }

    private void send(URI uri, List<Outbox.Slot> slots) throws Exception {
        HttpRequest q = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(new Slots(region, slots)))).build();
        int code = http.send(q, HttpResponse.BodyHandlers.discarding()).statusCode();
        if (code != 204) throw new java.io.IOException("answered " + code);
    }

    /** Another region's own slots. It can only speak for itself, and only a region named as a peer is heard. */
    @POST
    @ConsistencyProfile(Consistency.CRDT)
    public void merge(Slots s) {
        if (boxes.isEmpty()) throw new WebApplicationException(404);
        if (s == null || s.region() == null || !boxes.containsKey(s.region())) throw new WebApplicationException(403);
        if (s.slots() == null || s.slots().isEmpty() || s.slots().size() > Outbox.BATCH) throw new WebApplicationException(400);
        List<String> keys = new ArrayList<>(), argv = new ArrayList<>(List.of(s.region(), Long.toString(ttlSeconds())));
        for (Outbox.Slot x : s.slots()) {
            if (x == null || x.key() == null || !x.key().startsWith("rl:{") || x.key().length() > 512 || x.p() < 0 || x.n() < 0 || x.p() > 1L << 52 || x.n() > 1L << 52)
                throw new WebApplicationException(400);
            keys.add(x.key());
            argv.add(Long.toString(x.p()));
            argv.add(Long.toString(x.n()));
        }
        redis.execute("EVAL", args(MERGE, keys, argv.toArray(String[]::new)));
    }
}
