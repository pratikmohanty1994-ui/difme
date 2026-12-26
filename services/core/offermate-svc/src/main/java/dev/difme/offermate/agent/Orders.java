package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.Artifact;
import dev.difme.offermate.agent.Model.Attempt;
import dev.difme.offermate.agent.Model.CardApproval;
import dev.difme.offermate.agent.Model.DeliverTo;
import dev.difme.offermate.agent.Model.Evidence;
import dev.difme.offermate.agent.Model.Hold;
import dev.difme.offermate.agent.Model.Order;
import dev.difme.offermate.agent.Model.OrderEvent;
import dev.difme.offermate.agent.Model.OrderItem;
import dev.difme.offermate.agent.Model.Proof;
import dev.difme.offermate.agent.Model.Refund;
import dev.difme.offermate.agent.Model.Returning;
import dev.difme.offermate.agent.Model.Run;
import dev.difme.offermate.agent.Model.Split;
import dev.difme.offermate.agent.Model.Verdict;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import dev.difme.offermate.store.Store.OrderRow;
import dev.difme.offermate.store.Work;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The shopper's orders, from approval to settlement. On the exchange:
 * <ol>
 *   <li>HELD: approved; vc-mandate-svc reserves the closed mandate against the allowance (retried if it is down);</li>
 *   <li>CARD_APPROVAL: outside a budget, the shopper's card approves the hold with its passkey (below);</li>
 *   <li>BUYING: the exchange executes: the shopper's card hold B, then the winning partner's agent buys with their
 *       card, with failover to the backups; only now is the address handed over (to the exchange, for that agent);</li>
 *   <li>PLACED, DELIVERED (proof of delivery checked), SETTLED (return window over, A and F paid out);</li>
 *   <li>FAILED (nobody could buy: the hold is voided and the reservation given back), RETURNED (refund breakdown).</li>
 * </ol>
 * With the shopper's own card: HELD and reserved, then CARD_APPROVAL: the agent asks the agent PSP for a mandate of
 * one purchase of exactly the approved amount at the store, which the shopper approves on the PSP's page with the
 * card's passkey; then BUYING: a signed UCP checkout at the store (with the address, and the card's BIN so the
 * store applies its bank offer), a network-token credential from the PSP for that checkout, and the signed complete;
 * PLACED with the store's order id. The store, not the exchange, handles delivery and returns.
 * Writes to an order are made by whoever holds its lease (the approving request, the worker, or a read refreshing it).
 */
public final class Orders {
    static final long REFRESH_MS = 5_000;
    /** How long the shopper has to approve an own-card payment with the card's passkey. */
    static final long CARD_APPROVAL_TTL_MS = 15 * 60_000;
    /** Who holds an exchange purchase's money on the shopper's card: the name a budget's card mandate lists for it. */
    static final String HOLDS_AS = Partners.MERCHANT;
    /** DIFME's card acceptor id at its acquirer (the exchange's rails), which the hold's credential is bound to. */
    static final String ACCEPTOR = "HYPERSWITCH";
    static final int LIST = 50;
    static final String OWN_CARD = "own-card";
    private static final Set<String> SHOWN = Set.of("HELD", "CARD_APPROVAL", "BUYING", "PLACED", "DELIVERED", "SETTLED", "RETURNED",
            "FAILED");

    private final Context x;
    private final People people;
    private final Referrals referrals;
    private volatile Consumer<String> kicker = id -> {};

    public Orders(Context x, People people, Referrals referrals) {
        this.x = x;
        this.people = people;
        this.referrals = referrals;
    }

    /** What runs the worker for an order now (the scheduler's executor); by default the next scheduled pass does. */
    public void kicker(Consumer<String> k) {
        this.kicker = k;
    }

    // ---- placing ---------------------------------------------------------------------------------------------------

    public enum Kind { RESERVED, PENDING, REFUSED }

    public record Outcome(Kind kind, Problem problem) {}

    /**
     * The order, kept (unreserved, leased to the caller) before vc-mandate-svc is asked. {@code proof}: the shopper's
     * approval of this purchase, or null when the agent buys inside the budget they approved; then
     * {@code standingCardMandate} is the budget's card mandate: it pays an own-card order, and holds the money of one
     * bought on the exchange.
     */
    Order open(String sub, Runs.RunDoc d, Runs.Pending p, String jws, Proof proof, Address to, String standingCardMandate) {
        Run r = d.run;
        Model.Route route = Runs.chosen(r);
        boolean own = OWN_CARD.equals(route.kind());
        Order o = new Order();
        o.id = p.closedMandateId();
        o.auctionId = own ? null : d.auctionId;
        o.route = route.kind();
        o.product = new OrderItem(r.product.name(), r.product.store(), r.product.kind(), r.product.coupon(), r.product.deliveryMinor(), r.product.booking(), r.product.bill());
        o.bank = route.offer().bank();
        o.state = "HELD";
        long list = r.product.due(), pay = route.payAtMostMinor();
        o.split = own ? new Split(list, route.discountMinor(), pay, 0, 0, pay, route.discountMinor()) : r.deal.award().split();
        o.deliverTo = new DeliverTo(to.name(), to.city(), to.pincode());
        o.createdAtMs = x.now();
        event(o, "HELD", proof != null ? "You approved it on your phone." : "Inside the budget you approved, so your agent went ahead.");
        String tracked = own ? null : asciiPage(referrals.partnerLink(sub, o.id, r.product, d.productId));
        Work w = new Work(r.id, d.allowanceId, o.id, jws, proof == null ? null : proof.eventJws(), proof == null ? null : proof.deviceEat(), p.addressId(), p.cardRef(), r.product.store(),
                o.split.bMinor(), false, d.productId,
                standingCardMandate, null, standingCardMandate != null, own ? referrals.attribution(sub, o.id, r.product) : null, null,
                tracked != null ? tracked : d.productId == null ? asciiPage(r.product.url()) : null, null, d.account);
        try {
            x.store().insertOrder(sub, o.id, x.json(o), w.write(), o.state, x.now());
        } catch (RuntimeException e) {
            if (x.store().orderForWork(o.id).isPresent()) throw Problem.movedOn();      // the same approval, sent twice
            throw e;
        }
        return o;
    }

    /** vc-mandate-svc checks the closed mandate with the shopper's approval and reserves it against the allowance. */
    Outcome reserve(String id) {
        OrderRow row = x.store().orderForWork(id).orElseThrow(() -> Problem.notFound("order"));
        Work w = Work.read(row.work());
        JsonNode c;
        try {
            c = x.mandates().closed(w.allowanceId(), w.closedJws(), w.eventJws(), w.deviceEat(), w.closedMandateId());
        } catch (Ports.Unavailable e) {
            return new Outcome(Kind.PENDING, null);
        } catch (Ports.Refused e) {
            return new Outcome(Kind.REFUSED, Proofs.refusal(e, "DIFME's mandate service didn't accept this purchase"));
        }
        List<String> reasons = new ArrayList<>();
        c.path("reasons").forEach(n -> reasons.add(n.asText()));
        // the nonce is this closed mandate's own: "reused" means an earlier attempt of this order was allowed
        if (c.path("allowed").asBoolean(false) || reasons.equals(List.of("nonce_reused"))) {
            Order o = x.read(row.doc(), Order.class);
            Work reserved = w.reserved();
            save(row, o, reserved, true);
            return new Outcome(Kind.RESERVED, null);
        }
        return new Outcome(Kind.REFUSED, refused(reasons));
    }

    private static Problem refused(List<String> reasons) {
        if (reasons.contains("paused")) return new Problem(409, "Your budget is paused. Resume it to go on.", reasons);
        if (reasons.contains("approval_required") && reasons.size() > 1)
            return new Problem(409, reasons.contains("too_often") ? "Your agent has bought as often as your budget allows, so this one needs your approval."
                    : "This is outside your budget, so it needs your approval.", reasons);
        if (reasons.contains("approval_required") || reasons.contains("approval_refused") || reasons.contains("bad_signature"))
            return new Problem(403, "Your phone's approval wasn't accepted. Please approve again.", reasons);
        if (reasons.contains("revoked") || reasons.contains("expired"))
            return new Problem(409, "Your allowance is no longer active. Set a new one to buy this.", reasons);
        if (reasons.contains("over_order_cap") || reasons.contains("over_cumulative_cap"))
            return new Problem(409, "This is more than your allowance has left.", reasons);
        return new Problem(422, "DIFME's mandate service didn't accept this purchase.", reasons);
    }

    /** Drops an order that was never reserved (its approval was refused, or the run moved on meanwhile). */
    void abandon(String id) {
        x.store().deleteOrder(id);
    }

    /** Hands the order to the worker now. */
    void kick(String id) {
        x.store().unlease(id);
        kicker.accept(id);
    }

    // ---- reading -----------------------------------------------------------------------------------------------------

    public Order get(String sub, String id) {
        OrderRow row = x.store().order(sub, id).orElseThrow(() -> Problem.notFound("order"));
        return refresh(row);
    }

    public List<Order> list(String sub) {
        List<Order> out = new ArrayList<>();
        for (String id : x.store().orderIds(sub, LIST)) x.store().order(sub, id).ifPresent(r -> out.add(refresh(r)));
        return out;
    }

    public Evidence evidence(String sub, String id) {
        Order o = get(sub, id);
        if ("HELD".equals(o.state) || o.auctionId == null) throw new Problem(404, "The proof chain starts once the order is being bought.");
        JsonNode e;
        try {
            e = x.exchange().evidence(o.auctionId);
        } catch (Ports.Refused r) {
            throw new Problem(404, "The exchange has no proof chain for this order yet.");
        }
        List<Artifact> artifacts = new ArrayList<>();
        for (JsonNode a : e.path("artifacts"))
            artifacts.add(new Artifact(a.path("seq").asInt(), a.path("type").asText(), a.path("signal").asText(), a.path("hash").asText(),
                    a.path("prevHash").asText(), a.path("postSeal").asBoolean()));
        JsonNode v = e.path("verdict");
        List<String> notes = new ArrayList<>();
        v.path("notes").forEach(n -> notes.add(n.asText()));
        return new Evidence(e.path("chain").asText(), e.path("sealed").asBoolean(), artifacts,
                new Verdict(v.path("hashes").asBoolean(), v.path("links").asBoolean(), v.path("seal").asBoolean(), v.path("witnesses").asBoolean(), notes));
    }

    /** A placed order's delivery and settlement, from the exchange, at most every REFRESH_MS. */
    private Order refresh(OrderRow row) {
        Order o = x.read(row.doc(), Order.class);
        if (!"PLACED".equals(o.state) && !"DELIVERED".equals(o.state) || o.auctionId == null) return o;   // own card: the store delivers
        long now = x.now();
        if (now - row.checkedAt() < REFRESH_MS || !x.store().lease(row.id(), now)) return o;
        try {
            Work w = Work.read(row.work());
            try {
                JsonNode f = x.exchange().fulfilment(o.auctionId);
                if (f.path("verified").asBoolean(false)) {
                    o.hold = hold(f.path("escrow"), o.hold);
                    o.yieldReleaseAtMs = f.path("yieldReleaseAtMs").asLong();
                    if ("PLACED".equals(o.state)) {
                        boolean booked = o.product.booking() != null, bill = o.product.bill() != null;
                        event(o, "DELIVERED", bill ? "The biller confirmed it; the proof checked out. Tell us within a day if something is wrong." : booked ? "It took place as booked; the proof checked out. Tell us within 7 days if something was wrong."
                                : "Delivered. The proof of delivery checked out; the return window is open.");
                        x.notify(row.customer(), booked || bill ? o.product.name() + ": all done. Tell us within " + (bill ? "a day" : "7 days") + " if something was wrong." : o.product.name() + " was delivered.");
                    }
                    boolean refunded = o.returning != null && returned(row, o);
                    if (!refunded && o.returning == null && now >= o.yieldReleaseAtMs && paidOut(o.auctionId)) {
                        event(o, "SETTLED", (o.product.bill() != null ? "The day to report a problem is over." : "The return window is over.") + " The partner is paid and your deal is closed.");
                        x.notify(row.customer(), "Your deal for " + o.product.name() + " is settled.");
                    }
                }
            } catch (Ports.Refused e) {
                if (e.status != 404) throw e;                    // no proof of delivery yet
            }
            save(row, o, w, row.reserved(), now);
            if (o.refund != null && o.refund.fractionBps() == 10_000) giveBack(row.customer(), row.id(), o, w, row.reserved());
        } catch (Ports.Unavailable | Ports.Refused e) {
            // shown as last known; asked again on the next read
        } finally {
            x.store().unlease(row.id());
        }
        return o;
    }

    private boolean paidOut(long auctionId) {
        try {
            x.exchange().payout(auctionId);
            return true;
        } catch (Ports.Refused e) {
            if (e.status == 404) return false;
            throw e;
        }
    }

    // ---- what the shopper may do with an order ------------------------------------------------------------------------

    /** Development clusters only: the simulated store and carrier deliver and sign the proof of delivery. */
    public Order simulateDelivery(String sub, String id) {
        if (!x.cfg().devCluster()) throw Problem.notFound("order action");
        OrderRow row = x.store().order(sub, id).orElseThrow(() -> Problem.notFound("order"));
        Order o = x.read(row.doc(), Order.class);
        if (!"PLACED".equals(o.state)) throw new Problem(409, "Only a placed order can be delivered.");
        if (o.auctionId == null) throw new Problem(409, "The store delivers this order itself; its delivery isn't simulated here.");
        JsonNode r = x.exchange().simDelivery(o.auctionId);
        if (!r.path("verified").asBoolean(false)) {
            List<String> problems = new ArrayList<>();
            r.path("problems").forEach(p -> problems.add(p.asText()));
            throw new Problem(422, "The simulated delivery didn't check out.", problems);
        }
        x.store().saveOrder(row.id(), row.doc(), row.work(), row.state(), row.reserved(), due(o, Work.read(row.work()), row.reserved()), 0);
        return get(sub, id);
    }

    /**
     * Asks for a full (10000) or partial return while the return window is open. The money comes back once the store
     * confirms that it has the goods ({@link #refresh}); until then the partner isn't paid.
     */
    public Order returnOrder(String sub, String id, int fractionBps) {
        if (fractionBps < 1 || fractionBps > 10_000) throw new Problem(422, "Return between 0.01% and all of it.");
        Order current = get(sub, id);
        if (current.auctionId == null) throw new Problem(409, "Return this order to the store you bought it from.");
        if (!"DELIVERED".equals(current.state)) throw new Problem(409, "Only a delivered order can be returned.");
        if (current.returning != null) throw new Problem(409, "A return is already open for this order.");
        if (current.yieldReleaseAtMs != null && x.now() >= current.yieldReleaseAtMs) throw new Problem(409, "The return window is over.");
        return change(sub, id, "The exchange didn't accept the return.", o -> {
            JsonNode q = x.exchange().requestReturn(o.auctionId, fractionBps);
            o.returning = new Returning(q.path("fractionBps").asInt(), q.path("openedAtMs").asLong(), q.path("confirmByMs").asLong(), null);
            event(o, "DELIVERED", "Return requested. Send it back through the store; your money comes back once the store confirms.");
        });
    }

    /** The shopper keeps it after all, before the store confirmed. */
    public Order keepOrder(String sub, String id) {
        if (get(sub, id).returning == null) throw new Problem(409, "No return is open for this order.");
        return change(sub, id, "The return can't be cancelled any more.", o -> {
            x.exchange().withdrawReturn(o.auctionId);
            o.returning = null;
            event(o, "DELIVERED", "Return cancelled. You're keeping it.");
        });
    }

    /** The shopper sent it back and the store doesn't confirm: the money stays held until the store does or we decide. */
    public Order disputeReturn(String sub, String id, String carrier, String trackingRef) {
        String by = carrier == null ? "" : carrier.strip(), ref = trackingRef == null ? "" : trackingRef.strip();
        List<String> bad = new ArrayList<>();
        if (!by.matches("[A-Za-z0-9][A-Za-z0-9 .&-]{1,39}")) bad.add("Courier's name");
        if (!ref.matches("[A-Za-z0-9-]{6,40}")) bad.add("Tracking number from the courier's receipt");
        if (!bad.isEmpty()) throw new Problem(422, "Tell us how you sent it back.", bad);
        Returning open = get(sub, id).returning;
        if (open == null) throw new Problem(409, "No return is open for this order.");
        if (open.disputedAtMs() != null) throw new Problem(409, "We're already looking into this return.");
        return change(sub, id, "The return can't be disputed any more.", o -> {
            JsonNode q = x.exchange().disputeReturn(o.auctionId, by, ref);
            o.returning = new Returning(open.fractionBps(), open.openedAtMs(), open.confirmByMs(), q.path("dispute").path("openedAtMs").asLong());
            event(o, "DELIVERED", "You sent it back with " + by + " and the store hasn't confirmed. We're looking into it; the money stays held.");
        });
    }

    /** Development clusters only: the simulated store takes the goods back and signs its credit note. */
    public Order simulateReturn(String sub, String id) {
        if (!x.cfg().devCluster()) throw Problem.notFound("order action");
        Order current = get(sub, id);
        if (current.returning == null) {
            if ("RETURNED".equals(current.state)) return current;
            throw new Problem(409, "No return is open for this order.");
        }
        try {
            x.exchange().simReturn(current.auctionId);
        } catch (Ports.Refused e) {
            throw new Problem(409, "The simulated store couldn't confirm the return.", e.reason().isEmpty() ? List.of() : List.of(e.reason()));
        }
        OrderRow row = x.store().order(sub, id).orElseThrow();
        x.store().saveOrder(row.id(), row.doc(), row.work(), row.state(), row.reserved(), due(x.read(row.doc(), Order.class), Work.read(row.work()), row.reserved()), 0);
        return get(sub, id);
    }

    /** Changes a delivered order under its lease, on what is stored now. */
    private Order change(String sub, String id, String refused, java.util.function.Consumer<Order> f) {
        if (!x.store().lease(id, x.now())) throw Problem.movedOn();
        try {
            OrderRow row = x.store().order(sub, id).orElseThrow();
            Order o = x.read(row.doc(), Order.class);
            if (!"DELIVERED".equals(o.state)) throw Problem.movedOn();
            try {
                f.accept(o);
            } catch (Ports.Refused e) {
                throw new Problem(409, refused, e.reason().isEmpty() ? List.of() : List.of(e.reason()));
            }
            save(row, o, Work.read(row.work()), row.reserved());
            return o;
        } finally {
            x.store().unlease(id);
        }
    }

    /** What became of an open return: refunded once the store confirmed, or lapsed. True when the order is refunded. */
    private boolean returned(OrderRow row, Order o) {
        JsonNode r = x.exchange().returned(o.auctionId);
        JsonNode done = r.path("refund");
        if (done.isObject()) {
            o.refund = new Refund(done.path("fractionBps").asInt(), done.path("buyerRefundMinor").asLong(), done.path("merchantRefundMinor").asLong(),
                    done.path("partnerClawbackMinor").asLong(), done.path("yieldVoidedMinor").asLong(), done.path("feeReversedMinor").asLong());
            o.hold = hold(done.path("escrow"), o.hold);
            o.returning = null;
            event(o, "RETURNED", (r.path("request").path("decision").isObject() ? "We looked into it and accepted your return" : "The store confirmed your return") + (o.refund.fractionBps() == 10_000 ? "" : " in part") + ". "
                    + Pricing.rupees(o.refund.buyerRefundMinor()) + " comes back to you.");
            x.notify(row.customer(), Pricing.rupees(o.refund.buyerRefundMinor()) + " is on its way back to you for " + o.product.name() + ".");
            return true;
        }
        String state = r.path("request").path("state").asText();
        if ("DECIDED_KEEP".equals(state)) {
            o.returning = null;
            event(o, "DELIVERED", "We looked into your return and couldn't accept it: " + r.path("request").path("decision").path("reason").asText());
            x.notify(row.customer(), "We couldn't accept your return of " + o.product.name() + ". The reason is in the order.");
        } else if (!"OPEN".equals(state) && !"DISPUTED".equals(state)) {
            o.returning = null;
            event(o, "DELIVERED", "The store didn't confirm the return in time, so it is closed. Nothing was refunded.");
            x.notify(row.customer(), "The store didn't confirm your return of " + o.product.name() + " in time, so it is closed.");
        }
        return false;
    }

    // ---- the worker --------------------------------------------------------------------------------------------------

    /** Carries an order on as far as it can go now: reserve it, buy it, or give its reservation back. */
    public void carry(String id) {
        OrderRow row = x.store().orderForWork(id).orElse(null);
        if (row == null || !x.store().lease(id, x.now())) return;
        try {
            carry(row);
        } finally {
            x.store().unlease(id);
        }
    }

    private void carry(OrderRow row) {
        Order o = x.read(row.doc(), Order.class);
        Work w = Work.read(row.work());
        boolean reserved = row.reserved();
        if ("HELD".equals(o.state) && !reserved) {
            Outcome out = reserve(row.id());
            if (out.kind() == Kind.PENDING) return;
            if (out.kind() == Kind.REFUSED) {
                event(o, "FAILED", out.problem().getMessage());
                save(row, o, w, false);
                x.notify(row.customer(), "Your purchase of " + o.product.name() + " didn't go through: " + out.problem().getMessage());
                return;
            }
            row = x.store().orderForWork(row.id()).orElseThrow();
            w = Work.read(row.work());
            reserved = true;
            runDone(row.customer(), w.runId(), row.id());
        }
        boolean buying = "HELD".equals(o.state) || "CARD_APPROVAL".equals(o.state) || "BUYING".equals(o.state);
        if (buying && OWN_CARD.equals(o.route)) buyOwnCard(row, o, w);
        else if (buying) buy(row, o, w);
        else if (reserved && !w.released()) giveBack(row.customer(), row.id(), o, w, true);
    }

    // ---- buying with the shopper's own card ------------------------------------------------------------------------

    private void buyOwnCard(OrderRow row, Order o, Work w) {
        String sub = row.customer();
        Model.Store st = x.catalogue().store(o.product.store()).filter(Model.Store::ownCard).orElse(null);
        Store.Card card = people.enrolledCards(sub).stream().filter(c -> c.ref().equals(w.cardRef())).findFirst().orElse(null);
        if ("HELD".equals(o.state)) {
            if (st == null) { fail(row, o, w, "The store no longer takes orders from your agent."); return; }
            if (card == null) { fail(row, o, w, "The card was removed before it could pay."); return; }
            if (w.standing()) {                                 // the card's passkey approved the budget: nothing more to ask
                event(o, "BUYING", "Your agent is buying it with your " + Pricing.bankCard(card.bank()) + ", inside your budget.");
                save(row, o, w, true);
                checkout(row, o, w, st, card);
                return;
            }
            askCard(row, o, w, card, st.name());
            return;
        }
        if (w.cardFormAtMs() != null) {                         // the browser may have paid, whatever was removed since
            cardFormOutcome(row, o, w, st == null ? "the store" : st.name(), card);
            return;
        }
        if ("CARD_APPROVAL".equals(o.state) && !cardApproved(row, o, w)) return;
        if (st == null) { cancelCardMandate(w); fail(row, o, w, "The store no longer takes orders from your agent."); return; }
        if (card == null) { cancelCardMandate(w); fail(row, o, w, "The card was removed before it could pay."); return; }
        checkout(row, o, w, st, card);
    }

    /**
     * CARD_APPROVAL: asks the agent PSP for a mandate of this one purchase on the shopper's card, at most the approved
     * amount and only for {@code payee}, which the shopper approves on the PSP's page with the card's passkey.
     */
    private void askCard(OrderRow row, Order o, Work w, Store.Card card, String payee) {
        String sub = row.customer();
        ObjectNode q = Jose.JSON.createObjectNode().put("cardholderId", people.cardholder(sub)).put("cardRef", card.ref()).put("merchant", payee)
                .put("description", "OfferMate: " + o.product.name()).put("limit", major(w.amountMinor())).put("currency", "INR").put("validDays", 1)
                .put("maxPurchases", 1).put("autonomous", false);
        JsonNode m;
        try {
            m = x.cardAgent().requestMandate(q);
        } catch (Ports.Unavailable e) {
            return;
        } catch (Ports.Refused e) {
            fail(row, o, w, "Your card's payment service didn't accept the purchase" + (e.reason().isEmpty() ? "." : ": " + e.reason()));
            return;
        }
        // a crash before this is saved asks for a second mandate next time; the first lapses unapproved within a day
        String url = m.path("consentUrl").asText("");
        if (!m.path("mandateId").isTextual() || !consentPage(url)) throw new Ports.Unavailable("agent PSP: no mandate or consent page in its answer");
        o.cardApproval = new CardApproval(url, x.now() + CARD_APPROVAL_TTL_MS);
        event(o, "CARD_APPROVAL", "Approve " + (OWN_CARD.equals(o.route) ? "the payment of " : "the hold of ") + Pricing.rupees(w.amountMinor()) + " with your " + Pricing.bankCard(card.bank()) + "'s passkey.");
        save(row, o, w.withCardMandate(m.path("mandateId").asText()), true);
        x.notify(sub, "Approve the payment for " + o.product.name() + " with your " + Pricing.bankCard(card.bank()) + "'s passkey.");
    }

    /** CARD_APPROVAL: true once the card's holder approved on the PSP's page; false while waiting, or when it ended there. */
    private boolean cardApproved(OrderRow row, Order o, Work w) {
        // the shopper approves on the PSP's page: the mandate itself, or (when the PSP asked again) this purchase
        boolean purchase = w.cardApprovalId() != null;
        String status;
        try {
            status = (purchase ? x.cardAgent().approval(w.cardApprovalId()) : x.cardAgent().mandate(w.cardMandateId())).path("status").asText("");
        } catch (Ports.Unavailable e) {
            return false;
        } catch (Ports.Refused e) {
            fail(row, o, w, "Your card's payment service no longer has this purchase, so nothing was bought.");
            return false;
        }
        if ("CANCELLED".equals(status)) {
            fail(row, o, w, "The payment with your card was cancelled, so nothing was bought.");
            return false;
        }
        if (!(purchase ? "APPROVED" : "ACTIVE").equals(status)) {
            if (o.cardApproval != null && x.now() > o.cardApproval.expiresAtMs()) {
                cancelCardMandate(w);
                fail(row, o, w, "Your card's approval didn't come in time, so nothing was bought.");
            }
            return false;
        }
        o.cardApproval = null;
        event(o, "BUYING", "Your card approved the payment. Your agent is buying it now.");
        save(row, o, w, true);
        return true;
    }

    /** BUYING: the signed UCP checkout, the PSP's credential for it, the signed complete. Each step is safe to repeat. */
    private void checkout(OrderRow row, Order o, Work w, Model.Store st, Store.Card card) {
        if (st.ucp() == null) {
            cardForm(row, o, w, st, card);
            return;
        }
        Address to;
        try {
            to = people.address(row.customer(), w.addressId());
        } catch (Problem e) {
            cancelCardMandate(w);
            fail(row, o, w, "The delivery address was removed before it could be bought.");
            return;
        }
        ObjectNode q = Jose.JSON.createObjectNode();
        q.putArray("line_items").addObject().put("quantity", 1).putObject("item").put("id", w.productId());
        ObjectNode ship = q.putObject("shipping_address").put("recipient", to.name());
        ship.putArray("address_line").add(to.line());
        ship.put("city", to.city()).put("postal_code", to.pincode()).put("country", "IN").put("phone", "+91" + to.phone());
        if (o.product.coupon() != null) q.putObject("discounts").putArray("codes").add(o.product.coupon().code());
        q.putObject("card_offer").put("issuer_bin", card.bin());
        if (w.attribution() != null) q.set("attribution", Jose.JSON.valueToTree(w.attribution()));
        JsonNode session, cred, done;
        try {
            session = x.stores().checkout(st.ucp(), q, "om-co-" + o.id);
            String problem = checkoutProblem(session, st, w);
            if (problem != null) {
                cancelCardMandate(w);
                fail(row, o, w, problem);
                return;
            }
            cred = x.cardAgent().ucpCredential(w.cardMandateId(), session, w.cardApprovalId());
            if (askedAgain(row, o, w, cred)) return;
            ObjectNode pay = Jose.JSON.createObjectNode();
            pay.putObject("payment_data").put("handler_id", cred.path("handler_id").asText()).set("credential", cred.path("credential"));
            done = x.stores().complete(st.ucp(), session.path("id").asText(), pay, "om-pay-" + o.id);
        } catch (Ports.Unavailable e) {
            return;                                             // asked again: the store replays a checkout and a payment per key
        } catch (Ports.Refused e) {
            cancelCardMandate(w);
            fail(row, o, w, e.status == 402 ? "Your card declined the payment at " + st.name() + ", so nothing was bought."
                    : st.name() + " or your card's payment service didn't take the order, so nothing was bought.");
            return;
        }
        if (!"completed".equals(done.path("status").asText()) || !done.path("order").path("id").isTextual()) {
            cancelCardMandate(w);
            fail(row, o, w, st.name() + " didn't confirm the order, so nothing was bought.");
            return;
        }
        placed(row, o, w, st.name(), card, done.path("order").path("id").asText());
    }

    /** {@code storeOrderId}: null when the store took the payment and showed no order number. */
    private void placed(OrderRow row, Order o, Work w, String store, Store.Card card, String storeOrderId) {
        o.cardApproval = null;
        o.storeOrderId = storeOrderId;
        boolean booked = o.product.booking() != null;
        if (o.product.bill() != null) {
            event(o, "PLACED", "Paid at " + store + " with your " + (card == null ? "card" : Pricing.bankCard(card.bank()) + " ending " + card.last4())
                    + (storeOrderId == null ? ". The site showed no payment number: look for its message to you." : " (payment " + storeOrderId + ")."));
            save(row, o, w, true);
            x.notify(row.customer(), o.product.name() + " is paid at " + store + ".");
            return;
        }
        event(o, "PLACED", (booked ? "Booked" : "Bought") + " at " + store + " with your " + (card == null ? "card" : Pricing.bankCard(card.bank()) + " ending " + card.last4())
                + (storeOrderId == null ? ". The store showed no order number: look for its message to you." : (booked ? " (booking " + storeOrderId + "), in your name." : " (order " + storeOrderId + "). It ships to you.")));
        save(row, o, w, true);
        x.notify(row.customer(), booked ? o.product.name() + " is booked at " + store + "." : "Your agent bought " + o.product.name() + " at " + store + ". It ships to " + o.deliverTo.city() + ".");
    }

    /** The amount on the bill as its form takes it, in rupees: the price before any code. */
    private static String rupeesPlain(OrderItem p, Split s) {
        long bill = s.listMinor() + (p.coupon() == null ? 0 : p.coupon().offMinor());
        return java.math.BigDecimal.valueOf(bill, 2).setScale(bill % 100 == 0 ? 0 : 2).toPlainString();   // 640 or 640.50, as people write it
    }

    /** The browser gives up well before this; what it or the network hasn't said by then never happened. */
    private static final long CARD_FORM_MS = 10 * 60_000L;

    /**
     * BUYING at a store without an agent protocol (ADR-042, decision 16, route 2): the agent's browser types the card's
     * network token and its one-time code on the store's own form. That a payment is about to be made is stored before the
     * browser is asked, and it is asked once: afterwards only the outcome is read, there or from the card network.
     */
    private void cardForm(OrderRow row, Order o, Work w, Model.Store st, Store.Card card) {
        Address to;
        try {
            to = people.address(row.customer(), w.addressId());
        } catch (Problem e) {
            cancelCardMandate(w);
            fail(row, o, w, "The delivery address was removed before it could be bought.");
            return;
        }
        JsonNode c;
        try {
            x.stores().identify();
            c = x.cardAgent().cardForm(w.cardMandateId(), st.name(), st.cardForm().merchantId(), w.amountMinor(), "om-pay-" + o.id, w.cardApprovalId());
            if (askedAgain(row, o, w, c)) return;
        } catch (Ports.Unavailable e) {
            return;
        } catch (Ports.Refused e) {
            cancelCardMandate(w);
            fail(row, o, w, "Your card's payment service didn't allow the payment, so nothing was bought.");
            return;
        }
        Work paying = w.withCardForm(c.path("credentialRef").asText(), x.now());
        ObjectNode job = Jose.JSON.createObjectNode().put("reference", o.id).put("product", w.productId()).put("bin", card.bin()).put("totalMinor", w.amountMinor());
        if (o.product.booking() instanceof Model.Booked b) {
            job.put("date", b.date()).put("people", b.people());
            if (b.nights() != null) job.put("nights", b.nights());
        }
        if (o.product.bill() instanceof Model.Billed b) {
            job.put("account", people.account(row.customer(), w.runId(), w.account()));
            if (Boolean.TRUE.equals(b.open())) job.put("amount", rupeesPlain(o.product, o.split));
        }
        if (o.product.coupon() != null) job.put("coupon", o.product.coupon().code());
        if (w.attribution() != null) job.put("click", w.attribution().get("click_id"));
        job.set("recipe", Jose.JSON.valueToTree(st.cardForm()));
        job.putObject("shipTo").put("name", to.name()).put("line", to.line()).put("city", to.city()).put("pincode", to.pincode()).put("phone", to.phone());
        job.putObject("card").put("name", to.name()).put("number", c.path("token").asText()).put("expMonth", c.path("tokenExpirationMonth").asText())
                .put("expYear", c.path("tokenExpirationYear").asText()).put("code", c.path("oneTimeCode").asText());
        o.browserCheckout = true;
        event(o, "BUYING", st.name() + " has no connection for agents, so your agent fills in its checkout page. It pays only if the total there is " + Pricing.rupees(w.amountMinor()) + ".");
        save(row, o, paying, true);
        try {
            x.browser().start(job);
        } catch (Ports.Unavailable e) {
            // it may have started: only its outcome or the network can tell
        } catch (Ports.Refused e) {
            cancelCardMandate(paying);
            fail(row, o, paying, "Your agent couldn't open " + st.name() + "'s checkout, so nothing was bought.");
        }
    }

    private static String sentence(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private void cardFormOutcome(OrderRow row, Order o, Work w, String store, Store.Card card) {
        String status = "unknown";
        JsonNode r = null;
        try {
            r = x.browser().outcome(o.id);
            status = r.path("status").asText("unknown");
        } catch (Ports.Unavailable | Ports.Refused e) {
            // restarted meanwhile, or never reached: the network knows whether the card was charged
        }
        boolean late = x.now() - w.cardFormAtMs() > CARD_FORM_MS;
        if ("running".equals(status) && !late) return;
        String number = r != null && r.path("storeOrderId").isTextual() ? r.path("storeOrderId").asText() : null;
        boolean bought = "placed".equals(status);
        if (!bought && !"refused".equals(status)) {              // refused: the pay button was never pressed
            try {
                bought = x.cardAgent().charged(w.cardMandateId(), w.cardCredentialRef());
            } catch (Ports.Unavailable | Ports.Refused e) {
                return;
            }
            if (!bought && !late && !"declined".equals(status) && !"challenge".equals(status)) return;
        }
        if (bought) {
            confirmed(w.cardCredentialRef());
            placed(row, o, w, store, card, number);
            return;
        }
        cancelCardMandate(w);
        String needs = r == null ? "" : r.path("needs").asText();
        if ("refused".equals(status) || "challenge".equals(status))
            o.needsYou = "sign-in".equals(needs) ? "SIGN_IN" : "one-time-code".equals(needs) ? "ONE_TIME_CODE" : "challenge".equals(status) ? "BANK" : null;
        fail(row, o, w, switch (status) {
            case "refused" -> "sign-in".equals(needs) ? sentence(store) + " sells to signed-in customers only, and your agent never signs in for you. Nothing was bought; you can buy it there yourself."
                    : "one-time-code".equals(needs) ? sentence(store) + " asks for a one-time code first, which is only for you to type. Nothing was bought; you can buy it there yourself."
                    : sentence(store) + "'s checkout didn't show the " + Pricing.rupees(w.amountMinor()) + " you approved, so your agent didn't pay.";
            case "declined" -> "Your card declined the payment at " + store + ", so nothing was bought.";
            case "challenge" -> "one-time-code".equals(needs)
                    ? sentence(store) + " asked for a one-time code, which is only for you to type: your agent never reads or enters one. Nothing was charged; you can buy it there yourself."
                    : "Your bank wanted to check with you in person, which your agent can't do for you. Nothing was charged; you can buy it at " + store + " yourself.";
            default -> sentence(store) + " didn't take the payment, so nothing was bought.";
        });
    }

    /** Whether the PSP answered that the card's holder must approve this purchase too (then the order waits for that). */
    private boolean askedAgain(OrderRow row, Order o, Work w, JsonNode cred) {
        if (!"APPROVAL_REQUIRED".equals(cred.path("status").asText())) return false;
        String url = cred.path("approvalUrl").asText("");
        if (!cred.path("approvalId").isTextual() || !approvalPage(url)) throw new Ports.Unavailable("agent PSP: no approval page in its answer");
        o.cardApproval = new CardApproval(url, x.now() + CARD_APPROVAL_TTL_MS);
        event(o, "CARD_APPROVAL", "Your card's payment service asks you to approve this payment with the card's passkey once more.");
        save(row, o, w.withCardApproval(cred.path("approvalId").asText()), true);
        x.notify(row.customer(), "Approve the payment for " + o.product.name() + " with your card's passkey.");
        return true;
    }

    /** Why the store's checkout isn't the purchase the shopper approved, or null when it is. */
    private static String checkoutProblem(JsonNode session, Model.Store st, Work w) {
        if (!session.path("id").isTextual() || !"ready_for_complete".equals(session.path("status").asText()))
            return st.name() + " couldn't prepare the order, so nothing was bought.";
        if (!st.name().equals(session.path("merchant").path("name").asText()) || !"INR".equals(session.path("currency").asText()))
            return "The checkout wasn't " + st.name() + "'s, so your agent didn't pay.";
        long total = -1;
        for (JsonNode t : session.path("totals")) if ("total".equals(t.path("type").asText())) total = t.path("amount").asLong(-1);
        if (total != w.amountMinor())
            return st.name() + " asked " + Pricing.rupees(Math.max(total, 0)) + ", not the " + Pricing.rupees(w.amountMinor()) + " you approved, so your agent didn't pay.";
        return null;
    }

    /** Best effort: the card's mandate is withdrawn when the order fails (it would expire on its own within a day). */
    private void cancelCardMandate(Work w) {
        if (w.cardMandateId() == null || w.standing()) return;
        try {
            x.cardAgent().cancel(w.cardMandateId());
        } catch (Ports.Unavailable | Ports.Refused e) {
            // nothing more to do: a one-purchase mandate for this amount lapses by itself
        }
    }

    /** A shopper's link as an order carries it, or null when it isn't usable there (the partner's agent then has the name only). */
    static String asciiPage(String url) {
        try {
            String u = url == null ? null : new URI(url).toASCIIString();
            return u == null || !u.startsWith("https://") || u.length() > 2_000 ? null : u;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    static boolean consentPage(String url) {
        return page(url, "/consent/mandate/");
    }

    private static boolean approvalPage(String url) {
        return page(url, "/consent/purchase/");
    }

    private static boolean page(String url, String prefix) {
        try {
            URI u = new URI(url);
            return ("https".equals(u.getScheme()) || "http".equals(u.getScheme())) && u.getHost() != null && u.getRawPath() != null
                    && u.getRawPath().startsWith(prefix) && u.getRawQuery() == null && u.getRawFragment() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** Paise as the agent PSP's major units: "4599.00". */
    static String major(long minor) {
        return minor / 100 + "." + (minor % 100 < 10 ? "0" : "") + minor % 100;
    }

    private void buy(OrderRow row, Order o, Work kept) {
        Work w = kept;
        if ("HELD".equals(o.state) && !w.standing() && w.cardRef() != null) {      // approved by the shopper: their card approves the hold
            Store.Card card = people.enrolledCards(row.customer()).stream().filter(c -> c.ref().equals(kept.cardRef())).findFirst().orElse(null);
            if (card == null) fail(row, o, w, "The card was removed before it could pay.");
            else askCard(row, o, w, card, HOLDS_AS);
            return;
        }
        if ("HELD".equals(o.state)) {
            event(o, "BUYING", "Your card hold is being placed and the partner's agent is buying it.");
            save(row, o, w, true);
        }
        if ("CARD_APPROVAL".equals(o.state) && !cardApproved(row, o, w)) return;
        Store.PurchaseRow asked = x.store().purchaseOf(o.id).orElse(null);
        if (asked != null) {                                    // a partner buys it on their phone: the exchange waits for them
            JsonNode e = heard(row, o, w, asked);
            if (e != null) outcome(row, o, w, e);
            return;
        }
        Address to;
        try {
            to = people.address(row.customer(), w.addressId());
        } catch (Problem e) {
            fail(row, o, w, "The delivery address was removed before it could be bought.");
            return;
        }
        ObjectNode body = Jose.JSON.createObjectNode().put("merchantId", w.merchant());
        ObjectNode ship = body.putObject("shipTo").put("recipient", to.name());
        // nothing is shipped for a booking: the partner needs the name and phone, not where the shopper lives
        ship.putArray("addressLine").add(o.product.bill() != null ? "A bill, nothing is shipped" : o.product.booking() == null ? to.line() : "A booking, nothing is shipped");
        ship.put("city", to.city()).put("postalCode", to.pincode()).put("country", "IN").put("phone", "+91" + to.phone());
        if (w.productId() != null || w.productUrl() != null) {  // and the code its price counts on, or the store asks for more
            ObjectNode item = body.putArray("items").addObject().put("quantity", 1);
            if (w.productId() != null) item.put("id", w.productId());
            if (w.productUrl() != null) item.put("url", w.productUrl());
            if (o.product.coupon() != null) body.putArray("discountCodes").add(o.product.coupon().code());
        }
        if (x.catalogue().store(o.product.store()).filter(s -> Boolean.TRUE.equals(s.phoneCheckout())).isPresent()) body.put("inPerson", true);
        if (w.cardMandateId() != null) {                        // held on the card whose holder approved the budget, or this purchase
            JsonNode c;
            try {
                c = x.cardAgent().credential(w.cardMandateId(), HOLDS_AS, ACCEPTOR, w.amountMinor(), o.id, w.cardApprovalId());
                if (askedAgain(row, o, w, c)) return;
                if (!c.path("credentialRef").isTextual() || !c.path("token").isTextual() || !c.path("cryptogram").isTextual())
                    throw new Ports.Unavailable("agent PSP: no credential in its answer");
            } catch (Ports.Unavailable u) {
                return;                                         // asked again with the same reference: the same credential
            } catch (Ports.Refused r) {
                fail(row, o, w, "Your card's payment service didn't allow this purchase, so nothing was bought.");
                return;
            }
            if (!c.path("credentialRef").asText().equals(w.cardCredentialRef())) {
                w = w.withCardCredential(c.path("credentialRef").asText());
                save(row, o, w, true);                          // before it is used: a failed purchase gives it back
            }
            body.putObject("buyerCard").put("token", c.path("token").asText()).put("expMonth", c.path("tokenExpirationMonth").asText())
                    .put("expYear", c.path("tokenExpirationYear").asText()).put("cryptogram", c.path("cryptogram").asText())
                    .put("eci", c.path("eci").asText("07"));
        }
        JsonNode e;
        try {
            e = x.exchange().execute(o.auctionId, body);
        } catch (Ports.Unavailable u) {
            return;                                             // execute is idempotent per auction: asked again
        } catch (Ports.Refused r) {
            fail(row, o, w, "The exchange couldn't carry out this deal.");
            return;
        }
        outcome(row, o, w, e);
    }

    /** Tells the exchange what the partner did, once they answered or their time is over; null while neither. */
    private JsonNode heard(OrderRow row, Order o, Work w, Store.PurchaseRow asked) {
        Store.PurchaseRow t = asked;
        if (t.code() == null) {
            if (x.now() <= t.expiresAt()) return null;
            if (x.store().lapsePurchase(t.id(), Purchases.NO_ANSWER, x.now())) x.notify(t.customer(), "Your time to buy " + o.product.name() + " is over. Don't order it now; if you just did, cancel it at the store.");
            t = x.store().purchaseOf(o.id).orElseThrow();       // that, or an answer that came at the last moment
        }
        try {
            JsonNode e = x.exchange().purchased(o.auctionId, t.nodeRef(), t.code(), t.reference());
            x.store().settlePurchase(t.id());
            return e;
        } catch (Ports.Unavailable u) {
            return null;                                        // told again: the same answer changes nothing
        } catch (Ports.Refused r) {
            x.store().settlePurchase(t.id());
            fail(row, o, w, "The exchange couldn't carry out this deal.");
            return null;
        }
    }

    /** What the exchange answered: bought, nobody could, or a partner has to buy it on their own phone first. */
    private void outcome(OrderRow row, Order o, Work w, JsonNode answer) {
        JsonNode e = answer;
        while ("PARTNER_BUYS".equals(e.path("status").asText())) {
            int node = e.path("partnerId").asInt();
            String partner = x.store().partnerByNode(node).orElse(null);
            boolean deliverable = people.addresses(row.customer()).stream().anyMatch(a -> a.id().equals(w.addressId()));
            if (partner != null && deliverable) {
                x.store().askPurchase(new Store.PurchaseRow(Ids.uuid7(x.now()), o.id, node, partner, e.path("amountMinor").asLong(), "WAITING", null, null,
                        x.now() + Purchases.ANSWER_MS), x.now());
                event(o, "BUYING", "Partner #" + node + " has " + Purchases.ANSWER_MS / 60_000 + " minutes to start buying it on their phone. If they don't, the next partner is asked, or your card hold is released.");
                save(row, o, w, true);
                x.notify(partner, "You won an order: " + o.product.name() + " for " + Pricing.rupees(e.path("amountMinor").asLong()) + ". Buy it on your phone in the next 30 minutes.");
                return;
            }
            try {                                               // no person here to ask, or nowhere to send it: nobody's fault
                e = x.exchange().purchased(o.auctionId, node, Purchases.NOT_ASKED, null);
            } catch (Ports.Unavailable u) {
                return;
            } catch (Ports.Refused r) {
                fail(row, o, w, "The exchange couldn't carry out this deal.");
                return;
            }
        }
        o.attempts = new ArrayList<>();
        for (JsonNode a : e.path("attempts")) o.attempts.add(new Attempt(a.path("partnerId").asLong(), a.path("responseCode").asText()));
        o.slashedMinor = e.path("slashedMinor").asLong();
        o.hold = hold(e.path("escrow"), o.hold);
        if (!e.path("fulfilled").asBoolean(false)) {
            long due = e.path("compensationMinor").asLong();
            if (due > 0) o.compensationMinor = due;
            fail(row, o, w, o.attempts.isEmpty() ? "Your card declined the hold, so nothing was bought."
                    : "No partner could buy it, so your card hold was released." + (due > 0 ? " You are paid " + Pricing.rupees(due) + " from their deposits." : ""));
            return;
        }
        o.boughtBy = e.path("boughtBy").asLong();
        o.cardApproval = null;
        if (w.cardCredentialRef() != null) confirmed(w.cardCredentialRef());
        event(o, "PLACED", "Partner #" + o.boughtBy + " " + (o.product.bill() != null ? "paid it with their card." : o.product.booking() != null ? "booked it with their card, in your name." : "bought it with their card. It ships to you."));
        save(row, o, w, true);
        x.notify(row.customer(), o.product.bill() != null ? o.product.name() + " is paid." : o.product.booking() != null ? o.product.name() + " is booked." : "Your agent bought " + o.product.name() + ". It ships to " + o.deliverTo.city() + ".");
    }

    /** Best effort: the PSP already counts the amount against the budget; this only tells the network it went through. */
    private void confirmed(String credentialRef) {
        try {
            x.cardAgent().confirm(credentialRef, "APPROVED");
        } catch (Ports.Unavailable | Ports.Refused e) {
            // it stays counted, which is right
        }
    }

    private void fail(OrderRow row, Order o, Work w, String note) {
        o.cardApproval = null;
        event(o, "FAILED", note);
        save(row, o, w, true);
        x.notify(row.customer(), "Your purchase of " + o.product.name() + " didn't go through. " + note);
        giveBack(row.customer(), row.id(), o, w, true);
    }

    /** Gives the reservation back to the allowance (failed or fully returned); retried by the worker until it is. */
    private void giveBack(String sub, String id, Order o, Work w, boolean reserved) {
        String reason = "FAILED".equals(o.state) ? "payment_failed" : "payment_reversed";
        try {
            if ("FAILED".equals(o.state) && w.cardCredentialRef() != null) cancelCredential(w.cardCredentialRef());
            if ("FAILED".equals(o.state) && !OWN_CARD.equals(o.route)) cancelCardMandate(w);
            x.mandates().release(w.allowanceId(), w.closedMandateId(), reason, "om-release-" + w.closedMandateId());
        } catch (Ports.Unavailable e) {
            return;
        } catch (Ports.Refused e) {
            // nothing reserved under it any more: the release already happened
        }
        OrderRow row = x.store().orderForWork(id).orElseThrow();
        save(row, o, w.releasedNow(), reserved);
    }

    /** The card's budget gets the amount back too; throws {@link Ports.Unavailable} so that the worker tries again. */
    private void cancelCredential(String ref) {
        try {
            x.cardAgent().confirm(ref, "CANCELLED");
        } catch (Ports.Refused e) {
            // already cancelled, or the PSP no longer has it: nothing is counted for it
        }
    }

    /** An approval whose request ended before it recorded the order on its run (a crash): the run shows it now. */
    private void runDone(String sub, String runId, String orderId) {
        x.store().run(sub, runId).ifPresent(v -> {
            Runs.RunDoc d = x.read(v.doc(), Runs.RunDoc.class);
            if (!"APPROVE".equals(d.run.state) || d.pending == null || !orderId.equals(d.pending.closedMandateId())) return;
            d.run.state = "DONE";
            d.run.orderId = orderId;
            d.pending = null;
            x.store().updateRun(sub, runId, x.json(d), v.version());
        });
    }

    // ---- helpers -----------------------------------------------------------------------------------------------------

    private void save(OrderRow row, Order o, Work w, boolean reserved) {
        save(row, o, w, reserved, row.checkedAt());
    }

    private void save(OrderRow row, Order o, Work w, boolean reserved, long checkedAt) {
        x.store().saveOrder(row.id(), x.json(o), w.write(), o.state, reserved, due(o, w, reserved), checkedAt);
    }

    /** The worker has something to do: reserve or buy it, or give back what a failed or fully returned order reserved. */
    static boolean due(Order o, Work w, boolean reserved) {
        if ("HELD".equals(o.state) || "CARD_APPROVAL".equals(o.state) || "BUYING".equals(o.state)) return true;
        boolean back = "FAILED".equals(o.state) || "RETURNED".equals(o.state) && o.refund != null && o.refund.fractionBps() == 10_000;
        return reserved && !w.released() && back;
    }

    private void event(Order o, String state, String note) {
        if (!SHOWN.contains(state)) throw new IllegalArgumentException(state);
        o.state = state;
        o.events.add(new OrderEvent(state, x.now(), note));
    }

    private static Hold hold(JsonNode h, Hold before) {
        if (h == null || !h.isObject()) return before;
        return new Hold(h.path("heldMinor").asLong(), h.path("releasedMinor").asLong(), h.path("refundedMinor").asLong(), h.path("state").asText());
    }
}
