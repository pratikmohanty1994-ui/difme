package dev.difme.openfinance.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.store.Ids;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The ports over HTTP inside the mesh (identity and encryption come from it). */
public final class Http {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    record Reply(int status, JsonNode body) {
        String detail() { return body.path("detail").asText(body.path("title").asText("HTTP " + status)); }
    }

    private Reply call(String method, String url, JsonNode body, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
        if (headers.length > 0) b.headers(headers);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()));
        String host = URI.create(url).getHost();
        try {
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 500) throw new Ports.Unavailable(host + " answered " + r.statusCode(), null);
            return new Reply(r.statusCode(), r.body().isBlank() ? Jwk.JSON.createObjectNode() : Jwk.JSON.readTree(r.body()));
        } catch (java.io.IOException e) {
            throw new Ports.Unavailable(host + " unreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Ports.Unavailable("interrupted", e);
        }
    }

    private static String seg(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    public Ports.Surface surface(String base) {
        return (action, subject, digest, jwk, event, eat) -> {
            ObjectNode b = Jwk.JSON.createObjectNode().put("action", action).put("subject_id", subject).put("digest", digest);
            b.set("holder_jwk", jwk);
            b.putObject("surface_event").put("event_jws", event).put("device_eat", eat);
            Reply r = call("POST", base + "/v1/surface/confirmations", b, "Idempotency-Key", Ids.uuid7());
            if (r.status() != 200) throw new Ports.Refused(403, "not confirmed: " + r.detail());
            return new Ports.Confirmed(r.body().path("holder_jkt").asText(), r.body().path("jti").asText());
        };
    }

    /** The bank's customer facade (api/openapi/bank.openapi.yaml), the customer named as the edge names them. */
    public Ports.Accounts bank(String base) {
        return new Ports.Accounts() {
            private JsonNode savings(String account) {
                Reply r = call("GET", base + "/bank/v1/accounts", null, "X-Difme-Account", account);
                if (r.status() != 200) throw new Ports.Refused(r.status() == 404 ? 404 : 502, "accounts: " + r.detail());
                return r.body().path("savings");
            }

            @Override public JsonNode balances(String account) {
                ArrayNode out = Jwk.JSON.createArrayNode();
                for (JsonNode s : savings(account)) out.add(s.path("balance"));
                return out;
            }

            @Override public JsonNode transactions(String account, String ref) {
                for (JsonNode s : savings(account)) {
                    if (!ref.equals(s.path("balance").path("account_ref").asText())) continue;
                    Reply r = call("GET", base + "/bank/v1/accounts/" + s.path("id").asLong() + "/transactions", null, "X-Difme-Account", account);
                    if (r.status() != 200) throw new Ports.Refused(502, "transactions: " + r.detail());
                    return r.body();
                }
                return null;
            }
        };
    }

    /** The bank's side of service requests. Anything but an answer to the request itself is "not known yet". */
    public Ports.Bank services(String base) {
        return (account, id, verb, request, grant, confirmation) -> {
            ObjectNode b = Jwk.JSON.createObjectNode().put("verb", verb).put("grant_id", grant).put("confirmation", confirmation);
            b.set("request", request);
            Reply r = call("PUT", base + "/internal/bank/service-requests/" + seg(id), b, "X-Difme-Account", account);
            String state = r.body().path("state").asText();
            if (r.status() != 200 || !state.equals("DONE") && !state.equals("REFUSED")) throw new Ports.Unavailable("bank answered HTTP " + r.status(), null);
            return new Ports.Answer(state.equals("DONE"), r.body().path("result"), r.body().path("reason").asText(null));
        };
    }

    /** The A2A mandate rail: the labelled simulator (services/scheme-sim cmd/upi-sim). */
    public A2AMandateRail rail(String base) { return new Rail(base + "/a2a/v1/mandates"); }

    private final class Rail implements A2AMandateRail {
        private final String base;

        Rail(String base) { this.base = base; }

        private JsonNode ask(String method, String path, JsonNode body) {
            Reply r;
            try {
                r = call(method, base + path, body);
            } catch (Ports.Unavailable e) {
                throw new Unavailable("rail: " + e.getMessage(), e);
            }
            return switch (r.status()) {
                case 404 -> throw new NotFound(r.detail());
                case 409 -> throw new Conflict(r.detail());
                case 422 -> {
                    if (r.body().has("instruction_id")) yield r.body(); // refused by a limit: an answer, not an error
                    throw new Invalid(r.detail());
                }
                default -> {
                    if (r.status() >= 300) throw new Unavailable("rail: HTTP " + r.status(), null);
                    yield r.body();
                }
            };
        }

        @Override public Mandate create(Terms t) {
            ObjectNode b = Jwk.JSON.createObjectNode().put("mandate_id", t.mandateId()).put("kind", t.kind().name().toLowerCase(Locale.ROOT))
                    .put("mode", t.mode().name().toLowerCase(Locale.ROOT)).put("owner", t.owner()).put("agent", t.agent()).put("payee", t.payee())
                    .put("category", t.category()).put("currency", t.currency())
                    .put("not_before", Instant.ofEpochSecond(t.notBeforeS()).toString()).put("not_after", Instant.ofEpochSecond(t.notAfterS()).toString());
            if (t.blockMinor() > 0) b.put("block_minor", t.blockMinor());
            ObjectNode l = b.putObject("limits");
            if (t.limits().perPaymentMinor() > 0) l.put("per_payment_minor", t.limits().perPaymentMinor());
            if (t.kind() == Kind.RECURRING)
                l.put("per_period_minor", t.limits().perPeriodMinor()).put("period_count", t.limits().periodCount()).put("period", t.limits().period())
                        .put("total_minor", t.limits().totalMinor());
            return mandate(ask("POST", "", b));
        }

        @Override public Mandate get(String id) {
            try {
                return mandate(ask("GET", "/" + seg(id), null));
            } catch (NotFound e) {
                return null;
            }
        }

        @Override public List<Mandate> list(String owner) {
            List<Mandate> out = new ArrayList<>();
            for (JsonNode m : ask("GET", "?owner=" + seg(owner), null).path("mandates")) out.add(mandate(m));
            return out;
        }

        @Override public Headroom headroom(String id) {
            JsonNode h = ask("GET", "/" + seg(id) + "/headroom", null);
            return new Headroom(id, State.valueOf(h.path("state").asText()), h.path("next_payment_minor").asLong(), h.path("period_minor").asLong(),
                    h.path("period_instructions").asInt(), h.path("total_minor").asLong(), h.path("simulated").asBoolean());
        }

        @Override public Instruction instruct(Order o) {
            ObjectNode b = Jwk.JSON.createObjectNode().put("instruction_id", o.instructionId()).put("amount_minor", o.amountMinor())
                    .put("payee", o.payee()).put("category", o.category()).put("agent", o.agent()).put("device", o.device());
            return instruction(ask("POST", "/" + seg(o.mandateId()) + "/instructions", b));
        }

        @Override public Instruction decide(String id, String iid, boolean approve) {
            return instruction(ask("POST", "/" + seg(id) + "/instructions/" + seg(iid) + "/decision", Jwk.JSON.createObjectNode().put("approve", approve)));
        }

        @Override public List<Instruction> instructions(String id) {
            List<Instruction> out = new ArrayList<>();
            for (JsonNode i : ask("GET", "/" + seg(id) + "/instructions", null).path("instructions")) out.add(instruction(i));
            return out;
        }

        @Override public Mandate revoke(String id) { return mandate(ask("POST", "/" + seg(id) + "/revoke", Jwk.JSON.createObjectNode())); }

        private static Long seconds(JsonNode t) { return t.isTextual() ? Instant.from(java.time.OffsetDateTime.parse(t.asText())).getEpochSecond() : null; }

        private static Mandate mandate(JsonNode m) {
            JsonNode l = m.path("limits");
            Terms t = new Terms(m.path("mandate_id").asText(), Kind.valueOf(m.path("kind").asText().toUpperCase(Locale.ROOT)),
                    Mode.valueOf(m.path("mode").asText().toUpperCase(Locale.ROOT)), m.path("owner").asText(), m.path("agent").asText(),
                    m.path("payee").asText(), m.path("category").asText(), m.path("currency").asText(),
                    new Limits(l.path("per_payment_minor").asLong(), l.path("per_period_minor").asLong(), l.path("period_count").asInt(),
                            l.path("period").asText(null), l.path("total_minor").asLong()),
                    m.path("block_minor").asLong(), seconds(m.path("not_before")), seconds(m.path("not_after")));
            return new Mandate(t, State.valueOf(m.path("state").asText()), m.path("settled_minor").asLong(), m.path("released_minor").asLong(),
                    m.path("remaining_minor").asLong(), seconds(m.path("last_used")), m.path("simulated").asBoolean());
        }

        private static Instruction instruction(JsonNode i) {
            return new Instruction(new Order(i.path("instruction_id").asText(), i.path("mandate_id").asText(), i.path("amount_minor").asLong(),
                    i.path("payee").asText(), i.path("category").asText(), i.path("agent").asText(), i.path("device").asText(null)),
                    Outcome.valueOf(i.path("state").asText()), i.path("limit").asText(null), seconds(i.path("at")), seconds(i.path("hold_until")),
                    i.path("simulated").asBoolean());
        }
    }
}
