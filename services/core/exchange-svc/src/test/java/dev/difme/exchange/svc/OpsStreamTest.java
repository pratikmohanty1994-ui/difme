package dev.difme.exchange.svc;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The back-office stream: subscribe, then an auction's open and close arrive pushed, and counters each second. */
@QuarkusTest
class OpsStreamTest {
    @TestHTTPResource("/v1/exchange/stream")
    URI stream;

    @Test
    void pushesAuctionsAndCounters() throws Exception {
        LinkedBlockingQueue<String> frames = new LinkedBlockingQueue<>();
        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create(stream.toString().replace("http", "ws")), new WebSocket.Listener() {
            final StringBuilder b = new StringBuilder();
            @Override
            public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                b.append(data);
                if (last) { frames.add(b.toString()); b.setLength(0); }
                w.request(1);
                return null;
            }
        }).get(5, TimeUnit.SECONDS);
        ws.sendText("{\"op\":\"sub\",\"topics\":[\"auctions\",\"stats\",\"bids\"]}", true).get(5, TimeUnit.SECONDS);
        String ack = frames.poll(5, TimeUnit.SECONDS);
        assertTrue(ack != null && ack.contains("subscribed") && !ack.contains("bids"), ack);

        long id = given().contentType(ContentType.JSON).body("""
                {"riskScore": 900, "offerSanctioned": true, "listMinor": 2000000, "discountBps": 2000,
                 "feeMinor": 20000, "maxPriceMinor": 1900000}""")
                .post("/v1/exchange/fr01-buy/intents").then().statusCode(202).extract().jsonPath().getLong("auctionId");
        boolean sawOpen = false, sawClose = false, sawStats = false;
        long end = System.currentTimeMillis() + 10_000;
        while (!(sawOpen && sawClose && sawStats) && System.currentTimeMillis() < end) {
            String f = frames.poll(500, TimeUnit.MILLISECONDS);
            if (f == null) continue;
            sawOpen |= f.contains("\"type\":\"opened\"") && f.contains("\"auctionId\":" + id);
            sawClose |= f.contains("\"type\":\"closed\"") && f.contains("\"auctionId\":" + id);
            sawStats |= f.contains("\"type\":\"stats\"");
        }
        assertTrue(sawOpen && sawClose && sawStats, "open " + sawOpen + " close " + sawClose + " stats " + sawStats);
        ws.sendText("{\"op\":\"bid\"}", true);
        ws.abort();
    }
}
