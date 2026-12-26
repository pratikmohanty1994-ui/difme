package dev.difme.exchange.svc;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

/**
 * End to end through HTTP on the FR-01 pack: eligibility (embedded DMN), a sealed-bid auction, and the award with the
 * conservation-identity split and FR-14 collateral. Amounts in paise: P = ₹1,00,000, d = 20 %, F = ₹1,000.
 */
@QuarkusTest
class ExchangeResourceTest {
    @Inject Exchange exchange;
    @Inject BidAdmission admission;
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Bids reach the engine over FIX or Aeron only (ADR-032: no REST in the window); tests use the shared admission. */
    BidAdmission.Outcome place(long auctionId, String json) {
        try {
            return admission.admit(auctionId, JSON.readValue(json, ExchangeResource.Bid.class));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static java.util.List<dev.difme.exchange.rules.Finding> findings(BidAdmission.Outcome o) {
        return (java.util.List<dev.difme.exchange.rules.Finding>) o.body().get("findings");
    }

    static void expect(BidAdmission.Outcome o, int status, String findingCode) {
        org.junit.jupiter.api.Assertions.assertEquals(status, o.status(), String.valueOf(o.body()));
        if (findingCode != null) {
            var codes = findings(o).stream().map(dev.difme.exchange.rules.Finding::code).toList();
            org.junit.jupiter.api.Assertions.assertTrue(codes.contains(findingCode), codes.toString());
        }
    }

    static void expectFirst(BidAdmission.Outcome o, int status, String code, String message) {
        org.junit.jupiter.api.Assertions.assertEquals(status, o.status(), String.valueOf(o.body()));
        var first = findings(o).get(0);
        if (code != null) org.junit.jupiter.api.Assertions.assertEquals(code, first.code());
        org.junit.jupiter.api.Assertions.assertEquals(message, first.message());
    }

    static void expectError(BidAdmission.Outcome o, int status, String error) {
        org.junit.jupiter.api.Assertions.assertEquals(status, o.status());
        org.junit.jupiter.api.Assertions.assertEquals(error, o.body().get("error"));
    }

    static String intent(int risk, long maxPriceMinor) {
        return """
                {"riskScore": %d, "offerSanctioned": true, "listMinor": 10000000, "discountBps": 2000,
                 "feeMinor": 100000, "maxPriceMinor": %d}""".formatted(risk, maxPriceMinor);
    }

    /** A bid with an eligible buying partner (flow A, mandate allows A, budget covers A) unless the deposit says otherwise. */
    static String bid(int node, long ask, int reputation, long latencyMicros, long depositMinor) {
        return """
                {"nodeRef": %d, "askMinor": %d, "reputation": %d, "latencyMicros": %d,
                 "partner": {"flow": "A", "intentAgeDays": 1, "depositMinor": %d, "budgetLeftMinor": 10000000,
                             "merchantApproved": true, "goodsInScope": true, "maxPerOrderMinor": 10000000, "validityDays": 30}}"""
                .formatted(node, ask, reputation, latencyMicros, depositMinor);
    }

    @Test
    void ineligibleIntentIsRefusedWithTheRuleFindings() {
        given().contentType(ContentType.JSON).body(intent(700, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(422).body("findings.code", hasItem("RISK_TOO_LOW"));
    }

    static String mandate(long depositMinor, int validityDays) {
        return """
                {"partnerRef": "bp-7", "limitMinor": 5000000, "maxPerOrderMinor": 2000000, "minYieldPct": 4,
                 "depositMinor": %d, "budgetTotalMinor": 4000000, "merchantCount": 3, "goodsCount": 12,
                 "validityDays": %d, "cardJurisdiction": "IN_DOMESTIC_AFA"}""".formatted(depositMinor, validityDays);
    }

    @Test
    void mandateIsValidatedWithTheExchangesOwnDepositRequirement() {
        // depositRequired = max(5 % of the 40,000 budget = 2,000; collateral on the 20,000 largest order = 14,400), by the exchange
        given().contentType(ContentType.JSON).body(mandate(1_440_000, 5))
                .post("/v1/exchange/fr01-buy/mandates")
                .then().statusCode(201).body("depositRequiredMinor", equalTo(1_440_000))   // collateral on the ₹20,000 largest order, new partner: 2,000,000 × 0.2 × 1.8 × 2.0
                .body("mandateId", org.hamcrest.Matchers.notNullValue())
                .body("findings.code", hasItem("INDIA_PREAUTH_MANDATE"));
        given().contentType(ContentType.JSON).body(mandate(100_000, 10))
                .post("/v1/exchange/fr01-buy/mandates")
                .then().statusCode(422).body("findings.code", hasItem("DEPOSIT_SHORT"))
                .body("findings.code", hasItem("VALIDITY_TOO_LONG"));
    }

    /** Runs one small auction (P = ₹20,000, A = ₹16,000) with a single mandate-backed bid; returns the bid's status. */
    int auctionWithMandate(long mandateId) throws InterruptedException {
        return auctionWithMandate(mandateId, new java.util.concurrent.atomic.AtomicLong());
    }

    int auctionWithMandate(long mandateId, java.util.concurrent.atomic.AtomicLong auction) throws InterruptedException {
        for (long other : exchange.standingMandates("fr01-buy")) if (other != mandateId) setStatus(other, "REVOKED");   // other tests'
        long id = given().contentType(ContentType.JSON).body("""
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000,
                 "feeMinor": 20000, "maxPriceMinor": 1900000}""")
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        auction.set(id);
        int status = place(id, """
                {"nodeRef": %d, "askMinor": 100000, "reputation": 90, "latencyMicros": 5000,
                 "partner": {"flow": "A", "intentAgeDays": 0, "depositMinor": 0, "budgetLeftMinor": 999999999,
                             "merchantApproved": true, "goodsInScope": true, "maxPerOrderMinor": 0, "validityDays": 0,
                             "mandateId": %d}}""".formatted(mandateNow(mandateId).getInt("nodeRef"), mandateId)).status();
        if (status == 202) {
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
                Thread.sleep(20);
            }
        }
        return status;
    }

    @Test
    void mandateBudgetIsTheExchangesToTrackAndIsDrawnDownByAwards() throws InterruptedException {
        // Budget ₹40,000, deposit ₹14,400 (the COLD_START FR-14 collateral on its ₹20,000 largest order, required at
        // registration since 2026-11-21; ₹12,000 used to pass and only covered A = ₹16,000); limits from the mandate,
        // not from the bid (the bid claims a huge budget and zero limits, which the exchange ignores).
        long mandateId = given().contentType(ContentType.JSON).body("""
                {"partnerRef": "bp-9", "limitMinor": 5000000, "maxPerOrderMinor": 2000000, "minYieldPct": 4,
                 "depositMinor": 1440000, "budgetTotalMinor": 4000000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
        org.junit.jupiter.api.Assertions.assertEquals(202, auctionWithMandate(mandateId));   // budget 40,000 -> 24,000
        org.junit.jupiter.api.Assertions.assertEquals(202, auctionWithMandate(mandateId));   // 24,000 -> 8,000
        org.junit.jupiter.api.Assertions.assertEquals(422, auctionWithMandate(mandateId));   // 8,000 < A: BUDGET_EXHAUSTED
    }

    /** ADR-042: sent back but not confirmed. The money waits past the store's time until a person decides, either way. */
    @Test
    void aDisputedReturnWaitsForAPersonsDecision() throws InterruptedException {
        String good = "{\"carrier\": \"Blue Dart\", \"trackingRef\": \"BD-12345678\"}";
        for (boolean refund : new boolean[] {true, false}) {
            long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            String path = "/v1/exchange/auctions/" + id;
            expect(place(id, bid(62, 400_000, 95, 5_000, 6_000_000)), 202, null);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && given().get(path).jsonPath().get("award") == null) Thread.sleep(20);
            // the credential the shopper's agent brings for the hold is checked first, and is what the hold is placed with
            for (String bad : new String[] {"\"token\": \"x\"", "\"token\": \"4895370000000001\", \"expMonth\": \"13\"", "\"token\": \"4895370000000001\", \"expMonth\": \"12\", \"expYear\": \"2030\""}) {
                given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-8\", \"buyerCard\": {" + bad + "}}").post(path + "/execute").then().statusCode(400);
            }
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-8\", \"buyerCard\": {\"token\": \"4895370000000001\", \"expMonth\": \"12\","
                    + " \"expYear\": \"2030\", \"cryptogram\": \"TAVV:AAEC\", \"eci\": \"07\"}}").post(path + "/execute").then().statusCode(200)
                    .body("fulfilled", equalTo(true)).body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("489537")));
            org.junit.jupiter.api.Assertions.assertTrue(exchange.rails().buyerCard.steps().contains("preauth " + Exchange.cardHoldId(id) + " with a credential"));
            long now = System.currentTimeMillis();
            given().post(path + "/sim/delivery").then().statusCode(200);
            given().contentType(ContentType.JSON).body(good).post(path + "/returns/dispute").then().statusCode(409);          // nothing to dispute
            long lapse = exchange.requestReturn(id, 10_000, now - 1_000).confirmByMs();
            String decision = "{\"refund\": " + refund + ", \"by\": \"asha\", \"reason\": \"courier says delivered\"}";
            given().contentType(ContentType.JSON).body(decision).post(path + "/returns/decision").then().statusCode(409);     // not disputed
            given().contentType(ContentType.JSON).body("{\"carrier\": \"Blue Dart\", \"trackingRef\": \"<b>\"}").post(path + "/returns/dispute").then().statusCode(400);
            given().contentType(ContentType.JSON).body(good).post(path + "/returns/dispute").then().statusCode(200).body("state", equalTo("DISPUTED"));
            exchange.escrowPass(lapse + 1);
            org.junit.jupiter.api.Assertions.assertNull(exchange.payout(id), "a disputed return doesn't lapse");
            org.junit.jupiter.api.Assertions.assertTrue(given().get("/v1/exchange/orders?state=RETURN_DISPUTED&limit=500").jsonPath()
                    .getList("orders.auctionId", Long.class).contains(id), "listed for the operator");
            given().get("/v1/exchange/escrow").then().statusCode(404);                  // no aggregator here
            given().header("X-Difme-Operator", "ravi").header("X-Difme-Acting", "agent-1").contentType(ContentType.JSON)
                    .body("{\"id\": \"rel-1\", \"reason\": \"new account\"}").post("/v1/exchange/escrow/retries").then().statusCode(403);
            given().header("X-Difme-Operator", "ravi").contentType(ContentType.JSON).body("{\"id\": \"rel-1\"}").post("/v1/exchange/escrow/retries").then().statusCode(400);
            given().header("X-Difme-Operator", "ravi").contentType(ContentType.JSON)
                    .body("{\"id\": \"rel-1\", \"reason\": \"new account\"}").post("/v1/exchange/escrow/retries").then().statusCode(409);
            given().contentType(ContentType.JSON).body("{\"refund\": true, \"by\": \"asha\"}").post(path + "/returns/decision").then().statusCode(400);
            given().header("X-Difme-Operator", "ravi").header("X-Difme-Acting", "agent-1").contentType(ContentType.JSON).body(decision).post(path + "/returns/decision").then().statusCode(403);
            given().header("X-Difme-Operator", "ravi").contentType(ContentType.JSON).body(decision).post(path + "/returns/decision").then().statusCode(200)
                    .body("state", equalTo(refund ? "DECIDED_REFUND" : "DECIDED_KEEP")).body("decision.by", equalTo("ravi"));   // the sign-in, not what was typed
            given().contentType(ContentType.JSON).body(decision).post(path + "/returns/decision").then().statusCode(409);     // final
            exchange.escrowPass(System.currentTimeMillis() + 1_000);
            org.junit.jupiter.api.Assertions.assertEquals(refund ? 8_500_000 : 0, exchange.rails().escrow.get("auction-" + id).refundedMinor());
            org.junit.jupiter.api.Assertions.assertEquals(!refund, exchange.rails().escrow.get("auction-" + id).releasedMinor() > 0, "the partner is paid when the sale is kept");
            given().get(path + "/evidence").then().statusCode(200).body("verdict.hashes", equalTo(true)).body("verdict.links", equalTo(true));
        }
    }

    static io.restassured.path.json.JsonPath mandateNow(long id) {
        return given().get("/v1/exchange/fr01-buy/mandates/" + id).then().statusCode(200).extract().jsonPath();
    }

    static void setStatus(long mandateId, String status) {
        given().contentType(ContentType.JSON).body("{\"status\": \"" + status + "\"}")
                .post("/v1/exchange/fr01-buy/mandates/" + mandateId + "/status").then().statusCode(200);
    }

    static void expectDeposit(long mandateId, String state, long leftMinor, long slashedMinor) {
        var m = mandateNow(mandateId);
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(state, leftMinor, slashedMinor),
                java.util.List.of(m.getString("depositState"), m.getLong("depositLeftMinor"), m.getLong("depositSlashedMinor")));
    }

    /** ADR-042: the deposit sits in escrow while the mandate bids, pays the slash, and the rest goes back afterwards. */
    @Test
    void depositIsHeldInEscrowPaysTheSlashAndTheRestGoesBack() throws InterruptedException {
        long mandateId = given().contentType(ContentType.JSON).body(mandate(1_500_000, 5).replace("bp-7", "bp-deposit"))
                .post("/v1/exchange/fr01-buy/mandates?status=PAUSED").then().statusCode(201).extract().jsonPath().getLong("mandateId");
        expectDeposit(mandateId, "NOT_TAKEN", 0, 0);                       // nothing is taken before the partner's approvals are in
        setStatus(mandateId, "ACTIVE");
        expectDeposit(mandateId, "HELD", 1_500_000, 0);
        org.junit.jupiter.api.Assertions.assertEquals(1_500_000, exchange.rails().escrow.get("deposit-" + mandateId).heldMinor());

        int node = mandateNow(mandateId).getInt("nodeRef");
        java.util.concurrent.atomic.AtomicLong auction = new java.util.concurrent.atomic.AtomicLong();
        org.junit.jupiter.api.Assertions.assertEquals(202, auctionWithMandate(mandateId, auction));
        setStatus(mandateId, "REVOKED");
        long now = System.currentTimeMillis();
        exchange.returnDeposits(now);
        expectDeposit(mandateId, "HELD", 1_500_000, 0);                    // it still answers for the order it won

        exchange.rails().checkout.limit(node, 1);                           // the card can't cover A = 1,600,000, and no backup
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}")
                .post("/v1/exchange/auctions/" + auction.get() + "/execute").then().statusCode(200)
                .body("fulfilled", equalTo(false)).body("slashedMinor", equalTo(48_000))       // 1,600,000 × 2 % × 1.5
                .body("compensationMinor", equalTo(48_000));                                   // nobody bought: the buyer is paid it
        expectDeposit(mandateId, "HELD", 1_452_000, 48_000);
        exchange.returnDeposits(now);
        exchange.returnDeposits(now);
        expectDeposit(mandateId, "RETURNED", 0, 48_000);
        var hold = exchange.rails().escrow.get("deposit-" + mandateId);
        org.junit.jupiter.api.Assertions.assertEquals(1_452_000, hold.refundedMinor());
        org.junit.jupiter.api.Assertions.assertEquals(48_000, hold.releasedMinor());
    }

    /** FR-15: what the declined winner loses goes to the backup that bought at the winner's price, not to the exchange. */
    @Test
    void theBackupThatBuysIsPaidTheWinnersSlash() throws InterruptedException {
        long[] mandates = new long[2];
        int[] nodes = new int[2];
        long id = given().contentType(ContentType.JSON).body("{\"riskScore\": 900, \"offerSanctioned\": true, \"listMinor\": 2000000, \"discountBps\": 2000,"
                + " \"feeMinor\": 10000, \"maxPriceMinor\": 1900000}").post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        for (int i = 0; i < 2; i++) {
            mandates[i] = given().contentType(ContentType.JSON).body(mandate(1_500_000, 5).replace("bp-7", "bp-slash-" + i))
                    .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
            nodes[i] = mandateNow(mandates[i]).getInt("nodeRef");
        }
        for (int i = 0; i < 2; i++) {
            expect(place(id, bid(nodes[i], 80_000 + 40_000 * i, 90, 5_000, 0).replace("\"flow\"", "\"mandateId\": " + mandates[i] + ", \"flow\"")), 202, null);
        }
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) Thread.sleep(20);
        exchange.rails().checkout.limit(nodes[0], 1);
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}").post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200)
                .body("boughtBy", equalTo(nodes[1])).body("slashedMinor", equalTo(38_400)).body("compensationMinor", equalTo(0));     // 1,600,000 × 2 % × 1.2
        expectDeposit(mandates[0], "HELD", 1_461_600, 38_400);
        expectDeposit(mandates[1], "HELD", 1_500_000, 0);
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200)
                .body("artifacts.payload.paidTo", hasItem("partner-" + nodes[1]));
    }

    /** A bid answers with the mandate it names, so nobody bids on another partner's deposit. */
    @Test
    void aMandateBidsOnlyForItsOwnPartner() {
        long mandateId = given().contentType(ContentType.JSON).body(mandate(1_500_000, 5).replace("bp-7", "bp-own"))
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id, bid(mandateNow(mandateId).getInt("nodeRef") + 1, 400_000, 90, 5_000, 6_000_000)
                .replace("\"flow\"", "\"mandateId\": " + mandateId + ", \"flow\"")), 409, null);
    }

    /** Found by Schemathesis (ADR-014): a JSON null body was a NullPointerException, i.e. HTTP 500. */
    @Test
    void nullBodiesAreBadRequestsNotServerErrors() {
        given().contentType(ContentType.JSON).body("null").post("/v1/exchange/fr01-buy/intents").then().statusCode(400);
        given().contentType(ContentType.JSON).body("null").post("/v1/exchange/fr01-buy/mandates").then().statusCode(400);
        org.junit.jupiter.api.Assertions.assertEquals(400, admission.admit(1, null).status());
    }

    @Test
    void theBuyersAgentMayCapTheYieldBelowThePool() {
        String capped = """
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 10000000, "discountBps": 2000,
                 "feeMinor": 100000, "maxPriceMinor": 9500000, "maxYieldMinor": %d}""";
        // a cap below the pool lowers Y_max; one above it changes nothing (Y_max = d·P − F − 1 at most); 0 is refused
        given().contentType(ContentType.JSON).body(capped.formatted(1_425_000)).post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(202).body("maxYieldMinor", equalTo(1_425_000));
        given().contentType(ContentType.JSON).body(capped.formatted(5_000_000)).post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(202).body("maxYieldMinor", equalTo(1_899_999));
        given().contentType(ContentType.JSON).body(capped.formatted(0)).post("/v1/exchange/fr01-buy/intents").then().statusCode(400);
    }

    @Test
    void unknownPackIs404() {
        given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/nope/intents").then().statusCode(404);
    }

    @Test
    void auctionAwardsTheBestScoreWithSplitAndCollateral() throws InterruptedException {
        var opened = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(202).extract().jsonPath();
        long id = opened.getLong("auctionId");
        // Y_max = d·P − F − 1 = 2,000,000 − 100,000 − 1
        org.junit.jupiter.api.Assertions.assertEquals(1_899_999L, opened.getLong("maxYieldMinor"));
        String[] bids = {bid(1, 600_000, 80, 20_000, 6_000_000), bid(2, 400_000, 95, 5_000, 6_000_000)};
        for (String b : bids) {
            expect(place(id, b), 202, null);
        }
        // Refused at the door by investor_eligibility: the yield asked exceeds the room (Y_max), ...
        expect(place(id, bid(3, 2_500_000, 99, 1_000, 6_000_000)), 422, "PRICE_ABOVE_MAX");
        // ... and the deposit is below the FR-14 collateral the exchange computes for A at the new partner's tier (5,760,000).
        expect(place(id, bid(4, 300_000, 99, 1_000, 1_000_000)), 422, "DEPOSIT_SHORT");
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline
                && given().get("/v1/exchange/auctions/" + id).jsonPath().get("ranked") == null) {
            Thread.sleep(20);
        }
        given().get("/v1/exchange/auctions/" + id).then().statusCode(200)
                .body("ranked", equalTo(2))
                .body("top[0].nodeRef", equalTo(2))
                .body("top[1].nodeRef", equalTo(1))
                // A = P − d·P = 8,000,000; B = A + Y + F = 8,500,000; buyer saves 1,500,000
                .body("award.split.a", equalTo(8_000_000))
                .body("award.split.b", equalTo(8_500_000))
                .body("award.split.buyerSaves", equalTo(1_500_000))
                // D_req = max(50,000, 8,000,000 × 0.20 × 1.8 × φ) with φ(COLD_START) = 2.0: no deliveries on record yet
                .body("award.tier", equalTo("COLD_START"))
                .body("award.collateralMinor", equalTo(5_760_000));
        expect(place(id, bids[0]), 409, null);
        // Evidence: intent + authorization, hash-linked, operator-sealed with a witness, and it verifies.
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200)
                .body("sealed", equalTo(true))
                .body("artifacts.type", org.hamcrest.Matchers.contains("intent", "authorization"))
                .body("artifacts[1].payload.amount", equalTo(8_500_000))
                .body("artifacts[1].payload.winnerNode", equalTo(2))
                .body("verdict.hashes", equalTo(true))
                .body("verdict.links", equalTo(true))
                .body("verdict.seal", equalTo(true))
                .body("verdict.witnesses", equalTo(true));
        given().get("/v1/exchange/keys").then().statusCode(200)
                .body("'exchange-svc'", org.hamcrest.Matchers.notNullValue());
    }

    /** ADR-018 rails: escrow holds B, the winner's card can't cover A (51), the backup buys, the winner is slashed. */
    @Test
    void awardIsExecutedOverTheRailsWithFailoverToTheBackup() throws Exception {
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(409);   // still open: no award yet
        expect(place(id, bid(41, 600_000, 80, 20_000, 6_000_000)), 202, null);
        expect(place(id, bid(42, 400_000, 95, 5_000, 6_000_000)), 202, null);
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        exchange.rails().checkout.limit(42, 1);            // the winner's card can't cover A = 8,000,000
        given().contentType(ContentType.JSON).body("{}").post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(400);
        for (String bad : new String[] {"\"items\": []", "\"discountCodes\": [\"SAVE10\"]", "\"items\": [{\"id\": \"p1\", \"quantity\": 0}]", "\"items\": [{\"quantity\": 1}]",
                "\"items\": [{\"url\": \"http://shop.example/p1\", \"quantity\": 1}]", "\"items\": [{\"id\": \"p1\", \"quantity\": 1}], \"discountCodes\": [\"a b\"]", "\"items\": [null]"}) {
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\", " + bad + "}").post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(400);
        }
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200)
                .body("fulfilled", equalTo(true))
                .body("boughtBy", equalTo(41))
                .body("attempts[0].partnerId", equalTo(42))
                .body("attempts[0].responseCode", equalTo("51"))
                .body("attempts[1].responseCode", equalTo("00"))
                // FR-15: β = iso_51_bps 200 (2 % of A), μ = 1.2 seamless failover: 8,000,000 × 0.02 × 1.2
                .body("slashedMinor", equalTo(192_000))
                // B = A + Y + F = 8,000,000 + 400,000 + 100,000 held on the buyer's card (ADR-018); the merchant's sale
                // presented the partner's card, so the buyer's is presented too: B waits in escrow, nothing paid out yet
                .body("escrow.heldMinor", equalTo(8_500_000))
                .body("escrow.releasedMinor", equalTo(0))
                .body("escrow.state", equalTo("HELD"));
        var card = exchange.rails().cardHolds.get("escrow-auction-" + id);
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.rails.CardHoldPort.State.CAPTURED, card.state());
        org.junit.jupiter.api.Assertions.assertEquals(8_500_000, card.capturedMinor());
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200).body("boughtBy", equalTo(41));   // once only
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}")
                .post("/v1/exchange/auctions/987654321/execute").then().statusCode(404);

        // FR-16: the 51 is a failed task for partner 42 (fast drop from the 80 prior, V = A, V_ref = 5,000,000)
        var p42 = given().get("/v1/exchange/fr01-buy/partners/42").then().statusCode(200).body("tracked", equalTo(true))
                .extract().jsonPath();
        org.junit.jupiter.api.Assertions.assertEquals(60.889771, p42.getDouble("reputation"), 0.001);
        given().get("/v1/exchange/fr01-buy/partners/41").then().statusCode(200).body("tracked", equalTo(false))
                .body("tier", equalTo("COLD_START")).body("verifiedDeliveries", equalTo(0));
        // ---- FR-01 proof of delivery: signed invoice + carrier event, then fee F now and yield Y after the window ----
        java.security.KeyPair merchant = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        java.security.KeyPair carrier = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        for (var party : java.util.Map.of("merchant:m-1", merchant, "carrier:bluedart", carrier).entrySet()) {
            given().contentType(ContentType.JSON).body(java.util.Map.of("name", party.getKey(), "publicKey",
                    java.util.Base64.getEncoder().encodeToString(party.getValue().getPublic().getEncoded())))
                    .post("/v1/exchange/parties").then().statusCode(201);
        }
        long delivered = System.currentTimeMillis();
        given().contentType(ContentType.JSON).body(proof(merchant, carrier, id, 7_999_999, delivered))
                .post("/v1/exchange/auctions/" + id + "/fulfilment").then().statusCode(422)
                .body("problems[0]", org.hamcrest.Matchers.containsString("differs from the principal A"));
        given().post("/v1/exchange/auctions/" + id + "/settle").then().statusCode(409);          // nothing accepted yet
        given().contentType(ContentType.JSON).body(proof(merchant, carrier, id, 8_000_000, delivered))
                .post("/v1/exchange/auctions/" + id + "/fulfilment").then().statusCode(200)
                .body("verified", equalTo(true))
                .body("payoutAtMs", equalTo(delivered))                                          // test profile: dispute window 0
                .body("escrow.releasedMinor", equalTo(0));                                       // nothing before the pass
        given().post("/v1/exchange/auctions/" + id + "/settle").then().statusCode(409);          // not paid out yet
        given().get("/v1/exchange/auctions/" + id + "/payout").then().statusCode(404);
        // the dispute window has closed: A goes to the partner and F to the exchange out of escrow; with the return window
        // closed too (0 here) the yield follows, once
        given().post("/v1/exchange/escrow/run").then().statusCode(200)
                .body("steps.findAll { it.auctionId == " + id + "L }.action", org.hamcrest.Matchers.hasItems("payout", "yield"));
        given().get("/v1/exchange/orders?state=SETTLED&limit=500").then().statusCode(200).body("orders.auctionId", hasItem(id));
        given().post("/v1/exchange/escrow/run").then().statusCode(200)
                .body("steps.findAll { it.auctionId == " + id + "L }", org.hamcrest.Matchers.empty());
        given().get("/v1/exchange/auctions/" + id + "/payout").then().statusCode(200)
                .body("capturedMinor", equalTo(8_500_000)).body("principalMinor", equalTo(8_000_000)).body("feeMinor", equalTo(100_000));
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.rails.CardHoldPort.State.CAPTURED,
                exchange.rails().cardHolds.get("escrow-auction-" + id).state());
        given().post("/v1/exchange/auctions/" + id + "/settle").then().statusCode(200)
                .body("state", equalTo("SETTLED"))
                .body("releasedMinor", equalTo(8_500_000));                                      // A + F + Y = B
        org.junit.jupiter.api.Assertions.assertEquals(81.911023,                                 // delivered: slow gain
                given().get("/v1/exchange/fr01-buy/partners/41").then().statusCode(200).extract().jsonPath().getDouble("reputation"), 0.001);
        given().get("/v1/exchange/fr01-buy/partners/41").then().statusCode(200)
                .body("verifiedDeliveries", equalTo(1)).body("tier", equalTo("COLD_START"));   // 1 of 3 deliveries
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200)
                .body("artifacts.type", hasItem("fulfillment"))
                .body("verdict.hashes", equalTo(true));
    }

    /** ADR-042 decision 16, routes 3 and 4: the partners buy themselves, one at a time; nobody buys: the hold is released. */
    @Test
    void partnersBuyInPersonOneAfterTheOther() throws Exception {
        for (boolean bought : new boolean[] {true, false}) {
            long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            String to = "/v1/exchange/auctions/" + id;
            expect(place(id, bid(1041, 600_000, 80, 20_000, 6_000_000)), 202, null);
            expect(place(id, bid(1042, 400_000, 95, 5_000, 6_000_000)), 202, null);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && given().get(to).jsonPath().get("award") == null) Thread.sleep(20);
            java.util.function.BiFunction<Integer, String, io.restassured.response.ValidatableResponse> answer = (partner, code) ->
                    given().contentType(ContentType.JSON).body("{\"partnerId\": " + partner + ", \"responseCode\": \"" + code + "\", \"reference\": \"OD-1\"}")
                            .post(to + "/purchases").then();
            answer.apply(1042, "00").statusCode(409);                                        // nobody was asked yet
            String go = "{\"merchantId\": \"m-1\", \"inPerson\": true}";
            for (int i = 0; i < 2; i++)                                                    // asked again: still the winner's turn, one hold
                given().contentType(ContentType.JSON).body(go).post(to + "/execute").then().statusCode(202)
                        .body("status", equalTo("PARTNER_BUYS")).body("partnerId", equalTo(1042)).body("amountMinor", equalTo(8_000_000));
            var held = exchange.rails().cardHolds.get("escrow-auction-" + id);
            org.junit.jupiter.api.Assertions.assertEquals(8_500_000, held.amountMinor());
            org.junit.jupiter.api.Assertions.assertEquals(0, held.capturedMinor());
            answer.apply(1041, "00").statusCode(409);                                        // not their turn
            answer.apply(1042, "0").statusCode(400);
            answer.apply(1042, "68").statusCode(202).body("partnerId", equalTo(1041));         // no answer in time: the backup's turn
            answer.apply(1042, "68").statusCode(202).body("partnerId", equalTo(1041));         // said again
            answer.apply(1042, "00").statusCode(409);                                        // too late to have bought it
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-1\"}").post(to + "/execute").then().statusCode(202);   // never to an agent
            if (bought) {
                answer.apply(1041, "00").statusCode(200).body("fulfilled", equalTo(true)).body("boughtBy", equalTo(1041))
                        .body("attempts[0].responseCode", equalTo("68")).body("slashedMinor", equalTo(48_000))    // 0.5 % of A, × 1.2
                        .body("escrow.heldMinor", equalTo(8_500_000)).body("escrow.releasedMinor", equalTo(0));
                org.junit.jupiter.api.Assertions.assertEquals(8_500_000, exchange.rails().cardHolds.get("escrow-auction-" + id).capturedMinor());
                answer.apply(1041, "00").statusCode(200).body("boughtBy", equalTo(1041));
            } else {
                answer.apply(1041, "91").statusCode(200).body("fulfilled", equalTo(false)).body("escrow.refundedMinor", equalTo(8_500_000));
                org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.rails.CardHoldPort.State.VOIDED,
                        exchange.rails().cardHolds.get("escrow-auction-" + id).state());
            }
            given().contentType(ContentType.JSON).body(go).post(to + "/execute").then().statusCode(200).body("fulfilled", equalTo(bought));
        }
        given().contentType(ContentType.JSON).body("{\"partnerId\": 1041, \"responseCode\": \"00\"}")
                .post("/v1/exchange/auctions/987654321/purchases").then().statusCode(404);
    }

    /** Dev clusters: the simulated merchant and carrier sign a proof the exchange checks like a real one. */
    @Test
    void simulatedPartiesDeliverAnExecutedOrder() throws Exception {
        given().post("/v1/exchange/auctions/987654322/sim/delivery").then().statusCode(409);
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id, bid(51, 400_000, 95, 5_000, 6_000_000)), 202, null);
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        given().post("/v1/exchange/auctions/" + id + "/sim/delivery").then().statusCode(409);     // not executed yet
        given().get("/v1/exchange/auctions/" + id + "/fulfilment").then().statusCode(404);      // nothing delivered yet
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-7\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200).body("fulfilled", equalTo(true));
        given().post("/v1/exchange/auctions/" + id + "/sim/delivery").then().statusCode(200)
                .body("verified", equalTo(true))
                .body("escrow.releasedMinor", equalTo(0));                                       // paid out after capture
        given().post("/v1/exchange/auctions/" + id + "/sim/delivery").then().statusCode(200).body("verified", equalTo(true));
        given().get("/v1/exchange/auctions/" + id + "/fulfilment").then().statusCode(200).body("verified", equalTo(true));
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200)
                .body("artifacts.type", hasItem("fulfillment"));
    }

    /** A partner's agent signs its answer to one order (RFC 9421; the contract is in api/openapi). */
    private static void signAnswer(com.sun.net.httpserver.HttpExchange ex, byte[] answer, java.security.KeyPair pair) {
        try {
            var b64 = java.util.Base64.getUrlEncoder().withoutPadding();
            byte[] spki = pair.getPublic().getEncoded();
            String keyId = b64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(
                    ("{\"crv\":\"Ed25519\",\"kty\":\"OKP\",\"x\":\"" + b64.encodeToString(java.util.Arrays.copyOfRange(spki, 12, 44)) + "\"}").getBytes()));
            String digest = dev.difme.exchange.rails.agent.AgentSignatures.contentDigest(answer);
            String params = "(\"@status\" \"content-digest\" \"content-digest\";req \"idempotency-key\";req);keyid=\"" + keyId + "\";tag=\"difme-purchase-answer\"";
            var s = java.security.Signature.getInstance("Ed25519");
            s.initSign(pair.getPrivate());
            s.update(("\"@status\": 200\n\"content-digest\": " + digest + "\n\"content-digest\";req: " + ex.getRequestHeaders().getFirst("Content-Digest")
                    + "\n\"idempotency-key\";req: " + ex.getRequestHeaders().getFirst("Idempotency-Key") + "\n\"@signature-params\": " + params).getBytes());
            ex.getResponseHeaders().add("Content-Digest", digest);
            ex.getResponseHeaders().add("Signature-Input", "a=" + params);
            ex.getResponseHeaders().add("Signature", "a=:" + java.util.Base64.getEncoder().encodeToString(s.sign()) + ":");
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An order the winner's agent took but didn't answer: 503 and nobody else buys; asked again, the same order's answer counts. */
    @Test
    void anUnansweredPurchaseIsAskedForAgain() throws Exception {
        java.util.List<String> keys = new java.util.concurrent.CopyOnWriteArrayList<>();
        var pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var agent = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/v1/purchases", ex -> {
            ex.getRequestBody().readAllBytes();
            keys.add(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            if (keys.size() > 1) {
                byte[] out = "{\"responseCode\":\"00\",\"reference\":\"ord_2\"}".getBytes();
                signAnswer(ex, out, pair);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
            }
            ex.close();
        });
        agent.start();
        String url = "http://127.0.0.1:" + agent.getAddress().getPort(), key = java.util.Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        given().contentType(ContentType.JSON).body(java.util.Map.of("url", url)).put("/v1/exchange/partners/64/agent").then().statusCode(400);
        given().contentType(ContentType.JSON).body(java.util.Map.of("url", url + "?x", "publicKey", key)).put("/v1/exchange/partners/64/agent").then().statusCode(400);
        given().contentType(ContentType.JSON).body(java.util.Map.of("url", url, "publicKey", key)).put("/v1/exchange/partners/64/agent").then().statusCode(200);
        try {
            long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            String path = "/v1/exchange/auctions/" + id;
            expect(place(id, bid(64, 400_000, 95, 5_000, 6_000_000)), 202, null);
            expect(place(id, bid(65, 450_000, 90, 5_000, 6_000_000)), 202, null);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && given().get(path).jsonPath().get("award") == null) Thread.sleep(20);
            int winner = given().get(path).jsonPath().getInt("award.winner.nodeRef");
            org.junit.jupiter.api.Assertions.assertEquals(64, winner);
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}").post(path + "/execute").then().statusCode(503)
                    .header("Retry-After", equalTo("5")).body("error", org.hamcrest.Matchers.containsString("not finished"));
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}").post(path + "/execute").then().statusCode(200)
                    .body("fulfilled", equalTo(true)).body("boughtBy", equalTo(64)).body("attempts.size()", equalTo(1));
            org.junit.jupiter.api.Assertions.assertEquals(2, keys.size());
            org.junit.jupiter.api.Assertions.assertEquals(keys.get(0), keys.get(1));
        } finally {
            given().delete("/v1/exchange/partners/64/agent").then().statusCode(204);
            agent.stop(0);
        }
    }

    /** §11.1 FAIL path: raw features → server-side score replaces the client's; no scorer → RISK_UNSCORED (fails closed). */
    @Test
    void serverSideRiskScoring() throws Exception {
        var stub = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 18091), 0);
        stub.createContext("/v1/score", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes());
            boolean risky = body.contains("\"amountZscore\":6.5");
            byte[] out = (risky ? "{\"probability\":0.98,\"riskScore\":20,\"decision\":\"BLOCK\",\"model\":\"stub\"}"
                                : "{\"probability\":0.01,\"riskScore\":990,\"decision\":\"ALLOW\",\"model\":\"stub\"}").getBytes();
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        stub.start();
        String base = "{\"riskScore\": 999, \"offerSanctioned\": true, \"listMinor\": 2000000, \"discountBps\": 2000, "
                + "\"feeMinor\": 20000, \"maxPriceMinor\": 1900000, \"fraudFeatures\": %s}";
        String safe = "{\"amountZscore\":0.2,\"txnCount1h\":1,\"distinctCounterparties24h\":2,\"geoJumpKm1h\":3,\"newDeviceFlag\":0,\"edgeScoreMean24h\":860}";
        String risky = "{\"amountZscore\":6.5,\"txnCount1h\":14,\"distinctCounterparties24h\":18,\"geoJumpKm1h\":1400,\"newDeviceFlag\":1,\"edgeScoreMean24h\":280}";
        try {
            given().contentType(ContentType.JSON).body(base.formatted(safe))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).body("riskSource", equalTo("server:stub"));
            // the client claimed 999; the server's 20 is what the pack rules see
            given().contentType(ContentType.JSON).body(base.formatted(risky))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(422);
        } finally {
            stub.stop(0);
        }
        given().contentType(ContentType.JSON).body(base.formatted(safe))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(422).body("findings[0].code", equalTo("RISK_UNSCORED"));
        given().contentType(ContentType.JSON).body(intent(900, 9_500_000))                  // no features: edge score as before
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).body("riskSource", equalTo("edge"));
    }

    /**
     * ADR-018 (owner 2026-12-05/06): a merchant that authorises the partner's card at purchase and presents it at
     * shipment: the buyer's hold is extended until then; when the issuer declines an extension the hold is captured at
     * once, but the partner is paid only once the window closes. The merchant's presentment presents the buyer's card.
     * A buyer whose card declines the hold gets no purchase; nobody able to buy voids the hold.
     */
    @Test
    void buyersCardHoldIsExtendedCapturedEarlyOnDeclineAndPaidOutAfterTheWindow() throws Exception {
        exchange.rails().checkout.presentLater(true);
        try {
            presentLater();
        } finally {
            exchange.rails().checkout.presentLater(false);
        }
    }

    private void presentLater() throws Exception {
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id, bid(71, 400_000, 95, 5_000, 6_000_000)), 202, null);
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200).body("fulfilled", equalTo(true));
        String cardId = "escrow-auction-" + id;
        var held = exchange.rails().cardHolds.get(cardId);
        long validity = exchange.rails().cardHolds.validityMs();
        // not delivered yet; a day before the hold lapses (inside the 2-day margin) the pass extends it
        var steps = exchange.escrowPass(held.validUntilMs() - 86_400_000L);
        org.junit.jupiter.api.Assertions.assertTrue(steps.stream().anyMatch(st -> st.auctionId() == id && st.action().equals("extend") && st.code().equals("00")), steps.toString());
        var extended = exchange.rails().cardHolds.get(cardId);
        org.junit.jupiter.api.Assertions.assertEquals(1, extended.extensions());
        org.junit.jupiter.api.Assertions.assertEquals(held.validUntilMs() - 86_400_000L + validity, extended.validUntilMs());
        // the issuer declines the next extension: captured early, but no pay-out (the order is not even delivered)
        exchange.rails().buyerCard.declineExtensions(true);
        try {
            steps = exchange.escrowPass(extended.validUntilMs() - 3_600_000L);
        } finally {
            exchange.rails().buyerCard.declineExtensions(false);
        }
        org.junit.jupiter.api.Assertions.assertTrue(steps.stream().anyMatch(st -> st.auctionId() == id && st.action().equals("capture-early")), steps.toString());
        org.junit.jupiter.api.Assertions.assertEquals(8_500_000, exchange.rails().cardHolds.get(cardId).capturedMinor());
        given().get("/v1/exchange/auctions/" + id + "/payout").then().statusCode(404);
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.rails.EscrowPort.State.HELD,
                exchange.rails().escrow.get("auction-" + id).state());                         // the money waits in escrow
        // delivered: the window (0 in tests) has closed, so the next pass pays out
        given().post("/v1/exchange/auctions/" + id + "/sim/delivery").then().statusCode(200).body("verified", equalTo(true));
        given().post("/v1/exchange/escrow/run").then().statusCode(200);
        given().get("/v1/exchange/auctions/" + id + "/payout").then().statusCode(200)
                .body("capturedMinor", equalTo(8_500_000)).body("principalMinor", equalTo(8_000_000));
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200).body("artifacts.type", hasItem("settlement"));
        given().post("/v1/exchange/auctions/" + id + "/presentment").then().statusCode(200).body("detail", equalTo("already captured"));

        // the merchant presents the partner's card at shipment: the buyer's card is presented at once, paid out later
        long id3 = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id3, bid(73, 400_000, 95, 5_000, 6_000_000)), 202, null);
        deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id3).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}")
                .post("/v1/exchange/auctions/" + id3 + "/execute").then().statusCode(200)
                .body("fulfilled", equalTo(true)).body("escrow.state", equalTo("PENDING_CAPTURE"));
        given().post("/v1/exchange/auctions/987654323/presentment").then().statusCode(409);
        given().post("/v1/exchange/auctions/" + id3 + "/presentment").then().statusCode(200)
                .body("action", equalTo("capture")).body("code", equalTo("00"));
        org.junit.jupiter.api.Assertions.assertEquals(8_500_000, exchange.rails().cardHolds.get("escrow-auction-" + id3).capturedMinor());
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.rails.EscrowPort.State.HELD,
                exchange.rails().escrow.get("auction-" + id3).state());
        given().get("/v1/exchange/auctions/" + id3 + "/payout").then().statusCode(404);        // not delivered yet

        // a buyer whose card declines the hold: no partner is asked to buy, nothing is held
        long id2 = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id2, bid(72, 400_000, 95, 5_000, 6_000_000)), 202, null);
        deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id2).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        exchange.rails().buyerCard.declinePreAuthFor("buyer-" + id2);
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}")
                .post("/v1/exchange/auctions/" + id2 + "/execute").then().statusCode(200)
                .body("fulfilled", equalTo(false)).body("attempts.size()", equalTo(0))
                .body("escrow.state", equalTo("REFUNDED"));
        org.junit.jupiter.api.Assertions.assertEquals("51", exchange.rails().cardHolds.get("escrow-auction-" + id2).code());
    }

    /**
     * ADR-018, Visa: no zero-amount extension, so a buyer's hold about to lapse before the merchant presents is
     * re-authorised for the full amount under a new network id and the replaced authorisation reversed; a declined
     * re-authorisation captures nothing before presentment (the old hold stands); the presentment captures the live one.
     */
    @Test
    void visaHoldIsReauthorisedBeforeItLapsesAndCapturedAtPresentment() throws Exception {
        var card = exchange.rails().buyerCard;
        exchange.rails().checkout.presentLater(true);
        card.visa(true);
        try {
            long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            expect(place(id, bid(74, 400_000, 95, 5_000, 6_000_000)), 202, null);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
                Thread.sleep(20);
            }
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}")
                    .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200).body("fulfilled", equalTo(true));
            String cardId = "escrow-auction-" + id;
            var held = exchange.rails().cardHolds.get(cardId);
            org.junit.jupiter.api.Assertions.assertEquals(172_800_000L, held.validUntilMs() - held.createdAtMs());   // 2 days
            long t1 = held.validUntilMs() - 3_600_000L;
            var steps = exchange.escrowPass(t1);
            org.junit.jupiter.api.Assertions.assertTrue(steps.stream().anyMatch(st -> st.auctionId() == id
                    && st.action().equals("reauthorise") && st.code().equals("00")), steps.toString());
            var renewed = exchange.rails().cardHolds.get(cardId);
            org.junit.jupiter.api.Assertions.assertEquals(cardId + "~1", renewed.ref());
            org.junit.jupiter.api.Assertions.assertEquals(t1 + 172_800_000L, renewed.validUntilMs());
            org.junit.jupiter.api.Assertions.assertTrue(card.steps().containsAll(java.util.List.of("reauth " + cardId + "~1 of " + cardId, "void " + cardId)),
                    card.steps().toString());
            // the issuer declines the next re-authorisation: nothing is captured before presentment
            card.declineExtensions(true);
            try {
                steps = exchange.escrowPass(renewed.validUntilMs() - 3_600_000L);
            } finally {
                card.declineExtensions(false);
            }
            org.junit.jupiter.api.Assertions.assertTrue(steps.stream().anyMatch(st -> st.auctionId() == id
                    && st.action().equals("reauthorise") && st.code().equals("05")), steps.toString());
            org.junit.jupiter.api.Assertions.assertTrue(steps.stream().noneMatch(st -> st.auctionId() == id && st.action().startsWith("capture")));
            var still = exchange.rails().cardHolds.get(cardId);
            org.junit.jupiter.api.Assertions.assertTrue(still.authorised());
            org.junit.jupiter.api.Assertions.assertEquals(cardId + "~1", still.ref());
            // the merchant presents: the live authorisation is captured
            given().post("/v1/exchange/auctions/" + id + "/presentment").then().statusCode(200).body("action", equalTo("capture"));
            org.junit.jupiter.api.Assertions.assertTrue(card.steps().contains("capture " + cardId + "~1"), card.steps().toString());
            org.junit.jupiter.api.Assertions.assertEquals(8_500_000, exchange.rails().cardHolds.get(cardId).capturedMinor());
        } finally {
            card.visa(false);
            exchange.rails().checkout.presentLater(false);
        }
    }

    /**
     * CLOB (ADR-018): a partner posts standing offers from its mandate (floor and budget enforced); a buyer's IOC intent
     * is taken at once by the cheapest offer that can fund the whole A, at that offer's yield, and becomes an ordinary
     * award (mandate budget drawn, executable); a GTC intent outside every offer rests and can be cancelled (no match);
     * an IOC that cannot fill is no match. A = 2,000,000 for list 2,500,000 at 20% off (the pack caps an order at 25,000).
     */
    @Test
    void clobOffersAndIntentsTradeAndBecomeAwards() throws Exception {
        String m = """
                {"partnerRef": "bp-clob", "limitMinor": 10000000, "maxPerOrderMinor": 2500000, "minYieldPct": 4,
                 "depositMinor": 1800000, "budgetTotalMinor": 10000000, "merchantCount": 3, "goodsCount": 12,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""";
        long mid = given().contentType(ContentType.JSON).body(m).post("/v1/exchange/fr01-buy/mandates").then().statusCode(201)
                .extract().jsonPath().getLong("mandateId");
        String book = "/v1/exchange/fr01-buy/book";
        String small = """
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2500000, "discountBps": 2000,
                 "feeMinor": 25000, "maxPriceMinor": 2450000}""";
        try {
            long o1 = given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 500, \"capacityMinor\": 6000000}")
                    .post(book + "/offers").then().statusCode(201).body("state", equalTo("RESTING")).extract().jsonPath().getLong("orderId");
            long o2 = given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 450, \"capacityMinor\": 1000000}")
                    .post(book + "/offers").then().statusCode(201).extract().jsonPath().getLong("orderId");
            given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 300, \"capacityMinor\": 5000000}")
                    .post(book + "/offers").then().statusCode(422).body("error", org.hamcrest.Matchers.containsString("floor"));
            given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 500, \"capacityMinor\": 40000000}")
                    .post(book + "/offers").then().statusCode(422).body("error", org.hamcrest.Matchers.containsString("budget"));
            given().contentType(ContentType.JSON).body("{\"mandateId\": 1, \"yieldBps\": 500, \"capacityMinor\": 1}")
                    .post("/v1/exchange/nope/book/offers").then().statusCode(404);

            // IOC: 450 cannot fund 2,000,000 whole, so 500 takes it: yield 100,000
            long id = given().contentType(ContentType.JSON).body(small).post(book + "/intents")
                    .then().statusCode(202).body("state", equalTo("FILLED")).body("tif", equalTo("IOC"))
                    .extract().jsonPath().getLong("auctionId");
            given().get("/v1/exchange/auctions/" + id).then().statusCode(200)
                    .body("award.winner.askMinor", equalTo(100_000)).body("award.mandateId", equalTo(mid))
                    .body("award.split.a", equalTo(2_000_000));
            given().get("/v1/exchange/fr01-buy/mandates/" + mid).then().statusCode(200).body("budgetLeftMinor", equalTo(8_000_000));
            given().get(book).then().statusCode(200)
                    .body("offers.yieldBps", equalTo(java.util.List.of(450, 500)))
                    .body("offers.quantityMinor", equalTo(java.util.List.of(1_000_000, 4_000_000)));
            given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-9\"}")
                    .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200).body("fulfilled", equalTo(true));

            // the buyer's room is 79,999 (399 bps of A): GTC rests, then is cancelled with no match; IOC is no match
            String tight = """
                    {"riskScore": 900, "offerSanctioned": true, "listMinor": 2500000, "discountBps": 2000,
                     "feeMinor": 420000, "maxPriceMinor": 2450000}""";
            long g = given().contentType(ContentType.JSON).body(tight).post(book + "/intents?tif=GTC")
                    .then().statusCode(202).body("state", equalTo("RESTING")).extract().jsonPath().getLong("orderId");
            given().get("/v1/exchange/auctions/" + g).then().statusCode(200).body("status", equalTo("OPEN"));
            given().get(book).then().statusCode(200).body("intents.yieldBps", equalTo(java.util.List.of(399)));
            given().delete(book + "/orders/" + g).then().statusCode(200).body("state", equalTo("CANCELLED"));
            given().delete(book + "/orders/" + g).then().statusCode(404);
            given().get("/v1/exchange/auctions/" + g).then().statusCode(200).body("ranked", equalTo(0));
            given().contentType(ContentType.JSON).body(tight).post(book + "/intents")
                    .then().statusCode(202).body("state", equalTo("UNFILLED_IOC"));
            given().contentType(ContentType.JSON).body(tight).post(book + "/intents?tif=FOK").then().statusCode(400);
            given().get(book + "/orders/" + o1).then().statusCode(200).body("remainingMinor", equalTo(4_000_000));
            given().delete(book + "/orders/" + o1).then().statusCode(200);
            given().delete(book + "/orders/" + o2).then().statusCode(200);
            given().get(book).then().statusCode(200).body("offers.size()", equalTo(0));

            // pausing the mandate withdraws its resting offers: an IOC that only it could fund is then no match
            long o3 = given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 500, \"capacityMinor\": 4000000}")
                    .post(book + "/offers").then().statusCode(201).extract().jsonPath().getLong("orderId");
            given().contentType(ContentType.JSON).body("{\"status\":\"PAUSED\"}")
                    .post("/v1/exchange/fr01-buy/mandates/" + mid + "/status").then().statusCode(200);
            given().get(book + "/orders/" + o3).then().statusCode(200).body("state", equalTo("CANCELLED"));
            given().get(book).then().statusCode(200).body("offers.size()", equalTo(0));
            given().contentType(ContentType.JSON).body(small).post(book + "/intents")
                    .then().statusCode(202).body("state", equalTo("UNFILLED_IOC"));
        } finally {   // a standing mandate would bid in other tests' auctions
            given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}")
                    .post("/v1/exchange/fr01-buy/mandates/" + mid + "/status").then().statusCode(200);
        }
    }

    /** FR-01 return: two-leg refund inside the window; the partner keeps only the yield on what was kept. */
    @Test
    void halfReturnRefundsTheBuyerAndVoidsHalfTheYield() throws Exception {
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(id, bid(61, 400_000, 95, 5_000, 6_000_000)), 202, null);
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        given().contentType(ContentType.JSON).body("{}").post("/v1/exchange/auctions/" + id + "/returns").then().statusCode(409);  // not bought
        given().contentType(ContentType.JSON).body("{\"merchantId\": \"m-8\"}")
                .post("/v1/exchange/auctions/" + id + "/execute").then().statusCode(200);
        given().post("/v1/exchange/auctions/" + id + "/sim/delivery").then().statusCode(200);
        // Test profile: return window 0, so over HTTP the window has already closed...
        given().contentType(ContentType.JSON).body("{}").post("/v1/exchange/auctions/" + id + "/returns").then().statusCode(409)
                .body("error", equalTo("the return window has closed"));
        given().contentType(ContentType.JSON).body("{\"fractionBps\": 0}").post("/v1/exchange/auctions/" + id + "/returns").then().statusCode(400);
        // ...so the half return is made at a time inside it. A = 8,000,000, Y = 400,000, F = 100,000, B = 8,500,000.
        // It comes before the pay-out (ADR-018): the buyer's half of B is refunded out of escrow to the buyer's card, and
        // the partner keeps the merchant's refund in place of half of A (no clawback).
        // Asking refunds nothing: the pay-out and the yield wait for the store's own signed credit note.
        org.junit.jupiter.api.Assertions.assertNull(exchange.confirmReturn(id, null, 0));        // nothing asked for yet
        var asked = exchange.requestReturn(id, 5_000, 0);
        org.junit.jupiter.api.Assertions.assertEquals(asked, exchange.requestReturn(id, 5_000, 1)); // a repeat is the same request
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> exchange.requestReturn(id, 10_000, 1));
        org.junit.jupiter.api.Assertions.assertNull(exchange.returned(id));
        long lapse = asked.confirmByMs();
        exchange.escrowPass(lapse - 1);
        org.junit.jupiter.api.Assertions.assertNull(exchange.payout(id), "the pay-out waits while a return is open");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> exchange.settle(id, lapse - 1));
        org.junit.jupiter.api.Assertions.assertEquals(Exchange.ReturnState.LAPSED, exchange.returnRequest(id, lapse).state());
        org.junit.jupiter.api.Assertions.assertEquals(Exchange.ReturnState.WITHDRAWN, exchange.withdrawReturn(id, 1).state());
        org.junit.jupiter.api.Assertions.assertNull(exchange.confirmReturn(id, exchange.simParties().takeBack(id, "m-8", 4_000_000, 1), 1));
        exchange.requestReturn(id, 5_000, 2);
        // Another store's note, another amount, or an altered note changes nothing.
        var good = exchange.simParties().takeBack(id, "m-8", 4_000_000, 3);
        for (var bad : java.util.List.of(exchange.simParties().takeBack(id, "m-9", 4_000_000, 3), exchange.simParties().takeBack(id, "m-8", 8_000_000, 3),
                new ProofOfReturn.CreditNote(good.creditNoteId(), "m-8", id, 4_000_000, "INR", 4, good.signature()))) {
            var refused = exchange.confirmReturn(id, bad, 3);
            org.junit.jupiter.api.Assertions.assertFalse(refused.problems().isEmpty());
            org.junit.jupiter.api.Assertions.assertNull(exchange.returned(id));
        }
        var ret = exchange.confirmReturn(id, good, 3).refund();
        given().get("/v1/exchange/auctions/" + id + "/returns").then().statusCode(200)
                .body("request.state", equalTo("CONFIRMED")).body("refund.buyerRefundMinor", equalTo(4_250_000));
        given().delete("/v1/exchange/auctions/" + id + "/returns").then().statusCode(409);
        given().post("/v1/exchange/auctions/" + id + "/sim/return").then().statusCode(409);
        org.junit.jupiter.api.Assertions.assertEquals(4_000_000, ret.merchantRefundMinor());   // leg 1: merchant → partner card
        org.junit.jupiter.api.Assertions.assertEquals(0, ret.partnerClawbackMinor());          // ...kept, paid less A later
        org.junit.jupiter.api.Assertions.assertEquals(200_000, ret.yieldVoidedMinor());
        org.junit.jupiter.api.Assertions.assertEquals(50_000, ret.feeReversedMinor());
        org.junit.jupiter.api.Assertions.assertEquals(4_250_000, ret.buyerRefundMinor());      // leg 2: half of B
        org.junit.jupiter.api.Assertions.assertEquals(4_250_000, ret.escrow().refundedMinor()); // back to the buyer's card
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> exchange.requestReturn(id, 5_000, 0));
        given().post("/v1/exchange/escrow/run").then().statusCode(200);                    // pays out the half that was kept
        org.junit.jupiter.api.Assertions.assertEquals(8_500_000, exchange.rails().cardHolds.get("escrow-auction-" + id).capturedMinor());
        given().get("/v1/exchange/auctions/" + id + "/payout").then().statusCode(200)
                .body("principalMinor", equalTo(4_000_000)).body("feeMinor", equalTo(50_000));
        // Settlement pays the partner only the yield on the half that was kept, and the hold balances exactly.
        given().post("/v1/exchange/auctions/" + id + "/settle").then().statusCode(200)
                .body("releasedMinor", equalTo(4_000_000 + 50_000 + 200_000))
                .body("refundedMinor", equalTo(4_250_000))
                .body("state", equalTo("SETTLED"));
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200).body("artifacts.type", hasItem("refund"));
        // The operator's order list shows where this order stands, from the exchange's own records.
        var row = given().get("/v1/exchange/orders?state=PARTLY_RETURNED&limit=500").then().statusCode(200)
                .body("totals.orders", org.hamcrest.Matchers.greaterThan(0))
                .extract().jsonPath().getMap("orders.find { it.auctionId == " + id + "L }");
        org.junit.jupiter.api.Assertions.assertNotNull(row, "order " + id + " listed as PARTLY_RETURNED");
        org.junit.jupiter.api.Assertions.assertEquals(4_250_000, ((Number) row.get("refundedMinor")).longValue());
        org.junit.jupiter.api.Assertions.assertEquals(8_500_000, ((Number) row.get("bMinor")).longValue());
        org.junit.jupiter.api.Assertions.assertEquals("SETTLED", ((java.util.Map<?, ?>) row.get("escrow")).get("state"));
        org.junit.jupiter.api.Assertions.assertTrue(((Number) row.get("closedAtMs")).longValue() > 0);
        given().get("/v1/exchange/orders?pack=nope").then().statusCode(404);
        // File-based report for regulators (2026-11-21): today's orders as signed JSON and as CSV.
        String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString();
        var rep = given().get("/v1/exchange/reports/orders?format=json&from=" + today).then().statusCode(200)
                .header("Content-Disposition", org.hamcrest.Matchers.containsString("difme-orders-all-" + today + ".json"))
                .extract();
        var doc = rep.jsonPath();
        java.util.List<java.util.Map<String, Object>> rows = doc.getList("rows");
        var mine = rows.stream().filter(r -> ((Number) r.get("auctionId")).longValue() == id).findFirst().orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("PARTLY_RETURNED", mine.get("state"));
        org.junit.jupiter.api.Assertions.assertEquals(Boolean.TRUE, mine.get("evidenceVerified"));
        // The digest is over the compact JSON of `rows` exactly as served; the signature verifies with the published key.
        try {
            var tree = new com.fasterxml.jackson.databind.ObjectMapper().readTree(rep.asByteArray());
            byte[] rowsJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(tree.get("rows"));
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(rowsJson);
            org.junit.jupiter.api.Assertions.assertEquals(java.util.HexFormat.of().formatHex(digest), doc.getString("meta.rowsSha256"));
            org.junit.jupiter.api.Assertions.assertEquals(doc.getString("meta.rowsSha256"), rep.header("X-Report-SHA256"));
            String keyB64 = given().get("/v1/exchange/keys").jsonPath().getString(doc.getString("meta.signedBy"));
            var key = java.security.KeyFactory.getInstance("Ed25519").generatePublic(new java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(keyB64)));
            var sig = java.security.Signature.getInstance("Ed25519");
            sig.initVerify(key);
            sig.update(digest);
            org.junit.jupiter.api.Assertions.assertTrue(sig.verify(java.util.Base64.getDecoder().decode(doc.getString("meta.signatureEd25519"))), "report signature");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        String csv = given().get("/v1/exchange/reports/orders?format=csv&from=" + today + "&to=" + today).then().statusCode(200)
                .contentType(org.hamcrest.Matchers.startsWith("text/csv")).extract().asString();
        org.junit.jupiter.api.Assertions.assertTrue(csv.startsWith("closedAt,auctionId,pack,state,merchant,bMinor"), csv.substring(0, 80));
        org.junit.jupiter.api.Assertions.assertTrue(csv.contains("," + id + ",fr01-buy,PARTLY_RETURNED,"), "row for " + id);
        given().get("/v1/exchange/reports/orders?from=21-11-2026").then().statusCode(400);
        given().get("/v1/exchange/reports/orders?format=pdf").then().statusCode(400);
    }

    /** Registered PAUSED (the partner's card mandate still waits for the passkey) and without a deposit: given the required one. */
    @Test
    void mandateCanStartPausedWithTheRequiredDeposit() {
        given().contentType(ContentType.JSON).body(mandate(0, 5)).queryParam("status", "REVOKED")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(400);
        var reg = given().contentType(ContentType.JSON).body(mandate(0, 5)).queryParam("status", "PAUSED")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201)
                .body("status", equalTo("PAUSED")).body("depositMinor", equalTo(1_440_000)).body("depositRequiredMinor", equalTo(1_440_000))
                .extract().jsonPath();
        long m = reg.getLong("mandateId");
        String path = "/v1/exchange/fr01-buy/mandates/" + m;
        given().get(path).then().statusCode(200).body("status", equalTo("PAUSED")).body("standing", equalTo(false))
                .body("nodeRef", equalTo(reg.getInt("nodeRef")));
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expectError(place(id, bid(mandateNow(m).getInt("nodeRef"), 400_000, 90, 5_000, 6_000_000).replace("\"validityDays\": 30}", "\"validityDays\": 30, \"mandateId\": " + m + "}")),
                409, "mandate is paused");
        given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}").post(path + "/status").then().statusCode(200);
    }

    /** A paused mandate stops standing and its bids are refused; resume restores it; revoke is final. */
    @Test
    void mandateCanBePausedResumedAndRevoked() {
        long m = given().contentType(ContentType.JSON).body(mandate(1_440_000, 5))
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
        String path = "/v1/exchange/fr01-buy/mandates/" + m;
        given().get(path).then().statusCode(200).body("status", equalTo("ACTIVE"));
        given().contentType(ContentType.JSON).body("{\"status\":\"PAUSED\"}").post(path + "/status").then().statusCode(200)
                .body("status", equalTo("PAUSED")).body("standing", equalTo(false));
        long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        String pausedBid = bid(mandateNow(m).getInt("nodeRef"), 400_000, 90, 5_000, 6_000_000).replace("\"validityDays\": 30}", "\"validityDays\": 30, \"mandateId\": " + m + "}");
        org.junit.jupiter.api.Assertions.assertTrue(pausedBid.contains("\"mandateId\": " + m), pausedBid);
        expectError(place(id, pausedBid), 409, "mandate is paused");
        given().contentType(ContentType.JSON).body("{\"status\":\"ACTIVE\"}").post(path + "/status").then().statusCode(200)
                .body("standing", equalTo(true));
        given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}").post(path + "/status").then().statusCode(200)
                .body("status", equalTo("REVOKED")).body("standing", equalTo(false));
        given().contentType(ContentType.JSON).body("{\"status\":\"ACTIVE\"}").post(path + "/status").then().statusCode(409);
        given().contentType(ContentType.JSON).body("{\"status\":\"SOMETHING\"}").post(path + "/status").then().statusCode(400);
        given().contentType(ContentType.JSON).body("{\"status\":\"PAUSED\"}").post("/v1/exchange/fr01-buy/mandates/1/status").then().statusCode(404);
    }

    /** A partner's custom rules run at bid time: REJECT means no bid, FLAG bids and is recorded in the evidence. */
    @Test
    void customRulesDecideWhetherAMandateBids() {
        String rules = """
                {"fields": [{"key": "shop", "label": "Merchant", "type": "string", "expr": "merchant"},
                            {"key": "amount", "label": "Card amount", "type": "number", "expr": "amount"}],
                 "rules": [{"tests": {"shop": "not(\\"Shop A\\")"}, "action": "REJECT", "message": "Only Shop A."},
                           {"tests": {"amount": "> 15000"}, "action": "FLAG", "message": "Big order."}],
                 "defaultAction": "APPROVE"}""";
        String m = mandate(1_440_000, 5).replace("\"cardJurisdiction\": \"IN_DOMESTIC_AFA\"}", "\"cardJurisdiction\": \"IN_DOMESTIC_AFA\", \"customRules\": " + rules + "}");
        long mid = given().contentType(ContentType.JSON).body(m).post("/v1/exchange/fr01-buy/mandates").then().statusCode(201)
                .extract().jsonPath().getLong("mandateId");
        String intentAt = """
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
                 "maxPriceMinor": 1900000, "order": {"merchant": "%s"}}""";
        String bidWith = bid(mandateNow(mid).getInt("nodeRef"), 64_000, 90, 5_000, 6_000_000).replace("\"validityDays\": 30}", "\"validityDays\": 30, \"mandateId\": " + mid + "}");
        long shopB = given().contentType(ContentType.JSON).body(intentAt.formatted("Shop B")).post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expectFirst(place(shopB, bidWith), 422, "CUSTOM_RULE_REJECT", "Only Shop A.");
        long shopA = given().contentType(ContentType.JSON).body(intentAt.formatted("Shop A")).post("/v1/exchange/fr01-buy/intents")
                .then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(shopA, bidWith), 202, null);
        // A = 16,000 > 15,000: the FLAG rule matched; the bid went in and the flag is in the auction's evidence.
        given().get("/v1/exchange/auctions/" + shopA + "/evidence").then().statusCode(200)
                .body("artifacts.find { it.type == 'policy' }.payload.message", equalTo("Big order."));
        // Unsafe or malformed rules are refused at registration, with the reason.
        String bad = mandate(1_440_000, 5).replace("\"cardJurisdiction\": \"IN_DOMESTIC_AFA\"}", "\"cardJurisdiction\": \"IN_DOMESTIC_AFA\", \"customRules\": "
                + "{\"fields\": [{\"key\": \"x\", \"label\": \"x\", \"type\": \"number\", \"expr\": \"count(for i in 1..999999999 return i)\"}], \"rules\": [], \"defaultAction\": \"APPROVE\"}}");
        given().contentType(ContentType.JSON).body(bad).post("/v1/exchange/fr01-buy/mandates").then().statusCode(422)
                .body("error", equalTo("custom rules not accepted"));
        // The factory's preview.
        given().contentType(ContentType.JSON).body("{\"table\": " + rules + ", \"order\": {\"merchant\": \"Shop B\", \"amount\": 100}}")
                .post("/v1/exchange/custom-rules/check").then().statusCode(200)
                .body("ok", equalTo(true)).body("outcome.action", equalTo("REJECT"));
    }

    /** A body that isn't text in any encoding JSON allows is the caller's mistake (400), never a server error. */
    @Test
    void undecodableBodyIsABadRequest() throws Exception {
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            for (byte[] body : java.util.List.of(new byte[] {(byte) 0xC3, (byte) 0xA9, 0, 0}, new byte[] {0, 0, (byte) 0xFF, (byte) 0xFE},
                    new byte[] {'{', '"', (byte) 0xC3, (byte) 0x28, '"', ':', '1', '}'}, new byte[] {0, 0, 0, '{', 0x7F, 0, 0, 0})) {
                var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(io.restassured.RestAssured.baseURI + ":"
                        + io.restassured.RestAssured.port + "/v1/exchange/fr01-buy/attributes")).header("Content-Type", "application/json")
                        .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                org.junit.jupiter.api.Assertions.assertEquals(400, r.statusCode(), java.util.HexFormat.of().formatHex(body) + " " + r.body());
            }
        }
    }

    /** The operator's master list of order attributes: what custom rules may name and what intents may carry. */
    @Test
    void uploadedAttributesBecomeUsableInRulesAndIntents() {
        given().get("/v1/exchange/fr01-buy/attributes").then().statusCode(200)
                .body("builtIn.key", hasItem("amount")).body("attributes.key", hasItem("merchant"));
        given().contentType(ContentType.JSON).body("""
                {"attributes": [{"key": "Bad Key", "type": "number"}, {"key": "amount", "type": "number"}, {"key": "x", "type": "date"}]}""")
                .put("/v1/exchange/fr01-buy/attributes").then().statusCode(422)
                .body("problems", hasItem(org.hamcrest.Matchers.containsString("must start with a lower-case letter")))
                .body("problems", hasItem(org.hamcrest.Matchers.containsString("computed by the exchange")))
                .body("problems", hasItem(org.hamcrest.Matchers.containsString("must be number, string or boolean")));
        // The defaults stay (other tests use merchant), plus two new attributes.
        String list = """
                {"attributes": [{"key": "merchant", "type": "string"}, {"key": "category", "type": "string"}, {"key": "brand", "type": "string"},
                  {"key": "mcc", "type": "string"}, {"key": "quantity", "type": "number"}, {"key": "city", "type": "string"},
                  {"key": "pincode", "type": "string"},
                  {"key": "warrantyYears", "type": "Number", "label": "Warranty (years)", "example": "2"},
                  {"key": "giftWrap", "type": "boolean", "label": "Gift wrapped"}]}""";
        given().contentType(ContentType.JSON).body(list).put("/v1/exchange/fr01-buy/attributes").then().statusCode(200)
                .body("attributes.find { it.key == 'warrantyYears' }.type", equalTo("number"));
        String rules = """
                {"fields": [{"key": "warranty", "label": "Warranty", "type": "number", "expr": "warrantyYears"}],
                 "rules": [{"tests": {"warranty": "< 1"}, "action": "REJECT", "message": "Needs a warranty."}],
                 "defaultAction": "APPROVE"}""";
        String m = mandate(1_440_000, 5).replace("\"cardJurisdiction\": \"IN_DOMESTIC_AFA\"}", "\"cardJurisdiction\": \"IN_DOMESTIC_AFA\", \"customRules\": " + rules + "}");
        long mid = given().contentType(ContentType.JSON).body(m).post("/v1/exchange/fr01-buy/mandates").then().statusCode(201)
                .extract().jsonPath().getLong("mandateId");
        String intentWith = """
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
                 "maxPriceMinor": 1900000, "attributes": %s}""";
        String bidWith = bid(mandateNow(mid).getInt("nodeRef"), 64_000, 90, 5_000, 6_000_000).replace("\"validityDays\": 30}", "\"validityDays\": 30, \"mandateId\": " + mid + "}");
        long none = given().contentType(ContentType.JSON).body(intentWith.formatted("{\"warrantyYears\": 0, \"giftWrap\": true}"))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expectFirst(place(none, bidWith), 422, null, "Needs a warranty.");
        long two = given().contentType(ContentType.JSON).body(intentWith.formatted("{\"warrantyYears\": 2}"))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        expect(place(two, bidWith), 202, null);
        given().contentType(ContentType.JSON).body(intentWith.formatted("{\"colour\": \"red\"}"))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(400).body("error", equalTo("unknown attribute colour"));
        given().contentType(ContentType.JSON).body(intentWith.formatted("{\"warrantyYears\": \"two\"}"))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(400).body("error", equalTo("attribute warrantyYears must be a number"));
        // Dropping an attribute an active mandate's rules read is refused, naming the mandate.
        given().contentType(ContentType.JSON).body("{\"attributes\": [{\"key\": \"merchant\", \"type\": \"string\"}]}")
                .put("/v1/exchange/fr01-buy/attributes").then().statusCode(409)
                .body("problems[0]", org.hamcrest.Matchers.containsString("uses “warrantyYears”"));
        // Rules naming something outside the list are refused at registration.
        String unknown = mandate(1_440_000, 5).replace("\"cardJurisdiction\": \"IN_DOMESTIC_AFA\"}", "\"cardJurisdiction\": \"IN_DOMESTIC_AFA\", \"customRules\": "
                + rules.replace("warrantyYears", "insuranceTier") + "}");
        given().contentType(ContentType.JSON).body(unknown).post("/v1/exchange/fr01-buy/mandates").then().statusCode(422)
                .body("problems[0]", org.hamcrest.Matchers.containsString("unknown name “insuranceTier”"));
        // Clean up: a standing mandate left active would bid in other tests' auctions.
        given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}").post("/v1/exchange/fr01-buy/mandates/" + mid + "/status").then().statusCode(200);
    }

    /** Operator settings change what the exchange does: the risk gate, and who wins (scoring weights). */
    @Test
    void operatorSettingsApplyAtRuntime() throws InterruptedException {
        var d = given().get("/v1/exchange/fr01-buy/settings").then().statusCode(200)
                .body("defaults.minRiskScore", equalTo(850)).extract().jsonPath();
        java.util.Map<String, Object> defaults = d.getMap("defaults");
        java.util.function.Function<java.util.Map<String, Object>, String> body = m -> {
            try { return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(java.util.Map.of("settings", m, "by", "test-operator")); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.Consumer<java.util.Map<String, Object>> apply = m ->
                given().contentType(ContentType.JSON).body(body.apply(m)).put("/v1/exchange/fr01-buy/settings").then().statusCode(200);
        try {
            var bad = new java.util.HashMap<>(defaults); bad.put("priceWeight", 0.9); bad.put("windowMs", 1);
            given().contentType(ContentType.JSON).body(body.apply(bad)).put("/v1/exchange/fr01-buy/settings").then().statusCode(422)
                    .body("problems", hasItem("The three weights must add up to 1."))
                    .body("problems", hasItem("The batch window must be 100–1000 ms."));
            // almost 1 is refused as the engine would refuse it, before anything is stored (a fuzzing run, 2026-12-24: 500)
            var near = new java.util.HashMap<>(defaults); near.put("priceWeight", 0.6); near.put("reputationWeight", 0.39999); near.put("latencyWeight", 0.0);
            given().contentType(ContentType.JSON).body(body.apply(near)).put("/v1/exchange/fr01-buy/settings").then().statusCode(422)
                    .body("problems", hasItem("The three weights must add up to 1."));
            given().get("/v1/exchange/fr01-buy/settings").then().body("version", equalTo(d.getInt("version")))
                    .body("settings.priceWeight", equalTo(d.get("settings.priceWeight")));
            // Risk gate: 900 passes at 850, not at 950.
            var strict = new java.util.HashMap<>(defaults); strict.put("minRiskScore", 950);
            apply.accept(strict);
            given().contentType(ContentType.JSON).body(intent(900, 9_500_000)).post("/v1/exchange/fr01-buy/intents").then().statusCode(422)
                    .body("findings.code", hasItem("RISK_TOO_LOW"));
            // Weights: node 101 asks less (better price), node 102 answers faster (better latency). Reputation can't be
            // used here: the exchange ignores self-reported reputation, so two untracked nodes score the same on it.
            for (var w : java.util.List.of(new Object[] {1.0, 0.0, 101}, new Object[] {0.0, 1.0, 102})) {
                var ws = new java.util.HashMap<>(defaults);
                ws.put("priceWeight", w[0]); ws.put("reputationWeight", 0.0); ws.put("latencyWeight", w[1]); ws.put("windowMs", 400);
                apply.accept(ws);
                long id = given().contentType(ContentType.JSON).body(intent(900, 9_500_000)).post("/v1/exchange/fr01-buy/intents")
                        .then().statusCode(202).extract().jsonPath().getLong("auctionId");
                expect(place(id, bid(101, 300_000, 60, 40_000, 6_000_000)), 202, null);
                expect(place(id, bid(102, 600_000, 60, 1_000, 6_000_000)), 202, null);
                long deadline = System.currentTimeMillis() + 10_000;
                while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) Thread.sleep(20);
                given().get("/v1/exchange/auctions/" + id).then().body("award.winner.nodeRef", equalTo(w[2]));
                given().get("/v1/exchange/auctions/" + id + "/evidence").then()
                        .body("artifacts[0].payload.settingsVersion", org.hamcrest.Matchers.greaterThan(0));
            }
            given().get("/v1/exchange/fr01-buy/settings").then().statusCode(200)
                    .body("log.field", hasItem("minRiskScore")).body("log.by", hasItem("test-operator"))
                    .body("version", org.hamcrest.Matchers.greaterThanOrEqualTo(3));
        } finally {
            apply.accept(defaults);   // shared exchange: put the defaults back for the other tests
        }
    }

    static java.util.Map<String, Object> proof(java.security.KeyPair merchant, java.security.KeyPair carrier, long auction,
                                              long amount, long deliveredAt) throws Exception {
        var invoice = new java.util.LinkedHashMap<String, Object>(java.util.Map.of("invoiceId", "inv-" + auction, "merchantId", "m-1",
                "auctionId", auction, "amountMinor", amount, "currency", "INR"));
        var delivery = new java.util.LinkedHashMap<String, Object>(java.util.Map.of("carrier", "bluedart", "trackingId", "BD123",
                "auctionId", auction, "status", "DELIVERED", "deliveredAtMs", deliveredAt));
        invoice.put("signature", sign(merchant, invoice));
        delivery.put("signature", sign(carrier, delivery));
        return java.util.Map.of("invoice", invoice, "delivery", delivery);
    }

    static String sign(java.security.KeyPair k, java.util.Map<String, Object> unsigned) throws Exception {
        var s = java.security.Signature.getInstance("Ed25519");
        s.initSign(k.getPrivate());
        var payload = new java.util.TreeMap<>(unsigned);
        payload.remove("signature");
        s.update(dev.difme.exchange.kernel.Canonical.json(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.Base64.getEncoder().encodeToString(s.sign());
    }

    /** Decided 2026-11-20: the tier comes from the exchange's history, never from the intent or the bid. */
    @Test
    void tierIsEarnedByVerifiedDeliveriesWithAGoodRecord() {
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.kernel.Risk.Tier.COLD_START, Exchange.tierFor(0, null, 3));
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.kernel.Risk.Tier.COLD_START, Exchange.tierFor(2, 90.0, 3));
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.kernel.Risk.Tier.COLD_START, Exchange.tierFor(5, 79.9, 3));
        org.junit.jupiter.api.Assertions.assertEquals(dev.difme.exchange.kernel.Risk.Tier.ESTABLISHED, Exchange.tierFor(3, 80.0, 3));
    }

    /** Decided 2026-11-20: a standing mandate is a resting order; the exchange bids for it as soon as an intent opens. */
    @Test
    void standingMandateBidsAtTheFloorAndIsDrawnDownByTheAward() throws InterruptedException {
        // P = ₹20,000, d = 20 % → A = 1,600,000 (card mandates cap one order at ₹25,000). Budget = exactly one A, so after
        // this award it stops standing and can't bid in other tests' auctions; deposit covers the COLD_START collateral.
        var m = given().contentType(ContentType.JSON).body("""
                {"partnerRef": "standing-1", "limitMinor": 1600000, "maxPerOrderMinor": 1600000, "minYieldPct": 4,
                 "depositMinor": 1200000, "budgetTotalMinor": 1600000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath();
        long mandateId = m.getLong("mandateId");
        var opened = given().contentType(ContentType.JSON).body("""
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000,
                 "feeMinor": 20000, "maxPriceMinor": 1900000}""")
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath();
        org.junit.jupiter.api.Assertions.assertTrue(opened.getInt("standingBids") >= 1);
        long id = opened.getLong("auctionId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("award") == null) {
            Thread.sleep(20);
        }
        int node = given().get("/v1/exchange/fr01-buy/mandates/" + mandateId).jsonPath().getInt("nodeRef");
        given().get("/v1/exchange/auctions/" + id).then().statusCode(200)
                .body("award.winner.nodeRef", equalTo(node))
                .body("award.split.yield", equalTo(64_000));                        // 4 % of A, the mandate's floor
        given().get("/v1/exchange/fr01-buy/mandates/" + mandateId).then().statusCode(200)
                .body("awards", equalTo(1))
                .body("budgetLeftMinor", equalTo(0))
                .body("yieldEarnedMinor", equalTo(64_000))
                .body("yieldByDay." + Exchange.istDay(), equalTo(64_000))   // the day-by-day history the investor chart shows
                .body("standing", equalTo(false));
        given().get("/v1/exchange/fr01-buy/mandates/987654321").then().statusCode(404);
        // The partner list: this mandate's node, with its award and yield.
        var p = given().get("/v1/exchange/fr01-buy/partners").then().statusCode(200).extract().jsonPath()
                .getMap("partners.find { it.partnerRef == 'standing-1' }");
        org.junit.jupiter.api.Assertions.assertNotNull(p);
        org.junit.jupiter.api.Assertions.assertTrue(((Number) p.get("awards")).intValue() >= 1);
        org.junit.jupiter.api.Assertions.assertTrue(((Number) p.get("yieldEarnedMinor")).longValue() >= 64_000);
    }

    /** ADR-052: a recharge or a bill waits one day for both; anything bought, or an unknown area, waits as the pack says. */
    @Test
    void aBillsMoneyWaitsOneDayAndAPurchasesAsThePackSays() {
        String intent = """
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
                 "maxPriceMinor": 1900000, "order": {"merchant": "Shop A"%s}}""";
        var oneDay = new VerticalPack.Waits(1, 1);
        var purchase = new VerticalPack.Waits(exchange.settings("fr01-buy").returnWindowDays(), 7);
        java.util.Map.of(", \"area\": \"bill\"", oneDay, ", \"area\": \"recharge\"", oneDay, ", \"area\": \"shopping\"", purchase,
                ", \"area\": \"other\"", purchase, "", purchase).forEach((area, waits) -> {
            long id = given().contentType(ContentType.JSON).body(intent.formatted(area)).post("/v1/exchange/fr01-buy/intents")
                    .then().statusCode(202).extract().jsonPath().getLong("auctionId");
            org.junit.jupiter.api.Assertions.assertEquals(waits, exchange.waits(id, "fr01-buy"), area);
        });
    }
}
