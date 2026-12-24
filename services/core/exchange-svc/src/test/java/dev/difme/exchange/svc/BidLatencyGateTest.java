package dev.difme.exchange.svc;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NFR-02 latency gate for the whole per-bid path inside the window, not only the engine (MatchingPerfTest covers the
 * engine): admission (the pack's investor_eligibility DMN on the exchange's mandate records, custom rules, reputation)
 * plus the publish onto the matching engine's Aeron stream. Budget: p99 < 100 µs per bid. Every bid here carries a
 * registered mandate with the partner's own custom rules, so every check runs. The same timer is exported as
 * {@code difme_exchange_bid_admission_seconds} and gated on the cluster (ci/fix-check.py).
 */
@QuarkusTest
@TestProfile(BidLatencyGateTest.LongWindow.class)
class BidLatencyGateTest {
    static final long BUDGET_NANOS = 100_000;

    public static class LongWindow implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.exchange.window-override-ms", "5000");
        }
    }

    /**
     * A partner's own rules on the mandate (the PWA's default shape, minus its time-of-day rule): a merchant list, an
     * arithmetic field and a FLAG, so every bid also runs custom rules and records a flag, as a real partner's would.
     */
    static final String CUSTOM_RULES = """
            {"fields": [{"key": "amount", "label": "Card amount", "type": "number", "expr": "amount"},
                        {"key": "merchant", "label": "Merchant", "type": "string", "expr": "merchant"},
                        {"key": "share", "label": "Discount left", "type": "number", "expr": "discountPct - yieldPct * (1 - discountPct / 100)"}],
             "rules": [{"tests": {"merchant": "not(\\"Shop A\\",\\"Shop B\\")"}, "action": "REJECT", "message": "Not my merchant."},
                       {"tests": {"share": "< 10"}, "action": "REJECT", "message": "Too little left for the buyer."},
                       {"tests": {"amount": "> 9000"}, "action": "FLAG", "message": "Large order."}],
             "defaultAction": "APPROVE"}""";

    @Inject BidAdmission admission;

    @Test
    void admissionPlusPublishStaysWithinNfr02() {
        var registered = given().contentType(ContentType.JSON).body("""
                {"partnerRef": "bp-gate", "limitMinor": 5000000000, "maxPerOrderMinor": 2000000, "minYieldPct": 4,
                 "depositMinor": 200000000, "budgetTotalMinor": 4000000000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA", "customRules": %s}""".formatted(CUSTOM_RULES))
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath();
        long mandate = registered.getLong("mandateId");
        int node = registered.getInt("nodeRef");
        ExchangeResource.Partner partner = new ExchangeResource.Partner("A", 0, 0, 0, true, true, 0, 0, mandate);

        measure(node, partner, 40, false);   // warm-up: JIT, caches
        long best = Long.MAX_VALUE;
        for (int round = 1; round <= 3; round++) best = Math.min(best, measure(node, partner, 80, true));
        // Best of three rounds: a shared CI runner's transient noise doesn't fail the build, a real regression (the FEEL
        // interpreter on the bid path was p99 1.9 ms) fails every round.
        assertTrue(best < BUDGET_NANOS, "NFR-02: p99 per bid " + best + " ns must be < 100 µs");

        String metrics = given().get("/q/metrics").then().statusCode(200).extract().asString();
        assertTrue(metrics.contains("difme_exchange_bid_admission_seconds{quantile=\"0.99\""), "admission timer exported");
    }

    /** Opens {@code auctions} auctions with 100 bids each; returns the p99 of admission + publish (ns). */
    long measure(int node, ExchangeResource.Partner partner, int auctions, boolean report) {
        int bidsEach = 100;
        long[] samples = new long[auctions * bidsEach];
        int n = 0;
        for (int a = 0; a < auctions; a++) {
            long id = given().contentType(ContentType.JSON).body("""
                    {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000,
                     "feeMinor": 20000, "maxPriceMinor": 1900000, "order": {"merchant": "Shop A"}}""")
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            for (int i = 0; i < bidsEach; i++) {
                ExchangeResource.Bid bid = new ExchangeResource.Bid(node, 64_000 + i, 0, 1_000, partner);
                long t0 = System.nanoTime();
                BidAdmission.Outcome o = admission.admit(id, bid);
                samples[n++] = System.nanoTime() - t0;
                assertEquals(202, o.status(), String.valueOf(o.body()));
            }
        }
        Arrays.sort(samples);
        long p99 = samples[(int) Math.ceil(samples.length * 0.99) - 1];
        if (report) {
            System.out.printf("bid admission + publish: p50 %d ns, p99 %d ns, p99.9 %d ns over %d bids%n", samples[samples.length / 2],
                    p99, samples[(int) Math.ceil(samples.length * 0.999) - 1], samples.length);
        }
        return p99;
    }
}
