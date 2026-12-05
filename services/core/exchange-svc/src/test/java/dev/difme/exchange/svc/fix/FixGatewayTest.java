package dev.difme.exchange.svc.fix;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import dev.difme.fix.FixDictionaryImpl;
import dev.difme.fix.builder.QuoteEncoder;
import dev.difme.fix.decoder.QuoteRequestDecoder;
import dev.difme.fix.decoder.QuoteStatusReportDecoder;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/**
 * A buying partner over FIX (ADR-032), end to end: a real Artio initiator logs on to OME's gateway over TCP, gets a
 * QuoteRequest when an intent opens, quotes, and learns the outcome at close.
 */
@QuarkusTest
@TestProfile(FixGatewayTest.WithFix.class)
class FixGatewayTest {
    static final int PORT = 19878;
    static final String ARCHIVE_DIR = System.getProperty("java.io.tmpdir") + "/difme-fix-archive-" + ProcessHandle.current().pid();

    public static class WithFix implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("difme.exchange.fix.port", Integer.toString(PORT), "difme.exchange.window-override-ms", "3000",
                    "difme.exchange.fix.archive-dir", ARCHIVE_DIR);
        }
    }

    /** What the partner's side received. */
    record Msg(char type, String reqId, int status, int reason, int outcome, int rank, String text, long cardPriceMinor) {}

    static MediaDriver driver;
    static FixEngine engine;
    static FixLibrary library;
    static final Deque<Msg> inbox = new ArrayDeque<>();
    static final Deque<DisconnectReason> disconnects = new ArrayDeque<>();

    @BeforeAll
    static void partnerSide() throws Exception {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .ipcTermBufferLength(128 * 1024).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        Path logs = Files.createTempDirectory("partner-fix");
        EngineConfiguration ec = new EngineConfiguration().libraryAeronChannel("aeron:ipc").logFileDir(logs.toString())
                .deleteLogFileDirOnStart(true).logInboundMessages(false).logOutboundMessages(false)
                .acceptorfixDictionary(FixDictionaryImpl.class);
        ec.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        engine = FixEngine.launch(ec);
        QuoteRequestDecoder rq = new QuoteRequestDecoder();
        QuoteStatusReportDecoder sr = new QuoteStatusReportDecoder();
        MutableAsciiBuffer ascii = new MutableAsciiBuffer();
        LibraryConfiguration lc = new LibraryConfiguration().libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler((session, info) -> new SessionHandler() {
                    @Override
                    public Action onMessage(org.agrona.DirectBuffer buffer, int offset, int length, int libraryId, Session s,
                                            int sequenceIndex, long messageType, long ts, long position, OnMessageInfo mi) {
                        ascii.wrap(buffer, offset, length);
                        if (messageType == QuoteRequestDecoder.MESSAGE_TYPE) {
                            rq.reset();
                            rq.decode(ascii, 0, length);
                            long price = rq.cardPrice().value() * (rq.cardPrice().scale() == 2 ? 1 : rq.cardPrice().scale() == 1 ? 10 : 100);
                            inbox.add(new Msg('R', rq.quoteReqIDAsString(), -1, 0, 0, 0, null, price));
                        } else if (messageType == QuoteStatusReportDecoder.MESSAGE_TYPE) {
                            sr.reset();
                            sr.decode(ascii, 0, length);
                            inbox.add(new Msg('I', sr.quoteReqIDAsString(), sr.quoteStatus(),
                                    sr.hasQuoteRejectReason() ? sr.quoteRejectReason() : 0, sr.hasAuctionOutcome() ? sr.auctionOutcome() : 0,
                                    sr.hasAuctionRank() ? sr.auctionRank() : 0, sr.hasText() ? sr.textAsString() : null, 0));
                        }
                        return Action.CONTINUE;
                    }

                    @Override
                    public void onTimeout(int libraryId, Session s) {}

                    @Override
                    public void onSlowStatus(int libraryId, Session s, boolean slow) {}

                    @Override
                    public Action onDisconnect(int libraryId, Session s, DisconnectReason reason) {
                        disconnects.add(reason);
                        return Action.CONTINUE;
                    }

                    @Override
                    public void onSessionStart(Session s) {}
                });
        lc.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        library = FixLibrary.connect(lc);
        pollUntil(() -> library.isConnected(), "partner library connected");
    }

    @AfterAll
    static void close() {
        if (library != null) library.close();
        if (engine != null) engine.close();
        if (driver != null) driver.close();
    }

    static void pollUntil(BooleanSupplier done, String what) {
        long end = System.currentTimeMillis() + 15_000;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for " + what);
            if (library.poll(10) == 0) Thread.onSpinWait();
        }
    }

    static Msg next(char type, String what) {
        pollUntil(() -> inbox.stream().anyMatch(m -> m.type() == type), what);
        Msg m = inbox.stream().filter(x -> x.type() == type).findFirst().orElseThrow();
        inbox.remove(m);
        return m;
    }

    static Reply<Session> logon(String partnerRef, String password) {
        Reply<Session> reply = library.initiate(SessionConfiguration.builder().address("localhost", PORT)
                .senderCompId(partnerRef).targetCompId("DIFME-OME").credentials(partnerRef, password)
                .fixDictionary(FixDictionaryImpl.class).build());
        pollUntil(() -> !reply.isExecuting(), "logon reply");
        return reply;
    }

    static long mandate(String partnerRef) {
        return given().contentType(ContentType.JSON).body("""
                {"partnerRef": "%s", "limitMinor": 5000000, "maxPerOrderMinor": 2000000, "minYieldPct": 4,
                 "depositMinor": 1440000, "budgetTotalMinor": 4000000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"}""".formatted(partnerRef))
                .post("/v1/exchange/fr01-buy/mandates").then().statusCode(201).extract().jsonPath().getLong("mandateId");
    }

    static long openIntent() {
        var r = given().contentType(ContentType.JSON).body("""
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
                 "maxPriceMinor": 1900000, "order": {"merchant": "Shop A"}}""")
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath();
        assertEquals(0, r.getInt("standingBids"), "OME must not bid for a partner that quotes over FIX");
        return r.getLong("auctionId");
    }

    static void quote(Session s, String reqId, String quoteId, long askMinor, long mandateId) {
        QuoteEncoder q = new QuoteEncoder();
        q.quoteReqID(reqId).quoteID(quoteId).offerPx(askMinor, 2).currency("INR").mandateID(mandateId);
        pollUntil(() -> s.trySend(q) > 0, "quote sent");
    }

    @jakarta.inject.Inject dev.difme.exchange.svc.Exchange exchange;
    @jakarta.inject.Inject FixGateway gateway;

    /** Every FIX message in the gateway's archive (inbound and outbound library streams), as text. */
    java.util.List<String> scanMessageLog() {
        java.util.List<String> out = new java.util.ArrayList<>();
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end) {
            out.clear();
            var cfg = new uk.co.real_logic.artio.engine.logger.FixArchiveScanner.Configuration()
                    .aeronDirectoryName(exchange.aeronDirectory())
                    .idleStrategy(new org.agrona.concurrent.BackoffIdleStrategy())
                    .archiveContext(new io.aeron.archive.client.AeronArchive.Context()
                            .controlRequestChannel(dev.difme.exchange.svc.fix.FixGateway.ARCHIVE_CONTROL)
                            .controlResponseChannel(dev.difme.exchange.svc.fix.FixGateway.ARCHIVE_CONTROL));
            var streams = new org.agrona.collections.IntHashSet();
            streams.add(uk.co.real_logic.artio.CommonConfiguration.DEFAULT_INBOUND_LIBRARY_STREAM);
            streams.add(uk.co.real_logic.artio.CommonConfiguration.DEFAULT_OUTBOUND_LIBRARY_STREAM);
            try (var scanner = new uk.co.real_logic.artio.engine.logger.FixArchiveScanner(cfg)) {
                scanner.scan("aeron:ipc", streams, (decoder, buffer, offset, length, header) ->
                        out.add(buffer.getStringWithoutLengthAscii(offset, length)), null, false,
                        uk.co.real_logic.artio.engine.EngineConfiguration.DEFAULT_ARCHIVE_SCANNER_STREAM);
            }
            if (out.stream().anyMatch(m -> m.contains("\u000135=AI\u0001"))) break;   // recordings catch up asynchronously
        }
        return out;
    }

    @Test
    void aPartnerQuotesOverFixAndLearnsItWon() {
        long mine = mandate("bp-fix-1");
        long theirs = mandate("bp-fix-2");
        // paused: no resting bid of its own in these auctions (it is only here to be quoted against wrongly)
        given().contentType(ContentType.JSON).body("{\"status\":\"PAUSED\"}")
                .post("/v1/exchange/fr01-buy/mandates/" + theirs + "/status").then().statusCode(200);
        String password = given().post("/v1/exchange/partners/bp-fix-1/fix").then().statusCode(201)
                .extract().jsonPath().getString("password");
        given().post("/v1/exchange/partners/bad%20ref/fix").then().statusCode(400);

        // A wrong password is refused at logon.
        Reply<Session> refused = logon("bp-fix-1", "not-the-password");
        assertNotEquals(Reply.State.COMPLETED, refused.state(), "logon with a wrong password must fail");

        Reply<Session> ok = logon("bp-fix-1", password);
        assertEquals(Reply.State.COMPLETED, ok.state(), "logon: " + ok.error());
        Session session = ok.resultIfPresent();

        long auction = openIntent();
        Msg rfq = next('R', "QuoteRequest");
        assertEquals(Long.toString(auction), rfq.reqId());
        assertEquals(1_600_000, rfq.cardPriceMinor(), "card price A in the QuoteRequest");

        // Another partner's mandate is not this session's to quote with.
        quote(session, rfq.reqId(), "q-0", 64_000, theirs);
        Msg notMine = next('I', "rejection for another partner's mandate");
        assertEquals(5, notMine.status());
        assertEquals(9, notMine.reason(), notMine.text());

        quote(session, rfq.reqId(), "q-1", 60_000, mine);
        Msg accepted = next('I', "QuoteStatusReport accepted");
        assertEquals(0, accepted.status(), "accepted: " + accepted.text());

        quote(session, rfq.reqId(), "q-2", 50_000, mine);
        Msg dup = next('I', "second quote refused");
        assertEquals(5, dup.status());
        assertEquals(6, dup.reason(), "a sealed bid is final");

        Msg outcome = next('I', "outcome at close");
        assertEquals(7, outcome.status(), "the quote expired with the auction");
        assertEquals(1, outcome.outcome(), "won");
        assertEquals(1, outcome.rank());
        given().get("/v1/exchange/auctions/" + auction).then().statusCode(200)
                .body("award.winner.askMinor", org.hamcrest.Matchers.equalTo(60_000));

        // The FIX message log: the archive holds the session's messages both ways, read back with Artio's scanner.
        java.util.List<String> logged = scanMessageLog();
        assertTrue(logged.stream().anyMatch(m -> m.contains("\u000135=R\u0001") && m.contains("\u0001131=" + auction + "\u0001")),
                "the QuoteRequest sent is in the log");
        assertTrue(logged.stream().anyMatch(m -> m.contains("\u000135=S\u0001") && m.contains("\u0001117=q-1\u0001")),
                "the partner's quote received is in the log");
        assertTrue(logged.stream().anyMatch(m -> m.contains("\u000135=AI\u0001")), "the status reports sent are in the log");
        // Retention: a prune now keeps everything (nothing is older than the retention), and the log reads back whole.
        assertTrue(gateway.pruneMessageLog(System.currentTimeMillis()).values().stream().allMatch(p -> p == 0L),
                "nothing pruned inside the retention");
        assertEquals(logged.size(), scanMessageLog().size(), "the log is intact after a prune");

        // Logged off: OME bids its standing mandate again.
        session.logoutAndDisconnect();
        pollUntil(() -> !disconnects.isEmpty(), "disconnect");
        long end = System.currentTimeMillis() + 5_000;
        int standing = 0;
        while (System.currentTimeMillis() < end && standing == 0) {
            standing = given().contentType(ContentType.JSON).body("""
                    {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
                     "maxPriceMinor": 1900000, "order": {"merchant": "Shop A"}}""")
                    .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getInt("standingBids");
        }
        assertTrue(standing >= 1, "resting bids resume once the partner is off FIX");
    }
}
