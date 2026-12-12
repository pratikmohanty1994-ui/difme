package dev.difme.offermate.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.jose.Jose;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PublicKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

/** The HTTP clients of the ports: JSON in and out, a deadline on every call, the mesh supplying the caller identity. */
public final class Clients {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private Clients() {}

    /** One downstream service at {@code base}, named {@code name} in errors. */
    record Service(String base, String name, String bearer) {
        Service {
            base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }

        Service(String base, String name) {
            this(base, name, null);
        }

        JsonNode call(String method, String path, JsonNode body, String idempotencyKey, Duration timeout, int... ok) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).header("Accept", "application/json");
            if (body != null) b.header("Content-Type", "application/json");
            if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey);
            if (bearer != null) b.header("Authorization", "Bearer " + bearer);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()));
            HttpResponse<String> r;
            try {
                r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new Ports.Unavailable(name + ": " + e.getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Ports.Unavailable(name + ": interrupted");
            }
            JsonNode parsed = parse(r.body());
            for (int s : ok) if (r.statusCode() == s) return parsed;
            if (r.statusCode() >= 400 && r.statusCode() < 500) throw new Ports.Refused(r.statusCode(), parsed);
            throw new Ports.Unavailable(name + ": HTTP " + r.statusCode());
        }

        private static JsonNode parse(String s) {
            if (s == null || s.isBlank()) return Jose.JSON.createObjectNode();
            try {
                return Jose.JSON.readTree(s);
            } catch (IOException e) {
                return Jose.JSON.createObjectNode();
            }
        }
    }

    private static final Duration FAST = Duration.ofSeconds(5);
    /** Buying runs the partners' failover (each a card authorisation): the exchange may take this long to answer. */
    private static final Duration EXECUTE = Duration.ofSeconds(90);

    public static Ports.FrontDoor frontDoor(String base) {
        Service s = new Service(base, "front door");
        return intent -> s.call("POST", "/v1/intents", intent, null, FAST, 200);
    }

    public static Ports.Exchange exchange(String base) {
        Service s = new Service(base, "exchange");
        return new Ports.Exchange() {
            @Override public JsonNode openIntent(String pack, ObjectNode intent) { return s.call("POST", "/v1/exchange/" + pack + "/intents", intent, null, FAST, 202); }
            @Override public JsonNode result(long id) { return s.call("GET", "/v1/exchange/auctions/" + id, null, null, FAST, 200); }
            @Override public JsonNode partner(String pack, int nodeRef) { return s.call("GET", "/v1/exchange/" + pack + "/partners/" + nodeRef, null, null, FAST, 200); }
            @Override public JsonNode execute(long id, ObjectNode body) { return s.call("POST", "/v1/exchange/auctions/" + id + "/execute", body, null, EXECUTE, 200); }
            @Override public JsonNode fulfilment(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/fulfilment", null, null, FAST, 200); }
            // a proof the exchange rejects (422) is still its answer: the order stays undelivered and says why
            @Override public JsonNode simDelivery(long id) { return s.call("POST", "/v1/exchange/auctions/" + id + "/sim/delivery", null, null, FAST, 200, 422); }
            @Override public JsonNode returnOrder(long id, int bps) {
                return s.call("POST", "/v1/exchange/auctions/" + id + "/returns", Jose.JSON.createObjectNode().put("fractionBps", bps), null, FAST, 200);
            }
            @Override public JsonNode evidence(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/evidence", null, null, FAST, 200); }
            @Override public JsonNode payout(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/payout", null, null, FAST, 200); }
        };
    }

    public static Ports.Mandates mandates(String base) {
        Service s = new Service(base, "mandate service");
        return new Ports.Mandates() {
            @Override public JsonNode register(String jws, String ev, String eat, String key) {
                ObjectNode b = Jose.JSON.createObjectNode().put("jws", jws);
                b.putObject("surface_event").put("event_jws", ev).put("device_eat", eat);
                return s.call("POST", "/v1/mandates/open", b, key, FAST, 201);
            }
            @Override public JsonNode revoke(String id, String ev, String eat, String key) {
                return s.call("POST", "/v1/mandates/" + id + "/revoke", Jose.JSON.createObjectNode().put("event_jws", ev).put("device_eat", eat), key, FAST, 200);
            }
            @Override public JsonNode closed(String id, String jws, String ev, String eat, String key) {
                ObjectNode b = Jose.JSON.createObjectNode().put("jws", jws);
                b.putObject("surface_event").put("event_jws", ev).put("device_eat", eat);
                return s.call("POST", "/v1/mandates/" + id + "/closed", b, key, FAST, 200, 422);
            }
            @Override public JsonNode release(String id, String closedId, String reason, String key) {
                return s.call("POST", "/v1/mandates/" + id + "/release", Jose.JSON.createObjectNode().put("closed_mandate_id", closedId).put("reason", reason), key, FAST, 200);
            }
        };
    }

    /** The agent PSP's owner API, with the owner token (it stands for the cardholder's session in the PSP's app). */
    public static Ports.AgentPsp agentPsp(String base, String ownerToken) {
        Service s = new Service(base, "agent PSP", ownerToken.isBlank() ? null : ownerToken);
        return new Ports.AgentPsp() {
            @Override public JsonNode startEnrolment(String cardholderId) {
                return s.call("POST", "/v1/cardholders/" + cardholderId + "/enrolments", null, null, FAST, 201);
            }
            @Override public JsonNode enrolment(String id) { return s.call("GET", "/v1/enrolments/" + id, null, null, FAST, 200); }
        };
    }

    /** The security module's keyed operations (services/hsm): signatures, AES-GCM and HMAC by key label. */
    public static Ports.Keys keys(String base, String agentLabel, String addressLabel, String subjectLabel) {
        Service s = new Service(base, "security module");
        HexFormat hex = HexFormat.of();
        return new Ports.Keys() {
            private volatile ObjectNode agentJwk;

            @Override public ObjectNode agentJwk() {
                ObjectNode k = agentJwk;
                if (k != null) return k.deepCopy();
                String x5c = s.call("GET", "/v1/certs/" + agentLabel, null, null, FAST, 200).path("x5c").asText();
                try {
                    PublicKey pk = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Base64.getMimeDecoder().decode(x5c))).getPublicKey();
                    agentJwk = k = Jose.jwk(pk);
                    return k.deepCopy();
                } catch (CertificateException | IllegalArgumentException e) {
                    throw new Ports.Unavailable("security module: unreadable certificate for " + agentLabel);
                }
            }

            @Override public byte[] signEs256(byte[] input) {
                return field(s.call("POST", "/v1/sign/es256", body(agentLabel, "data", input, null), null, FAST, 200), "signature");
            }

            @Override public byte[] seal(byte[] plain, byte[] aad) {
                return field(s.call("POST", "/v1/data/encrypt", body(addressLabel, "data", plain, aad), null, FAST, 200), "ciphertext");
            }

            @Override public byte[] open(byte[] sealed, byte[] aad) {
                return field(s.call("POST", "/v1/data/decrypt", body(addressLabel, "ciphertext", sealed, aad), null, FAST, 200), "data");
            }

            @Override public byte[] subjectDigest(byte[] data) {
                return field(s.call("POST", "/v1/hmac", body(subjectLabel, "data", data, null), null, FAST, 200), "mac");
            }

            private ObjectNode body(String key, String field, byte[] value, byte[] aad) {
                ObjectNode b = Jose.JSON.createObjectNode().put("key", key).put(field, hex.formatHex(value));
                if (aad != null) b.put("aad", hex.formatHex(aad));
                return b;
            }

            private byte[] field(JsonNode r, String f) {
                try {
                    return hex.parseHex(r.path(f).asText());
                } catch (IllegalArgumentException e) {
                    throw new Ports.Unavailable("security module: no " + f + " in its answer");
                }
            }
        };
    }
}
