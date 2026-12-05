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
 * registered mandate, so the full set of checks runs. The same timer is exported as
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

    @Inject BidAdmission admission;

    @Test
    void admissionPlusPublishStaysWithinNfr02() {
        long mandate = given().contentType(ContentType.JSON).body("""
                {"partnerRef": "bp-gate", "limitMinor": 500000000, "maxPerOrderMinor": 2000000, "minYieldPct": 4,
                 "depositMinor": 20000000, "budgetTotalMinor": 400000000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
        ExchangeResource.Partner partner = new ExchangeResource.Partner("A", 0, 0, 0, true, true, 0, 0, mandate);

        int warmAuctions = 40, auctions = 120, bidsEach = 100;
        long[] samples = new long[(auctions - warmAuctions) * bidsEach];
        int n = 0;
        for (int a = 0; a < auctions; a++) {
            long id = given().contentType(ContentType.JSON).body("""
                    {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000,
                     "feeMinor": 20000, "maxPriceMinor": 1900000}""")
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
            for (int i = 0; i < bidsEach; i++) {
                ExchangeResource.Bid bid = new ExchangeResource.Bid(10_000 + i, 64_000 + i, 0, 1_000, partner);
                long t0 = System.nanoTime();
                BidAdmission.Outcome o = admission.admit(id, bid);
                long took = System.nanoTime() - t0;
                assertEquals(202, o.status(), String.valueOf(o.body()));
                if (a >= warmAuctions) samples[n++] = took;
            }
        }
        Arrays.sort(samples);
        long p50 = samples[samples.length / 2];
        long p99 = samples[(int) Math.ceil(samples.length * 0.99) - 1];
        long p999 = samples[(int) Math.ceil(samples.length * 0.999) - 1];
        System.out.printf("bid admission + publish: p50 %d ns, p99 %d ns, p99.9 %d ns over %d bids%n", p50, p99, p999, samples.length);
        assertTrue(p99 < BUDGET_NANOS, "NFR-02: p99 per bid " + p99 + " ns must be < 100 µs");

        String metrics = given().get("/q/metrics").then().statusCode(200).extract().asString();
        assertTrue(metrics.contains("difme_exchange_bid_admission_seconds{quantile=\"0.99\""), "admission timer exported");
    }
}
