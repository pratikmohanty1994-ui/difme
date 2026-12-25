package dev.difme.exchange.svc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.difme.exchange.rails.sim.SimRails;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The aggregator (as services/scheme-sim pa-sim answers) and its settlement reports against the exchange's own journal. */
class AggregatorEscrowTest {
    /** The aggregator's books: id → movement with its day. */
    private final Map<String, ObjectNode> theirs = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, AggregatorEscrow.Line> lines = new ConcurrentHashMap<>();
    private final Map<String, AggregatorEscrow.Mismatch> mismatches = new ConcurrentHashMap<>();
    private volatile Instant now = Instant.parse("2026-12-24T12:00:00Z");
    private volatile boolean simulated = true, down, willPay;
    private HttpServer server;
    private SimRails rails;
    private AggregatorEscrow books;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", x -> {
            String last = x.getRequestURI().getPath().replaceAll(".*/", "");
            ObjectNode a = StateStore.JSON.createObjectNode();
            int code = 200;
            if (down) code = 503;
            else if (x.getRequestMethod().equals("GET")) report(last, a);
            else {
                ObjectNode m = (ObjectNode) StateStore.JSON.readTree(x.getRequestBody());
                if (!willPay && m.path("party").asText().endsWith("-no-funds")) code = 422;
                else {
                    m.put("kind", last.substring(0, last.length() - 1).toUpperCase()).put("settled_on", now.toString().substring(0, 10));
                    theirs.putIfAbsent(m.path("id").asText(), m);
                    a.put("settled_on", theirs.get(m.path("id").asText()).path("settled_on").asText());
                }
            }
            if (code != 200) a.put("error", "no");
            if (simulated) a.put("simulated", true);
            byte[] b = StateStore.JSON.writeValueAsBytes(a);
            x.sendResponseHeaders(code, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        restart();
    }

    @AfterEach
    void stop() {
        rails.aggregator().close();
        server.stop(0);
    }

    private void report(String day, ObjectNode a) {
        long opening = 0, closing = 0;
        ArrayNode entries = StateStore.JSON.createArrayNode();
        for (JsonNode m : List.copyOf(theirs.values())) {
            long signed = m.path("amount_minor").asLong() * (m.path("kind").asText().equals("COLLECTION") ? 1 : -1);
            int c = m.path("settled_on").asText().compareTo(day);
            if (c < 0) opening += signed;
            if (c <= 0) closing += signed;
            if (c == 0) entries.add(m);
        }
        a.put("day", day).put("opening_minor", opening).put("closing_minor", closing).set("entries", entries);
    }

    /** A new process with what the last one wrote down. */
    private void restart() {
        if (rails != null) rails.aggregator().close();
        rails = new SimRails();
        books = new AggregatorEscrow("http://127.0.0.1:" + server.getAddress().getPort() + "/", new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId z) { return this; }
            @Override public Instant instant() { return now; }
        }, new AggregatorEscrow.Journal() {
            public void line(AggregatorEscrow.Line l) { lines.put(l.id(), roundTrip(l, AggregatorEscrow.Line.class)); }
            public void mismatch(AggregatorEscrow.Mismatch m) { mismatches.put(m.id(), roundTrip(m, AggregatorEscrow.Mismatch.class)); }
        }, m -> {});
        books.restore(new ArrayList<>(lines.values()), new ArrayList<>(mismatches.values()));
        rails.useAggregator(books, m -> {});
        rails.aggregator().journalTo(books::record);
        rails.aggregator().refusedBefore(books.refused());
        rails.aggregator().resume(books.unsent());
    }

    private static <T> T roundTrip(T v, Class<T> c) {
        try {
            return StateStore.JSON.readValue(StateStore.JSON.writeValueAsString(v), c);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void sent() { assertTrue(rails.aggregator().drain(5_000)); }

    private String reason(String id) {
        return books.mismatches().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow().reason();
    }

    @Test
    void depositsAndBuyersMoneyGoInAndOutThroughTheAggregatorAndTheReportsAgree() {
        rails.escrow.hold("deposit-1", "partner-7", 1_000);
        rails.escrow.release("deposit-1", "slash-5", "buyer-5", 300);
        rails.escrow.refund("deposit-1");
        rails.escrow.holdPending("auction-6", "buyer-6", 2_000);
        rails.escrow.refund("auction-6", "return", 500);          // before capture: nothing has been collected
        rails.escrow.fund("auction-6");
        rails.escrow.release("auction-6", "principal", "partner-7", 1_400);
        sent();
        assertEquals(List.of("hold-deposit-1 COLLECTION partner-7 1000", "rel-deposit-1-slash-5 PAYOUT buyer-5 300", "ref-deposit-1-all REFUND partner-7 700",
                "hold-auction-6 COLLECTION buyer-6 1500", "rel-auction-6-principal PAYOUT partner-7 1400"),
                theirs.values().stream().map(m -> m.path("id").asText() + " " + m.path("kind").asText() + " " + m.path("party").asText() + " " + m.path("amount_minor").asText()).toList());
        assertEquals(0, books.reconcile());
        now = Instant.parse("2026-12-25T00:30:00Z");
        assertEquals(0, books.reconcile());
        assertTrue(mismatches.isEmpty());
    }

    @Test
    void whatTheReportHasWrongStaysOpenUntilItIsPutRight() {
        rails.escrow.hold("deposit-1", "partner-7", 1_000);
        rails.escrow.hold("deposit-2", "partner-8", 2_000);
        sent();
        theirs.get("hold-deposit-1").put("amount_minor", 900);
        ObjectNode lost = theirs.remove("hold-deposit-2");
        theirs.put("x", lost.deepCopy().put("id", "x"));
        assertEquals(3, books.reconcile());
        assertTrue(reason("hold-deposit-1").contains("900"));
        assertTrue(reason("hold-deposit-2").startsWith("not in the report"));
        assertTrue(reason("x").startsWith("not in our books"));

        now = Instant.parse("2026-12-30T09:00:00Z");                // a restart days later forgets none of them
        restart();
        assertEquals(3, books.mismatches().size());
        theirs.get("hold-deposit-1").put("amount_minor", 1_000);
        theirs.remove("x");
        assertEquals(1, books.reconcile());
        theirs.put("hold-deposit-2", lost);
        assertEquals(0, books.reconcile());
        assertTrue(mismatches.values().stream().noneMatch(AggregatorEscrow.Mismatch::open));
        assertFalse(books.knows("hold-deposit-1"), "settled days are not kept in memory");
    }

    @Test
    void aDepositThatCannotBeCollectedCountsForNothingAndIsAMismatch() {
        rails.escrow.hold("deposit-3", "partner-9-no-funds", 1_000);
        sent();
        assertTrue(books.uncollected("deposit-3"));
        assertFalse(rails.settled("hold-deposit-3"));
        assertEquals(1, books.reconcile());
        restart();
        assertTrue(books.uncollected("deposit-3"));
        assertFalse(rails.settled("hold-deposit-3"));
        assertEquals(1, books.reconcile());
    }

    @Test
    void aRefusedPayoutIsSentAgainOnceAndARefusedCollectionNever() {
        rails.escrow.hold("deposit-6", "partner-7", 1_000);
        rails.escrow.release("deposit-6", "slash-1", "buyer-5-no-funds", 300);
        rails.escrow.hold("deposit-7", "partner-9-no-funds", 1_000);
        sent();
        assertEquals(2, books.reconcile());
        assertEquals(List.of("hold-deposit-7 COLLECTION false", "rel-deposit-6-slash-1 PAYOUT true"),
                books.shown().stream().map(m -> m.id() + " " + m.kind() + " " + m.retry()).toList());
        assertEquals(null, books.refusedPayment("hold-deposit-7"));
        var payout = books.refusedPayment("rel-deposit-6-slash-1");
        restart();                                                 // refused before a restart: still a person's to send
        assertTrue(rails.aggregator().retry(payout));              // refused once more
        books.sentAgain(payout.id());
        assertEquals(1, books.mismatches().size());
        sent();
        assertEquals(2, books.reconcile());
        willPay = true;
        assertTrue(rails.aggregator().retry(payout));
        assertFalse(rails.aggregator().retry(payout), "once");
        sent();
        assertEquals(1, books.reconcile());
        assertTrue(rails.settled(payout.id()));
        assertFalse(rails.aggregator().retry(payout), "paid");
        assertEquals(null, books.refusedPayment(payout.id()));
    }

    @Test
    void anUnreachableAggregatorIsAskedAgainAlsoAfterARestart() {
        down = true;
        rails.escrow.hold("deposit-4", "partner-7", 1_000);
        assertFalse(rails.aggregator().drain(300));
        assertEquals("PENDING", lines.get("hold-deposit-4").state());
        assertThrows(IllegalStateException.class, books::reconcile);
        now = now.plusSeconds(60);
        assertEquals(60, books.comparedSecondsAgo());
        restart();
        down = false;
        sent();
        assertEquals("BOOKED", lines.get("hold-deposit-4").state());
        assertEquals(0, books.reconcile());
        assertEquals(0, books.comparedSecondsAgo());
    }

    @Test
    void anAnswerThatDoesNotSayItIsSimulatedIsNoAnswer() {
        simulated = false;
        rails.escrow.hold("deposit-5", "partner-7", 1_000);
        assertFalse(rails.aggregator().drain(300));
        assertThrows(IllegalStateException.class, books::reconcile);
    }

    @Test
    void partyAccountsAreReadOrTheStartFails() {
        assertEquals(Map.of("spiffe://a/ns/b/sa/c", "bank-tasks-settlement"), Exchange.partyAccounts(List.of(" spiffe://a/ns/b/sa/c=bank-tasks-settlement ")));
        assertThrows(IllegalStateException.class, () -> Exchange.partyAccounts(List.of("spiffe://a/ns/b/sa/c")));
        assertThrows(IllegalStateException.class, () -> Exchange.partyAccounts(List.of("x=Bank Account")));
    }
}
