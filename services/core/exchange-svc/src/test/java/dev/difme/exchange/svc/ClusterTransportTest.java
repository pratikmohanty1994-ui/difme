package dev.difme.exchange.svc;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import dev.difme.exchange.matching.EngineNode;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * exchange-svc on the clustered engine (ADR-032 step 3): a real one-member matching cluster (EngineNode, the same
 * launcher the deployment runs), exchange-svc its client over UDP. An auction opens, two admitted bids go through the
 * cluster's log, the window closes on cluster time and the award, split, collateral and evidence are what the
 * in-process engine produces for the same bids (ExchangeResourceTest.auctionAwardsTheBestScoreWithSplitAndCollateral).
 */
@QuarkusTest
@TestProfile(ClusterTransportTest.OnCluster.class)
class ClusterTransportTest {
    public static class OnCluster implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.exchange.transport", "cluster", "difme.exchange.window-override-ms", "1000");
        }

        @Override
        public List<TestResourceEntry> testResources() {
            return List.of(new TestResourceEntry(Engine.class));
        }
    }

    /** One matching cluster member on localhost, ports offset so they don't meet a real deployment's. */
    public static class Engine implements QuarkusTestResourceLifecycleManager {
        static EngineNode node;
        static String endpoints;

        @Override
        public Map<String, String> start() {
            try {
                var c = new EngineNode.Config(0, List.of("localhost"), Files.createTempDirectory("difme-engine"), 9, 256, 64, 3000);
                node = EngineNode.launch(c);
                endpoints = c.ingressEndpoints();
                return Map.of("difme.exchange.cluster.ingress-endpoints", c.ingressEndpoints());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public void stop() {
            if (node != null) node.close();
        }
    }

    @Inject BidAdmission admission;
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    BidAdmission.Outcome place(long auctionId, String json) throws java.io.IOException {
        return admission.admit(auctionId, JSON.readValue(json, ExchangeResource.Bid.class));
    }

    @Test
    void anAuctionRunsThroughTheMatchingCluster() throws Exception {
        long id = given().contentType(ContentType.JSON).body(ExchangeResourceTest.intent(900, 9_500_000))
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        ExchangeResourceTest.expect(place(id, ExchangeResourceTest.bid(1, 600_000, 80, 20_000, 6_000_000)), 202, null);
        ExchangeResourceTest.expect(place(id, ExchangeResourceTest.bid(2, 400_000, 95, 5_000, 6_000_000)), 202, null);
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline && given().get("/v1/exchange/auctions/" + id).jsonPath().get("ranked") == null) {
            Thread.sleep(20);
        }
        given().get("/v1/exchange/auctions/" + id).then().statusCode(200)
                .body("ranked", equalTo(2))
                .body("top[0].nodeRef", equalTo(2))
                .body("top[1].nodeRef", equalTo(1))
                .body("award.split.a", equalTo(8_000_000))
                .body("award.split.b", equalTo(8_500_000))
                .body("award.collateralMinor", equalTo(5_760_000));
        given().get("/v1/exchange/auctions/" + id + "/evidence").then().statusCode(200)
                .body("artifacts.type", org.hamcrest.Matchers.contains("intent", "authorization"))
                .body("artifacts[1].payload.winnerNode", equalTo(2))
                .body("verdict.seal", equalTo(true));
    }

    /** CLOB over the cluster: the order goes through the Raft log, the fill comes back as a BookEvent and becomes the award. */
    @Test
    void aClobIntentIsFilledThroughTheMatchingCluster() throws Exception {
        String m = """
                {"partnerRef": "bp-clob-cluster", "limitMinor": 10000000, "maxPerOrderMinor": 2500000, "minYieldPct": 4,
                 "depositMinor": 1800000, "budgetTotalMinor": 10000000, "merchantCount": 3, "goodsCount": 12,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""";
        long mid = given().contentType(ContentType.JSON).body(m).post("/v1/exchange/fr01-buy/mandates").then().statusCode(201)
                .extract().jsonPath().getLong("mandateId");
        String book = "/v1/exchange/fr01-buy/book";
        try {
            long offer = given().contentType(ContentType.JSON).body("{\"mandateId\": " + mid + ", \"yieldBps\": 600, \"capacityMinor\": 5000000}")
                    .post(book + "/offers").then().statusCode(201).extract().jsonPath().getLong("orderId");
            awaitState(book, offer, "RESTING");
            long id = given().contentType(ContentType.JSON).body("""
                    {"riskScore": 900, "offerSanctioned": true, "listMinor": 2500000, "discountBps": 2000,
                     "feeMinor": 25000, "maxPriceMinor": 2450000}""").post(book + "/intents").then().statusCode(202)
                    .extract().jsonPath().getLong("orderId");
            awaitState(book, id, "FILLED");
            given().get("/v1/exchange/auctions/" + id).then().statusCode(200)
                    .body("award.winner.askMinor", equalTo(120_000)).body("award.mandateId", equalTo(mid));
            given().get(book + "/orders/" + offer).then().statusCode(200).body("remainingMinor", equalTo(3_000_000));
            given().delete(book + "/orders/" + offer).then().statusCode(200);
            awaitState(book, offer, "CANCELLED");
        } finally {
            given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}")
                    .post("/v1/exchange/fr01-buy/mandates/" + mid + "/status").then().statusCode(200);
        }
    }

    static void awaitState(String book, long orderId, String state) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        String got = null;
        while (System.currentTimeMillis() < deadline) {
            got = given().get(book + "/orders/" + orderId).jsonPath().getString("state");
            if (state.equals(got)) return;
            Thread.sleep(20);
        }
        throw new AssertionError("order " + orderId + " is " + got + ", want " + state);
    }

    @Inject Exchange exchange;

    /**
     * ADR-033 L2: this instance's mandate goes into the cluster's log as a state record; a mandate another replica
     * wrote into the log (another origin) appears in this instance's view without any database.
     */
    @Test
    void mandatesTravelThroughTheLogBetweenReplicas() throws Exception {
        int before = Engine.node.service().stateRecords();
        given().contentType(ContentType.JSON).body(ExchangeResourceTest.mandate(1_440_000, 5).replace("bp-7", "bp-log"))
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201);
        long deadline = System.currentTimeMillis() + 20_000;
        while (Engine.node.service().stateRecords() <= before && System.currentTimeMillis() < deadline) Thread.sleep(20);
        org.junit.jupiter.api.Assertions.assertTrue(Engine.node.service().stateRecords() > before, "the mandate is in the log");

        var terms = JSON.readValue(ExchangeResourceTest.mandate(1_440_000, 5).replace("bp-7", "bp-elsewhere"), ExchangeResource.Mandate.class);
        long id = 9_000_000_001L;
        var rec = new Exchange.MandateRecord(id, "fr01-buy", terms, System.currentTimeMillis(), 1_234_000, 777, 2, 50_000,
                Exchange.MandateStatus.ACTIVE, Map.of());
        String body = JSON.writeValueAsString(new Exchange.StateEnvelope("another-replica", StateStore.JSON.valueToTree(rec)));
        try (var other = io.aeron.cluster.client.AeronCluster.connect(new io.aeron.cluster.client.AeronCluster.Context()
                .aeronDirectoryName(exchange.aeronDirectory()).egressListener((sid, ts, b, o, l, h) -> { })
                .ingressChannel(Exchange.CLUSTER_CHANNEL).ingressEndpoints(Engine.endpoints)
                .egressChannel(Exchange.CLUSTER_CHANNEL + "|endpoint=localhost:0"))) {
            var intake = new dev.difme.exchange.matching.ClusterIntake(other, 0);
            long until = System.currentTimeMillis() + 10_000;
            while (!intake.state(Exchange.STATE_MANDATE, String.valueOf(id), body)) {
                if (System.currentTimeMillis() > until) throw new AssertionError("state record refused");
                Thread.sleep(10);
            }
            deadline = System.currentTimeMillis() + 20_000;
            int status = 404;
            while (status != 200 && System.currentTimeMillis() < deadline) {
                status = given().get("/v1/exchange/fr01-buy/mandates/" + id).statusCode();
                if (status != 200) Thread.sleep(20);
            }
            given().get("/v1/exchange/fr01-buy/mandates/" + id).then().statusCode(200)
                    .body("budgetLeftMinor", equalTo(1_234_000)).body("awards", equalTo(2));

            // a partner's own agent, registered at another replica: known here, and an older record does not undo it
            String key = java.util.Base64.getEncoder().encodeToString(java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded());
            for (var a : java.util.List.of(new Exchange.PartnerAgentRecord(778, "https://agent.example", key, 2_000), new Exchange.PartnerAgentRecord(778, null, null, 1_000),
                    new Exchange.PartnerAgentRecord(779, "https://last.example", key, 1))) {
                String env = JSON.writeValueAsString(new Exchange.StateEnvelope("another-replica", StateStore.JSON.valueToTree(a)));
                while (!intake.state(Exchange.STATE_PARTNER_AGENT, "partneragent-" + a.partnerId(), env)) {
                    if (System.currentTimeMillis() > deadline) throw new AssertionError("state record refused");
                    Thread.sleep(10);
                }
            }
            while (exchange.partnerAgentUrl(779) == null && System.currentTimeMillis() < deadline) Thread.sleep(20);
            org.junit.jupiter.api.Assertions.assertEquals("https://last.example", exchange.partnerAgentUrl(779));
            org.junit.jupiter.api.Assertions.assertEquals("https://agent.example", exchange.partnerAgentUrl(778));
        }
        given().contentType(ContentType.JSON).body("{\"status\":\"REVOKED\"}").post("/v1/exchange/fr01-buy/mandates/" + id + "/status")
                .then().statusCode(200);
    }
}
