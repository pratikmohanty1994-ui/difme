package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The buying partner: verified once by a wallet credential (no ID number kept), a mandate the exchange holds paused
 * until the partner approves the standing card mandate with the card's passkey, then pause, resume and revoke.
 */
@QuarkusTest
class PartnersTest {
    @Inject World world;

    @BeforeEach
    void reset() {
        world.reset();
    }

    private String verify(Shopper s, String digest) throws Exception {
        JsonNode r = s.json(s.post("/partner/kyc", null), 201);
        String id = r.path("requestId").asText();
        assertTrue(r.path("link").asText().startsWith("openid4vp://"), r.toString());
        assertEquals("partner_kyc", world.kycRequests.get(id).path("purpose").asText());
        world.walletAnswers(id, digest, true);
        assertTrue(s.json(s.get("/partner/kyc/" + id), 200).path("kyc").path("verified").asBoolean());
        return id;
    }

    private String card(Shopper s) throws Exception {
        String url = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
        world.finishEnrolment(url.substring(url.lastIndexOf('/') + 1), "437551", "0015", "Visa");
        return s.json(s.get("/cards"), 200).get(0).path("ref").asText();
    }

    private static final String NOTICE = "2026-12-26.7";

    private static Map<String, Object> terms(String card) {
        return Map.of("cardRef", card, "limitMinor", 5_000_000, "maxPerOrderMinor", 2_000_000, "minYieldPct", 4, "validityDays", 7, "noticeVersion", NOTICE);
    }

    @Test
    void kycKeepsOnlyThatTheWalletVerifiedAnAdultAndOnePersonIsOnePartner() throws Exception {
        Shopper s = new Shopper();
        JsonNode before = s.json(s.get("/partner"), 200);
        assertFalse(before.path("kyc").path("verified").asBoolean());
        assertEquals("COLD_START", before.path("tier").asText());

        JsonNode r = s.json(s.post("/partner/kyc", null), 201);
        String id = r.path("requestId").asText();
        assertFalse(s.json(s.get("/partner/kyc/" + id), 200).path("kyc").path("verified").asBoolean(), "pending: asked again later");
        new Shopper().get("/partner/kyc/" + id).then().statusCode(404);            // another customer's request
        world.walletAnswers(id, "digest-of-asha-000001", true);
        JsonNode p = s.json(s.get("/partner/kyc/" + id), 200);
        assertTrue(p.path("kyc").path("verified").asBoolean(), p.toString());
        assertEquals("[\"AgeAbove18\",\"MaskedUID\"]", p.path("kyc").path("claims").toString());
        assertFalse(p.toString().contains("1234"), "no masked UID value is kept or shown");
        assertTrue(s.json(s.get("/partner/kyc/" + id), 200).path("kyc").path("verified").asBoolean(), "a repeated poll after collection");
        s.post("/partner/kyc", null).then().statusCode(409);

        // the same person on another account
        Shopper twin = new Shopper();
        String tid = s.json(twin.post("/partner/kyc", null), 201).path("requestId").asText();
        world.walletAnswers(tid, "digest-of-asha-000001", true);
        twin.get("/partner/kyc/" + tid).then().statusCode(409);
        // not an adult
        Shopper minor = new Shopper();
        String mid = minor.json(minor.post("/partner/kyc", null), 201).path("requestId").asText();
        world.walletAnswers(mid, "digest-of-ravi-000002", false);
        minor.get("/partner/kyc/" + mid).then().statusCode(422);
        assertFalse(minor.json(minor.get("/partner"), 200).path("kyc").path("verified").asBoolean());
    }

    @Test
    void aMandateBidsOnlyAfterThePartnerApprovesTheCardMandateWithThePasskey() throws Exception {
        Shopper s = new Shopper();
        String card = card(s);
        s.post("/partner/mandates", terms(card)).then().statusCode(403);          // not verified yet
        verify(s, "digest-of-meera-000003");
        s.post("/partner/mandates", Map.of("cardRef", "card_x", "limitMinor", 5_000_000, "maxPerOrderMinor", 2_000_000, "minYieldPct", 4, "validityDays", 7, "noticeVersion", NOTICE))
                .then().statusCode(422);
        s.post("/partner/mandates", Map.of("cardRef", card, "limitMinor", 5_000_000, "maxPerOrderMinor", 2_000_000, "minYieldPct", 4, "validityDays", 30, "noticeVersion", NOTICE))
                .then().statusCode(422);

        // the notice must be accepted, in its current words
        Map<String, Object> unread = new java.util.HashMap<>(terms(card));
        unread.remove("noticeVersion");
        s.post("/partner/mandates", unread).then().statusCode(422);
        unread.put("noticeVersion", "2020-01-01");
        s.post("/partner/mandates", unread).then().statusCode(422);
        JsonNode notice = s.json(s.get("/partner"), 200).path("notice");
        assertEquals(NOTICE, notice.path("version").asText());
        assertTrue(notice.path("points").toString().contains("Your bank may block the card"), notice.toString());

        JsonNode m = s.json(s.post("/partner/mandates", terms(card)), 201);
        long id = m.path("mandateId").asLong();
        assertEquals("AWAITING_CARD", m.path("status").asText(), m.toString());
        assertTrue(m.path("cardApproval").path("url").asText().startsWith("https://agent-psp.difme.local/consent/mandate/"), m.toString());
        assertEquals("0015", m.path("card").path("last4").asText());
        assertEquals(250_000, m.path("depositMinor").asLong(), "the deposit the exchange requires");
        assertEquals(0, m.path("depositHeldMinor").asLong(), "nothing is held before the card is approved");
        JsonNode ex = world.exchangeMandates.get(id);
        assertEquals("PAUSED", ex.path("status").asText(), "the exchange holds it paused");
        assertTrue(ex.path("partnerRef").asText().startsWith("omp-") && !ex.path("partnerRef").asText().contains(s.sub), "a pseudonym, not the subject");
        int node = ex.path("nodeRef").asInt();
        JsonNode cm = world.partnerCardMandates.get(node);
        assertEquals("[\"DIFME marketplace\"]", cm.path("merchants").toString());
        assertEquals("50000.00", cm.path("limit").asText());
        assertEquals(7, cm.path("validDays").asInt());
        assertTrue(cm.path("cardholderId").asText().startsWith("om-"), "the cardholder who enrolled the card");
        s.post("/partner/mandates", terms(card)).then().statusCode(409);           // one live mandate
        s.post("/partner/mandates/" + id + "/status", Map.of("status", "ACTIVE")).then().statusCode(409);   // the agent can't approve

        // the partner approves with the card's passkey: the exchange mandate turns ACTIVE
        world.approvePartnerCard(node);
        JsonNode p = s.json(s.get("/partner"), 200);
        assertEquals(node, p.path("nodeRef").asInt());
        JsonNode live = p.path("mandates").get(0);
        assertEquals("ACTIVE", live.path("status").asText(), p.toString());
        assertEquals(250_000, live.path("depositHeldMinor").asLong(), "what the exchange holds");
        assertTrue(live.path("cardApproval").isMissingNode());
        assertEquals("ACTIVE", world.exchangeMandates.get(id).path("status").asText());

        // the agent wins: the partner sees it
        world.award(id, 32_000);
        p = s.json(s.get("/partner"), 200);
        assertEquals(1, p.path("mandates").get(0).path("awards").asInt());
        assertEquals(32_000, p.path("mandates").get(0).path("yieldEarnedMinor").asLong());
        JsonNode won = p.path("activity").findParents("yieldMinor").get(0);
        assertEquals(32_000, won.path("yieldMinor").asLong(), p.path("activity").toString());
        assertEquals(1, p.path("activity").findValues("yieldMinor").size(), "only the win carries a yield");

        // pause and resume; another customer can't touch it
        new Shopper().post("/partner/mandates/" + id + "/status", Map.of("status", "PAUSED")).then().statusCode(404);
        assertEquals("PAUSED", s.json(s.post("/partner/mandates/" + id + "/status", Map.of("status", "PAUSED")), 200).path("status").asText());
        assertEquals("PAUSED", world.exchangeMandates.get(id).path("status").asText());
        assertEquals("ACTIVE", s.json(s.post("/partner/mandates/" + id + "/status", Map.of("status", "ACTIVE")), 200).path("status").asText());

        // revoke: final, and the card mandate is cancelled too
        assertEquals("REVOKED", s.json(s.post("/partner/mandates/" + id + "/status", Map.of("status", "REVOKED")), 200).path("status").asText());
        assertEquals("REVOKED", world.exchangeMandates.get(id).path("status").asText());
        assertEquals("CANCELLED", world.partnerCardMandates.get(node).path("status").asText());
        s.post("/partner/mandates/" + id + "/status", Map.of("status", "ACTIVE")).then().statusCode(409);
        assertEquals("AWAITING_CARD", s.json(s.post("/partner/mandates", terms(card)), 201).path("status").asText(), "a new one after revoking");
    }

    @Test
    void aCardMandateThatEndsStopsTheAgentAndAnUnapprovedOneLapses() throws Exception {
        Shopper s = new Shopper();
        String card = card(s);
        verify(s, "digest-of-kiran-000004");
        long id = s.json(s.post("/partner/mandates", terms(card)), 201).path("mandateId").asLong();
        int node = world.exchangeMandates.get(id).path("nodeRef").asInt();
        world.approvePartnerCard(node);
        assertEquals("ACTIVE", s.json(s.get("/partner"), 200).path("mandates").get(0).path("status").asText());
        world.partnerCardMandates.get(node).put("status", "EXPIRED");               // the card mandate ran its days at the PSP
        assertEquals("REVOKED", s.json(s.get("/partner"), 200).path("mandates").get(0).path("status").asText());
        assertEquals("REVOKED", world.exchangeMandates.get(id).path("status").asText(), "the exchange stops awarding it");

        long next = s.json(s.post("/partner/mandates", terms(card)), 201).path("mandateId").asLong();
        world.now.addAndGet(16 * 60_000L);                                           // not approved within 15 minutes
        JsonNode p = s.json(s.get("/partner"), 200);
        assertEquals("REVOKED", p.path("mandates").get(0).path("status").asText(), p.toString());
        assertEquals("REVOKED", world.exchangeMandates.get(next).path("status").asText());
        assertEquals("CANCELLED", world.partnerCardMandates.get(node).path("status").asText(), "the pending card mandate is withdrawn");
    }

    @Test
    void aPartnerAgentFailureLeavesNothingBidding() throws Exception {
        Shopper s = new Shopper();
        String card = card(s);
        verify(s, "digest-of-latha-000005");
        world.partnerAgentDown = true;
        s.post("/partner/mandates", terms(card)).then().statusCode(503);
        world.partnerAgentDown = false;
        long id = world.exchangeMandates.keySet().stream().mapToLong(Long::longValue).max().orElseThrow();
        assertEquals("REVOKED", world.exchangeMandates.get(id).path("status").asText());
        assertEquals("REVOKED", s.json(s.get("/partner"), 200).path("mandates").get(0).path("status").asText());
        assertEquals("AWAITING_CARD", s.json(s.post("/partner/mandates", terms(card)), 201).path("status").asText(), "and it can be set up again");
    }

    @Test
    void rulesAreCheckedAtTheExchange() throws Exception {
        Shopper s = new Shopper();
        JsonNode ok = s.json(s.post("/partner/rules/check", Map.of("table", Map.of("fields", java.util.List.of(), "rules", java.util.List.of(), "defaultAction", "APPROVE"),
                "order", Map.of("amount", 30_000, "yieldPct", 5, "merchant", "amazon", "category", "Phones", "city", "Pune"))), 200);
        assertTrue(ok.path("ok").asBoolean());
        assertEquals("REJECT", ok.path("outcome").path("action").asText());
        JsonNode bad = s.json(s.post("/partner/rules/check", Map.of("table", Map.of("rules", java.util.List.of()))), 200);
        assertFalse(bad.path("ok").asBoolean());
        assertEquals(1, bad.path("problems").size());
    }
}
