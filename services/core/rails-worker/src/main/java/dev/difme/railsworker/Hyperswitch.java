package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * The PSP (Juspay Hyperswitch). DIFME is one merchant account on it ({@link #MERCHANT}), with one card connector: the
 * test processor, whose calls DIFME's acquirer answers over ISO 8583 from the card network. {@link #bootstrap()} sets
 * that up idempotently with the admin key and keeps the merchant API key in memory only.
 */
public final class Hyperswitch {
    public static final String MERCHANT = "difme_marketplace";
    static final String CONNECTOR = "stripe_test";   // Hyperswitch's test processor; its base URL points at our acquirer

    /** The card, only ever passed through to the PSP: never logged, stored or put in a workflow. */
    public record Card(String number, String expiryMonth, String expiryYear, String cvc, String holder, String cryptogram, String eci) {
        public Card(String number, String expiryMonth, String expiryYear, String cvc, String holder) { this(number, expiryMonth, expiryYear, cvc, holder, null, null); }
        /** An agentic credential (ADR-030): a network token with its one-time cryptogram, charged as payment_method network_token. */
        public boolean networkToken() { return cryptogram != null; }
        @Override public String toString() { return "Card[****]"; }
    }

    /** Outcome of a charge or refund. errorCode is the card network's response code when it declined. */
    public record Outcome(String id, String status, long amountMinor, String errorCode, String errorMessage, String connectorRef) {
        public boolean succeeded() { return "succeeded".equals(status); }
        /** Authorised, not yet captured (charge with manual capture). */
        public boolean authorised() { return "requires_capture".equals(status); }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI base;
    private final String adminKey, acquirerKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile String apiKey;

    public Hyperswitch(String baseUrl, String adminKey, String acquirerKey) {
        this.base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        this.adminKey = adminKey;
        this.acquirerKey = acquirerKey;
    }

    /** Creates (or finds) the merchant account and its card connector, and issues an API key for this process. */
    public synchronized void bootstrap() {
        if (apiKey != null) return;
        // A missing merchant answers 401, not 404: the merchant-route admin auth fails when the route's merchant doesn't
        // exist and the router falls back to API-key auth (cluster-verify run 22). So: create unless the lookup is 200,
        // and accept "already exists" (a concurrent or earlier create).
        if (call("GET", "accounts/" + MERCHANT, null, "admin-api-key=" + adminKey, "Authorization").status() != 200) {
            ObjectNode m = JSON.createObjectNode();
            m.put("merchant_id", MERCHANT).put("merchant_name", "DIFME marketplace").put("return_url", "https://difme.local/return");
            Reply created = call("POST", "accounts", m, "admin-api-key=" + adminKey, "Authorization");
            if (created.status() / 100 != 2 && !duplicate(created.body())) ok(created, "create merchant");
        }
        ObjectNode k = JSON.createObjectNode();
        k.put("name", "rails-worker").put("description", "PH-EE card flows worker").put("expiration", "never");
        // The key is kept only once the connector exists: run 25 failed the connector step once, and the retry then
        // returned early (key already set) and charged with no connector.
        String key = ok(call("POST", "api_keys/" + MERCHANT, k, "admin-api-key=" + adminKey, "Authorization"), "create api key").path("api_key").asText();
        // Connector routes: admin auth with the merchant from the route; the merchant's own key where the router
        // refuses that (run 25: "API key not provided or invalid" right after the merchant was created).
        Reply listed = call("GET", "account/" + MERCHANT + "/connectors", null, "admin-api-key=" + adminKey, "Authorization");
        if (listed.status() == 401) listed = call("GET", "account/" + MERCHANT + "/connectors", null, key, "api-key");
        boolean exists = false;
        if (listed.status() / 100 == 2) {
            for (JsonNode c : ok(listed, "list connectors")) exists |= CONNECTOR.equals(c.path("connector_name").asText());
        }
        if (!exists) {
            ObjectNode c = JSON.createObjectNode();
            c.put("connector_type", "payment_processor").put("connector_name", CONNECTOR).put("test_mode", true).put("disabled", false);
            c.putObject("connector_account_details").put("auth_type", "HeaderKey").put("api_key", acquirerKey);
            var pms = c.putArray("payment_methods_enabled");
            // network tokens too: agents' credentials from the agent PSP (ADR-030), charged as payment_method network_token
            pms.addObject().put("payment_method", "network_token").putArray("payment_method_types").addObject().put("payment_method_type", "network_token")
                    .put("minimum_amount", 1).put("maximum_amount", 1_000_000_000).put("recurring_enabled", true).put("installment_payment_enabled", false);
            var pm = pms.addObject().put("payment_method", "card").putArray("payment_method_types");
            for (String t : new String[] {"credit", "debit"}) {
                pm.addObject().put("payment_method_type", t).put("minimum_amount", 1).put("maximum_amount", 1_000_000_000)
                        // recurring: saved cards can be charged off-session (network token / mandate); with false the
                        // router finds "No eligible connector" for a merchant-initiated charge (cluster run 61, IR_39)
                        .put("recurring_enabled", true).put("installment_payment_enabled", false);
            }
            Reply created = call("POST", "account/" + MERCHANT + "/connectors", c, "admin-api-key=" + adminKey, "Authorization");
            if (created.status() == 401) created = call("POST", "account/" + MERCHANT + "/connectors", c, key, "api-key");
            if (created.status() / 100 != 2 && !duplicate(created.body())) ok(created, "create card connector");
        }
        apiKey = key;
    }

    /** Charges a card (authorise + capture). paymentId is DIFME's id: a retry with the same id returns the first result. */
    public Outcome charge(String paymentId, long amountMinor, String currency, Card card, String description) {
        return charge(paymentId, amountMinor, currency, card, description, false);
    }

    /**
     * Charges a card; with authoriseOnly the payment stops at requires_capture, so a fraud check can run before money
     * is taken (then {@link #capture} or {@link #cancel}).
     */
    public Outcome charge(String paymentId, long amountMinor, String currency, Card card, String description, boolean authoriseOnly) {
        return charge(paymentId, amountMinor, currency, card, description, authoriseOnly, false);
    }

    /**
     * A pre-authorisation held until captured, voided or lapsed (escrow leg, ADR-018): manual capture with extended
     * authorisation requested, so that {@link #extend} may restart its validity at the issuer.
     */
    public Outcome preAuth(String paymentId, long amountMinor, String currency, Card card, String description) {
        return charge(paymentId, amountMinor, currency, card, description, true, true);
    }

    /**
     * A merchant-initiated re-authorisation of originalPaymentId (a Visa hold about to lapse before shipment): a new
     * manual-capture payment naming the original's network transaction id. The cardholder is not there, so no security
     * code is sent. Refused when the original has no network transaction id: an authorisation that hides being
     * merchant-initiated is never sent in its place.
     */
    public Outcome reauthorise(String paymentId, String originalPaymentId, long amountMinor, String currency, Card card, String description) {
        if (originalPaymentId == null) throw new IllegalArgumentException("a re-authorisation names its original payment");
        bootstrap();
        String ntid = text(ok(call("GET", "payments/" + originalPaymentId, null, apiKey, "api-key"), "original payment"), "network_transaction_id");
        if (ntid == null) return new Outcome(paymentId, "failed", amountMinor, "12", "no network transaction id for " + originalPaymentId, null);
        ObjectNode p = JSON.createObjectNode();
        p.put("payment_id", paymentId).put("amount", amountMinor).put("currency", currency).put("confirm", true).put("off_session", true)
                .put("capture_method", "manual").put("description", description).put("authentication_type", "no_three_ds")
                .put("payment_method", "card");
        ObjectNode d = p.putObject("recurring_details").put("type", "network_transaction_id_and_card_details").putObject("data");
        d.put("card_number", card.number()).put("card_exp_month", card.expiryMonth()).put("card_exp_year", card.expiryYear())
                .put("card_holder_name", card.holder()).put("network_transaction_id", ntid);
        Reply r = call("POST", "payments", p, apiKey, "api-key");
        if (r.status() >= 400 && duplicate(r.body())) return payment(paymentId);
        return payment(ok(r, "re-authorisation"));
    }

    private Outcome charge(String paymentId, long amountMinor, String currency, Card card, String description, boolean authoriseOnly, boolean extendable) {
        bootstrap();
        ObjectNode p = JSON.createObjectNode();
        p.put("payment_id", paymentId).put("amount", amountMinor).put("currency", currency).put("confirm", true)
                .put("capture_method", authoriseOnly ? "manual" : "automatic").put("description", description).put("authentication_type", "no_three_ds");
        if (extendable) p.put("request_extended_authorization", true);
        if (card.networkToken()) { // an agent's network credential (agent PSP, ADR-030)
            p.put("payment_method", "network_token").put("payment_method_type", "network_token");
            p.putObject("payment_method_data").putObject("network_token").put("network_token", card.number()).put("token_exp_month", card.expiryMonth())
                    .put("token_exp_year", card.expiryYear()).put("token_cryptogram", card.cryptogram()).put("eci", card.eci() == null ? "07" : card.eci());
        } else {
            p.put("payment_method", "card").put("payment_method_type", "credit");
            p.putObject("payment_method_data").putObject("card").put("card_number", card.number()).put("card_exp_month", card.expiryMonth())
                    .put("card_exp_year", card.expiryYear()).put("card_holder_name", card.holder()).put("card_cvc", card.cvc());
        }
        Reply r = call("POST", "payments", p, apiKey, "api-key");
        if (r.status() >= 400 && duplicate(r.body())) return payment(paymentId);
        return payment(ok(r, "charge"));
    }

    /** Captures an authorised payment in full. Idempotent: an already captured payment is returned as it is. */
    public Outcome capture(String paymentId) {
        bootstrap();
        Outcome now = payment(paymentId);
        if (!now.authorised()) return now;
        return payment(ok(call("POST", "payments/" + paymentId + "/capture", JSON.createObjectNode(), apiKey, "api-key"), "capture"));
    }

    /** Captures part (or all) of an authorised payment; amountMinor never above what was authorised. Idempotent. */
    public Outcome capture(String paymentId, long amountMinor) {
        bootstrap();
        Outcome now = payment(paymentId);
        if (!now.authorised()) return now;
        ObjectNode b = JSON.createObjectNode().put("amount_to_capture", amountMinor);
        return payment(ok(call("POST", "payments/" + paymentId + "/capture", b, apiKey, "api-key"), "capture"));
    }

    /** Outcome of an extension: extended, or declined with the network's reason; the hold stays as it was either way. */
    public record Extension(boolean extended, String status, String errorCode, String errorMessage, String lastAppliedAt) {}

    /**
     * Asks the issuer, through the scheme, to restart a pre-authorisation's validity (a zero-amount pre-authorisation
     * naming the original). Extended when the payment's last extension time moved; a decline leaves the hold as it was.
     */
    public Extension extend(String paymentId) {
        bootstrap();
        JsonNode before = ok(call("GET", "payments/" + paymentId, null, apiKey, "api-key"), "payment");
        if (!"requires_capture".equals(before.path("status").asText())) {
            return new Extension(false, before.path("status").asText(), "12", "not a pre-authorisation holding its amount", text(before, "extended_authorization_last_applied_at"));
        }
        Reply r = call("POST", "payments/" + paymentId + "/extend_authorization", JSON.createObjectNode(), apiKey, "api-key");
        if (r.status() >= 500 || r.status() == 429) ok(r, "extend");   // retryable
        JsonNode n = r.status() < 300 ? r.body() : ok(call("GET", "payments/" + paymentId, null, apiKey, "api-key"), "payment");
        String was = text(before, "extended_authorization_last_applied_at"), at = text(n, "extended_authorization_last_applied_at");
        boolean extended = r.status() < 300 && at != null && !at.equals(was);
        String why = r.status() < 300 ? text(n, "error_message") : r.body().path("error").path("message").asText("HTTP " + r.status());
        return new Extension(extended, n.path("status").asText(), text(n, "error_code"), why, at);
    }

    /** Releases a pre-authorisation (void): never refunds, since nothing was captured. Idempotent. */
    public Outcome voidHold(String paymentId, String reason) {
        bootstrap();
        Outcome now = payment(paymentId);
        if (!now.authorised()) return now;
        ObjectNode b = JSON.createObjectNode().put("cancellation_reason", reason);
        return payment(ok(call("POST", "payments/" + paymentId + "/cancel", b, apiKey, "api-key"), "cancel"));
    }

    /** Releases an authorised payment without taking money (fraud alert or interdiction, escrow released). Idempotent. */
    public Outcome cancel(String paymentId, String reason) {
        bootstrap();
        Outcome now = payment(paymentId);
        // Already captured: Hyperswitch's test processor takes the money at authorisation (it sends no capture
        // method, and its capture and void are not implemented; cluster run 42). A void can't undo that, so refund the
        // full amount, under an id derived from the payment so that a retried task finds the same refund.
        if (now.succeeded()) {
            Outcome r = refund(reason + "-" + paymentId, paymentId, now.amountMinor(), reason);
            boolean ok = "succeeded".equals(r.status()) || "pending".equals(r.status());
            return new Outcome(paymentId, ok ? "refunded" : "refund " + r.status(), now.amountMinor(), r.errorCode(), r.errorMessage(), r.connectorRef());
        }
        if (!now.authorised()) return now;
        ObjectNode b = JSON.createObjectNode().put("cancellation_reason", reason);
        return payment(ok(call("POST", "payments/" + paymentId + "/cancel", b, apiKey, "api-key"), "cancel"));
    }

    public Outcome payment(String paymentId) {
        bootstrap();
        return payment(ok(call("GET", "payments/" + paymentId, null, apiKey, "api-key"), "payment"));
    }

    /** Refunds part or all of a charge; refundId is DIFME's id and makes retries safe. */
    public Outcome refund(String refundId, String paymentId, long amountMinor, String reason) {
        bootstrap();
        ObjectNode b = JSON.createObjectNode();
        b.put("payment_id", paymentId).put("refund_id", refundId).put("amount", amountMinor).put("reason", reason).put("refund_type", "instant");
        Reply r = call("POST", "refunds", b, apiKey, "api-key");
        if (r.status() >= 400 && duplicate(r.body())) r = call("GET", "refunds/" + refundId, null, apiKey, "api-key");
        JsonNode n = ok(r, "refund");
        return new Outcome(n.path("refund_id").asText(refundId), n.path("status").asText(), n.path("amount").asLong(),
                text(n, "error_code"), text(n, "error_message"), text(n, "connector_refund_id"));
    }

    private static Outcome payment(JsonNode n) {
        return new Outcome(n.path("payment_id").asText(), n.path("status").asText(), n.path("amount").asLong(),
                text(n, "error_code"), text(n, "error_message"), text(n, "connector_transaction_id"));
    }

    private static boolean duplicate(JsonNode body) {
        String m = body.path("error").path("message").asText("").toLowerCase(Locale.ROOT);
        return m.contains("already exists") || m.contains("duplicate");
    }

    private static String text(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asText() : null; }

    // ── HTTP ────────────────────────────────────────────────────────────────────────────────────────────────────────

    private record Reply(int status, JsonNode body) {}

    private Reply call(String method, String path, ObjectNode body, String key, String header) {
        HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json").header(header, key == null ? "" : key);
        if (body != null) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        else b.method(method, HttpRequest.BodyPublishers.noBody());
        HttpRequest req = b.build();
        // One retry on a transport error: a pooled keep-alive connection the router has already closed fails with
        // "header parser received no bytes" (cluster run 26). Every call here is safe to repeat: payments, refunds and
        // connectors are keyed by DIFME's ids and a repeat answers "already exists".
        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
                JsonNode n = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
                return new Reply(r.statusCode(), n);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("PSP answered " + method + " " + path + " with a body that isn't JSON", e);
            } catch (java.io.IOException e) {
                if (attempt >= 2) throw new IllegalStateException("PSP unreachable (" + method + " " + path + "): " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }
    }

    private static JsonNode ok(Reply r, String what) {
        if (r.status() >= 200 && r.status() < 300) return r.body();
        String why = r.body().path("error").path("message").asText("HTTP " + r.status());
        if (r.status() >= 500 || r.status() == 429) throw new IllegalStateException("PSP " + what + ": " + why);   // retryable
        throw new IllegalArgumentException("PSP " + what + " refused: " + why);
    }
}
