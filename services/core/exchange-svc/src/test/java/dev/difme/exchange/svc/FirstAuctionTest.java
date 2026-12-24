package dev.difme.exchange.svc;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The checks of resting bids spend none of the auction's window, however long they take. */
@QuarkusTest
@TestProfile(FirstAuctionTest.ShortWindow.class)
class FirstAuctionTest {
    public static class ShortWindow implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.exchange.window-override-ms", "50");
        }
    }

    @Inject Exchange exchange;
    @Inject BidAdmission admission;

    @Test
    void slowChecksDoNotCostTheBid() throws Exception {
        var m = given().contentType(ContentType.JSON).body("""
                {"partnerRef": "bp-first", "limitMinor": 1600000, "maxPerOrderMinor": 1600000, "minYieldPct": 4, "depositMinor": 1200000,
                 "budgetTotalMinor": 1600000, "merchantCount": 2, "goodsCount": 5, "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""")
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath();
        var partner = new ExchangeResource.Partner("A", 0, 0, 0, true, true, 0, 0, m.getLong("mandateId"));
        long id = exchange.open("fr01-buy", 280_000, new Exchange.Terms(2_000_000, 2000, 20_000), Map.of(), Map.of(), auction -> {
            var bid = admission.ready(auction, new ExchangeResource.Bid(m.getInt("nodeRef"), 64_000, 0, 0, partner));
            assertNotNull(bid, "the partner qualifies");
            try { Thread.sleep(400); } catch (InterruptedException e) { throw new IllegalStateException(e); }   // eight windows
            return () -> assertTrue(bid.publish().accepted());
        });
        Exchange.Result r = null;
        for (int i = 0; i < 100 && r == null; i++) { Thread.sleep(20); r = exchange.result(id); }
        assertNotNull(r, "the auction closed");
        assertEquals(List.of(1, true), List.of(r.ranked(), r.award() != null), r.toString());
    }
}
