package dev.difme.openfinance.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.fapi.OAuthError;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Ids;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * What an agent does with a live grant, and the customer's say in it. The rail enforces the limits; this class enforces
 * what the grant covers. Nothing here can settle a payment the rail holds: only the customer's confirmation does.
 */
public final class Actions {
    static final long HOLD = 600;
    /** The verbs that may run without a prompt, and only in autonomous mode: they move no money and change no owner's data. */
    static final Set<String> UNPROMPTED = Set.of("raise_dispute", "stop_cheque");
    static final Set<String> VERBS = Set.of("open_deposit", "close_deposit", "update_nominee", "raise_dispute", "stop_cheque", "update_contact");

    /** Recorded at the bank, but no cheque clearing here would present the cheque. */
    static final Set<String> SIMULATED = Set.of("stop_cheque");
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(Actions.class);

    private final Store store;
    private final Grants grants;
    private final Schemas schemas;
    private final Ports.Accounts accounts;
    private final Ports.Bank bank;
    private final A2AMandateRail rail;
    private final LongSupplier now;

    public Actions(Store store, Grants grants, Schemas schemas, Ports.Accounts accounts, Ports.Bank bank, A2AMandateRail rail, LongSupplier now) {
        this.store = store;
        this.grants = grants;
        this.schemas = schemas;
        this.accounts = accounts;
        this.bank = bank;
        this.rail = rail;
        this.now = now;
    }

    /** An answer to an agent: 201 done, 202 waiting for the customer, 422 refused. */
    public record Done(int status, ObjectNode body) {}

    // -------------------------------------------------------------------------------------------------- reading

    private void needsRead(Store.Grant g, String datatype) {
        for (JsonNode d : g.details())
            if (d.path("type").asText().equals("account_read"))
                for (JsonNode t : d.path("datatypes")) if (t.asText().equals(datatype)) return;
        throw OAuthError.scope("the grant does not cover reading " + datatype);
    }

    public ObjectNode balances(Store.Grant g) {
        needsRead(g, "balances");
        ObjectNode out = Jwk.JSON.createObjectNode();
        out.set("balances", accounts.balances(g.account()));
        store.audit(g, "agent", "read_balances", null, "OK", now.getAsLong());
        return out;
    }

    public ObjectNode transactions(Store.Grant g, String accountRef) {
        needsRead(g, "transactions");
        JsonNode t = accounts.transactions(g.account(), accountRef);
        if (t == null) throw new Ports.Refused(404, "no such account");
        store.audit(g, "agent", "read_transactions", null, "OK", now.getAsLong());
        ObjectNode out = Jwk.JSON.createObjectNode().put("account_ref", accountRef);
        out.set("transactions", t);
        return out;
    }

    // -------------------------------------------------------------------------------------------------- payments

    private static void needsWrite(Store.Grant g) {
        if (!g.write()) throw OAuthError.scope("this grant only reads; a write needs a grant the customer approves for it");
    }

    /** Each live mandate of the grant with what may still be asked for: never the account's balance. */
    public ObjectNode mandates(Store.Grant g) {
        needsWrite(g);
        ObjectNode out = Jwk.JSON.createObjectNode();
        ArrayNode l = out.putArray("mandates");
        for (String id : store.mandates(g.id())) {
            A2AMandateRail.Mandate m = rail.get(id);
            if (m == null) continue;
            A2AMandateRail.Headroom h = rail.headroom(id);
            l.addObject().put("mandate_id", id).put("state", h.state().name()).put("mode", lower(m.terms().mode())).put("rail", lower(m.terms().kind()))
                    .put("payee", m.terms().payee()).put("category", m.terms().category()).put("currency", m.terms().currency())
                    .put("next_payment_minor", h.nextPaymentMinor()).put("period_minor", h.periodMinor()).put("total_minor", h.totalMinor())
                    .put("not_after", m.terms().notAfterS()).put("simulated", h.simulated());
        }
        return out;
    }

    private static String lower(Enum<?> e) { return e.name().toLowerCase(java.util.Locale.ROOT); }

    /** The id an Idempotency-Key names within a grant: the same key with the same body is the same action, whatever happened since. */
    private record Named(String ref, boolean fresh) {}

    private Named name(Connection c, Store.Grant g, String key, JsonNode body, String mandate) throws SQLException {
        String hash = Grants.jcs(body), ref = Ids.uuid7();
        boolean fresh = Store.run(c, "INSERT INTO of_idem (grant_id, idem_key, body_hash, ref, mandate, at) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                g.id(), key, hash, ref, mandate, now.getAsLong()) == 1;
        if (fresh) return new Named(ref, true);
        String[] had = Store.one(c, r -> new String[] {r.getString(1), r.getString(2)},
                "SELECT body_hash, ref FROM of_idem WHERE grant_id = ? AND idem_key = ?", g.id(), key);
        if (!had[0].equals(hash)) throw new Ports.Refused(409, "this Idempotency-Key was used for something else");
        return new Named(had[1], false);
    }

    private static void key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{8,128}")) throw OAuthError.request("Idempotency-Key: 8 to 128 of A-Z a-z 0-9 . _ : -");
    }

    private static final Set<String> PAYMENT = Set.of("mandate_id", "amount_minor", "payee", "category");

    public Done pay(Store.Grant g, String key, String jkt, JsonNode b) {
        needsWrite(g);
        key(key);
        for (var it = b.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!PAYMENT.contains(f)) throw OAuthError.request("unknown member " + (f.matches("[a-z_]{1,40}") ? f : "in the body"));
        }
        String mandate = b.path("mandate_id").asText(""), payee = b.path("payee").asText(""), category = b.path("category").asText("");
        JsonNode amount = b.path("amount_minor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() < 1) throw OAuthError.request("amount_minor: a positive integer");
        if (!payee.matches("[A-Za-z0-9][A-Za-z0-9:._@-]{0,127}") || payee.matches("(.*[^0-9])?[0-9]{12}([^0-9].*)?")) throw OAuthError.request("payee: an opaque payee reference");
        if (!category.matches("[a-z0-9_]{1,40}")) throw OAuthError.request("category: 1 to 40 of a-z 0-9 _");
        if (!store.mandates(g.id()).contains(mandate)) throw new Ports.Refused(404, "no such live mandate in this grant");
        Named n = store.db.tx(c -> name(c, g, key, b, mandate));
        A2AMandateRail.Instruction i = rail.instruct(new A2AMandateRail.Order(n.ref(), mandate, amount.asLong(), payee, category, g.clientId(), "dpop:" + jkt));
        if (n.fresh()) store.audit(g, "agent", "pay", n.ref(), outcome(i), now.getAsLong());
        return payment(i);
    }

    /** An assistant's payment for one basket or one bill at the commerce engine; its payee is its key, so each is paid once. */
    public Done payEngine(Store.Grant g, String payee, long amount, String currency) {
        if (!payee.matches("(basket|bill):[A-Za-z0-9_-]{8,64}")) throw OAuthError.request("payee: basket:<id> or bill:<id>");
        List<String> m = store.mandates(g.id());
        if (m.isEmpty()) throw new Ports.Refused(409, "the permission has no live mandate");
        if (!g.details().path(0).path("currency").asText().equals(currency)) throw new Ports.Refused(422, "the permission is in another currency");
        return pay(g, payee, Grants.ASSISTANT, Jwk.JSON.createObjectNode().put("mandate_id", m.get(0)).put("amount_minor", amount).put("payee", payee).put("category", "shopping"));
    }

    /** The payment an assistant's session asked for under a basket's or a bill's payee; the engine looks here when an answer was lost. */
    public ObjectNode enginePayment(String session, String payee) {
        record Asked(String grant, String ref, String mandate) {}
        List<Asked> l = store.db.tx(c -> Store.all(c, r -> new Asked(r.getString(1), r.getString(2), r.getString(3)), "SELECT grant_id, ref, mandate FROM of_idem WHERE idem_key = ?", payee));
        for (Asked a : l)
            if (a.mandate() != null && Grants.session(store.grant(a.grant())).equals(session))
                return Jwk.JSON.createObjectNode().put("mandate_id", a.mandate()).put("payment_id", a.ref());
        throw new Ports.Refused(404, "no payment for this payee");
    }

    private static String outcome(A2AMandateRail.Instruction i) { return i.outcome() + (i.limit() == null ? "" : ":" + i.limit()); }

    private static Done payment(A2AMandateRail.Instruction i) {
        ObjectNode o = Jwk.JSON.createObjectNode().put("payment_id", i.order().instructionId()).put("mandate_id", i.order().mandateId())
                .put("amount_minor", i.order().amountMinor()).put("payee", i.order().payee()).put("state", i.outcome().name()).put("simulated", i.simulated());
        if (i.limit() != null) o.put("limit", i.limit());
        if (i.holdUntilS() != null) o.put("hold_until", i.holdUntilS());
        return new Done(switch (i.outcome()) { case SETTLED -> 201; case HELD -> 202; case REFUSED -> 422; }, o);
    }

    public ObjectNode paymentState(Store.Grant g, String id) {
        needsWrite(g);
        String mandate = store.db.tx(c -> Store.one(c, r -> r.getString(1), "SELECT mandate FROM of_idem WHERE ref = ? AND grant_id = ?", id, g.id()));
        if (mandate != null)
            for (A2AMandateRail.Instruction i : rail.instructions(mandate)) if (i.order().instructionId().equals(id)) return payment(i).body();
        throw new Ports.Refused(404, "no such payment in this grant");
    }

    // -------------------------------------------------------------------------------------------------- services

    /** The strictest mode among the grant's details that name the verb; null when none does. */
    private static String mode(Store.Grant g, String verb) {
        List<String> order = List.of("authorised", "user_consented", "autonomous");
        int best = order.size();
        for (JsonNode d : g.details()) {
            if (!d.path("type").asText().equals("service_initiation")) continue;
            for (JsonNode v : d.path("verbs")) if (v.asText().equals(verb)) best = Math.min(best, order.indexOf(d.path("mode").asText()));
        }
        return best == order.size() ? null : order.get(best);
    }

    /**
     * Starts a service request. The customer signed the verb, not this request's particulars, so only an autonomous grant
     * runs one unprompted, and only for a verb in {@link #UNPROMPTED}. What may run goes to the bank at once.
     */
    public Done service(Store.Grant g, String key, String verb, JsonNode b) {
        needsWrite(g);
        key(key);
        if (!VERBS.contains(verb)) throw new Ports.Refused(404, "no such service");
        String mode = mode(g, verb);
        if (mode == null) throw OAuthError.scope("the grant does not cover " + verb);
        List<String> errors = schemas.validate(Schemas.BASE + "difme.service." + verb.replace('_', '-') + ".v1.json", b);
        if (!errors.isEmpty()) throw OAuthError.request(String.join("; ", errors.subList(0, Math.min(3, errors.size()))));
        boolean run = mode.equals("autonomous") && UNPROMPTED.contains(verb);
        ObjectNode named = Jwk.JSON.createObjectNode().put("verb", verb);
        named.set("body", b);
        long t = now.getAsLong();
        Store.Service s = store.db.tx(c -> {
            Store.Grant live = Store.lockGrant(c, g.id());
            if (!live.live(t) || live.version() != g.version()) throw OAuthError.token("the grant has ended or changed");
            Named n = name(c, g, key, named, null);
            if (n.fresh()) {
                Store.run(c, "INSERT INTO of_service (id, grant_id, verb, body, state, hold_until, at) VALUES (?,?,?,?,?,CAST(? AS BIGINT),?)",
                        n.ref(), g.id(), verb, b.toString(), run ? "ACCEPTED" : "HELD", run ? null : t + HOLD, t);
                Store.audit(c, g, "agent", verb, n.ref(), run ? "ACCEPTED" : "HELD", t);
            }
            return Store.lockService(c, n.ref());
        });
        s = send(s);
        return new Done(switch (state(s)) { case "DONE" -> 201; case "HELD", "ACCEPTED" -> 202; default -> 422; }, view(s));
    }

    /**
     * Takes an accepted request to the bank and keeps the answer. Without one it stays accepted and {@link #sendWaiting}
     * asks again: the bank knows the request by its id. Ending the grant meanwhile doesn't call it back, since the bank may
     * have begun, and what matters was confirmed by the customer for this request alone.
     */
    private Store.Service send(Store.Service s) {
        if (!s.state().equals("ACCEPTED")) return s;
        Ports.Answer a;
        try {
            a = bank.carryOut(store.grant(s.grantId()).account(), s.id(), s.verb(), s.body(), s.grantId(), s.confirmation());
        } catch (Ports.Unavailable e) {
            LOG.warnf("service request %s waits for the bank: %s", s.id(), e.getMessage());
            return s;
        }
        String state = a.done() ? "DONE" : "REFUSED";
        ObjectNode answer = Jwk.JSON.createObjectNode();
        if (a.done()) answer.set("result", a.result()); else answer.put("reason", a.reason());
        return store.db.tx(c -> {
            if (Store.run(c, "UPDATE of_service SET state = ?, answer = ? WHERE id = ? AND state = 'ACCEPTED'", state, answer.toString(), s.id()) == 1)
                Store.audit(c, Store.lockGrant(c, s.grantId()), "bank", s.verb(), s.id(), state, now.getAsLong());
            return Store.lockService(c, s.id());
        });
    }

    /** Asks the bank again for every request it has not answered (the sweep). */
    public void sendWaiting() { store.accepted(50).forEach(this::send); }

    private String state(Store.Service s) { return s.state().equals("HELD") && now.getAsLong() >= s.holdUntil() ? "REFUSED" : s.state(); }

    private ObjectNode view(Store.Service s) {
        ObjectNode o = Jwk.JSON.createObjectNode().put("service_id", s.id()).put("verb", s.verb()).put("state", state(s))
                .put("simulated", SIMULATED.contains(s.verb()));
        if (state(s).equals("HELD")) o.put("hold_until", s.holdUntil());
        if (s.answer() != null) o.setAll((ObjectNode) s.answer());
        return o;
    }

    public ObjectNode serviceState(Store.Grant g, String id) {
        needsWrite(g);
        Store.Service s = store.service(id);
        if (s == null || !s.grantId().equals(g.id())) throw new Ports.Refused(404, "no such service request in this grant");
        return view(s);
    }

    // -------------------------------------------------------------------------------------------------- the customer

    /** One waiting action. {@code statement} is what the customer reads; {@code digest}, its JCS SHA-256, is what they sign. */
    public record Hold(String action, String id, Store.Grant grant, ObjectNode statement, String digest) {}

    public List<Hold> holds(String customer) {
        List<Hold> out = new ArrayList<>();
        long t = now.getAsLong();
        for (Store.Grant g : store.grants(customer)) {
            if (!g.live(t) || !g.write()) continue;
            String name = store.client(g.clientId()).name();
            for (String id : store.mandates(g.id())) {
                String currency = null;
                for (A2AMandateRail.Instruction i : rail.instructions(id)) {
                    if (i.outcome() != A2AMandateRail.Outcome.HELD) continue;
                    if (currency == null) currency = rail.get(id).terms().currency();
                    ObjectNode s = statement("payment", i.order().instructionId(), g, name, i.holdUntilS()).put("mandate_id", id)
                            .put("amount_minor", i.order().amountMinor()).put("currency", currency).put("payee", i.order().payee()).put("category", i.order().category());
                    out.add(new Hold("instruct", i.order().instructionId(), g, s, Grants.jcs(s)));
                }
            }
            for (Store.Service v : store.services(g.id())) {
                if (!state(v).equals("HELD")) continue;
                ObjectNode s = statement("service", v.id(), g, name, v.holdUntil()).put("verb", v.verb());
                s.set("request", v.body());
                out.add(new Hold("service", v.id(), g, s, Grants.jcs(s)));
            }
        }
        return out;
    }

    private static ObjectNode statement(String kind, String id, Store.Grant g, String client, Long until) {
        return Jwk.JSON.createObjectNode().put("kind", kind).put("hold_id", id).put("grant_id", g.id()).put("client_id", g.clientId())
                .put("client_name", client).put("expires_at", until);
    }

    /** The customer's answer. An approval needs their trusted surface; a refusal only their session, as it can do no harm. */
    public ObjectNode decide(String customer, String id, boolean approve, JsonNode holderJwk, String eventJws, String deviceEat) {
        Hold h = holds(customer).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow(() -> new Ports.Refused(404, "nothing is waiting under this id"));
        String confirmation = approve ? grants.confirm(h.action(), id, h.digest(), customer, holderJwk, eventJws, deviceEat).jti() : null;
        long t = now.getAsLong();
        if (h.action().equals("instruct")) {
            A2AMandateRail.Instruction i = rail.decide(h.statement().path("mandate_id").asText(), id, approve);
            store.audit(h.grant(), "customer", approve ? "confirm_payment" : "decline_payment", id, outcome(i), t);
            return payment(i).body();
        }
        return view(send(store.db.tx(c -> {
            Store.Grant g = Store.lockGrant(c, h.grant().id());
            Store.Service s = Store.lockService(c, id);
            if (!g.live(t) || !state(s).equals("HELD")) throw new Ports.Refused(409, "no longer waiting");
            Store.run(c, "UPDATE of_service SET state = ?, hold_until = NULL, confirmation = ? WHERE id = ?", approve ? "ACCEPTED" : "REFUSED", confirmation, id);
            Store.audit(c, g, "customer", approve ? "confirm_service" : "decline_service", id, approve ? "ACCEPTED" : "REFUSED", t);
            return Store.lockService(c, id);
        })));
    }

    public ObjectNode permissions(String customer) {
        ObjectNode out = Jwk.JSON.createObjectNode();
        ArrayNode l = out.putArray("permissions");
        long t = now.getAsLong();
        for (Store.Grant g : store.grants(customer)) {
            ObjectNode o = l.addObject().put("grant_id", g.id()).put("client_id", g.clientId()).put("client_name", store.client(g.clientId()).name())
                    .put("level", g.level()).put("state", g.state().equals("ACTIVE") && !g.live(t) ? "EXPIRED" : g.state()).put("version", g.version())
                    .put("created_at", g.createdAt()).put("updated_at", g.updatedAt()).put("expires_at", g.exp());
            o.set("authorization_details", g.details());
            if (g.live(t) && g.write()) o.set("mandates", mandates(g).get("mandates"));
        }
        return out;
    }
}
