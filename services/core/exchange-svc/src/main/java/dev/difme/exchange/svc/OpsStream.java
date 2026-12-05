package dev.difme.exchange.svc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.Startup;
import io.quarkus.websockets.next.OnClose;
import io.quarkus.websockets.next.OnOpen;
import io.quarkus.websockets.next.OnTextMessage;
import io.quarkus.websockets.next.WebSocket;
import io.quarkus.websockets.next.WebSocketConnection;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * The back-office's live view of the exchange (ADR-020): one persistent WebSocket per operator screen at
 * {@code /v1/exchange/stream} (the gateway's /api/exchange/stream), pushing auction opens and closes (ranked bids only
 * after the sealed window, as the REST view) and engine counters. Read-only: the socket accepts only subscribe /
 * unsubscribe messages; bids stay Aeron / FIX (ADR-032).
 *
 * <p>Off the hot path: the engine's listener does one non-blocking offer into a bounded queue (a full queue drops the
 * event and counts it, it never waits); a separate timer drains and conflates every 50 ms and writes one frame per
 * subscriber, so a slow screen costs the matching thread nothing.
 */
@Startup
@WebSocket(path = "/v1/exchange/stream")
public class OpsStream {
    private static final Logger LOG = Logger.getLogger(OpsStream.class);
    static final Set<String> TOPICS = Set.of("auctions", "stats");

    private final ArrayBlockingQueue<Map<String, Object>> events = new ArrayBlockingQueue<>(65_536);
    private final AtomicLong dropped = new AtomicLong(), opened = new AtomicLong(), closed = new AtomicLong(), awarded = new AtomicLong();
    private final Map<String, Set<String>> subs = new ConcurrentHashMap<>();
    private final Map<String, WebSocketConnection> conns = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private long seq;

    private final java.util.concurrent.ScheduledExecutorService flusher = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ops-stream-flush");
        t.setDaemon(true);
        return t;
    });

    @Inject
    OpsStream(Exchange exchange) {
        flusher.scheduleWithFixedDelay(() -> {
            try {
                flush();
            } catch (RuntimeException e) {
                LOG.warnf("ops stream flush: %s", e.toString());
            }
        }, 50, 50, java.util.concurrent.TimeUnit.MILLISECONDS);
        exchange.addAuctionListener(new Exchange.AuctionListener() {
            @Override
            public void opened(long auctionId, String pack, Exchange.Context context, long closesAtMillis) {
                opened.incrementAndGet();
                offer(Map.of("type", "opened", "auctionId", auctionId, "pack", pack, "closesAtMs", closesAtMillis, "atMs", System.currentTimeMillis()));
            }

            @Override
            public void closed(Exchange.Result r) {
                closed.incrementAndGet();
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("type", "closed");
                e.put("auctionId", r.auctionId());
                e.put("pack", r.pack());
                e.put("ranked", r.ranked());
                e.put("atMs", r.closedAtMs());
                if (r.award() != null) {
                    awarded.incrementAndGet();
                    e.put("winnerNode", r.award().winner().nodeRef());
                    e.put("askMinor", r.award().winner().askMinor());
                    e.put("score", r.award().winner().score());
                    e.put("aMinor", r.award().split().a());
                    e.put("buyerSavesMinor", r.award().split().buyerSaves());
                    e.put("mandateId", r.award().mandateId());
                }
                offer(e);
            }
        });
    }

    private void offer(Map<String, Object> e) {
        if (!events.offer(e)) dropped.incrementAndGet();
    }

    @OnOpen
    void open(WebSocketConnection c) {
        conns.put(c.id(), c);
        subs.put(c.id(), ConcurrentHashMap.newKeySet());
    }

    @OnClose
    void close(WebSocketConnection c) {
        conns.remove(c.id());
        subs.remove(c.id());
    }

    /** {"op":"sub"|"unsub","topics":["auctions","stats"]}; anything else is refused with an error frame. */
    @OnTextMessage
    String message(WebSocketConnection c, String text) {
        try {
            Map<?, ?> m = json.readValue(text, Map.class);
            Object op = m.get("op");
            List<String> topics = new ArrayList<>();
            if (m.get("topics") instanceof List<?> l) for (Object t : l) if (t instanceof String s && TOPICS.contains(s)) topics.add(s);
            Set<String> mine = subs.get(c.id());
            if ("sub".equals(op)) mine.addAll(topics);
            else if ("unsub".equals(op)) topics.forEach(mine::remove);
            else return json.writeValueAsString(Map.of("type", "error", "error", "op: sub or unsub"));
            return json.writeValueAsString(Map.of("type", "subscribed", "topics", List.copyOf(mine)));
        } catch (Exception e) {
            return "{\"type\":\"error\",\"error\":\"malformed\"}";
        }
    }

    /** Drains and conflates: one frame per subscriber per tick with every event since the last, plus counters each second. */
    void flush() {
        List<Map<String, Object>> batch = new ArrayList<>();
        events.drainTo(batch, 4_096);
        boolean stats = ++seq % 20 == 0;
        if (batch.isEmpty() && !stats) return;
        String auctions = null, counters = null;
        try {
            if (!batch.isEmpty()) auctions = json.writeValueAsString(Map.of("type", "auctions", "events", batch));
            if (stats) counters = json.writeValueAsString(Map.of("type", "stats", "opened", opened.get(), "closed", closed.get(),
                    "awarded", awarded.get(), "dropped", dropped.get(), "atMs", System.currentTimeMillis()));
        } catch (Exception e) {
            LOG.warnf("ops stream encode: %s", e.toString());
            return;
        }
        for (var en : conns.entrySet()) {
            Set<String> t = subs.getOrDefault(en.getKey(), Set.of());
            WebSocketConnection c = en.getValue();
            if (auctions != null && t.contains("auctions")) c.sendText(auctions).subscribe().with(x -> {}, f -> {});
            if (counters != null && t.contains("stats")) c.sendText(counters).subscribe().with(x -> {}, f -> {});
        }
    }
}
