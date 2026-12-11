package dev.difme.vc.mandate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.delegation.DelegationChain;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.status.StatusList;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.EatAppraiser;
import dev.difme.vc.surface.SurfaceEvents;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The refusals mirror the mutants of DelegatedMandateLifecycle.tla (specs/tla/mutants.sh): each guard removed there lets
 * TLC find a violation; here the same guard refuses the request.
 */
class MandatesTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String PURCHASE = Schemas.BASE + "difme.action.purchase.v1.json";
    static int dbSeq;

    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final AtomicBoolean eatAffirms = new AtomicBoolean(true);
    final TestKeys.Key human = TestKeys.es256(), agent = TestKeys.es256();
    Db db;
    Mandates mandates;
    int nextIdx = 1;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:mandates" + (++dbSeq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2);
        EatAppraiser fake = (device, eat, nonce, bin) -> new EatAppraiser.Appraisal(eatAffirms.get(), eatAffirms.get() ? List.of() : List.of("signature"));
        mandates = new Mandates(db, new Schemas(), new SurfaceEvents(fake, 300), now::get,
                new Mandates.Config("did:web:vc.difme.local", "https://vc.difme.local", 1, 1024, 60));
    }

    @AfterEach
    void tearDown() { db.close(); }

    // ------------------------------------------------------------------------------------------------------ builders

    ObjectNode open(String id, long maxOrder, long cap, boolean esign) {
        ObjectNode m = M.createObjectNode().put("type", "difme.mandate.open.v1").put("mandate_id", id)
                .put("iss", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:" + Jwk.thumbprint(human.jwk()));
        ObjectNode p = m.putObject("principals");
        p.putObject("human").<ObjectNode>set("holder_jwk", human.jwk()).put("foundational_vc_digest", B64.sha256b64("vc"));
        p.putObject("agent").put("workload", "spiffe://difme.local/ns/agents/sa/shop-agent").set("agent_jwk", agent.jwk());
        p.put("platform", "did:web:vc.difme.local");
        m.putObject("cnf").set("jwk", agent.jwk());
        m.put("max_delegation_depth", 1).put("action_schema", PURCHASE);
        m.putObject("policy_constraints").put("currency", "INR").put("max_order_minor", maxOrder).put("cap_minor", cap)
                .putArray("allowed_counterparties").add("m-smoke");
        m.putObject("disclosure_hashes").put("tnc", B64.sha256b64("tnc"));
        var st = m.putArray("step_up_triggers");
        if (esign) st.add("esign");
        m.put("iat", now.get()).put("exp", now.get() + 86400);
        m.putObject("status").putObject("status_list").put("idx", nextIdx++).put("uri", "https://vc.difme.local/status/1");
        return m;
    }

    String sign(ObjectNode payload, TestKeys.Key k) {
        return Jws.sign(M.createObjectNode().put("typ", "mandate+jwt"), payload, k.signer());
    }

    String[] surface(TestKeys.Key k, String action, String id, String digest) {
        byte[] eat = ("eat-" + Math.random()).getBytes();
        ObjectNode e = M.createObjectNode().put("jti", B64.enc(java.util.UUID.randomUUID().toString())).put("action", action)
                .put("mandate_id", id).put("iat", now.get()).put("device_id", "dev-1").put("eat_nonce", B64.enc("nonce"))
                .put("eat_digest", B64.enc(B64.sha256(eat))).put("binary_sha256", "ab");
        if (digest != null) e.put("digest", digest);
        return new String[] {Jws.sign(M.createObjectNode().put("typ", SurfaceEvents.TYP), e, k.signer()), B64.enc(eat)};
    }

    Mandates.View register(ObjectNode m) {
        String[] ev = surface(human, "register", m.path("mandate_id").asText(), B64.enc(Mandates.jcsHash(m)));
        return mandates.register(sign(m, human), ev[0], ev[1]);
    }

    ObjectNode closed(ObjectNode open, long amount, String nonce) {
        ObjectNode c = M.createObjectNode().put("type", "difme.mandate.closed.v1").put("mandate_id", Mandates.uuid7())
                .put("open_mandate_id", open.path("mandate_id").asText()).put("open_mandate_digest", B64.enc(Mandates.jcsHash(open)))
                .put("nonce", nonce).put("amount_minor", amount).put("currency", "INR").put("counterparty", "m-smoke").put("iat", now.get());
        c.putObject("action").put("kind", "purchase").put("item_ref", "sku:coffee").put("quantity", 1);
        c.putObject("document_hashes").put("cart", B64.sha256b64("cart"));
        return c;
    }

    // --------------------------------------------------------------------------------------------------------- tests

    @Test
    void registerThenCloseWithinBoundsReservesTheAmount() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        Mandates.View v = register(o);
        assertEquals("registered", v.state());
        Mandates.Check c = mandates.check(o.path("mandate_id").asText(), sign(closed(o, 40_000, "nonce-000000000001"), agent), null);
        assertTrue(c.allowed(), c.reasons().toString());
        assertEquals(60_000L, c.remaining_minor());
        assertEquals(40_000L, mandates.get(o.path("mandate_id").asText()).spent_minor());
    }

    @Test
    void noCapOverflow() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        assertTrue(mandates.check(id, sign(closed(o, 50_000, "nonce-000000000001"), agent), null).allowed());
        assertTrue(mandates.check(id, sign(closed(o, 40_000, "nonce-000000000002"), agent), null).allowed());
        Mandates.Check over = mandates.check(id, sign(closed(o, 20_000, "nonce-000000000003"), agent), null);
        assertEquals(List.of("over_cumulative_cap"), over.reasons());
        assertEquals(List.of("over_order_cap"), mandates.check(id, sign(closed(o, 50_001, "nonce-000000000004"), agent), null).reasons().subList(0, 1));
        assertEquals(90_000L, mandates.get(id).spent_minor());
    }

    @Test
    void aFailedPaymentGivesTheReservationBackOnce() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        ObjectNode first = closed(o, 50_000, "nonce-000000000001");
        assertTrue(mandates.check(id, sign(first, agent), null).allowed());
        assertTrue(mandates.check(id, sign(closed(o, 50_000, "nonce-000000000002"), agent), null).allowed());
        assertEquals(List.of("over_cumulative_cap"), mandates.check(id, sign(closed(o, 1_000, "nonce-000000000003"), agent), null).reasons());
        Mandates.Release r = mandates.release(id, first.path("mandate_id").asText(), "payment_failed");
        assertEquals(50_000L, r.releasedMinor());
        assertFalse(r.alreadyReleased());
        assertEquals(50_000L, r.remainingMinor());
        Mandates.Release again = mandates.release(id, first.path("mandate_id").asText(), "payment_failed");
        assertTrue(again.alreadyReleased());
        assertEquals(50_000L, mandates.get(id).spent_minor());
        // the released closed mandate stays spent: its nonce cannot be presented again
        assertEquals(List.of("nonce_reused"), mandates.check(id, sign(first, agent), null).reasons());
        assertTrue(mandates.check(id, sign(closed(o, 40_000, "nonce-000000000004"), agent), null).allowed());
        Mandates.Problem none = assertThrows(Mandates.Problem.class, () -> mandates.release(id, Mandates.uuid7(), "payment_failed"));
        assertEquals(404, none.status);
    }

    @Test
    void nonceIsSpentOnce() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000001"), agent), null).allowed());
        assertEquals(List.of("nonce_reused"), mandates.check(id, sign(closed(o, 1_000, "nonce-000000000001"), agent), null).reasons());
        assertEquals(1_000L, mandates.get(id).spent_minor());
    }

    @Test
    void noExecutionAfterRevocation() throws Exception {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        Mandates.View v = register(o);
        String[] ev = surface(human, "revoke", id, null);
        assertEquals("revoked", mandates.revoke(id, ev[0], ev[1]).state());
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000001"), agent), null).reasons().contains("revoked"));
        assertEquals(StatusList.INVALID, mandates.statusList(1).get(v.status_idx()));
        assertEquals(StatusList.VALID, mandates.statusList(1).get(v.status_idx() + 1));
        // the kill switch went to the outbox for mandates.status.v1
        assertEquals(List.of("registered", "kill_switch"), db.tx(c -> {
            java.util.List<String> out = new java.util.ArrayList<>();
            try (ResultSet r = c.createStatement().executeQuery("SELECT payload FROM vc_outbox ORDER BY id")) {
                while (r.next()) out.add(M.readTree(r.getString(1)).path("reason").asText());
            } catch (java.io.IOException e) { throw new IllegalStateException(e); }
            return out;
        }));
    }

    @Test
    void onlyTheHumanOnTheTrustedSurfaceActs() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        String digest = B64.enc(Mandates.jcsHash(o));
        // the agent signs the open mandate itself: refused
        String[] ev = surface(human, "register", id, digest);
        assertEquals(422, assertThrows(Mandates.Problem.class, () -> mandates.register(sign(o, agent), ev[0], ev[1])).status);
        // a surface event signed by the agent key: refused
        String[] agentEv = surface(agent, "register", id, digest);
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.register(sign(o, human), agentEv[0], agentEv[1])).status);
        // an event for something else than what was signed: refused
        String[] other = surface(human, "register", id, B64.sha256b64("other"));
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.register(sign(o, human), other[0], other[1])).status);
        // a device whose EAT doesn't appraise: refused
        eatAffirms.set(false);
        String[] bad = surface(human, "register", id, digest);
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.register(sign(o, human), bad[0], bad[1])).status);
        eatAffirms.set(true);
        // a surface event used twice: refused the second time
        String[] once = surface(human, "register", id, digest);
        mandates.register(sign(o, human), once[0], once[1]);
        ObjectNode o2 = open(Mandates.uuid7(), 1, 1, false);
        String[] rev = surface(human, "revoke", id, null);
        mandates.revoke(id, rev[0], rev[1]);
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.revoke(id, rev[0], rev[1])).status);
        // and a revoke by the agent: refused
        register(o2);
        String[] agentRevoke = surface(agent, "revoke", o2.path("mandate_id").asText(), null);
        assertEquals(403, assertThrows(Mandates.Problem.class,
                () -> mandates.revoke(o2.path("mandate_id").asText(), agentRevoke[0], agentRevoke[1])).status);
    }

    @Test
    void eSignStepUpGatesExecution() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, true);
        String id = o.path("mandate_id").asText();
        register(o);
        assertEquals(List.of("not_signed"), mandates.check(id, sign(closed(o, 1_000, "nonce-000000000001"), agent), null).reasons());
        mandates.markSigned(id, Mandates.uuid7());
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000002"), agent), null).allowed());
    }

    @Test
    void boundedDelegationChain() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        TestKeys.Key sub = TestKeys.es256(), subsub = TestKeys.es256();
        String l1 = DelegationChain.link(id, sub.jwk(), now.get() + 600, 10_000L, agent.signer());
        // one link (max_delegation_depth 1), narrowed to 10 000 per order
        assertTrue(mandates.check(id, sign(closed(o, 9_000, "nonce-000000000001"), sub), List.of(l1)).allowed());
        assertEquals(List.of("over_order_cap"), mandates.check(id, sign(closed(o, 11_000, "nonce-000000000002"), sub), List.of(l1)).reasons());
        // two links: too deep
        String l2 = DelegationChain.link(id, subsub.jwk(), now.get() + 600, null, sub.signer());
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000003"), subsub), List.of(l1, l2)).reasons().contains("chain_too_deep"));
        // the sub-agent without its link, or a link the agent never signed: bad signature
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000004"), sub), null).reasons().contains("bad_signature"));
        String forged = DelegationChain.link(id, sub.jwk(), now.get() + 600, null, sub.signer());
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000005"), sub), List.of(forged)).reasons().contains("bad_signature"));
        // a link cannot widen the per-order limit
        String wide = DelegationChain.link(id, sub.jwk(), now.get() + 600, 60_000L, agent.signer());
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000006"), sub), List.of(wide)).reasons().contains("bad_signature"));
    }

    @Test
    void closedMandateMustMatchItsOpenMandate() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        ObjectNode c = closed(o, 1_000, "nonce-000000000001");
        c.put("counterparty", "m-other");
        assertEquals(List.of("counterparty_not_allowed"), mandates.check(id, sign(c, agent), null).reasons());
        ObjectNode d = closed(o, 1_000, "nonce-000000000002");
        d.put("open_mandate_digest", B64.sha256b64("x"));
        assertEquals(List.of("other_mandate"), mandates.check(id, sign(d, agent), null).reasons());
        ObjectNode a = closed(o, 1_000, "nonce-000000000003");
        ((ObjectNode) a.path("action")).put("quantity", 0);
        assertEquals(List.of("action_schema"), mandates.check(id, sign(a, agent), null).reasons());
        ObjectNode aadhaar = closed(o, 1_000, "nonce-000000000004");
        ((ObjectNode) aadhaar.path("action")).put("note", "2345 6789 0123");
        assertEquals(List.of("malformed"), mandates.check(id, sign(aadhaar, agent), null).reasons());
        now.addAndGet(86_401);
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000005"), agent), null).reasons().contains("expired"));
        assertEquals("expired", mandates.get(id).state());
    }

    @Test
    void registrationRules() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        register(o);
        assertEquals(409, assertThrows(Mandates.Problem.class, () -> register(o)).status);
        ObjectNode sameIdx = open(Mandates.uuid7(), 1, 1, false);
        ((ObjectNode) sameIdx.path("status").path("status_list")).put("idx", o.path("status").path("status_list").path("idx").asInt());
        assertEquals(422, assertThrows(Mandates.Problem.class, () -> register(sameIdx)).status);
        ObjectNode otherPlatform = open(Mandates.uuid7(), 1, 1, false);
        ((ObjectNode) otherPlatform.path("principals")).put("platform", "did:web:evil.example");
        assertEquals(422, assertThrows(Mandates.Problem.class, () -> register(otherPlatform)).status);
        ObjectNode selfAgent = open(Mandates.uuid7(), 1, 1, false);
        ((ObjectNode) selfAgent.path("cnf")).set("jwk", human.jwk());
        ((ObjectNode) selfAgent.path("principals").path("agent")).set("agent_jwk", human.jwk());
        assertEquals(422, assertThrows(Mandates.Problem.class, () -> register(selfAgent)).status);
        ObjectNode unknownAction = open(Mandates.uuid7(), 1, 1, false);
        unknownAction.put("action_schema", Schemas.BASE + "nope.v1.json");
        assertEquals(422, assertThrows(Mandates.Problem.class, () -> register(unknownAction)).status);
        assertFalse(mandates.get(o.path("mandate_id").asText()).state().isEmpty());
    }
}
