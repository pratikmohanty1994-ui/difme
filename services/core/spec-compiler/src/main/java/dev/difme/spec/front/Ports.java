package dev.difme.spec.front;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/** What the front door asks other services: the open mandate (vc-mandate-svc) and who serves a tier (exchange-svc). */
public final class Ports {
    private Ports() {}

    /** An open mandate as vc-mandate-svc reports it ({@code GET /v1/mandates/{id}}). */
    public record Mandate(String mandateId, String state, long spentMinor, long capMinor, String currency, long maxOrderMinor,
                          String actionSchema, boolean needsEsign, long exp) {
        /** Usable now: signed, or registered when it needs no eSign; never revoked or expired. */
        public boolean usable() {
            return "signed".equals(state) || "registered".equals(state) && !needsEsign;
        }

        /** What one more payment may be at most: min(max order, cap − spent), never negative. */
        public long headroomMinor() {
            return Math.max(0, Math.min(maxOrderMinor, capMinor - spentMinor));
        }
    }

    public interface Mandates {
        /** Empty when the mandate is not registered; {@link Unavailable} when the answer is not known. */
        Optional<Mandate> get(String id);
    }

    public interface Providers {
        /** How many agents on the exchange's identity registry serve the tier. */
        int serving(int tier);
    }

    public interface Kernels {
        /** The digest of the exchange's verifier kernel of this name, or null when its verifier has none. */
        String digest(String name);
    }

    /** A dependency did not answer; the front door says so instead of guessing a route. */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String m) { super(m); }
    }

    /** The ports over HTTP, inside the mesh (mTLS and identities are the mesh's). */
    public static final class Http implements Mandates, Providers, Kernels {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final URI vc, exchange;

        public Http(URI vc, URI exchange) {
            this.vc = vc;
            this.exchange = exchange;
        }

        @Override
        public Optional<Mandate> get(String id) {
            HttpResponse<String> r = send(vc.resolve("/v1/mandates/" + id), "vc-mandate-svc");
            if (r.statusCode() == 404) return Optional.empty();
            if (r.statusCode() != 200) throw new Unavailable("vc-mandate-svc answered " + r.statusCode());
            JsonNode m = read(r.body(), "vc-mandate-svc");
            if (!m.path("currency").isTextual() || !m.path("action_schema").isTextual() || !m.path("cap_minor").canConvertToLong())
                throw new Unavailable("vc-mandate-svc: the mandate view lacks its bounds");
            return Optional.of(new Mandate(m.path("mandate_id").asText(), m.path("state").asText(), m.path("spent_minor").asLong(),
                    m.path("cap_minor").asLong(), m.path("currency").asText(), m.path("max_order_minor").asLong(), m.path("action_schema").asText(),
                    m.path("needs_esign").asBoolean(true), m.path("exp").asLong()));
        }

        @Override
        public int serving(int tier) {
            HttpResponse<String> r = send(exchange.resolve("/v1/registry/agents?tier=" + tier), "exchange-svc");
            if (r.statusCode() != 200) throw new Unavailable("exchange-svc registry answered " + r.statusCode());
            JsonNode a = read(r.body(), "exchange-svc");
            if (!a.isArray()) throw new Unavailable("exchange-svc registry: not a list");
            return a.size();
        }

        @Override
        public String digest(String name) {
            HttpResponse<String> r = send(exchange.resolve("/v1/tasks/kernels"), "exchange-svc");
            if (r.statusCode() != 200) throw new Unavailable("exchange-svc: the verifier's kernels are not known (" + r.statusCode() + ")");
            for (JsonNode k : read(r.body(), "exchange-svc").path("kernels")) if (name.equals(k.path("name").asText())) return k.path("digest").asText();
            return null;
        }

        private HttpResponse<String> send(URI u, String who) {
            try {
                return client.send(HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(5)).header("Accept", "application/json").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new Unavailable(who + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable(who + ": interrupted");
            }
        }

        private static JsonNode read(String body, String who) {
            try {
                return JSON.readTree(body);
            } catch (IOException e) {
                throw new Unavailable(who + ": not JSON");
            }
        }
    }
}
