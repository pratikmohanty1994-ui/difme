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
class MandatesTest extends MandateFixture {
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

    String proof(TestKeys.Key k, String typ, String aud, long iat) {
        ObjectNode h = M.createObjectNode().put("typ", typ);
        h.set("jwk", k.jwk());
        return Jws.sign(h, M.createObjectNode().put("aud", aud).put("iat", iat), k.signer());
    }

    @Test
    void aHolderListsTheirOwnMandatesAndNobodyElses() {
        String here = "https://vc.difme.local";
        ObjectNode first = open(Mandates.uuid7(), 50_000, 100_000, false), second = open(Mandates.uuid7(), 10_000, 20_000, true);
        register(first);
        now.addAndGet(5);
        register(second);
        mandates.check(first.path("mandate_id").asText(), sign(closed(first, 40_000, "nonce-000000000001"), agent), null);
        Mandates.HeldList l = mandates.held(proof(human, "mandate-list+jwt", here, now.get()));
        assertEquals(List.of(second.path("mandate_id").asText(), first.path("mandate_id").asText()), l.mandates().stream().map(Mandates.Held::mandate_id).toList());
        assertFalse(l.more());
        Mandates.Held h = l.mandates().get(1);
        assertEquals("registered", h.state());
        assertEquals(40_000L, h.spent_minor());
        assertEquals(100_000L, h.cap_minor());
        assertEquals(first.path("principals").path("agent").path("workload").asText(), h.agent());
        assertEquals(List.of("esign"), l.mandates().get(0).step_ups());
        now.addAndGet(86_400);
        assertEquals("expired", mandates.held(proof(human, "mandate-list+jwt", here, now.get())).mandates().get(1).state());
        // the agent holds a key too, but gave nothing; and a proof works only here, now, and for this
        assertTrue(mandates.held(proof(agent, "mandate-list+jwt", here, now.get())).mandates().isEmpty());
        for (String bad : List.of(proof(human, "mandate-list+jwt", "https://evil.example", now.get()), proof(human, "mandate-list+jwt", here, now.get() - 61),
                proof(human, "mandate-list+jwt", here, now.get() + 61), proof(human, "mandate+jwt", here, now.get()), sign(first, human), "x"))
            assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.held(bad)).status);
        String[] p = proof(human, "mandate-list+jwt", here, now.get()).split("\\.");
        ObjectNode stolen = M.createObjectNode().put("typ", "mandate-list+jwt").put("alg", "ES256");
        stolen.set("jwk", agent.jwk());
        assertThrows(Mandates.Problem.class, () -> mandates.held(dev.difme.vc.jose.B64.enc(stolen.toString()) + "." + p[1] + "." + p[2]));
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
        // the relay sends them in order; a broker that fails keeps the rest, and the next pass sends them under the same id
        List<String> got = new java.util.ArrayList<>(), ids = new java.util.ArrayList<>();
        boolean[] down = {false};
        StatusRelay relay = new StatusRelay(db, (topic, key, payload, headers) -> {
            ids.add(headers.get("ce_id"));
            if (down[0]) throw new java.io.IOException("broker down");
            assertEquals(List.of("mandates.status.v1", id), List.of(topic, key));
            assertTrue(headers.keySet().containsAll(List.of("ce_specversion", "ce_id", "ce_source", "ce_type", "ce_time", "ce_traceparent", "ce_eventtimestamp")));
            got.add(M.readTree(payload).path("reason").asText());
            down[0] = true;
        });
        assertThrows(java.io.IOException.class, relay::runOnce);
        assertEquals(List.of("registered"), got);
        down[0] = false;
        assertEquals(1, relay.runOnce());
        assertEquals(List.of("registered", "kill_switch"), got);
        assertEquals(ids.get(1), ids.get(2), "sent again under its own id");
        assertEquals(0, relay.runOnce());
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
    void anIntentThatNamesAnAddressCoversPurchasesSentThereOnly() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        ((ObjectNode) o.path("policy_constraints")).put("ship_to", B64.sha256b64("home"));
        String id = o.path("mandate_id").asText();
        register(o);
        ObjectNode home = closed(o, 10_000, "nonce-000000000001");
        ((ObjectNode) home.path("document_hashes")).put("ship_to", B64.sha256b64("home"));
        assertTrue(mandates.check(id, sign(home, agent), null).allowed(), "inside the intent the agent needs no approval");
        // elsewhere, or not saying where: only with the human's approval of that purchase
        assertEquals(List.of("approval_required"), mandates.check(id, sign(closed(o, 10_000, "nonce-000000000002"), agent), null).reasons());
        ObjectNode away = closed(o, 10_000, "nonce-000000000003");
        ((ObjectNode) away.path("document_hashes")).put("ship_to", B64.sha256b64("elsewhere"));
        String jws = sign(away, agent);
        assertEquals(List.of("approval_required"), mandates.check(id, jws, null).reasons());
        String[] ok = surface(human, "approve", id, B64.enc(Mandates.jcsHash(away)));
        assertTrue(mandates.check(id, jws, null, ok[0], ok[1]).allowed());
        assertEquals(20_000L, mandates.get(id).spent_minor());
    }

    /** Each bound says what the agent may buy on its own; outside any of them the human's approval of that purchase is needed. */
    @Test
    void outsideWhatTheMandateAllowsAPurchaseNeedsTheHumansApproval() throws Exception {
        now.set(java.time.Instant.parse("2027-01-13T06:00:00Z").getEpochSecond());      // a Wednesday
        ObjectNode o = open(Mandates.uuid7(), 50_000, 500_000, false);
        ((ObjectNode) o.path("policy_constraints")).setAll((ObjectNode) M.readTree("""
                {"min_order_minor": 1000, "allowed_merchants": ["amazon", "myntra"], "allowed_goods_categories": ["Fashion"],
                 "allowed_goods": ["running shoes", "socks"], "max_quantity": 1, "min_rating_tenths": 40, "min_saving_minor": 500,
                 "recurrence": {"every": "WEEK", "purchases": 2}}"""));
        String id = o.path("mandate_id").asText();
        register(o);
        assertTrue(mandates.check(id, sign(shoes(o, "nonce-in-0000000001", "{}"), agent), null).allowed());
        String[][] outside = {{"{\"merchant\": \"croma\"}", "merchant_not_allowed"}, {"{\"category\": \"Audio\"}", "category_not_allowed"},
                {"{\"title\": \"Office shoes\"}", "goods_not_allowed"},
                {"{\"quantity\": 2}", "over_quantity"}, {"{\"rating_tenths\": 39}", "below_rating"}, {"{\"saving_minor\": 499}", "saves_too_little"},
                {"{\"merchant\": null}", "merchant_not_allowed"}, {"{\"rating_tenths\": null}", "below_rating"}};
        int n = 0;
        for (String[] c : outside) {
            assertEquals(List.of(c[1], "approval_required"), mandates.check(id, sign(shoes(o, "nonce-out-000000000" + n++, c[0]), agent), null).reasons(), c[0]);
        }
        ObjectNode cheap = shoes(o, "nonce-cheap-000000001", "{}").put("amount_minor", 999);
        assertEquals(List.of("under_order_minimum", "approval_required"), mandates.check(id, sign(cheap, agent), null).reasons());
        assertEquals(10_000L, mandates.get(id).spent_minor(), "a refused purchase takes nothing");

        // the second of this week, then none until one is given back or the next week begins; the human may still approve one
        ObjectNode second = shoes(o, "nonce-in-0000000002", "{}");
        assertTrue(mandates.check(id, sign(second, agent), null).allowed());
        assertEquals(List.of("too_often", "approval_required"), mandates.check(id, sign(shoes(o, "nonce-in-0000000003", "{}"), agent), null).reasons());
        assertEquals(20_000L, mandates.get(id).spent_minor());
        mandates.release(id, second.path("mandate_id").asText(), "payment_failed");
        assertTrue(mandates.check(id, sign(shoes(o, "nonce-in-0000000004", "{}"), agent), null).allowed());
        ObjectNode third = shoes(o, "nonce-in-0000000005", "{\"merchant\": \"croma\"}");
        String[] yes = surface(human, "approve", id, B64.enc(Mandates.jcsHash(third)));
        assertTrue(mandates.check(id, sign(third, agent), null, yes[0], yes[1]).allowed());
    }

    /** Only the human's phone pauses and resumes; while paused not even an approved purchase goes through. */
    @Test
    void aPausedMandateAllowsNothingUntilTheHumanResumesIt() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        String id = o.path("mandate_id").asText();
        register(o);
        String[] byAgent = surface(agent, "pause", id, null), p = surface(human, "pause", id, null);
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.pause(id, true, byAgent[0], byAgent[1])).status);
        assertEquals("paused", mandates.pause(id, true, p[0], p[1]).state());
        assertEquals(StatusList.SUSPENDED, mandates.statusList(1).get(mandates.get(id).status_idx()));
        ObjectNode buy = closed(o, 1_000, "nonce-000000000001");
        String[] yes = surface(human, "approve", id, B64.enc(Mandates.jcsHash(buy)));
        assertEquals(List.of("paused"), mandates.check(id, sign(buy, agent), null, yes[0], yes[1]).reasons());
        assertEquals(0, mandates.get(id).spent_minor());
        assertEquals(403, assertThrows(Mandates.Problem.class, () -> mandates.pause(id, false, p[0], p[1])).status, "a pause is no resumption");
        String[] r = surface(human, "resume", id, null);
        assertEquals("registered", mandates.pause(id, false, r[0], r[1]).state());
        assertTrue(mandates.check(id, sign(buy, agent), null).allowed());
        String[] again = surface(human, "pause", id, null), end = surface(human, "revoke", id, null), late = surface(human, "resume", id, null);
        mandates.pause(id, true, again[0], again[1]);
        assertEquals("revoked", mandates.revoke(id, end[0], end[1]).state());
        assertEquals(StatusList.INVALID, mandates.statusList(1).get(mandates.get(id).status_idx()));
        assertEquals(409, assertThrows(Mandates.Problem.class, () -> mandates.pause(id, false, late[0], late[1])).status);
    }

    @Test
    void periodsBeginOnTheDayTheMondayAndTheFirstInIndia() {
        long t = java.time.Instant.parse("2027-01-31T20:00:00Z").getEpochSecond();         // Monday 1 February, 01:30 in India
        long day = java.time.Instant.parse("2027-01-31T18:30:00Z").getEpochSecond();
        for (String every : List.of("DAY", "WEEK", "MONTH")) assertEquals(day, PurchaseMatch.periodStart(every, t), every);
        assertEquals(java.time.Instant.parse("2027-01-24T18:30:00Z").getEpochSecond(), PurchaseMatch.periodStart("WEEK", t - 86_400));
    }

    @Test
    void aMandateThatStartsLaterBuysNothingBeforeAndImpossibleBoundsAreRefused() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 500_000, false);
        ((ObjectNode) o.path("policy_constraints")).put("not_before", now.get() + 3_600);
        String id = o.path("mandate_id").asText();
        register(o);
        assertEquals(List.of("not_started", "approval_required"), mandates.check(id, sign(closed(o, 1_000, "nonce-000000000001"), agent), null).reasons());
        now.addAndGet(3_600);
        assertTrue(mandates.check(id, sign(closed(o, 1_000, "nonce-000000000002"), agent), null).allowed());
        for (String bad : List.of("min_order_minor", "not_before")) {
            ObjectNode x = open(Mandates.uuid7(), 50_000, 500_000, false);
            ((ObjectNode) x.path("policy_constraints")).put(bad, bad.equals("not_before") ? x.path("exp").asLong() : 50_001);
            assertEquals(422, assertThrows(Mandates.Problem.class, () -> register(x)).status, bad);
        }
    }

    /** A closed mandate for running shoes at 100.00, with some of what it says changed (null: not said). */
    private ObjectNode shoes(ObjectNode open, String nonce, String change) throws Exception {
        ObjectNode m = closed(open, 10_000, nonce);
        ObjectNode a = (ObjectNode) m.path("action");
        a.put("quantity", 1).put("merchant", "myntra").put("category", "Fashion").put("title", "Men's Running Shoe, blue").put("rating_tenths", 43).put("saving_minor", 900);
        M.readTree(change).fields().forEachRemaining(f -> {
            if (f.getValue().isNull()) a.remove(f.getKey());
            else a.set(f.getKey(), f.getValue());
        });
        return m;
    }

    @Test
    void aPasskeyMandateNeedsTheHumansApprovalOfEachPurchase() {
        ObjectNode o = open(Mandates.uuid7(), 50_000, 100_000, false);
        ((com.fasterxml.jackson.databind.node.ArrayNode) o.path("step_up_triggers")).add("passkey");
        String id = o.path("mandate_id").asText();
        register(o);
        ObjectNode buy = closed(o, 10_000, "nonce-000000000001");
        String jws = sign(buy, agent), digest = B64.enc(Mandates.jcsHash(buy));
        // the agent alone cannot buy: no approval, an approval signed with the agent's key, or one for another purchase
        assertEquals(List.of("approval_required"), mandates.check(id, jws, null).reasons());
        String[] byAgent = surface(agent, "approve", id, digest);
        assertEquals(List.of("approval_refused"), mandates.check(id, jws, null, byAgent[0], byAgent[1]).reasons());
        String[] other = surface(human, "approve", id, B64.sha256b64("another basket"));
        assertEquals(List.of("approval_refused"), mandates.check(id, jws, null, other[0], other[1]).reasons());
        String[] register = surface(human, "register", id, digest);
        assertEquals(List.of("approval_refused"), mandates.check(id, jws, null, register[0], register[1]).reasons());
        assertEquals(0L, mandates.get(id).spent_minor());
        // the human's approval of exactly this purchase: reserved once
        String[] ok = surface(human, "approve", id, digest);
        assertTrue(mandates.check(id, jws, null, ok[0], ok[1]).allowed());
        assertEquals(10_000L, mandates.get(id).spent_minor());
        assertEquals(List.of("nonce_reused"), mandates.check(id, jws, null, ok[0], ok[1]).reasons());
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
