package dev.difme.offermate;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.jose.Jose;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A store that pays for sales knows which ones came from OfferMate, by a click id that says nothing about the shopper. */
@QuarkusTest
class ReferralsTest {
    static final String KEY = "test-postback-key-0123456789";

    @Inject World world;
    @Inject Orders orders;
    @Inject dev.difme.offermate.agent.Cashbacks cashbacks;
    @Inject dev.difme.offermate.store.Store store;
    private String before;

    @BeforeEach
    void reset() throws Exception {
        world.reset();
        orders.kicker(id -> {});
        before = operator("/catalog").toString();
    }

    @AfterEach
    void restore() {
        put(before).then().statusCode(200);
    }

    private static JsonNode operator(String path) throws Exception {
        return Jose.JSON.readTree(given().header("X-Difme-Operator", "ops-1").get("/v1/operator/offermate" + path).then().statusCode(200).extract().asString());
    }

    private static io.restassured.response.Response put(String catalogue) {
        return given().header("X-Difme-Operator", "ops-1").contentType("application/json").body(catalogue).put("/v1/operator/offermate/catalog");
    }

    private io.restassured.response.Response agree(String store, String link, boolean agentOrders) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        for (JsonNode s : c.path("stores")) if (store.equals(s.path("id").asText()))
            ((ObjectNode) s).putObject("affiliate").put("network", "testnet").put("publisherId", "pub-77").put("link", link).put("agentOrders", agentOrders);
        return put(c.toString());
    }

    private static io.restassured.response.Response report(String click, String order, String status, String sale, String commission) {
        return given().header("Authorization", "Bearer " + KEY).queryParam("click", click).queryParam("order", order).queryParam("status", status)
                .queryParam("sale", sale).queryParam("commission", commission).get("/v1/referrals/testnet/postback");
    }

    private void terms(boolean exchangeOrders, int cashbackPct) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        for (JsonNode s : c.path("stores")) if ("flipkart".equals(s.path("id").asText()))
            ((ObjectNode) s).putObject("affiliate").put("network", "testnet").put("publisherId", "pub-77").put("link", "https://go.testnet.example/d?sub={click}&to={url}")
                    .put("agentOrders", false).put("exchangeOrders", exchangeOrders).put("cashbackPct", cashbackPct);
        put(c.toString()).then().statusCode(200);
    }

    /** "balance: kind amount, …", newest first. */
    private static String cashback(Shopper s) throws Exception {
        JsonNode r = s.json(s.get("/cashback"), 200);
        java.util.List<String> e = new java.util.ArrayList<>();
        for (JsonNode x : r.path("entries")) e.add(x.path("kind").asText() + " " + x.path("amountMinor").asLong());
        return r.path("balanceMinor").asLong() + ": " + String.join(", ", e);
    }

    /** What the operator sees confirmed at testnet: sales and commission. */
    private static long[] confirmed() throws Exception {
        for (JsonNode t : operator("/referrals")) if ("CONFIRMED".equals(t.path("state").asText()) && "testnet".equals(t.path("network").asText()))
            return new long[] {t.path("saleMinor").asLong(), t.path("commissionMinor").asLong()};
        return new long[2];
    }

    private String visit(Shopper s) throws Exception {
        String url = s.json(s.post("/referrals", Map.of("productId", "p1")), 201).path("url").asText();
        return url.replaceAll(".*[?&]sub=([0-9a-f]{32}).*", "$1");
    }

    @Test
    void aVisitIsTrackedOnlyWhereTheStorePaysAndSaysNothingAboutTheShopper() throws Exception {
        Shopper s = new Shopper();
        JsonNode plain = s.json(s.post("/referrals", Map.of("productId", "p1")), 201);
        assertFalse(plain.path("tracked").asBoolean());
        assertEquals("https://flipkart.com/", plain.path("url").asText());
        assertEquals(0, s.json(s.get("/referrals"), 200).size());

        agree("flipkart", "https://go.testnet.example/d?pub=pub-77&sub={click}&to={url}", false).then().statusCode(200);
        String page = "https://www.flipkart.com/a-phone/p/itm1?pid=2&x=a b".replace(" ", "%20");
        JsonNode r = s.json(s.post("/referrals", Map.of("url", page)), 201);
        assertTrue(r.path("tracked").asBoolean());
        URI u = new URI(r.path("url").asText());
        assertEquals("go.testnet.example", u.getHost());
        String[] q = u.getRawQuery().split("&");
        assertTrue(q[1].matches("sub=[0-9a-f]{32}"), u.toString());
        assertEquals("to=" + page, URLDecoder.decode(q[2], StandardCharsets.UTF_8));
        assertFalse(r.toString().contains(s.sub), "no customer id leaves");
        JsonNode mine = s.json(s.get("/referrals"), 200);
        assertEquals("OPENED", mine.path(0).path("state").asText());
        Shopper stranger = new Shopper();
        assertEquals(0, stranger.json(stranger.get("/referrals"), 200).size());

        JsonNode shown = s.json(s.get("/catalog"), 200);
        assertFalse(shown.toString().contains("pub-77"), "the agreement's terms are the operator's");
        assertTrue(shown.toString().contains("\"earns\":true"));
        s.post("/referrals", Map.of("url", "https://evil.example/flipkart.com")).then().statusCode(422);
        s.post("/referrals", "{}").then().statusCode(400);

        agree("flipkart", "?affid=pub-77&affExtParam1={click}", false).then().statusCode(200);
        assertTrue(s.json(s.post("/referrals", Map.of("url", page)), 201).path("url").asText().matches(".*pid=2&x=a%20b&affid=pub-77&affExtParam1=[0-9a-f]{32}"));
        for (String bad : new String[] {"http://go.example/d?u={url}&c={click}", "https://go.example/d?u={url}", "https://{url}/d?c={click}", "https://go.example/d?c={click}", "?a={click}#x", "?a={click}&u={url}"})
            agree("flipkart", bad, false).then().statusCode(422);
    }

    @Test
    void onlyTheNetworkReportsAndReportsAreIdempotentAndFinal() throws Exception {
        agree("flipkart", "https://go.testnet.example/d?sub={click}&to={url}", false).then().statusCode(200);
        Shopper s = new Shopper();
        String click = visit(s), other = visit(s);
        String o = "OD-" + click.substring(0, 8);
        long[] earlier = confirmed();                                                         // the other tests' orders
        given().queryParam("click", click).queryParam("order", o).queryParam("status", "pending").queryParam("sale", "10").queryParam("commission", "1")
                .get("/v1/referrals/testnet/postback").then().statusCode(401);
        given().queryParam("key", KEY).queryParam("click", click).get("/v1/referrals/other/postback").then().statusCode(401);
        report("0".repeat(32), o, "pending", "10", "1").then().statusCode(404);
        report(click, o, "paid", "10", "1").then().statusCode(422);
        report(click, o, "pending", "10", "11").then().statusCode(422);
        report(click, o, "pending", "-10", "1").then().statusCode(422);
        report(click, o, "pending", "99999999", "1").then().statusCode(422);

        Consumer<String> now = want -> {
            try {
                assertEquals(want, s.json(s.get("/referrals"), 200).findValues("state").stream().map(JsonNode::asText).filter(x -> !x.equals("OPENED")).findFirst().orElse(""));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        report(click, o, "pending", "1499.50", "74.975").then().statusCode(200);
        report(click, o, "pending", "1499.50", "74.975").then().statusCode(200);
        now.accept("PENDING");
        report(other, o, "approved", "1499.50", "74").then().statusCode(404);                 // the order is another visit's
        assertEquals("CONFIRMED", report(click, o, "approved", "1499.50", "74.975").jsonPath().getString("state"));
        assertEquals("CONFIRMED", report(click, o, "pending", "1", "1").jsonPath().getString("state"), "a late repeat doesn't undo it");
        long[] total = confirmed();
        assertEquals(149_950, total[0] - earlier[0]);
        assertEquals(7_498, total[1] - earlier[1]);
        assertEquals("REJECTED", report(click, o, "cancelled", "1499.50", "0").jsonPath().getString("state"));
        assertEquals("REJECTED", report(click, o, "approved", "1499.50", "74").jsonPath().getString("state"), "rejected is final");
        now.accept("REJECTED");
    }

    /** A made-up network, as its servers behave: it takes the shopper's click and reports in its own words, signed. */
    private static String signed(String query) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec("test-signing-key-01234567890".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return query + "&sig=" + java.util.HexFormat.of().formatHex(mac.doFinal(query.getBytes(StandardCharsets.UTF_8)));
    }

    private static io.restassured.response.Response signnet(String query) {
        return given().urlEncodingEnabled(false).get("/v1/referrals/signnet/postback?" + query);
    }

    private String signnetClick(Shopper s) throws Exception {
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        for (JsonNode x : c.path("stores")) if ("flipkart".equals(x.path("id").asText()))
            ((ObjectNode) x).putObject("affiliate").put("network", "signnet").put("publisherId", "p").put("link", "https://go.signnet.example/d?sub={click}&to={url}").put("agentOrders", false);
        put(c.toString()).then().statusCode(200);
        return visit(s);
    }

    @Test
    void aNetworkThatSignsReportsInItsOwnWordsAndItsKeyNeverTravels() throws Exception {
        String click = signnetClick(new Shopper()), txn = "T%2F" + click.substring(0, 8);
        String q = "subid=" + click + "&txn=" + txn + "&state=Validated&amount=1499.50&payout=74.97&extra=a%20b";
        assertEquals("CONFIRMED", signnet(signed(q)).jsonPath().getString("state"));
        String ok = signed(q);
        signnet(ok.replace("payout=74.97", "payout=974.97")).then().statusCode(401);
        signnet(q).then().statusCode(401);
        signnet(q + "&key=test-signing-key-01234567890").then().statusCode(401);
        given().header("Authorization", "Bearer test-signing-key-01234567890").urlEncodingEnabled(false).get("/v1/referrals/signnet/postback?" + q).then().statusCode(401);
        signnet(ok + "&payout=1").then().statusCode(422);                                     // which one was signed?
        signnet(signed(q.replace("Validated", "maybe"))).then().statusCode(422);
    }

    @Test
    void theOperatorLoadsAStatementAndSeesWhatDoesNotAgree() throws Exception {
        Shopper s = new Shopper();
        String a = signnetClick(s), b = visit(s), n = a.substring(0, 6);
        String csv = "\uFEFFOrder ID,subid,state,amount,payout,Store\r\n"
                + "A" + n + "," + a + ",validated,\"₹ 1,499.50\",74.97,\"Flip, kart\"\r\n"
                + "B" + n + "," + b + ",rejected,500,0,x\n"
                + "C1," + "0".repeat(32) + ",pending,10,1,x\n"
                + "D1," + a + ",odd,10,1,x\n\n";
        JsonNode r = Jose.JSON.readTree(load("signnet", csv).then().statusCode(200).extract().asString());
        assertEquals("{\"recorded\":2,\"notOurs\":1}", "{\"recorded\":" + r.path("recorded") + ",\"notOurs\":" + r.path("notOurs") + "}");
        assertEquals(1, r.path("problems").size());
        assertEquals(4, r.path("problems").path(0).path("line").asInt());
        JsonNode again = Jose.JSON.readTree(load("signnet", csv.replace("rejected,500", "validated,500")).then().statusCode(200).extract().asString());
        assertEquals(1, again.path("recorded").asInt());
        assertTrue(again.path("problems").path(0).path("problem").asText().contains("already REJECTED"), again.toString());
        assertEquals(java.util.List.of("CONFIRMED", "REJECTED"), s.json(s.get("/referrals"), 200).findValues("state").stream().map(JsonNode::asText).sorted().toList());

        load("nobody", csv).then().statusCode(404);
        load("signnet", "").then().statusCode(422);
        load("signnet", "Order ID,subid\n").then().statusCode(422);
        load("signnet", "\"open").then().statusCode(422);
        given().contentType("text/csv").body(csv).post("/v1/operator/offermate/referrals/signnet/statement").then().statusCode(401);
    }

    private static io.restassured.response.Response load(String network, String csv) {
        return given().header("X-Difme-Operator", "ops-1").contentType("text/csv; charset=UTF-8").body(csv.getBytes(StandardCharsets.UTF_8)).post("/v1/operator/offermate/referrals/" + network + "/statement");
    }

    @Test
    void aNetworkThatIsNotFullyDescribedStopsTheService() {
        String key = "net=0123456789012345678901234";
        for (String bad : new String[] {"{", "{\"other\":{}}", "{\"net\":{\"parms\":{}}}", "{\"net\":{\"params\":{\"click\":\"order\"}}}", "{\"net\":{\"params\":{\"clik\":\"x\"}}}",
                "{\"net\":{\"statuses\":{\"ok\":\"paid\"}}}", "{\"net\":{\"signature\":\"click\"}}"})
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new dev.difme.offermate.agent.Networks(key, bad), bad);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new dev.difme.offermate.agent.Networks("net=short", ""));
        var one = new dev.difme.offermate.agent.Networks(key, "");
        assertEquals(422, org.junit.jupiter.api.Assertions.assertThrows(dev.difme.offermate.agent.Problem.class, () -> one.postback("net", "click=%zz", null)).status);
    }

    @Test
    void theAgentsOwnCheckoutTellsTheStoreOnlyWhenTheAgreementCoversIt() throws Exception {
        for (boolean covered : new boolean[] {false, true}) {
            agree("difme-shop", "?ref=pub-77&click={click}", covered).then().statusCode(200);
            Shopper s = new Shopper();
            String allowance = s.allowance(10_000_000, 20_000_000), home = s.address();
            String page = s.json(s.post("/cards/enrolments", null), 201).path("consentUrl").asText();
            world.finishEnrolment(page.substring(page.lastIndexOf('/') + 1), "437551", "0015", "Visa");
            s.json(s.get("/cards"), 200);
            String id = s.json(s.post("/runs", Map.of("productId", "p11")), 201).path("id").asText();
            s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", "own-card-o11")), 200);
            JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
            String oid = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200).path("id").asText();
            orders.carry(oid);
            String card = s.json(s.get("/orders/" + oid), 200).path("cardApproval").path("url").asText();
            // the agreement ends meanwhile: the order's checkout stays the one it started with
            put(before).then().statusCode(200);
            world.approveOnCard(card.substring(card.lastIndexOf('/') + 1));
            orders.carry(oid);
            assertEquals("PLACED", s.json(s.get("/orders/" + oid), 200).path("state").asText());
            JsonNode said = world.lastCheckout.path("attribution");
            if (!covered) {
                assertTrue(said.isMissingNode(), said.toString());
                continue;
            }
            assertEquals("offermate", said.path("source").asText());
            assertEquals("pub-77", said.path("publisher_id").asText());
            assertFalse(said.toString().contains(s.sub));
            assertEquals(0, s.json(s.get("/referrals"), 200).size(), "it is in the shopper's orders already");
            assertEquals("PENDING", report(said.path("click_id").asText(), "ord-" + oid, "pending", "4499.10", "90").jsonPath().getString("state"));
        }
    }

    @Test
    void cashbackComesFromAConfirmedCommissionOnlyAndGoesBackWithTheReturn() throws Exception {
        terms(false, 60);
        Shopper s = new Shopper(), stranger = new Shopper();
        JsonNode shown = s.json(s.get("/catalog"), 200);
        assertTrue(shown.toString().contains("\"cashback\":true") && !shown.toString().contains("cashbackPct"), "the share is the operator's to know");
        String click = visit(s), o = "CB-" + click.substring(0, 8), o2 = o + "-2";
        terms(false, 0);                                                                       // it ends for later visits, not for this one
        assertEquals("0: ", cashback(s));
        report(click, o, "pending", "1499.50", "74.99").then().statusCode(200);
        assertEquals("0: ", cashback(s), "nothing before the store confirms");
        for (int i = 0; i < 2; i++) report(click, o, "approved", "1499.50", "74.99").then().statusCode(200);
        assertEquals("4499: EARNED 4499", cashback(s), "rounded down, and once");
        report(click, o, "approved", "999.50", "49.99").then().statusCode(200);              // part of it came back
        assertEquals("2999: ADJUSTED -1500, EARNED 4499", cashback(s));
        report(click, o2, "approved", "100", "10").then().statusCode(200);
        report(click, o, "rejected", "0", "0").then().statusCode(200);
        report(click, o, "approved", "1499.50", "74.99").then().statusCode(200);             // rejected is final
        JsonNode r = s.json(s.get("/cashback"), 200);
        assertEquals(600, r.path("balanceMinor").asLong(), r.toString());
        assertEquals(1, r.findValues("kind").stream().filter(k -> k.asText().equals("REVERSED")).count());
        assertEquals("0: ", cashback(stranger));
        long operators = 0;
        for (JsonNode t : operator("/referrals")) if ("CONFIRMED".equals(t.path("state").asText())) operators += t.path("cashbackMinor").asLong();
        assertTrue(operators >= 600, "the operator sees what it owes");

        String later = visit(s);
        report(later, "CB-" + later.substring(0, 8), "approved", "100", "10").then().statusCode(200);
        assertEquals(600, s.json(s.get("/cashback"), 200).path("balanceMinor").asLong(), "no share was agreed for that visit");
        ObjectNode c = (ObjectNode) Jose.JSON.readTree(before);
        ((ObjectNode) c.path("stores").path(0)).putObject("affiliate").put("network", "testnet").put("publisherId", "p").put("link", "?a={click}").put("agentOrders", false).put("cashbackPct", 101);
        put(c.toString()).then().statusCode(422);
    }

    /** A shopper whose store confirmed an order; answers its click and order number. */
    private String[] earned(Shopper s, String commission) throws Exception {
        terms(false, 100);
        String click = visit(s), o = "WD-" + click.substring(0, 8);
        report(click, o, "approved", "50000", commission).then().statusCode(200);
        return new String[] {click, o};
    }

    private static io.restassured.response.Response withdraw(Shopper s, String upi, long amount) {
        return s.post("/cashback/withdrawals", Map.of("upiId", upi, "amountMinor", amount));
    }

    private void later() {
        world.now.addAndGet(61_000);
        for (String id : store.dueWithdrawals(world.now.get(), 50)) cashbacks.carry(id);
    }

    @Test
    void cashbackIsPaidOnceToTheShoppersOwnAccount() throws Exception {
        Shopper s = new Shopper(), stranger = new Shopper();
        String[] sale = earned(s, "100");
        JsonNode r = s.json(s.get("/cashback"), 200);
        assertTrue(r.path("canWithdraw").asBoolean() && r.path("simulated").asBoolean() && r.path("minWithdrawMinor").asLong() == 1_000, r.toString());
        assertFalse(s.json(stranger.get("/cashback"), 200).path("canWithdraw").asBoolean());
        for (String bad : new String[] {"", "priya", "@okbank", "a b@okbank", "1234.5678.9012@okbank", "priya@okbank.com"}) withdraw(s, bad, 4_000).then().statusCode(422);
        withdraw(s, "priya@okbank", 999).then().statusCode(422);
        withdraw(s, "priya@okbank", 10_001).then().statusCode(409);
        withdraw(stranger, "priya@okbank", 1_000).then().statusCode(409);
        assertTrue(world.railPaid.isEmpty(), "nothing was asked of the rail");

        r = s.json(withdraw(s, " Priya@okbank ", 4_000), 201);
        assertEquals(6_000, r.path("balanceMinor").asLong(), r.toString());
        JsonNode w = r.path("withdrawals").path(0);
        assertEquals("PAID pr••••@okbank 4000", w.path("state").asText() + " " + w.path("to").asText() + " " + w.path("amountMinor").asLong());
        assertEquals(Map.of(w.path("id").asText(), "priya@okbank 4000"), world.railPaid);
        assertTrue(s.json(s.get("/notices"), 200).toString().contains("was sent to pr••••@okbank (simulated)"));
        assertFalse(s.json(s.get("/cashback"), 200).toString().contains("priya@"));

        // the order goes back after its cashback was paid: what comes next makes up for it first
        report(sale[0], sale[1], "rejected", "0", "0").then().statusCode(200);
        r = s.json(s.get("/cashback"), 200);
        assertEquals("-4000 false", r.path("balanceMinor").asLong() + " " + r.path("canWithdraw").asBoolean());
        earned(s, "50");
        assertEquals(1_000, s.json(s.get("/cashback"), 200).path("balanceMinor").asLong());
    }

    @Test
    void anUnansweredPayoutIsAskedAgainAndOnlyARefusalGivesTheMoneyBack() throws Exception {
        Shopper s = new Shopper();
        earned(s, "100");
        world.lostAnswer = true;                                                               // it paid, and the answer was lost
        JsonNode r = s.json(withdraw(s, "priya@okbank", 4_000), 201);
        assertEquals("PAYING 6000 false", r.path("withdrawals").path(0).path("state").asText() + " " + r.path("balanceMinor").asLong() + " " + r.path("canWithdraw").asBoolean());
        withdraw(s, "other@okbank", 1_000).then().statusCode(409);
        world.lostAnswer = false;
        for (int status : new int[] {401, 403, 404, 409, 429}) {                               // none of these says it wasn't paid
            world.railSays = status;
            later();
            assertEquals("PAYING", s.json(s.get("/cashback"), 200).path("withdrawals").path(0).path("state").asText(), "HTTP " + status);
        }
        world.railSays = 0;
        later();
        assertEquals("PAID", s.json(s.get("/cashback"), 200).path("withdrawals").path(0).path("state").asText());
        assertEquals(1, world.railPaid.size(), "paid once");

        world.railSays = 422;
        r = s.json(withdraw(s, "closed@okbank", 6_000), 201);
        assertEquals("REFUSED 6000 true", r.path("withdrawals").path(0).path("state").asText() + " " + r.path("balanceMinor").asLong() + " " + r.path("canWithdraw").asBoolean());
        JsonNode t = operator("/cashback");
        assertTrue(t.path("owedMinor").asLong() >= 6_000 && t.path("paidMinor").asLong() >= 4_000 && t.path("payingMinor").asLong() == 0, t.toString());
    }

    @Test
    void requestsAtOnceNeverTakeMoreThanTheBalance() throws Exception {
        Shopper s = new Shopper();
        earned(s, "100");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var all = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 16; i++) all.add(pool.submit(() -> withdraw(s, "priya@okbank", 3_000).statusCode()));
            for (var f : all) assertTrue(java.util.Set.of(201, 409).contains(f.get()), "HTTP " + f.get());
        }
        long left = s.json(s.get("/cashback"), 200).path("balanceMinor").asLong();
        assertTrue(left >= 0 && left < 10_000 && 10_000 - left == 3_000L * world.railPaid.size(), left + " " + world.railPaid);
    }

    @Test
    void aYearHasAMost() throws Exception {
        Shopper s = new Shopper();
        earned(s, "25000");
        withdraw(s, "priya@okbank", 2_000_001).then().statusCode(409);
        withdraw(s, "priya@okbank", 2_000_000).then().statusCode(201);
        withdraw(s, "priya@okbank", 1_000).then().statusCode(409);
        world.now.addAndGet(366 * 86_400_000L);
        withdraw(s, "priya@okbank", 1_000).then().statusCode(201);
    }

    @Test
    void aPartnersPurchaseCarriesTheTrackedPageOnlyWhenTheAgreementCoversIt() throws Exception {
        for (boolean covered : new boolean[] {false, true}) {
            world.reset();
            terms(covered, 50);
            Shopper s = new Shopper();
            String allowance = s.allowance(10_000_000, 20_000_000), home = s.address();
            JsonNode run = s.json(s.post("/runs", Map.of("productId", "p1")), 201);
            String id = run.path("id").asText();
            s.json(s.post("/runs/" + id + "/choice", Map.of("routeId", run.path("recommended").asText())), 200);
            s.json(s.get("/runs/" + id), 200);
            JsonNode draft = s.json(s.post("/runs/" + id + "/approval/draft", Map.of("addressId", home)), 201);
            String oid = s.json(s.post("/runs/" + id + "/approval", Map.of("proof", Shopper.proof("approve", allowance, draft.path("digest").asText()))), 200).path("id").asText();
            orders.carry(oid);
            JsonNode placed = s.json(s.get("/orders/" + oid), 200), item = world.executions.get(placed.path("auctionId").asLong()).path("items").path(0);
            assertEquals("PLACED", placed.path("state").asText());
            assertEquals("p1", item.path("id").asText());
            if (!covered) {
                assertFalse(item.has("url"));
                continue;
            }
            String url = item.path("url").asText(), click = url.replaceAll(".*[?&]sub=([0-9a-f]{32}).*", "$1");
            assertTrue(url.startsWith("https://go.testnet.example/d?sub=") && click.length() == 32, url);
            report(click, "PX-" + click.substring(0, 8), "approved", "1000", "50").then().statusCode(200);
            assertEquals("2500: EARNED 2500", cashback(s));
        }
    }
}
