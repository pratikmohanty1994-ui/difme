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
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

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

        Service as(String token) {
            return new Service(base, name, token);
        }

        JsonNode call(String method, String path, JsonNode body, String idempotencyKey, Duration timeout, int... ok) {
            return call(method, path, body, idempotencyKey, null, timeout, ok);
        }

        /** {@code sign}: headers that sign the request, from its method, URI and body bytes (none: unsigned). */
        JsonNode call(String method, String path, JsonNode body, String idempotencyKey, Signer sign, Duration timeout, int... ok) {
            return send(method, path, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8), "application/json", idempotencyKey, sign, timeout, ok);
        }

        JsonNode send(String method, String path, byte[] bytes, String type, String idempotencyKey, Signer sign, Duration timeout, int... ok) {
            URI uri = URI.create(base + path);
            HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "application/json");
            if (bytes != null) b.header("Content-Type", type);
            if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey);
            if (bearer != null) b.header("Authorization", "Bearer " + bearer);
            if (sign != null) sign.headers(method, uri, bytes).forEach(b::header);
            b.method(method, bytes == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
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

    interface Signer {
        Map<String, String> headers(String method, URI uri, byte[] body);
    }

    private static final Duration FAST = Duration.ofSeconds(5);
    /** A store's complete charges the card (an authorisation through its PSP and the network). */
    private static final Duration CHARGE = Duration.ofSeconds(30);
    /** Buying runs the partners' failover (each a card authorisation): the exchange may take this long to answer. */
    private static final Duration EXECUTE = Duration.ofSeconds(90);

    public static Ports.OfferFeed offerFeed(String base) {
        Service s = new Service(base, "offer feed");
        return () -> s.call("GET", "/v1/offers", null, null, FAST, 200);
    }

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
            @Override public JsonNode execute(long id, ObjectNode body) { return s.call("POST", "/v1/exchange/auctions/" + id + "/execute", body, null, EXECUTE, 200, 202); }
            @Override public JsonNode purchased(long id, int partner, String code, String reference) {
                ObjectNode b = Jose.JSON.createObjectNode().put("partnerId", partner).put("responseCode", code);
                if (reference != null) b.put("reference", reference);
                return s.call("POST", "/v1/exchange/auctions/" + id + "/purchases", b, null, EXECUTE, 200, 202);
            }
            @Override public JsonNode fulfilment(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/fulfilment", null, null, FAST, 200); }
            // a proof the exchange rejects (422) is still its answer: the order stays undelivered and says why
            @Override public JsonNode simDelivery(long id) { return s.call("POST", "/v1/exchange/auctions/" + id + "/sim/delivery", null, null, FAST, 200, 422); }
            @Override public JsonNode requestReturn(long id, int bps) {
                return s.call("POST", "/v1/exchange/auctions/" + id + "/returns", Jose.JSON.createObjectNode().put("fractionBps", bps), null, FAST, 200);
            }
            @Override public JsonNode returned(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/returns", null, null, FAST, 200); }
            @Override public JsonNode withdrawReturn(long id) { return s.call("DELETE", "/v1/exchange/auctions/" + id + "/returns", null, null, FAST, 200); }
            @Override public JsonNode disputeReturn(long id, String carrier, String trackingRef) {
                return s.call("POST", "/v1/exchange/auctions/" + id + "/returns/dispute",
                        Jose.JSON.createObjectNode().put("carrier", carrier).put("trackingRef", trackingRef), null, FAST, 200);
            }
            @Override public JsonNode simReturn(long id) { return s.call("POST", "/v1/exchange/auctions/" + id + "/sim/return", null, null, FAST, 200); }
            @Override public JsonNode evidence(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/evidence", null, null, FAST, 200); }
            @Override public JsonNode payout(long id) { return s.call("GET", "/v1/exchange/auctions/" + id + "/payout", null, null, FAST, 200); }
            @Override public JsonNode registerMandate(String pack, ObjectNode m, boolean paused) {
                return s.call("POST", "/v1/exchange/" + pack + "/mandates" + (paused ? "?status=PAUSED" : ""), m, null, FAST, 201);
            }
            @Override public JsonNode mandate(String pack, long id) { return s.call("GET", "/v1/exchange/" + pack + "/mandates/" + id, null, null, FAST, 200); }
            @Override public JsonNode mandateStatus(String pack, long id, String status) {
                return s.call("POST", "/v1/exchange/" + pack + "/mandates/" + id + "/status", Jose.JSON.createObjectNode().put("status", status), null, FAST, 200);
            }
            @Override public JsonNode checkRules(String pack, JsonNode table, JsonNode order) {
                ObjectNode b = Jose.JSON.createObjectNode().put("pack", pack);
                b.set("table", table);
                if (order != null) b.set("order", order);
                return s.call("POST", "/v1/exchange/custom-rules/check", b, null, FAST, 200);
            }
        };
    }

    public static Ports.Verifier verifier(String base) {
        Service s = new Service(base, "verifier");
        return new Ports.Verifier() {
            @Override public JsonNode request(String purpose, String key) {
                return s.call("POST", "/v1/oid4vp/requests", Jose.JSON.createObjectNode().put("purpose", purpose), key, FAST, 201);
            }
            @Override public JsonNode result(String id) { return s.call("GET", "/v1/oid4vp/requests/" + id, null, null, FAST, 200); }
        };
    }

    /**
     * The partner agents. Enrolling a partner's agent at the agent PSP takes the PSP's onboarding credential (the owner
     * token, passed through and not kept there); the partner's own calls take the partner app's token.
     */
    public static Ports.PartnerAgents partnerAgents(String base, String appToken, String pspOwnerToken) {
        Service app = new Service(base, "partner agent", appToken.isBlank() ? null : appToken);
        Service onboard = app.as(pspOwnerToken.isBlank() ? null : pspOwnerToken);
        return new Ports.PartnerAgents() {
            @Override public JsonNode enrol(int node, String name) {
                return onboard.call("POST", "/v1/partners/" + node + "/agent", Jose.JSON.createObjectNode().put("name", name), null, FAST, 201);
            }
            @Override public JsonNode requestMandate(int node, ObjectNode q) { return app.call("POST", "/v1/partners/" + node + "/mandate", q, null, FAST, 201); }
            @Override public JsonNode mandate(int node) { return app.call("GET", "/v1/partners/" + node + "/mandate", null, null, FAST, 200); }
            @Override public void cancelMandate(int node) { app.call("DELETE", "/v1/partners/" + node + "/mandate", null, null, FAST, 200); }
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
            @Override public JsonNode pause(String id, boolean paused, String ev, String eat, String key) {
                return s.call("POST", "/v1/mandates/" + id + (paused ? "/pause" : "/resume"), Jose.JSON.createObjectNode().put("event_jws", ev).put("device_eat", eat), key, FAST, 200);
            }
            @Override public JsonNode closed(String id, String jws, String ev, String eat, String key) {
                ObjectNode b = Jose.JSON.createObjectNode().put("jws", jws);
                if (ev != null) b.putObject("surface_event").put("event_jws", ev).put("device_eat", eat);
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

    /**
     * The agent PSP's agent API under this agent's key: {@code agentKey} when one is configured (a Secret), otherwise
     * registered on first use with the owner token, and again if the PSP no longer knows the key (its state is in
     * memory, so a restart forgets agents). It registers with its web key, and signs each request with it: the PSP
     * takes the agent key only that way, and a restarted OfferMate is the same agent there, with its mandates.
     */
    public static Ports.CardAgent cardAgent(String base, Ports.Keys keys, String agentId, String agentKey, String ownerToken) {
        Service psp = new Service(base, "agent PSP");
        Signer sign = signer(keys);
        boolean fixed = !agentKey.isBlank();
        if (fixed && agentId.isBlank()) throw new IllegalArgumentException("an agent PSP key needs its agent id");
        return new Ports.CardAgent() {
            private volatile String id = fixed ? agentId : null;
            private volatile Service as = fixed ? psp.as(agentKey) : null;

            private synchronized Service register(Service stale) {
                if (as != null && as != stale) return as;
                if (fixed) throw new Ports.Unavailable("agent PSP: it refused OfferMate's configured agent key");
                ObjectNode me = Jose.JSON.createObjectNode().put("name", "OfferMate");
                me.putObject("publicKey").put("kty", "OKP").put("crv", "Ed25519")
                        .put("x", Base64.getUrlEncoder().withoutPadding().encodeToString(raw(keys.webPublicKey())));
                JsonNode r = psp.as(ownerToken.isBlank() ? null : ownerToken).call("POST", "/v1/agents", me, null, FAST, 201);
                if (!r.path("agentId").isTextual() || !r.path("apiKey").isTextual()) throw new Ports.Unavailable("agent PSP: no agent key in its answer");
                id = r.path("agentId").asText();
                return as = psp.as(r.path("apiKey").asText());
            }

            private JsonNode call(String method, String path, JsonNode body, int... ok) {
                Service s = as != null ? as : register(null);
                try {
                    return s.call(method, path, body, null, sign, FAST, ok);
                } catch (Ports.Refused e) {
                    if (e.status != 401) throw e;
                    return register(s).call(method, path, body, null, sign, FAST, ok);
                }
            }

            @Override public String agentId() {
                if (id == null) register(null);
                return id;
            }
            @Override public JsonNode requestMandate(ObjectNode q) { return call("POST", "/v1/mandates", q, 201); }
            @Override public JsonNode mandate(String m) { return call("GET", "/v1/mandates/" + m, null, 200); }
            @Override public void cancel(String m) { call("DELETE", "/v1/mandates/" + m, null, 200); }
            @Override public JsonNode approval(String a) { return call("GET", "/v1/approvals/" + a, null, 200); }
            @Override public JsonNode ucpCredential(String m, JsonNode checkout, String approvalId) {
                ObjectNode b = Jose.JSON.createObjectNode();
                b.set("checkout", checkout);
                if (approvalId != null) b.put("approvalId", approvalId);
                return call("POST", "/v1/mandates/" + m + "/ucp-credential", b, 200, 202);
            }
            @Override public JsonNode credential(String m, String merchant, String merchantId, long amountMinor, String reference, String approvalId) {
                return credential("api", m, merchant, merchantId, amountMinor, reference, approvalId);
            }
            @Override public JsonNode cardForm(String m, String merchant, String merchantId, long amountMinor, String reference, String approvalId) {
                return credential("browser", m, merchant, merchantId, amountMinor, reference, approvalId);
            }
            @Override public boolean charged(String m, String ref) {
                for (JsonNode e : call("GET", "/v1/mandates/" + m + "/events", null, 200).path("events"))
                    if (e.path("approved").asBoolean() && ref.equals(e.path("credentialRef").asText())) return true;
                return false;
            }
            private JsonNode credential(String channel, String m, String merchant, String merchantId, long amountMinor, String reference, String approvalId) {
                ObjectNode b = Jose.JSON.createObjectNode().put("merchant", merchant)
                        .put("amount", java.math.BigDecimal.valueOf(amountMinor, 2).toPlainString()).put("channel", channel).put("reference", reference);
                if (merchantId != null) b.put("merchantId", merchantId);
                if (approvalId != null) b.put("approvalId", approvalId);
                return call("POST", "/v1/mandates/" + m + "/credentials", b, 200, 202);
            }
            @Override public void confirm(String ref, String status) {
                call("POST", "/v1/credentials/" + ref + "/confirmation", Jose.JSON.createObjectNode().put("status", status), 200);
            }
        };
    }

    public static Ports.Browser browser(String base) {
        Service s = new Service(base, "checkout browser");
        return new Ports.Browser() {
            @Override public void start(ObjectNode job) { s.call("POST", "/v1/checkouts", job, null, FAST, 202); }
            @Override public JsonNode outcome(String reference) { return s.call("GET", "/v1/checkouts/" + reference, null, null, FAST, 200); }
        };
    }

    /**
     * The commerce engine's bill tools (MCP over HTTP), each call signed with the agent's web key. {@code identify} files
     * that key in the network's directory, where the engine looks it up.
     */
    public static Ports.Billing billing(String base, Ports.Keys keys, Runnable identify) {
        Service engine = new Service(base, "commerce engine");
        Signer sign = signer(keys);
        return new Ports.Billing() {
            private JsonNode tool(String name, ObjectNode args) {
                ObjectNode call = Jose.JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
                call.putObject("params").put("name", name).set("arguments", args);
                JsonNode r;
                try {
                    r = engine.call("POST", "/mcp", call, null, sign, FAST, 200);
                } catch (Ports.Refused e) {
                    if (e.status != 401) throw e;
                    identify.run();
                    r = engine.call("POST", "/mcp", call, null, sign, FAST, 200);
                }
                JsonNode result = r.path("result"), answer = result.path("structuredContent");
                if (!answer.isObject() || "unavailable".equals(answer.path("error").asText())) throw new Ports.Unavailable("commerce engine: no answer to " + name);
                if (result.path("isError").asBoolean()) throw new Ports.Refused(422, answer);
                return answer;
            }

            @Override public JsonNode billers() { return tool("biller_list", Jose.JSON.createObjectNode()).path("billers"); }
            @Override public JsonNode fetch(String biller, String account) {
                return tool("bill_fetch", Jose.JSON.createObjectNode().put("biller_id", biller).put("account", account));
            }
            @Override public JsonNode pay(String bill, String mandate, String payment) {
                ObjectNode a = Jose.JSON.createObjectNode().put("bill_id", bill);
                a.putObject("payment").put("method", "account").put("mandate_id", mandate).put("payment_id", payment);
                return tool("bill_pay", a);
            }
        };
    }

    /** The simulated rail's way out of the operator's cashback account (services/scheme-sim upi-sim). */
    public static Ports.Payouts payouts(String base) {
        Service s = new Service(base, "payment rail");
        return (id, upiId, amount) -> {
            JsonNode r = s.call("POST", "/cashback/v1/payouts", Jose.JSON.createObjectNode().put("payout_id", id).put("payee", upiId).put("currency", "INR").put("amount_minor", amount), null, FAST, 200);
            if (!id.equals(r.path("payout_id").asText())) throw new Ports.Unavailable("payment rail: not an answer to this payment");
        };
    }

    /** Signs a request with the agent's web key. */
    private static Signer signer(Ports.Keys keys) {
        SecureRandom random = new SecureRandom();
        return (m, uri, bytes) -> {
            byte[] n = new byte[16];
            random.nextBytes(n);
            return WebBotAuth.headers(m, uri, bytes, raw(keys.webPublicKey()), keys::signEd25519, System.currentTimeMillis() / 1000,
                    Base64.getUrlEncoder().withoutPadding().encodeToString(n));
        };
    }

    /**
     * Stores over UCP, each request signed with the agent's web key (WebBotAuth). The key is filed in the card
     * network's agent registry under the agent's id before the first request, and again when a store does not know it
     * (the simulated network keeps its registry in memory).
     */
    public static Ports.Stores stores(Ports.Keys keys, String networkBase, Supplier<String> agentId) {
        Service network = new Service(networkBase, "card network");
        Signer sign = signer(keys);
        return new Ports.Stores() {
            private volatile boolean registered;

            private synchronized void register() {
                byte[] spki = keys.webPublicKey();
                String kid = WebBotAuth.thumbprint(raw(spki));
                network.call("POST", "/vars/v1/agents", Jose.JSON.createObjectNode().put("agentId", agentId.get()).put("keyId", "web-" + kid.substring(0, 8))
                        .put("alg", "Ed25519").put("publicKey", Base64.getEncoder().encodeToString(spki)), null, FAST, 200, 201);
                registered = true;
            }

            @Override public void identify() {
                register();
            }

            private JsonNode signed(String endpoint, String method, String path, JsonNode body, String idem, Duration timeout, int... ok) {
                if (!registered) register();
                Service store = new Service(endpoint, "store");
                try {
                    return store.call(method, path, body, idem, sign, timeout, ok);
                } catch (Ports.Refused e) {
                    if (e.status != 401 || !"agent_key_unknown".equals(e.body == null ? null : e.body.path("error").path("code").asText(null))) throw e;
                    register();
                    try {
                        return store.call(method, path, body, idem, sign, timeout, ok);
                    } catch (Ports.Refused again) {
                        if (again.status == 401) throw new Ports.Unavailable("store: it doesn't know the agent's key yet");
                        throw again;
                    }
                }
            }

            @Override public JsonNode checkout(String endpoint, ObjectNode session, String idem) {
                return signed(endpoint, "POST", "/checkout-sessions", session, idem, FAST, 201);
            }
            @Override public JsonNode complete(String endpoint, String id, ObjectNode payment, String idem) {
                return signed(endpoint, "POST", "/checkout-sessions/" + id + "/complete", payment, idem, CHARGE, 200);
            }
        };
    }

    /** The 32-byte Ed25519 key in a SubjectPublicKeyInfo (RFC 8410: a fixed 12-byte prefix). */
    static byte[] raw(byte[] spki) {
        byte[] prefix = HexFormat.of().parseHex("302a300506032b6570032100");
        if (spki.length != 44 || !Arrays.equals(spki, 0, 12, prefix, 0, 12))
            throw new Ports.Unavailable("security module: the web key is not an Ed25519 key");
        return Arrays.copyOfRange(spki, 12, 44);
    }

    /** The security module's keyed operations (services/hsm): signatures, AES-GCM and HMAC by key label. */
    public static Ports.Keys keys(String base, String agentLabel, String webLabel, String addressLabel, String subjectLabel) {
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

            private volatile byte[] webKey;

            @Override public byte[] webPublicKey() {
                byte[] k = webKey;
                if (k != null) return k.clone();
                String x5c = s.call("GET", "/v1/certs/" + webLabel, null, null, FAST, 200).path("x5c").asText();
                try {
                    PublicKey pk = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Base64.getMimeDecoder().decode(x5c))).getPublicKey();
                    webKey = k = pk.getEncoded();
                    return k.clone();
                } catch (CertificateException | IllegalArgumentException e) {
                    throw new Ports.Unavailable("security module: unreadable certificate for " + webLabel);
                }
            }

            @Override public byte[] signEd25519(byte[] input) {
                return field(s.call("POST", "/v1/sign/ed25519", body(webLabel, "data", input, null), null, FAST, 200), "signature");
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
