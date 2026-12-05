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
        EngineNode node;

        @Override
        public Map<String, String> start() {
            try {
                var c = new EngineNode.Config(0, List.of("localhost"), Files.createTempDirectory("difme-engine"), 9, 256, 64, 3000);
                node = EngineNode.launch(c);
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
}
