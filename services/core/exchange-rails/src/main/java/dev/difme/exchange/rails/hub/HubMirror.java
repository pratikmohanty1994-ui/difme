package dev.difme.exchange.rails.hub;

import dev.difme.exchange.rails.PaymentHub;
import dev.difme.exchange.rails.sim.SimEscrow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * Books the escrow's money movements in somebody else's books, in the background: on the core banking system through the
 * hub, or at the payment aggregator that keeps the money. The exchange's escrow ledger decides (conservation,
 * idempotency), they record. A hold is money arriving into the escrow account; a release moves escrow → payee; a refund
 * moves escrow → payer. Ids are derived from the hold and operation ids, so a
 * movement sent twice is booked once; failed sends are retried with backoff until they go through. Each movement is
 * journalled (PENDING, then BOOKED or REFUSED) so that, after a restart, the ones still pending are sent again.
 */
public final class HubMirror implements SimEscrow.Mirror, AutoCloseable {
    public static final String ESCROW = "escrow";

    /** One money movement to book, for {@code hold}. from == null: money arriving into {@code to} (a deposit). */
    public record Move(String id, String hold, String from, String to, long amountMinor, String note) {}

    /** Whose books: DONE, or any other status when they refuse for good; throws when it is not known yet. */
    public interface Books {
        PaymentHub.Outcome book(Move m);

        /** The account a party is paid on and, if it is one that pays its own holds, that they are taken from. */
        default String account(String party) { return party; }

        /** Where a payer's money comes from; null: from outside these books. */
        default String source(String payer) { return payer; }
    }

    /** Durable record of each movement's state: PENDING, BOOKED, REFUSED. */
    public interface Journal {
        void record(Move m, String state);
    }

    private final String name;
    private final Books books;
    /** Movements these books do not hold: id → PENDING or REFUSED. */
    private final java.util.Map<String, String> unsettled = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Journal journal = (m, s) -> {};
    private final LinkedBlockingQueue<Move> queue = new LinkedBlockingQueue<>();
    private final Consumer<String> log;
    private final Thread worker;
    private volatile boolean running = true;
    private volatile long booked, refusedCount;
    private volatile boolean inFlight;

    public HubMirror(PaymentHub hub, Consumer<String> log) { this(hub, java.util.Map.of(), log); }

    /**
     * On the core banking system. {@code partyAccounts}: the settlement accounts of parties that keep one there; their
     * holds are paid from it, everybody else's money arrives from outside. A workload's identity gets an account name.
     */
    public HubMirror(PaymentHub hub, java.util.Map<String, String> partyAccounts, Consumer<String> log) {
        this("CBS", new Books() {
            @Override public PaymentHub.Outcome book(Move m) {
                return m.from() == null ? hub.deposit(m.id(), m.to(), m.amountMinor()) : hub.transfer(m.id(), m.from(), m.to(), m.amountMinor(), m.note());
            }

            @Override public String account(String party) {
                String own = partyAccounts.get(party);
                return own != null ? own : party.startsWith("spiffe://") ? workloadAccount(party) : party;
            }

            @Override public String source(String payer) { return partyAccounts.get(payer); }
        }, log);
    }

    public HubMirror(String name, Books books, Consumer<String> log) {
        this.name = name;
        this.books = books;
        this.log = log;
        this.worker = Thread.ofPlatform().name("escrow-mirror-" + name.toLowerCase(java.util.Locale.ROOT)).daemon().start(this::loop);
    }

    /** An account name (a-z, 0-9 and -, up to 48) for a SPIFFE ID: what it ends in, for people, and a digest of all of it. */
    static String workloadAccount(String spiffeId) {
        try {
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(spiffeId.getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8);
            String last = spiffeId.substring(spiffeId.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
            return "agent-" + last.substring(0, Math.min(24, last.length())) + "-" + digest;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void journalTo(Journal j) { journal = j == null ? (m, s) -> {} : j; }

    /** Queues movements journalled as PENDING before a restart (their ids make a second booking a no-op). */
    public void resume(java.util.List<Move> pendingMoves) {
        pendingMoves.forEach(m -> unsettled.put(m.id(), "PENDING"));
        queue.addAll(pendingMoves);
    }

    /** Movements refused before a restart: they stay unsettled. */
    public void refusedBefore(java.util.Collection<String> ids) { ids.forEach(id -> unsettled.put(id, "REFUSED")); }

    /** Whether nothing is known against a movement: it is booked, or it was never one. */
    public boolean settled(String id) { return !unsettled.containsKey(id); }

    private void add(Move m) {
        unsettled.put(m.id(), "PENDING");
        journal.record(m, "PENDING");
        queue.add(m);
    }

    /** Sends a refused movement again, under its own id; false when it is not refused (any more). */
    public boolean retry(Move m) {
        if (!unsettled.replace(m.id(), "REFUSED", "PENDING")) return false;
        journal.record(m, "PENDING");
        queue.add(m);
        return true;
    }

    @Override public void hold(String holdId, String payer, long amountMinor) {
        add(new Move("hold-" + holdId, holdId, books.source(payer), ESCROW, amountMinor, "escrow hold " + holdId + " from " + payer));
    }

    @Override public void release(String holdId, String releaseId, String payee, long amountMinor) {
        add(new Move("rel-" + holdId + "-" + releaseId, holdId, ESCROW, books.account(payee), amountMinor, "escrow release " + holdId + "/" + releaseId));
    }

    @Override public void refund(String holdId, String refundId, String payer, long amountMinor) {
        add(new Move("ref-" + holdId + "-" + refundId, holdId, ESCROW, books.account(payer), amountMinor, "escrow refund " + holdId + "/" + refundId));
    }

    /** Movements not yet booked. */
    public int pending() { return queue.size(); }

    public long booked() { return booked; }

    /** Movements refused for good (e.g. insufficient funds): the books disagree and an operator must look. */
    public long refused() { return refusedCount; }

    private void loop() {
        long backoff = 200;
        while (running) {
            Move m;
            try {
                m = queue.take();
                inFlight = true;
            } catch (InterruptedException e) {
                return;
            }
            while (running) {
                try {
                    PaymentHub.Outcome o = books.book(m);
                    if ("DONE".equals(o.status())) {
                        booked++;
                        journal.record(m, "BOOKED");
                        unsettled.remove(m.id());
                    } else {
                        refusedCount++;
                        unsettled.put(m.id(), "REFUSED");
                        journal.record(m, "REFUSED");
                        log.accept(name + " refused " + m.id() + ": " + o.status() + " " + o.detail());
                    }
                    backoff = 200;
                    inFlight = false;
                    break;
                } catch (RuntimeException e) {
                    log.accept(name + " booking " + m.id() + " failed, retrying in " + backoff + " ms: " + e.getMessage());
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        return;
                    }
                    backoff = Math.min(backoff * 2, 30_000);
                }
            }
        }
    }

    /** Waits up to timeoutMs for the queue to drain (tests, shutdown). */
    public boolean drain(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (queue.isEmpty() && !inFlight) return true;
            try { Thread.sleep(20); } catch (InterruptedException e) { return false; }
        }
        return queue.isEmpty() && !inFlight;
    }

    @Override
    public void close() {
        running = false;
        worker.interrupt();
        if (!queue.isEmpty()) log.accept(queue.size() + " escrow movements not booked at shutdown (" + name + ")");
    }
}
