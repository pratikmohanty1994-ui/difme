package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Rule D04's facts (ADR-037 §1): what each signal counts, and the pain.013 that carries them. */
class IntegrityTest {

    static final String MARKET = "difme.local";
    static final String BUYER = "spiffe://difme.local/ns/agents/sa/buyer-agent";
    static final String OWN = "spiffe://difme.local/ns/agents/sa/coder";
    static final String P1 = "spiffe://difme.local/ns/partners/sa/provider-one";
    static final String P1_TWIN = "spiffe://difme.local/ns/partners/sa/provider-one-b";
    static final String OTHER = "spiffe://difme.local/ns/others/sa/x";
    static final long T = 100L * Integrity.DAY_MS;

    static Integrity.Award award(String buyer, String winner, List<String> bidders) {
        return new Integrity.Award("t", buyer, winner, 60_000, "INR", bidders, T);
    }

    static Integrity.Fact awarded(String buyer, String winner, long at) {
        return new Integrity.Fact(buyer, winner, at, null, TaskMarket.State.OPEN);
    }

    @Test
    void identities() {
        var self = Integrity.context(award(BUYER, OWN, List.of(OWN, P1)), List.of(), MARKET);
        assertTrue(self.selfAward(), "the buyer's own namespace");
        assertFalse(self.linked());
        var market = Integrity.context(award(BUYER, P1, List.of(P1)), List.of(), MARKET);
        assertFalse(market.selfAward());
        assertFalse(market.linked(), "the market's own trust domain links nobody");
        var fed = Integrity.context(award("spiffe://bank-a.example/ns/agents/sa/b", "spiffe://bank-a.example/ns/labs/sa/p",
                List.of()), List.of(), MARKET);
        assertTrue(fed.linked(), "same federated organisation");
        var junk = Integrity.context(award("not-spiffe", "spiffe://x/sa/y", List.of("", "spiffe://x/ns//sa/y")), List.of(), MARKET);
        assertFalse(junk.selfAward());
        assertFalse(junk.linked());
        assertEquals(0, junk.linkedBids());
    }

    @Test
    void washBids() {
        // P1 wins; its twin (P1's namespace) and the buyer's own agent (buyer's namespace) bid too, OTHER is independent;
        // a repeated commitment counts once
        var c = Integrity.context(award(BUYER, P1, List.of(P1, P1_TWIN, OWN, OTHER, P1_TWIN)), List.of(), MARKET);
        assertEquals(2, c.linkedBids());
    }

    @Test
    void concentrationAndVelocity() {
        List<Integrity.Fact> f = new ArrayList<>();
        for (int i = 0; i < 4; i++) f.add(awarded(BUYER, P1, T - i * Integrity.DAY_MS));          // inside 30 days
        f.add(awarded(BUYER, OTHER, T - 2 * Integrity.DAY_MS));
        f.add(awarded(BUYER, P1, T - Integrity.CONCENTRATION_WINDOW_MS));                           // just outside
        f.add(awarded(BUYER, P1, T + 1));                                                           // after this award
        f.add(awarded("spiffe://difme.local/ns/b2/sa/b", P1, T - 1));                               // another buyer
        f.add(new Integrity.Fact(BUYER, null, T, null, TaskMarket.State.OPEN));                    // not awarded
        var c = Integrity.context(award(BUYER, P1, List.of(P1)), f, MARKET);
        assertEquals(5, c.buyerAwards30d());
        assertEquals(0.8, c.winnerShare30d(), 1e-9);
        assertEquals(2, c.providerAwards24h(), "this award and the other buyer's, within 24 hours");
    }

    @Test
    void affirmAnomaly() {
        List<Integrity.Fact> f = new ArrayList<>();
        // four ordinary providers: 3 of 5 affirmed; P1: 5 of 5
        String[] ps = {"a", "b", "c", "d"};
        for (String p : ps) for (int i = 0; i < 5; i++) f.add(outcome("spiffe://difme.local/ns/" + p + "/sa/p", i < 3));
        for (int i = 0; i < 5; i++) f.add(outcome(P1, true));
        double z = Integrity.context(award(BUYER, P1, List.of(P1)), f, MARKET).affirmZ();
        assertEquals(2.0, z, 1e-9, "(1 - 0.68) / 0.16");
        // too few providers with history: no score
        assertEquals(0.0, Integrity.context(award(BUYER, P1, List.of(P1)), f.subList(5, f.size()), MARKET).affirmZ());
        // the winner without enough history: no score
        assertEquals(0.0, Integrity.context(award(BUYER, OTHER, List.of(OTHER)), f, MARKET).affirmZ());
        // all alike: no spread, no score
        List<Integrity.Fact> same = new ArrayList<>();
        for (String p : new String[] {"a", "b", "c", "d", "e"}) for (int i = 0; i < 5; i++) same.add(outcome("spiffe://difme.local/ns/" + p + "/sa/p", true));
        assertEquals(0.0, Integrity.context(award(BUYER, "spiffe://difme.local/ns/a/sa/p", List.of()), same, MARKET).affirmZ());
    }

    static Integrity.Fact outcome(String provider, boolean affirmed) {
        return new Integrity.Fact(BUYER, provider, 0, provider, affirmed ? TaskMarket.State.COMPLETED : TaskMarket.State.REJECTED);
    }

    @Test
    void pain013() {
        var a = new Integrity.Award("0190a5e4-0000-7000-8000-000000000001", BUYER, P1, 60_050, "INR", List.of(P1), T);
        var c = new Integrity.Context(false, false, 1, 6, 0.5, 3, 1.25);
        JsonNode m = TazamaIntegrity.pain013(a, c, Instant.parse("2026-12-12T10:00:00Z"));
        assertEquals("pain.013.001.09", m.get("TxTp").asText());
        assertFalse(m.has("TenantId"), "TMS sets the tenant");
        JsonNode inf = m.at("/CdtrPmtActvtnReq/PmtInf");
        assertEquals(BUYER, inf.at("/DbtrAcct/Id/Othr/0/Id").asText());
        assertEquals(P1, inf.at("/CdtTrfTxInf/CdtrAcct/Id/Othr/0/Id").asText());
        assertEquals("600.50", inf.at("/CdtTrfTxInf/Amt/InstdAmt/Amt/Amt").decimalValue().toPlainString());
        JsonNode ctx = inf.at("/CdtTrfTxInf/SplmtryData/Envlp/Doc/DifmeAgentCtx");
        assertEquals("task-award", ctx.get("channel").asText());
        assertEquals(1, ctx.get("linkedBids").asInt());
        assertEquals(1.25, ctx.get("affirmZ").asDouble());
        assertEquals(m.at("/CdtrPmtActvtnReq/GrpHdr/MsgId"), TazamaIntegrity.pain013(a, c, Instant.EPOCH).at("/CdtrPmtActvtnReq/GrpHdr/MsgId"),
                "one message id per award");
    }
}
