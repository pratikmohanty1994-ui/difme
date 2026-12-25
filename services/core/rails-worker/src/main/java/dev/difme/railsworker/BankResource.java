package dev.difme.railsworker;

import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Clock;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The bank app's accounts API (CustomerBank), reached only through the edge gateway (route bank-app; the mesh lets
 * only the gateway's namespace call this port). {@code X-Difme-Account} is set by the gateway from the verified token.
 */
@Path("/bank/v1")
@Produces(MediaType.APPLICATION_JSON)
@Singleton
public class BankResource {
    public record NewPayee(String label, String account, Long limit_minor) {}
    public record NewTransfer(Long from_account_id, Long payee_id, Long amount_minor, String note) {}

    @ConfigProperty(name = "difme.railsworker.fineract.url") java.util.Optional<String> fineractUrl;
    @ConfigProperty(name = "difme.railsworker.fineract.token-url") java.util.Optional<String> tokenUrl;
    @ConfigProperty(name = "difme.railsworker.bank.client-id") java.util.Optional<String> clientId;
    @ConfigProperty(name = "difme.railsworker.bank.client-secret") java.util.Optional<String> clientSecret;
    @ConfigProperty(name = "difme.railsworker.bank.max-payee-limit-minor", defaultValue = "10000000") long maxPayeeLimit;

    @ConfigProperty(name = "difme.railsworker.core-url", defaultValue = "http://quarkus-cmd-svc.core-platform.svc:8080") String coreUrl;

    @ConfigProperty(name = "difme.railsworker.issuer-url", defaultValue = "http://card-issuer.rails.svc:8080") String issuerUrl;

    // ADR-038 B7: the bank app's delegation to the task exchange (Delegation); on only where the ome profile runs
    @ConfigProperty(name = "difme.railsworker.delegation.enabled", defaultValue = "false") boolean delegationEnabled;
    @ConfigProperty(name = "difme.railsworker.delegation.spec-compiler-url", defaultValue = "http://spec-compiler.core-platform.svc:8096") String specCompilerUrl;
    @ConfigProperty(name = "difme.railsworker.delegation.exchange-url", defaultValue = "http://exchange-svc.core-platform.svc:8089") String exchangeUrl;
    @ConfigProperty(name = "difme.railsworker.delegation.mandates-url", defaultValue = "http://vc-mandate-svc.vc.svc:8095") String mandatesUrl;
    // the customer's limit is an open mandate for the bank's agent, whose key stays in the bank's security module
    @ConfigProperty(name = "difme.railsworker.delegation.hsm-url", defaultValue = "http://hsm-difmefsp.rails.svc:8700") String hsmUrl;
    @ConfigProperty(name = "difme.railsworker.delegation.agent-key", defaultValue = "bank-agent") String agentKey;
    @ConfigProperty(name = "difme.railsworker.delegation.agent-workload", defaultValue = "spiffe://difme.local/ns/rails/sa/rails-worker") String agentWorkload;
    // as vc-mandate-svc's difme.vc.platform-did, difme.vc.public-base/status/difme.vc.status-list-id and difme.vc.status-list-size
    @ConfigProperty(name = "difme.railsworker.delegation.platform-did", defaultValue = "did:web:vc.difme.local") String platformDid;
    @ConfigProperty(name = "difme.railsworker.delegation.status-uri", defaultValue = "https://vc.difme.local/status/1") String statusUri;
    @ConfigProperty(name = "difme.railsworker.delegation.status-size", defaultValue = "131072") int statusSize;
    /**
     * The bank's settlement account with the task exchange (exchange-svc difme.exchange.hub.party-accounts names it too):
     * the exchange takes a task's fee from it at funding and pays what it returns and slashed bonds into it; customers'
     * fees go in, their bonds out. Every ended task leaves it as it found it.
     */
    @ConfigProperty(name = "difme.railsworker.delegation.escrow-account", defaultValue = "bank-tasks-settlement") String escrowAccount;
    @ConfigProperty(name = "difme.railsworker.delegation.sweep-seconds", defaultValue = "60") long sweepSeconds;
    // the account-opening worker's identity: only it may open the bank's account for tasks
    @ConfigProperty(name = "difme.railsworker.fineract.client-id") java.util.Optional<String> workerClientId;
    @ConfigProperty(name = "difme.railsworker.fineract.client-secret") java.util.Optional<String> workerClientSecret;

    // where bank staff work a dispute an agent raised (ServiceRequests)
    @ConfigProperty(name = "difme.railsworker.fluxnova.url") String fluxnovaUrl;
    @ConfigProperty(name = "difme.railsworker.fluxnova.basic") java.util.Optional<String> fluxnovaBasic;

    private volatile ServiceRequests services;
    private volatile CustomerBank bank;
    private volatile Fineract cbs;
    private volatile Delegation delegation;
    private volatile Delegation.Platform mesh = new MeshPlatform();
    private java.util.concurrent.ScheduledExecutorService sweeper;

    /** For tests: a facade over a given CBS. */
    void use(CustomerBank b) { this.bank = b; }

    /** For tests: service requests over given ports. */
    void use(ServiceRequests s) { this.services = s; }

    /** For tests: a delegation over given ports. */
    void use(Delegation d) { this.delegation = d; }

    /** For tests: core over a given port. */
    void use(Delegation.Platform p) { this.mesh = p; }

    private CustomerBank bank() {
        CustomerBank b = bank;
        if (b != null) return b;
        synchronized (this) {
            if (bank == null) {
                // its own Fineract identity (user customer-bank), not the account-opening worker's
                String url = fineractUrl.filter(u -> !u.isBlank()).orElse(null);
                if (url == null || clientId.filter(c -> !c.isBlank()).isEmpty()) return null;
                cbs = new Fineract(url, Fineract.clientCredentials(tokenUrl.orElseThrow(), clientId.orElseThrow(), clientSecret.orElseThrow()), "default");
                bank = new CustomerBank(cbs, maxPayeeLimit, Clock.systemUTC());
            }
            return bank;
        }
    }

    /** The bank's side of agents' service requests; asked for only once {@link #bank()} is there. */
    ServiceRequests services() {
        ServiceRequests s = services;
        if (s != null) return s;
        synchronized (this) {
            if (services == null) {
                Fluxnova staff = new Fluxnova(fluxnovaUrl, fluxnovaBasic.orElse(null), "rails-worker-bank");
                services = new ServiceRequests(bank, cbs, cbs, staff::openDispute, Clock.systemUTC());
            }
            return services;
        }
    }

    private Delegation delegation() {
        Delegation d = delegation;
        if (d != null || !delegationEnabled) return d;
        synchronized (this) {
            if (delegation == null && bank() != null && cbs != null && workerClientId.filter(c -> !c.isBlank()).isPresent()) {
                Fineract worker = new Fineract(fineractUrl.orElseThrow(), Fineract.clientCredentials(tokenUrl.orElseThrow(),
                        workerClientId.orElseThrow(), workerClientSecret.orElseThrow()), "default");
                var signer = new dev.difme.vc.hsm.HsmSigner(hsmUrl, agentKey, "ES256");
                TaskLimits limits = new TaskLimits(cbs, mesh, new TaskLimits.Config(mandatesUrl, agentWorkload, platformDid, statusUri, statusSize),
                        new TaskLimits.AgentKey(signer, signer::publicKey), Clock.systemUTC());
                delegation = new Delegation(bank, cbs, mesh, new Delegation.Config(specCompilerUrl, exchangeUrl, mandatesUrl), limits,
                        () -> worker.account(escrowAccount));
            }
            return delegation;
        }
    }

    /** Settles every ended task's hold, whether or not its customer opens the app again. */
    void onStart(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent e) {
        if (!delegationEnabled || sweepSeconds <= 0) return;
        sweeper = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "task-hold-sweep");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleWithFixedDelay(() -> {
            try {
                Delegation d = delegation();
                if (d != null) d.sweep();
            } catch (RuntimeException ex) {
                org.jboss.logging.Logger.getLogger(BankResource.class).warnf("task hold sweep: %s", ex.getMessage());
            }
        }, sweepSeconds, sweepSeconds, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** Plain HTTP inside the mesh: the mesh adds mTLS and the workload identity the platform checks. */
    static final class MeshPlatform implements Delegation.Platform {
        private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();

        @Override
        public Delegation.Reply call(String method, String url, String body, String idempotencyKey) {
            var b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(30))
                    .header("Accept", "application/json")
                    .method(method, body == null ? java.net.http.HttpRequest.BodyPublishers.noBody() : java.net.http.HttpRequest.BodyPublishers.ofString(body));
            if (body != null) b.header("Content-Type", "application/json");
            if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey);
            try {
                var r = http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                return new Delegation.Reply(r.statusCode(), r.body());
            } catch (java.io.IOException ex) {
                return new Delegation.Reply(503, "{\"title\":\"unreachable: " + ex.getClass().getSimpleName() + "\"}");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return new Delegation.Reply(503, "{\"title\":\"interrupted\"}");
            }
        }
    }

    // ---- delegation (ADR-038 B7) ---------------------------------------------------------------------------------------

    @POST @Path("/delegation/keys") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationKey(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key,
                                  com.fasterxml.jackson.databind.JsonNode body) {
        return delegate(account, d -> d.registerKey(account, key, body == null ? null : body.get("jwk")), 201);
    }

    /** The customer's limit for tasks: drafted here, signed and confirmed on the phone, checked at every funding. */
    @GET @Path("/delegation/limits")
    public Response delegationLimit(@HeaderParam("X-Difme-Account") String account) {
        return delegate(account, d -> d.limit(account), 200);
    }

    @POST @Path("/delegation/limits") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationDraftLimit(@HeaderParam("X-Difme-Account") String account, com.fasterxml.jackson.databind.JsonNode b) {
        if (b == null || !b.path("jwk").isObject() || !whole(b, "per_task_minor") || !whole(b, "total_minor") || !whole(b, "valid_days"))
            return error(400, "invalid_request", "jwk, per_task_minor, total_minor and valid_days are required");
        return delegate(account, d -> d.draftLimit(account, b.get("jwk"), b.path("per_task_minor").asLong(), b.path("total_minor").asLong(),
                b.path("valid_days").asLong()), 201);
    }

    @POST @Path("/delegation/limits/{id}/register") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationRegisterLimit(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id, com.fasterxml.jackson.databind.JsonNode b) {
        if (b == null || !b.path("jws").isTextual() || !b.path("event_jws").isTextual() || !b.path("device_eat").isTextual())
            return error(400, "invalid_request", "jws, event_jws and device_eat are required");
        return delegate(account, d -> d.registerLimit(account, id, b.path("jws").asText(), b.path("event_jws").asText(), b.path("device_eat").asText()), 200);
    }

    @POST @Path("/delegation/limits/{id}/revoke") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationRevokeLimit(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id, com.fasterxml.jackson.databind.JsonNode b) {
        if (b == null || !b.path("event_jws").isTextual() || !b.path("device_eat").isTextual())
            return error(400, "invalid_request", "event_jws and device_eat are required");
        return delegate(account, d -> d.revokeLimit(account, id, b.path("event_jws").asText(), b.path("device_eat").asText()), 200);
    }

    private static boolean whole(com.fasterxml.jackson.databind.JsonNode b, String f) {
        return b.path(f).isIntegralNumber() && b.path(f).canConvertToLong();
    }

    @GET @Path("/delegation/templates")
    public Response delegationTemplates(@HeaderParam("X-Difme-Account") String account) {
        return delegate(account, d -> d.templates(account), 200);
    }

    @POST @Path("/delegation/intents") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationIntent(@HeaderParam("X-Difme-Account") String account, com.fasterxml.jackson.databind.JsonNode body) {
        return delegate(account, d -> d.intent(account, body), 200);
    }

    @POST @Path("/delegation/tasks") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationOpen(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key,
                                   com.fasterxml.jackson.databind.JsonNode body) {
        return delegate(account, d -> d.open(account, key, body == null ? null : body.path("jws").asText(null)), 201);
    }

    @GET @Path("/delegation/tasks/{id}")
    public Response delegationTask(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        return delegate(account, d -> d.task(account, id), 200);
    }

    @POST @Path("/delegation/tasks/{id}/award")
    public Response delegationAward(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, @PathParam("id") String id) {
        return delegate(account, d -> d.award(account, key, id), 200);
    }

    @POST @Path("/delegation/tasks/{id}/fund") @Consumes(MediaType.APPLICATION_JSON)
    public Response delegationFund(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, @PathParam("id") String id,
                                   com.fasterxml.jackson.databind.JsonNode b) {
        if (b == null || !b.path("from_account_id").canConvertToLong() || !b.path("expected_max_fee_minor").canConvertToLong()
                || !b.path("expected_spec_digest").isTextual() || !b.path("provider").isTextual())
            return error(400, "invalid_request", "from_account_id, expected_max_fee_minor, expected_spec_digest and provider are required");
        return delegate(account, d -> d.fund(account, key, id, b.path("from_account_id").asLong(), b.path("expected_max_fee_minor").asLong(),
                b.path("expected_spec_digest").asText(), b.path("provider").asText()), 200);
    }

    @POST @Path("/delegation/tasks/{id}/refund")
    public Response delegationRefund(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, @PathParam("id") String id) {
        return delegate(account, d -> d.refund(account, key, id), 200);
    }

    private Response delegate(String account, java.util.function.Function<Delegation, Object> f, int okStatus) {
        if (account == null || account.isBlank()) return error(401, "unauthenticated", "sign in through the bank app");
        Delegation d = delegation();
        if (d == null) return error(503, "unavailable", "delegation is not enabled here");
        try {
            return Response.status(okStatus).entity(f.apply(d)).build();
        } catch (Delegation.Failed e) {
            return error(e.status, e.status == 404 ? "not_found" : e.status >= 500 ? "unavailable" : "refused", e.getMessage());
        } catch (CustomerBank.NotFound e) {
            return error(404, "not_found", e.getMessage());
        } catch (Fineract.Rejected e) {
            return error(400, "invalid_request", e.getMessage());
        } catch (Fineract.Insufficient e) {
            return error(422, "refused", e.getMessage());
        } catch (IllegalStateException e) {
            return error(503, "unavailable", "core banking is unavailable; try again");
        }
    }

    // ---- the phones that may pay from the customer's wallet account (ADR-016) -------------------------------------------

    public record NewDevice(String device_id, String public_key, String push_topic, java.util.List<String> key_proof) {}

    public record Said(String by, Boolean approve, String signature) {}

    @POST @Path("/wallet/devices") @Consumes(MediaType.APPLICATION_JSON)
    public Response addDevice(@HeaderParam("X-Difme-Account") String account, NewDevice d) {
        if (d == null || d.device_id() == null || d.public_key() == null) return error(400, "invalid_request", "device_id and public_key are required");
        var o = Delegation.JSON.createObjectNode().put("device_id", d.device_id()).put("public_key", d.public_key());
        if (d.push_topic() != null) o.put("push_topic", d.push_topic());
        if (d.key_proof() != null) o.set("key_proof", Delegation.JSON.valueToTree(d.key_proof()));
        return core(account, "POST", "", o.toString(), null);
    }

    /** A linked phone's signed yes or no to a further phone; core checks the signature. */
    @POST @Path("/wallet/devices/requests/{id}") @Consumes(MediaType.APPLICATION_JSON)
    public Response answerDevice(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id, Said s) {
        if (!id.matches("[0-9a-f-]{36}")) return error(404, "not_found", "no such request");
        if (s == null || s.by() == null || s.approve() == null || s.signature() == null) return error(400, "invalid_request", "by, approve and signature are required");
        return core(account, "POST", "/requests/" + id, Delegation.JSON.createObjectNode().put("by", s.by()).put("approve", s.approve()).put("signature", s.signature()).toString(), null);
    }

    @GET @Path("/wallet/devices")
    public Response devices(@HeaderParam("X-Difme-Account") String account) {
        return core(account, "GET", "", null, null);
    }

    @jakarta.ws.rs.DELETE @Path("/wallet/devices/{id}")
    public Response removeDevice(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        if (!id.matches("[A-Za-z0-9._-]{8,64}")) return error(404, "not_found", "no such phone");
        return core(account, "DELETE", "/" + id, null, null);
    }

    public record SetAside(Long amount_minor) {}

    /** Moves money from the wallet account into what this phone may spend offline. */
    @POST @Path("/wallet/devices/{id}/offline") @Consumes(MediaType.APPLICATION_JSON)
    public Response setAside(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, @PathParam("id") String id, SetAside s) {
        if (!id.matches("[A-Za-z0-9._-]{8,64}")) return error(404, "not_found", "no such phone");
        if (key == null || s == null || s.amount_minor() == null || s.amount_minor() <= 0) return error(400, "invalid_request", "an Idempotency-Key and amount_minor are required");
        return core(account, "POST", "/" + id + "/offline", Delegation.JSON.createObjectNode().put("amount_minor", s.amount_minor()).toString(), key);
    }

    /** Core's answer about the signed-in customer's phones; the customer comes from the gateway, never from the body. */
    private Response core(String account, String method, String path, String body, String key) {
        Response me = run(account, b -> b.self(account));
        if (me.getStatus() != 200) return me;
        Delegation.Reply r = mesh.call(method, coreUrl + "/internal/wallets/" + account + "/devices" + path, body, key);
        if (r.status() == 204) return Response.noContent().build();
        if (r.status() / 100 == 2) return Response.status(r.status()).entity(r.body()).build();
        return switch (r.status()) {
            case 400 -> error(400, "invalid_request", "not a phone's name and key");
            case 422 -> error(400, "invalid_request", "Idempotency-Key: a UUIDv7, a new one for each request");
            case 403 -> error(403, "forbidden", "this phone may not answer that");
            case 404 -> error(404, "not_found", path.startsWith("/requests/") ? "that request has ended" : "no such phone");
            case 409 -> error(409, "refused", key == null ? "your account can't take a phone now; ask the bank" : detail(r.body()));
            default -> {
                org.jboss.logging.Logger.getLogger(BankResource.class).errorf("the phones' service answered %s with %d: %.300s", method, r.status(), r.body());
                yield error(503, "unavailable", "payments are unavailable; try again");
            }
        };
    }

    // ---- the customer's cards (ADR-024) ------------------------------------------------------------------------------

    /** The cards on the customer's own accounts and credit lines, with where their notices are pushed. Card numbers never come here. */
    @GET @Path("/cards")
    public Response cards(@HeaderParam("X-Difme-Account") String account) {
        return cardsOf(account, cards -> Response.ok(Delegation.JSON.createObjectNode().set("cards", cards).toString()).header("cache-control", "no-store").build());
    }

    /** The customer has the card that was in the post: from now on it pays. */
    @POST @Path("/cards/{id}/activate")
    public Response activateCard(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        return onCard(account, id, "POST", "/activate", null);
    }

    /** Lost or stolen: it pays for nothing from now on. Opening it again, or a new card, is the bank staff's. */
    @POST @Path("/cards/{id}/block")
    public Response blockCard(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        return onCard(account, id, "PUT", "/status", "{\"status\":\"BLOCKED\"}");
    }

    private Response onCard(String account, String id, String method, String path, String body) {
        return cardsOf(account, cards -> {
            for (com.fasterxml.jackson.databind.JsonNode c : cards) {
                if (!c.path("id").asText().equals(id)) continue;
                Delegation.Reply r = mesh.call(method, issuerUrl + "/v1/cards/" + id + path, body, null);
                if (r.status() == 200) return Response.noContent().build();
                return r.status() == 400 ? error(409, "refused", "this card can't be changed any more; ask the bank") : issuerAway(method, r);
            }
            return error(404, "not_found", "no such card");
        });
    }

    /** What to do with the cards on the signed-in customer's accounts; the customer comes from the gateway alone. */
    private Response cardsOf(String account, java.util.function.Function<com.fasterxml.jackson.databind.node.ArrayNode, Response> then) {
        Response own = run(account, b -> b.accounts(account));
        if (own.getStatus() != 200) return own;
        var cards = Delegation.JSON.createArrayNode();
        var accounts = (CustomerBank.Accounts) own.getEntity();
        // a credit card is on a loan; loans and savings accounts are numbered apart, so the issuer is asked for each by its kind
        var from = new java.util.LinkedHashMap<String, Long>();
        for (CustomerBank.Loan l : accounts.loans()) from.put("/v1/loans/" + l.id() + "/cards", l.id());
        for (CustomerBank.Savings s : accounts.savings()) from.put("/v1/accounts/" + s.id() + "/cards", s.id());
        for (var a : from.entrySet()) {
            Delegation.Reply r = mesh.call("GET", issuerUrl + a.getKey(), null, null);
            try {
                if (r.status() != 200) return issuerAway("GET", r);
                for (com.fasterxml.jackson.databind.JsonNode c : Delegation.JSON.readTree(r.body()).path("cards")) {
                    var card = cards.addObject().put("product", a.getKey().startsWith("/v1/loans/") ? "CREDIT" : "DEBIT")
                            .put("id", c.path("id").asText()).put("account_id", a.getValue()).put("last4", c.path("last4").asText())
                            .put("expiry", c.path("expiry").asText()).put("status", c.path("status").asText()).put("delivery", c.path("delivery").asText(""))
                            .put("activation_due", c.path("activationDue").asBoolean()).put("replaced", c.path("replaced").asBoolean())
                            .put("push_topic", c.path("pushTopic").asText());
                    var line = c.path("credit");
                    if (!line.isObject()) continue;
                    var credit = card.putObject("credit").put("limit_minor", line.path("limitMinor").asLong()).put("left_minor", line.path("openToBuyMinor").asLong());
                    var bill = line.path("bill");
                    if (bill.isObject()) credit.putObject("bill").put("amount_minor", bill.path("amountMinor").asLong())
                            .put("minimum_due_minor", bill.path("minimumDueMinor").asLong()).put("due_on", bill.path("dueDate").asText());
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return issuerAway("GET", r);
            }
        }
        return then.apply(cards);
    }

    private static Response issuerAway(String method, Delegation.Reply r) {
        org.jboss.logging.Logger.getLogger(BankResource.class).errorf("the card issuer answered %s with %d", method, r.status());
        return error(503, "unavailable", "your cards are unavailable; try again");
    }

    /** Why core set nothing aside, in its words. */
    private static String detail(String problem) {
        try {
            return Delegation.JSON.readTree(problem).path("detail").asText("the amount can't be set aside");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "the amount can't be set aside";
        }
    }

    @GET @Path("/me")
    public Response me(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> b.me(account));
    }

    @GET @Path("/accounts")
    public Response accounts(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> b.accounts(account));
    }

    @GET @Path("/accounts/{id}/transactions")
    public Response transactions(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        return run(account, b -> b.transactions(account, id(id)));
    }

    @GET @Path("/payees")
    public Response payees(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> Map.of("payees", b.payees(account)));
    }

    @POST @Path("/payees") @Consumes(MediaType.APPLICATION_JSON)
    public Response addPayee(@HeaderParam("X-Difme-Account") String account, NewPayee p) {
        if (p == null || p.limit_minor() == null) return error(400, "invalid_request", "label, account and limit_minor are required");
        Response r = run(account, b -> b.addPayee(account, p.label(), p.account(), p.limit_minor()));
        return r.getStatus() == 200 ? Response.status(201).entity(r.getEntity()).build() : r;
    }

    @POST @Path("/transfers") @Consumes(MediaType.APPLICATION_JSON)
    public Response transfer(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, NewTransfer t) {
        if (t == null || t.from_account_id() == null || t.payee_id() == null || t.amount_minor() == null)
            return error(400, "invalid_request", "from_account_id, payee_id and amount_minor are required");
        return run(account, b -> b.transfer(account, key, t.from_account_id(), t.payee_id(), t.amount_minor(), t.note()));
    }

    private static long id(String s) {
        if (s == null || !s.matches("[0-9]{1,18}")) throw new CustomerBank.NotFound("no such account");
        return Long.parseLong(s);
    }

    Response run(String account, java.util.function.Function<CustomerBank, Object> f) {
        if (account == null || account.isBlank()) return error(401, "unauthenticated", "sign in through the bank app");
        CustomerBank b = bank();
        if (b == null) return error(503, "unavailable", "core banking is not configured");
        try {
            return Response.ok(f.apply(b)).build();
        } catch (CustomerBank.NotFound e) {
            return error(404, "not_found", e.getMessage());
        } catch (CustomerBank.Invalid | Fineract.Rejected e) {
            return error(400, "invalid_request", e.getMessage());
        } catch (CustomerBank.Refused | Fineract.Insufficient e) {
            return error(422, "refused", e.getMessage());
        } catch (IllegalStateException e) {
            return error(503, "unavailable", "core banking is unavailable; try again");
        }
    }

    static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(Map.of("error", code, "message", message)).build();
    }

}
