package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Catalogue;
import dev.difme.offermate.agent.LiveOffers;
import dev.difme.offermate.agent.Model.Offer;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The banks' published offers lower a price only when they surely apply, and never in the sample catalogue. */
@QuarkusTest
class LiveOffersTest {
    private static final long DAY = 86_400_000;

    @Inject World world;
    @Inject LiveOffers live;
    @Inject Catalogue catalogue;
    private String before;

    @BeforeEach
    void reset() throws Exception {
        world.reset();
        before = given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").then().statusCode(200).extract().asString();
    }

    @AfterEach
    void restore() {
        live.accept(feed());
        put(before);
    }

    private static void put(String catalogue) {
        given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(catalogue).put("/v1/operator/offermate/catalog").then().statusCode(200);
    }

    /** The operator's catalogue, with no offers of its own at the store. */
    private void withoutOffersAt(String store) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        ArrayNode kept = Jose.JSON.createArrayNode();
        for (JsonNode o : c.path("offers")) if (!store.equals(o.path("store").asText())) kept.add(o);
        c.set("offers", kept);
        put(c.toString());
    }

    private static ObjectNode feed(ObjectNode... offers) {
        ObjectNode f = Jose.JSON.createObjectNode();
        f.putArray("offers").addAll(List.of(offers));
        return f;
    }

    private static ObjectNode offer(String bank, int pct, long cap, long min, Consumer<ObjectNode> more) {
        ObjectNode o = Jose.JSON.createObjectNode().put("id", "x-1").put("store", "flipkart").put("bank", bank).put("pct", pct).put("capMinor", cap).put("minOrderMinor", min)
                .put("text", "the bank's words");
        o.putObject("source").put("url", "https://bank.example/offers/1").put("seenAtMs", World.T0);
        more.accept(o);
        return o;
    }

    private static ObjectNode offer(String bank, int pct, long cap, long min) {
        return offer(bank, pct, cap, min, o -> {});
    }

    @Test
    void anOfferCountsOnlyWhenItSurelyApplies() throws Exception {
        withoutOffersAt("flipkart");
        assertEquals(2, live.accept(feed(
                offer("Kotak Bank", 10, 50_000, 400_000), offer("RBL Bank", 0, 15_000, 150_000), offer("Kotak Bank", 10, 50_000, 400_000),
                offer("A Bank", 10, 50_000, 0, o -> o.put("needs", "Only on selected products")), offer("B Bank", 10, 50_000, 0, o -> o.put("emi", true)),
                offer("C Bank", 10, 50_000, 0, o -> o.putArray("only").add("Mobiles")), offer("D Bank", 10, 50_000, 0, o -> o.putArray("except").add("Mobiles")),
                offer("E Bank", 10, 0, 0), offer("F Bank", 95, 50_000, 0), offer("G Bank", 10, 50_000, -1), offer("<b>", 10, 50_000, 0),
                offer("H Bank", 10, 50_000, 0, o -> o.put("pct", 7.5)), offer("I Bank", 10, 50_000, 0, o -> o.remove("source")),
                offer("J Bank", 10, 50_000, 0, o -> ((ObjectNode) o.path("source")).put("url", "javascript:alert(1)")))));
        List<Offer> at = catalogue.offers("flipkart");
        assertEquals(List.of("Kotak Bank", "RBL Bank"), at.stream().map(Offer::bank).toList());
        assertTrue(catalogue.offers("amazon").stream().allMatch(o -> o.source() == null));

        String id = at.get(0).id();
        live.accept(feed(offer("Z Bank", 5, 10_000, 0), offer("Kotak Bank", 10, 50_000, 400_000, o -> o.put("id", "x-9"))));
        assertTrue(catalogue.offers("flipkart").stream().anyMatch(o -> o.id().equals(id)), "the same terms stay the same offer");
        assertThrows(IllegalArgumentException.class, () -> live.accept(Jose.JSON.readTree("{\"error\":1}")));
        assertEquals(2, catalogue.offers("flipkart").size(), "a broken feed changes nothing");
    }

    @Test
    void offersEndOnTheirDateAndWhenTheFeedStops() throws Exception {
        withoutOffersAt("flipkart");
        live.accept(feed(offer("Kotak Bank", 10, 50_000, 0, o -> o.put("untilMs", World.T0 + DAY)), offer("RBL Bank", 10, 50_000, 0)));
        assertEquals(2, catalogue.offers("flipkart").size());
        world.now.set(World.T0 + DAY + 1);
        assertEquals(List.of("RBL Bank"), catalogue.offers("flipkart").stream().map(Offer::bank).toList());
        world.now.set(World.T0 + 3 * DAY);
        assertTrue(catalogue.offers("flipkart").isEmpty());
    }

    @Test
    void theOperatorsOwnWordOnABankAtAStoreWins() throws Exception {
        put(before);
        List<Offer> own = catalogue.offers("flipkart");
        String bank = own.get(0).bank();
        live.accept(feed(offer(bank, 90, 90_000_000, 0), offer("Kotak Bank", 1, 1_000, 0)));
        assertEquals(own.size() + 1, catalogue.offers("flipkart").size());
        assertTrue(catalogue.offers("flipkart").containsAll(own));
        String operator = given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").asString();
        assertTrue(!operator.contains("live-"), "the operator's document stays the operator's");
    }

    /** The simulated stores (services/scheme-sim/internal/samplemarket), as the operator loads them. */
    private static String sampleMarket() throws Exception {
        return java.nio.file.Files.readString(java.nio.file.Path.of("../../scheme-sim/internal/samplemarket/testdata/catalogue.json"));
    }

    private static ObjectNode shelf(String store, long seenAtMs) {
        ObjectNode f = feed();
        ObjectNode s = f.putArray("stores").addObject().put("store", store).put("seenAtMs", seenAtMs);
        s.putArray("products");
        s.putArray("coupons");
        return f;
    }

    private List<String> sold(String store) {
        return catalogue.get().products().stream().filter(p -> p.store().equals(store)).map(p -> p.id() + " " + p.listMinor()).toList();
    }

    @Test
    void aStoresOwnFeedSetsItsPricesAndCodes() throws Exception {
        put(sampleMarket());
        List<String> own = sold("maple"), harbour = sold("harbour");
        String document = given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").asString();
        ObjectNode f = shelf("maple", World.T0);
        ArrayNode products = (ArrayNode) f.at("/stores/0/products"), codes = (ArrayNode) f.at("/stores/0/coupons");
        ObjectNode kettle = products.addObject().put("id", "maple-kettle").put("name", "Steel kettle 1.5 L").put("category", "Home").put("kind", "home").put("listMinor", 199_900)
                .put("deliveryMinor", 0).put("url", "https://maple-sim.difme.local/p/maple-kettle").put("store", "harbour");
        products.add(kettle.deepCopy().put("id", "elsewhere").put("url", "https://evil.example/p/1"));
        products.add(kettle.deepCopy().put("id", "harbour-watch"));
        products.add(kettle.deepCopy().put("id", "free").put("listMinor", 0));
        products.add(kettle.deepCopy().put("id", "odd").put("surprise", true));
        products.add("text");
        codes.addObject().put("code", "NEWCODE").put("capMinor", 20_000).put("minOrderMinor", 0).put("withBankOffer", true).put("untilMs", World.T0 + 60_000);
        codes.addObject().put("code", "OVER").put("capMinor", 20_000).put("minOrderMinor", 0).put("withBankOffer", true).put("untilMs", World.T0 - 1);
        codes.addObject().put("code", "no code").put("capMinor", 20_000).put("minOrderMinor", 0).put("withBankOffer", true).put("untilMs", World.T0 + 60_000);
        live.accept(f);
        List<String> now = sold("maple");
        assertEquals("maple-kettle 199900", now.get(0));
        assertTrue(now.stream().noneMatch(p -> p.startsWith("elsewhere") || p.startsWith("harbour") || p.startsWith("free")), now.toString());
        assertEquals(harbour, sold("harbour"), "a store's feed speaks for that store only");
        assertEquals(List.of("NEWCODE"), catalogue.get().coupons().stream().filter(k -> k.store().equals("maple")).map(k -> k.code()).toList());
        assertEquals(document, given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate/catalog").asString(), "the operator's document stays the operator's");

        world.now.set(World.T0 + 120_000);
        assertTrue(catalogue.get().coupons().stream().noneMatch(k -> k.store().equals("maple")), "a code ends on its time");
        world.now.set(World.T0 + DAY);
        assertEquals(own, sold("maple"), "a price nobody read for a day no longer counts");
        world.now.set(World.T0);
        live.accept(shelf("maple", World.T0));
        assertEquals(own, sold("maple"), "an empty feed says nothing");

        put(before);
        if (catalogue.get().sample()) {
            live.accept(f);
            assertTrue(sold("maple").isEmpty(), "never in the sample");
        }
    }

    @Test
    void theAgentBuysWithABanksOwnOffer() throws Exception {
        withoutOffersAt("flipkart");
        live.accept(feed(offer("Kotak Bank", 0, 400_000, 500_000)));
        Shopper s = new Shopper();
        s.allowance(10_000_000, 20_000_000);
        assertTrue(s.json(s.get("/catalog"), 200).path("offers").findValuesAsText("url").contains("https://bank.example/offers/1"), "the app shows where it is from");
        JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
        assertEquals("CHOOSE", run.path("state").asText(), run.toString());
        JsonNode route = run.path("routes").path(0);
        assertEquals("Kotak Bank", route.path("offer").path("bank").asText());
        assertEquals(400_000, route.path("discountMinor").asLong(), 1_000);
        assertTrue(run.toString().contains("₹4,000 off, from the bank's own offer page"), run.toString());
        s.json(s.post("/runs/" + run.path("id").asText() + "/choice", Map.of("routeId", route.path("id").asText())), 200);
    }
}
