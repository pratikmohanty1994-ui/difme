package dev.difme.exchange.svc.fulfil;

import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Reputation;
import dev.difme.exchange.kernel.Risk;
import dev.difme.exchange.rails.EscrowPort;
import dev.difme.exchange.rails.Failover;
import dev.difme.exchange.rails.Iso8583;
import dev.difme.exchange.rails.ProviderPort;
import dev.difme.exchange.rules.Finding;
import dev.difme.exchange.rules.PackRules;
import dev.difme.exchange.svc.VerticalPack;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The service verticals' exchange (ADR-020, FR-02..FR-09): request for quotes. A requester opens a request with a budget
 * and the vertical's terms (the spec); the pack's eligibility rules gate it; providers quote inside the pack's RFQ window;
 * at the close the kernel's universal score (pack weights: price utility against the budget, tracked reputation,
 * latency) ranks them, the winner and hot backups post collateral by FR-14; execution holds the budget in escrow and
 * orders from the winner, failing over silently to the backups (FR-15, slashing a provider's own declines); fulfilment
 * is the pack's verifier over the parties' signed attestations, then the price goes to the provider, the rest of the
 * budget back to the requester, and the provider's reputation learns (FR-16). FR-01's sealed-bid engine is separate.
 */
public final class ServiceExchange {
    public enum State { OPEN, AWARDED, NO_QUOTES, EXECUTED, FAILED, FULFILLED }

    public record Request(String requester, long budgetMinor, String currency, Map<String, Object> spec, Map<String, Object> facts) {}

    public record Quote(long providerId, long priceMinor, long latencyMicros) {}

    public record Ranked(long providerId, long priceMinor, double score, long collateralMinor) {}

    public record View(long id, String pack, State state, long budgetMinor, long closesAtMs, List<Finding> findings, List<Ranked> ranking,
                       long providerId, long priceMinor, List<Failover.Attempt> attempts, EscrowPort.Hold escrow, List<String> problems) {}

    /** A request's whole state, written after every change (StateStore) and read back at start. */
    public record Snapshot(long id, String pack, Request request, long closesAtMs, List<Finding> findings, List<Quote> quotes, State state,
                           List<Ranked> ranking, long providerId, long priceMinor, List<Failover.Attempt> attempts, List<String> problems, boolean held) {}

    /** Where changes go to be kept: requests, and a provider's reputation and verified deliveries per pack. */
    public interface Listener {
        void saved(Snapshot s);

        void scored(String packProvider, double reputation, int deliveries);

        Listener NONE = new Listener() {
            public void saved(Snapshot s) {}

            public void scored(String k, double r, int d) {}
        };
    }

    private static final class Entry {
        final long id;
        final String pack;
        final Request req;
        final long closesAtMs;
        final List<Finding> findings;
        final List<Quote> quotes = new ArrayList<>();
        State state = State.OPEN;
        List<Ranked> ranking = List.of();
        long provider = -1, price;
        List<Failover.Attempt> attempts = List.of();
        List<String> problems = List.of();
        boolean held;

        Entry(long id, String pack, Request req, long closesAtMs, List<Finding> findings) {
            this.id = id; this.pack = pack; this.req = req; this.closesAtMs = closesAtMs; this.findings = findings;
        }
    }

    private final Map<String, VerticalPack> packs = new LinkedHashMap<>();
    private final Map<Long, Entry> requests = new ConcurrentHashMap<>();
    private final Map<String, Double> reputation = new ConcurrentHashMap<>();
    private final Map<String, Integer> delivered = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong(System.currentTimeMillis() << 8);
    private final EscrowPort escrow;
    private final ProviderPort providers;
    private final Function<String, PublicKey> keys;
    private final LongSupplier clock;
    private volatile Listener listener = Listener.NONE;

    public ServiceExchange(List<VerticalPack> packs, EscrowPort escrow, ProviderPort providers, Function<String, PublicKey> keys, LongSupplier clock) {
        this(packs, escrow, providers, keys, clock, 0);
    }

    /** @param windowOverrideMs every pack's quote window when > 0 (tests: HTTP round trips on a cold JVM exceed the window) */
    public ServiceExchange(List<VerticalPack> packs, EscrowPort escrow, ProviderPort providers, Function<String, PublicKey> keys, LongSupplier clock,
                           long windowOverrideMs) {
        this.windowOverrideMs = windowOverrideMs;
        for (VerticalPack p : packs) {
            if (Verifiers.of(p.id()) == null) throw new IllegalStateException("pack " + p.id() + " has no fulfilment verifier");
            this.packs.put(p.id(), p);
        }
        this.escrow = escrow;
        this.providers = providers;
        this.keys = keys;
        this.clock = clock;
    }

    private final long windowOverrideMs;

    public java.util.Set<String> packs() { return packs.keySet(); }

    public void listen(Listener l) { this.listener = l == null ? Listener.NONE : l; }

    /** Puts back a kept request (at start, before any new one). Requests of packs no longer served are skipped. */
    public void restore(Snapshot s) {
        if (!packs.containsKey(s.pack())) return;
        Entry e = new Entry(s.id(), s.pack(), s.request(), s.closesAtMs(), s.findings() == null ? List.of() : s.findings());
        if (s.quotes() != null) e.quotes.addAll(s.quotes());
        e.state = s.state();
        e.ranking = s.ranking() == null ? List.of() : s.ranking();
        e.provider = s.providerId();
        e.price = s.priceMinor();
        e.attempts = s.attempts() == null ? List.of() : s.attempts();
        e.problems = s.problems() == null ? List.of() : s.problems();
        e.held = s.held();
        requests.put(e.id, e);
        ids.accumulateAndGet(e.id, Math::max);
    }

    public void restoreScore(String packProvider, double rep, int deliveries) {
        reputation.put(packProvider, rep);
        if (deliveries > 0) delivered.put(packProvider, deliveries);
    }

    private void save(Entry e) {
        listener.saved(new Snapshot(e.id, e.pack, e.req, e.closesAtMs, e.findings, List.copyOf(e.quotes), e.state, e.ranking, e.provider, e.price,
                e.attempts, e.problems, e.held));
    }

    /** Opens a request; when a rule blocks it the view's state is FAILED and nothing is held. */
    public View open(String packId, Request r) {
        VerticalPack p = pack(packId);
        if (r.budgetMinor() <= 0) throw new IllegalArgumentException("budgetMinor must be positive");
        if (!"INR".equals(r.currency())) throw new IllegalArgumentException("currency must be INR");
        Map<String, Object> facts = new LinkedHashMap<>(r.facts() == null ? Map.of() : r.facts());
        facts.put("budget", r.budgetMinor() / 100.0);
        facts.putIfAbsent("riskScore", 900.0);
        facts.putIfAbsent("minRiskScore", 850.0);
        List<Finding> findings = p.rules().evaluate("request_eligibility", facts);
        long id = ids.incrementAndGet();
        long windowMs = windowOverrideMs > 0 ? windowOverrideMs : p.windowNanos() / 1_000_000L;
        Entry e = new Entry(id, packId, r, clock.getAsLong() + windowMs, findings);
        if (!PackRules.allowed(findings)) e.state = State.FAILED;
        requests.put(id, e);
        save(e);
        return view(e);
    }

    /** A provider's quote inside the window; false when late, over budget, or the request is not open. */
    public boolean quote(long requestId, Quote q) {
        Entry e = requests.get(requestId);
        if (e == null || q.priceMinor() <= 0) return false;
        synchronized (e) {
            if (e.state != State.OPEN || clock.getAsLong() >= e.closesAtMs || q.priceMinor() > e.req.budgetMinor()) return false;
            e.quotes.removeIf(x -> x.providerId() == q.providerId());   // a provider's latest quote stands
            e.quotes.add(q);
            save(e);
            return true;
        }
    }

    /** Closes the window (refused before it ends): ranks the quotes; the winner and backups with their collateral. */
    public View award(long requestId) {
        Entry e = entry(requestId);
        VerticalPack p = pack(e.pack);
        synchronized (e) {
            if (e.state != State.OPEN) return view(e);
            if (clock.getAsLong() < e.closesAtMs) throw new IllegalStateException("the quote window is still open");
            List<Ranked> r = new ArrayList<>();
            for (Quote q : e.quotes) {
                String k = e.pack + ":" + q.providerId();
                double rep = reputation.getOrDefault(k, Reputation.PRIOR_UNVERIFIED);
                double s = BidBook.score(q.priceMinor(), e.req.budgetMinor(), rep, q.latencyMicros(), p.latencyMaxMicros(), p.weights());
                Risk.Tier tier = delivered.getOrDefault(k, 0) >= p.establishedAfterDeliveries() && rep >= 80 ? Risk.Tier.ESTABLISHED : Risk.Tier.COLD_START;
                long coll = Risk.requiredCollateral(q.priceMinor(), p.collateral().alpha(), p.collateral().gammaRev(), tier, p.collateral().minMinor());
                r.add(new Ranked(q.providerId(), q.priceMinor(), s, coll));
            }
            r.sort(Comparator.comparingDouble(Ranked::score).reversed().thenComparingLong(Ranked::priceMinor).thenComparingLong(Ranked::providerId));
            e.ranking = List.copyOf(r.subList(0, Math.min(r.size(), 1 + p.backups())));
            e.state = r.isEmpty() ? State.NO_QUOTES : State.AWARDED;
            save(e);
            return view(e);
        }
    }

    /** Holds the budget and orders from the winner, then each backup; the first that accepts is the provider. */
    public View execute(long requestId) {
        Entry e = entry(requestId);
        VerticalPack p = pack(e.pack);
        synchronized (e) {
            if (e.state != State.AWARDED) return view(e);
            String hold = "request-" + e.id;
            escrow.hold(hold, e.req.requester(), e.req.budgetMinor());
            e.held = true;
            Map<Long, Long> priceOf = new LinkedHashMap<>();
            e.ranking.forEach(x -> priceOf.put(x.providerId(), x.priceMinor()));
            Failover.Result f = Failover.run(e.ranking.stream().map(x -> new Failover.Candidate(x.providerId(), x.collateralMinor())).toList(),
                    e.ranking.get(0).priceMinor(), new Failover.SlashingBps(p.slashing().fundsBps(), p.slashing().otherDeclineBps()),
                    pid -> providers.order(new ProviderPort.Order(e.pack, e.id, pid, priceOf.get(pid), e.req.currency(), e.req.spec())));
            e.attempts = f.attempts();
            for (Failover.Attempt a : f.attempts())   // a provider's own decline after the award counts as a failed task
                if (a.outcome() == Iso8583.Outcome.DECLINE_FUNDS || a.outcome() == Iso8583.Outcome.DECLINE_OTHER) learn(e.pack, a.partnerId(), 0, priceOf.get(a.partnerId()));
            if (f.fulfilled()) {
                e.provider = f.winner();
                e.price = priceOf.get(f.winner());
                e.state = State.EXECUTED;
            } else {
                escrow.refund(hold);
                e.state = State.FAILED;
            }
            save(e);
            return view(e);
        }
    }

    /** The provider's proof: the pack's verifier over signed attestations. Accepted: pay, refund the rest, learn. */
    public View fulfil(long requestId, List<Attestation> proof) {
        Entry e = entry(requestId);
        synchronized (e) {
            if (e.state != State.EXECUTED) return view(e);
            Verifiers.Context c = new Verifiers.Context(e.pack, e.id, "provider:" + e.provider, e.price, e.req.spec(), clock.getAsLong(), keys);
            List<String> problems = Verifiers.verify(proof, c);
            e.problems = problems;
            if (!problems.isEmpty()) {
                save(e);
                return view(e);
            }
            String hold = "request-" + e.id;
            escrow.release(hold, "price", "provider-" + e.provider, e.price);
            if (e.req.budgetMinor() > e.price) escrow.refund(hold, "unspent", e.req.budgetMinor() - e.price);
            learn(e.pack, e.provider, 100, e.price);
            delivered.merge(e.pack + ":" + e.provider, 1, Integer::sum);
            e.state = State.FULFILLED;
            save(e);
            return view(e);
        }
    }

    public View view(long requestId) { return view(entry(requestId)); }

    public double reputation(String pack, long providerId) { return reputation.getOrDefault(pack + ":" + providerId, Reputation.PRIOR_UNVERIFIED); }

    private void learn(String pack, long provider, double score, long value) {
        VerticalPack p = pack(pack);
        String k = pack + ":" + provider;
        double r = reputation.compute(k, (x, prev) -> Reputation.update(prev == null ? Reputation.PRIOR_UNVERIFIED : prev, score, value,
                p.reputationReferenceMinor(), p.reputationAlphaBase()));
        listener.scored(k, r, delivered.getOrDefault(k, 0) + (score >= 100 ? 1 : 0));
    }

    private View view(Entry e) {
        synchronized (e) {
            return new View(e.id, e.pack, e.state, e.req.budgetMinor(), e.closesAtMs, e.findings, e.ranking, e.provider, e.price, e.attempts,
                    !e.held ? null : escrow.get("request-" + e.id), e.problems);
        }
    }

    private Entry entry(long id) {
        Entry e = requests.get(id);
        if (e == null) throw new java.util.NoSuchElementException("no request " + id);
        return e;
    }

    private VerticalPack pack(String id) {
        VerticalPack p = packs.get(id);
        if (p == null) throw new java.util.NoSuchElementException("no service vertical " + id);
        return p;
    }
}
