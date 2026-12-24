package dev.difme.exchange.svc;

import dev.difme.exchange.rules.Finding;
import dev.difme.exchange.rules.PackRules;
import dev.difme.exchange.svc.ExchangeResource.Bid;
import dev.difme.exchange.svc.ExchangeResource.Partner;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;

/**
 * Admits a buying partner's sealed bid into an open auction (ADR-032): the pack's bid-time eligibility (DMN
 * investor_eligibility) on the exchange's own records for a registered mandate, the partner's custom rules, the tracked
 * reputation; then publishes it to the matching engine. One path for every way a bid arrives (OME's resting bids, the
 * FIX gateway), so no channel skips a check. There is no REST bid endpoint: nothing inside the window is HTTP.
 */
@ApplicationScoped
public class BidAdmission {
    /** 202 accepted into the book; otherwise the refusal (400, 404, 409, 422 with findings, 503 back pressure). */
    public record Outcome(int status, Map<String, Object> body) {
        static final Outcome ACCEPTED = new Outcome(202, Map.of());

        static Outcome of(int status, Map<String, ?> body) {
            return new Outcome(status, Map.copyOf(body));
        }

        public boolean accepted() {
            return status == 202;
        }
    }

    @Inject Exchange exchange;
    @Inject io.micrometer.core.instrument.MeterRegistry metrics;
    private io.micrometer.core.instrument.Timer timer;

    /**
     * NFR-02's per-bid budget (< 100 µs) covers admission too, not only the engine: every bid's time from arrival at
     * admission to being on the engine's ring (rules, mandate records, publish) is recorded here, with client-side
     * p50/p99/p99.9 that the cluster's latency gate reads.
     */
    @jakarta.annotation.PostConstruct
    void meter() {
        timer = io.micrometer.core.instrument.Timer.builder("difme_exchange_bid_admission")
                .description("Bid admission: eligibility rules, mandate records and publish to the matching engine")
                .publishPercentiles(0.5, 0.99, 0.999).register(metrics);
    }

    public Outcome admit(long auctionId, Bid b) {
        long t0 = System.nanoTime();
        try {
            Outcome refusal = check(auctionId, b);
            return refusal != null ? refusal : publish(auctionId, b);
        } finally {
            timer.record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    /** A checked bid, ready to go to the engine. */
    public interface Ready {
        Outcome publish();
    }

    /**
     * Checks a resting bid before its auction's window opens, so that only the publish spends the window: the first rules
     * a fresh process evaluates take longer than the 50 ms there are. Null when the bid is refused.
     */
    public Ready ready(long auctionId, Bid b) {
        long t0 = System.nanoTime();
        boolean refused = check(auctionId, b) != null;
        long checked = System.nanoTime() - t0;
        if (refused) {
            timer.record(checked, java.util.concurrent.TimeUnit.NANOSECONDS);
            return null;
        }
        return () -> {
            long t1 = System.nanoTime();
            try {
                return publish(auctionId, b);
            } finally {
                timer.record(checked + System.nanoTime() - t1, java.util.concurrent.TimeUnit.NANOSECONDS);
            }
        };
    }

    /** The refusal, or null for a bid that may go to the engine. */
    private Outcome check(long auctionId, Bid b) {
        if (b == null) return Outcome.of(400, Map.of("error", "a bid body is required"));
        if (!exchange.isOpen(auctionId)) return Outcome.of(409, Map.of("error", "auction not open"));
        VerticalPack pack = exchange.pack(exchange.packOf(auctionId));
        Exchange.Context ctx = exchange.context(auctionId);
        if (pack != null && ctx != null && pack.rules().decisionIds().contains("investor_eligibility")) {
            Partner pt = b.partner();
            if (pt == null) return Outcome.of(400, Map.of("error", "this vertical needs the partner block on bids"));
            // With a registered mandate the exchange's own records replace the bidder's claims for limits, age and budget.
            Exchange.MandateState ms = pt.mandateId() == null ? null : exchange.mandate(pt.mandateId());
            if (pt.mandateId() != null && ms == null) return Outcome.of(404, Map.of("error", "unknown mandate"));
            if (ms != null && !ms.pack().equals(exchange.packOf(auctionId))) {
                return Outcome.of(409, Map.of("error", "mandate belongs to another vertical"));
            }
            if (ms != null && ms.nodeRef() != b.nodeRef()) {      // its deposit answers for the bid (FR-15)
                return Outcome.of(409, Map.of("error", "mandate belongs to another partner"));
            }
            if (ms != null && ms.status().get() != Exchange.MandateStatus.ACTIVE) {
                return Outcome.of(409, Map.of("error", "mandate is " + ms.status().get().name().toLowerCase()));
            }
            Map<String, Object> in = new java.util.HashMap<>();
            in.put("flow", pt.flow());
            in.put("intentAgeDays", ms != null ? ms.ageDays() : pt.intentAgeDays());
            in.put("validityDays", ms != null ? ms.terms().validityDays() : pt.validityDays());
            in.put("deposit", (ms != null ? exchange.depositLeft(pt.mandateId()) : pt.depositMinor()) / 100.0);
            // The exchange's own number at this partner's own tier (from its delivery history), not the bidder's claim.
            in.put("maxDepositNeeded", exchange.depositNeeded(auctionId, b.nodeRef()) / 100.0);
            in.put("amountA", ctx.cardPriceMinor() / 100.0);
            in.put("maxPerOrder", (ms != null ? ms.terms().maxPerOrderMinor() : pt.maxPerOrderMinor()) / 100.0);
            in.put("budgetLeft", (ms != null ? ms.budgetLeftMinor().get() : pt.budgetLeftMinor()) / 100.0);
            in.put("merchantApproved", pt.merchantApproved());
            in.put("goodsInScope", pt.goodsInScope());
            in.put("yieldAsk", b.askMinor() / 100.0);
            in.put("yieldRoom", ctx.yieldRoomMinor() / 100.0);
            List<Finding> findings = pack.rules().evaluate("investor_eligibility", in);
            if (!PackRules.allowed(findings)) return Outcome.of(422, Map.of("findings", findings));
        }
        // The partner's own rules, on top of the standard limits: REJECT means no bid, FLAG bids and notes it in evidence.
        if (b.partner() != null && b.partner().mandateId() != null) {
            var outcome = exchange.customOutcome(auctionId, b.partner().mandateId(), b.askMinor());
            if (outcome != null && outcome.action() == dev.difme.exchange.rules.CustomRules.Action.REJECT) {
                return Outcome.of(422, Map.of("findings", List.of(new Finding("CUSTOM_RULE_REJECT", Finding.Severity.BLOCK,
                        outcome.message()))));
            }
            if (outcome != null && outcome.action() == dev.difme.exchange.rules.CustomRules.Action.FLAG) {
                exchange.noteFlag(auctionId, b.partner().mandateId(), outcome);
            }
        }
        if (b.partner() != null && b.partner().mandateId() != null) exchange.bindBidMandate(auctionId, b.nodeRef(), b.partner().mandateId());
        return null;
    }

    private Outcome publish(long auctionId, Bid b) {
        double rep = exchange.reputationOf(exchange.packOf(auctionId), b.nodeRef(), b.reputation());   // FR-16: tracked once known
        if (!exchange.bid(auctionId, b.nodeRef(), b.askMinor(), rep, b.latencyMicros())) {
            return Outcome.of(503, Map.of("error", "exchange busy, retry"));
        }
        return Outcome.ACCEPTED;
    }
}
