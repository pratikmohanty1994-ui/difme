package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Catalogue.Found;
import dev.difme.offermate.agent.Catalogue.Other;
import dev.difme.offermate.agent.Catalogue.Understood;
import dev.difme.offermate.agent.Catalogue.Unknown;
import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.ApprovalDraft;
import dev.difme.offermate.agent.Model.Award;
import dev.difme.offermate.agent.Model.Bid;
import dev.difme.offermate.agent.Model.Deal;
import dev.difme.offermate.agent.Model.Offer;
import dev.difme.offermate.agent.Model.Order;
import dev.difme.offermate.agent.Model.Proof;
import dev.difme.offermate.agent.Model.Route;
import dev.difme.offermate.agent.Model.Run;
import dev.difme.offermate.agent.Model.Split;
import dev.difme.offermate.agent.Model.Step;
import dev.difme.offermate.agent.Model.Watch;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import dev.difme.offermate.store.Store.AllowanceRow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The shopper's agent, one request at a time (a run): it understands the ask (the catalogue, then the front door,
 * which routes a purchase under the shopper's allowance to DIFME's own agent), finds the best bank offer, opens an
 * exchange intent whose auction finds a partner holding that bank's card, and prepares the purchase as a closed
 * mandate for the shopper to approve on their phone. Each thing it does is a step the shopper sees.
 *
 * <p>Under a budget the shopper approved (Allowances), it does all of that by itself, picks the way that costs least
 * and buys, whether or not the shopper is looking: the approval of the budget is the authority, and vc-mandate-svc
 * checks each closed mandate against it. What the budget does not cover comes back to the shopper. Without a budget
 * it only prepares: the closed mandate is signed after the shopper's trusted surface confirmed its digest, and
 * vc-mandate-svc refuses it without that confirmation. The address is given to nobody before the purchase.
 */
public final class Runs {
    static final long INTENT_TTL_S = 900;
    static final long APPROVAL_TTL_MS = 600_000;
    static final int MAX_ASK = 300;
    static final int LIST = 20;
    static final long DAY_MS = 86_400_000L;
    static final long LOOK_AGAIN_MS = 1_800_000L;              // how often a price that is waited for is looked at
    private static final long PAUSED_LOOK_MS = 60_000L;
    static final long WAIT_MS = 30 * DAY_MS;                   // and for how long, at most (never past the allowance)
    /** Inside a budget the shopper sees the pick this long before the agent takes it, and can stop it or pick another way. */
    static final long STEP_IN_MS = 15_000;
    static final int MAX_CARRIED = 10;                         // requests one shopper may leave with the agent at a time

    private final Context x;
    private final Allowances allowances;
    private final People people;
    private final Orders orders;
    private final Risk risk;

    public Runs(Context x, Allowances allowances, People people, Orders orders) {
        this.x = x;
        this.allowances = allowances;
        this.people = people;
        this.orders = orders;
        this.risk = new Risk(x);
    }

    /** What the shopper asked: words, a catalogue product (a booking with its day, people and, for a stay, nights;
     * a recharge or bill with its number and, for a bill, its amount), or a
     * store link with the price they see. Exactly one.
     * {@code maxPayMinor}: buy only when they pay at most this; the agent waits for it. */
    public record AskIn(String text, String productId, String link, String title, Long listMinor, Long maxPayMinor, Long deliveryMinor,
                        String date, Integer people, Integer nights, String account, Long amountMinor) {}

    /** What the service keeps of a run: the run as shown, and what the agent needs to carry it on. */
    public static final class RunDoc {
        public Run run;
        public String allowanceId;
        public long limitMinor;
        public String category;
        public Integer ratingTenths;                            // what its store's customers give it; null when not known
        public String productId;                                // the catalogue's (and its store's) id; null for a link
        public String account;                                  // a recharge's or bill's whole number, sealed; the order takes it over
        public Long auctionId;
        public Pending pending;
        public boolean auto;                                   // the agent goes on by itself, inside the budget
    }

    /** A closed mandate prepared for the shopper's approval: valid for APPROVAL_TTL_MS, for this address and card. */
    public record Pending(String closedMandateId, ObjectNode mandate, String digest, String addressId, String cardRef, long expiresAtMs) {}

    // ---- ask ---------------------------------------------------------------------------------------------------------

    public Run ask(String sub, AskIn in) {
        Understood u = understand(sub, in);
        Long maxPay = in.maxPayMinor();
        if (maxPay != null) {
            if (maxPay < 100 || maxPay > 100_000_000) throw new Problem(422, "Wait for a price between ₹1 and ₹10,00,000.");
            if (u instanceof Found f && f.productId() == null) throw new Problem(422, "Your agent can wait for a price on catalogue products only; it can't see a link's price change.");
            if (u instanceof Found f && f.item().bill() != null) throw new Problem(422, "A recharge or bill has one price, so there is nothing to wait for.");
            if (x.store().autoRuns(sub) >= MAX_CARRIED) throw new Problem(409, "Your agent is already on " + MAX_CARRIED + " requests. Stop one first.");
        }
        RunDoc d = new RunDoc();
        Run r = d.run = new Run();
        r.id = Ids.uuid7(x.now());
        r.state = "THINKING";
        switch (u) {
            case Other o -> {
                r.ask = in.text().strip();
                step(r, "agent", "Understood your request", "That's " + o.name() + ". OfferMate's agent buys from stores for now.", false, null);
                stop(r, "UNSUPPORTED", o.name() + " is coming soon. For now, ask for something from a store.");
            }
            case Unknown n -> {
                r.ask = in.text().strip();
                step(r, "catalogue", "Looked for it", n.note(), false, null);
                stop(r, "NO_DEAL", n.note());
            }
            case Found f -> {
                r.ask = in.text() != null ? in.text().strip() : f.item().name();
                r.product = f.item();
                if (maxPay != null) r.watch = new Watch(maxPay, x.now() + WAIT_MS, x.now());
                if (f.item().bill() != null) d.account = people.sealAccount(sub, r.id, in.account().strip());
                found(d, f);
                plan(sub, d);
                if (r.watch != null && "NO_DEAL".equals(r.state)) {
                    r.watch = new Watch(maxPay, Math.min(r.watch.untilMs(), allowances.active(sub).map(AllowanceRow::expiresAt).orElse(0L)), x.now());
                    keepWaiting(r);
                }
            }
        }
        x.store().insertRun(sub, r.id, x.json(d), x.now());
        boolean waits = "WAITING".equals(r.state);
        if (!d.auto && !waits) return r;
        x.store().addAutoRun(sub, r.id, waits ? x.now() + LOOK_AGAIN_MS : r.goesAtMs != null ? r.goesAtMs : 0, r.watch != null ? r.watch.untilMs() + DAY_MS : x.now() + DAY_MS);
        if (waits || r.goesAtMs != null) return r;
        carry(sub, r.id);
        return x.read(load(sub, r.id).doc(), RunDoc.class).run;
    }

    private void found(RunDoc d, Found f) {
        d.category = f.category();
        d.productId = f.productId();
        d.ratingTenths = f.productId() == null ? null : x.catalogue().get().products().stream().filter(p -> p.id().equals(f.productId()))
                .map(Model.Product::rating).filter(java.util.Objects::nonNull).map(t -> (int) Math.round(t * 10)).findFirst().orElse(null);
        List<List<String>> facts = new ArrayList<>(List.of(List.of("Store", storeName(f.item().store())), List.of("Price", Pricing.rupees(f.item().listMinor()))));
        if (f.item().deliveryMinor() != null) facts.add(List.of("Delivery", f.item().delivery() == 0 ? "Free" : Pricing.rupees(f.item().delivery())));
        step(d.run, "catalogue", "Found the product", f.item().name() + " at " + storeName(f.item().store()) + ".", true, facts);
    }

    /** The shopper stops a request the agent has not bought yet; nothing is bought for it after this returns. */
    public Run stop(String sub, String id) {
        Store.Versioned v = load(sub, id);
        RunDoc d = x.read(v.doc(), RunDoc.class);
        if (!List.of("WAITING", "CHOOSE", "AUCTION", "APPROVE").contains(d.run.state)) throw Problem.movedOn();
        d.run.watch = null;
        d.run.goesAtMs = null;
        d.pending = null;
        step(d.run, "agent", "Stopped", "You stopped this request.", true, null);
        stop(d.run, "NO_DEAL", "You stopped this. Nothing was bought.");
        save(sub, id, d, v.version());                          // a purchase that got in first wins: the shopper is told it moved on
        x.store().endAutoRun(id);
        return d.run;
    }

    // ---- under a budget: the agent goes on by itself -------------------------------------------------------------------

    /**
     * Carries a run on as far as the budget lets the agent go now: takes the way found, waits for the auction, buys.
     * Whatever needs the shopper ends it here and is left for them, with a notice. One carrier at a time (a lease);
     * nothing happens when the run isn't the agent's to carry on.
     */
    public void carry(String sub, String id) {
        if (!x.store().leaseAutoRun(id, x.now())) return;
        long next = 0;
        try {
            next = advance(sub, id);
        } finally {
            x.store().unleaseAutoRun(id, next);
        }
    }

    /** Takes the run as far as it goes now; returns when to look at it again (0: at the next pass). */
    private long advance(String sub, String id) {
        for (int i = 0; i < 6; i++) {
            Store.Versioned v = load(sub, id);
            RunDoc d = x.read(v.doc(), RunDoc.class);
            String was = d.run.state;
            if (!d.auto && d.run.watch == null) {               // the shopper picked a way their budget doesn't cover
                x.store().endAutoRun(id);
                return 0;
            }
            try {
                switch (was) {
                    case "WAITING" -> {
                        if (allowances.paused(sub)) return x.now() + PAUSED_LOOK_MS;   // it goes on waiting; it can't buy now
                        RunDoc now = lookAgain(sub, d);
                        if (!x.store().updateRun(sub, id, x.json(now), v.version())) return 0;
                        if ("WAITING".equals(now.run.state)) return x.now() + LOOK_AGAIN_MS;
                        if (!now.auto) {
                            x.store().endAutoRun(id);
                            x.notify(sub, "CHOOSE".equals(now.run.state) ? now.run.product.name() + " is at the price you wanted. Open your agent to buy it."
                                    : d.run.product.name() + ": " + now.run.note);
                            return 0;
                        }
                    }
                    case "CHOOSE" -> {
                        if (d.run.goesAtMs != null && x.now() < d.run.goesAtMs) return d.run.goesAtMs;
                        take(sub, id, v, d, d.run.recommended);
                    }
                    case "AUCTION" -> {
                        if (!settle(d)) return 0;               // still open: the next pass looks again
                        if (!x.store().updateRun(sub, id, x.json(d), v.version())) return 0;
                        if (!"APPROVE".equals(d.run.state) && d.run.watch == null) x.notify(sub, "Your agent couldn't buy " + d.run.product.name() + ": " + d.run.note);
                    }
                    case "APPROVE" -> buyInBudget(sub, id, d);
                    default -> {
                        if ("NO_DEAL".equals(was) && d.run.watch != null) {   // nobody could buy it this time: the wait goes on
                            keepWaiting(d.run);
                            return x.store().updateRun(sub, id, x.json(d), v.version()) ? x.now() + LOOK_AGAIN_MS : 0;
                        }
                        x.store().endAutoRun(id);
                        return 0;
                    }
                }
            } catch (Ports.Unavailable e) {
                return 0;                                       // asked again at the next pass
            } catch (Problem e) {
                Store.Versioned now = load(sub, id);
                RunDoc is = x.read(now.doc(), RunDoc.class);
                if (now.version() != v.version() && (!is.auto || !"APPROVE".equals(is.run.state))) continue;   // moved meanwhile
                x.store().endAutoRun(id);
                handOver(sub, id, now, e.getMessage());
                return 0;
            }
        }
        return 0;
    }

    private static void keepWaiting(Run r) {
        r.state = "WAITING";
        r.note = r.chosen = r.recommended = null;
        r.deal = null;
        r.routes = new ArrayList<>();
    }

    /**
     * Today's price and offers for a run that waits: still waiting, or planned again from the start when the shopper
     * could pay at most their price. The front door is asked only when some offer can reach it.
     */
    private RunDoc lookAgain(String sub, RunDoc d) {
        Watch w = d.run.watch;
        if (x.now() >= w.untilMs()) {
            d.run.watch = null;
            stop(d.run, "NO_DEAL", "It didn't come down to " + Pricing.rupees(w.maxPayMinor()) + " in the time your agent waited.");
            return d;
        }
        Watch looked = new Watch(w.maxPayMinor(), w.untilMs(), x.now());
        Understood u;
        try {
            Model.Booked b = d.run.product.booking();
            u = b == null ? x.catalogue().product(d.productId) : x.catalogue().product(d.productId, b.date(), b.people(), b.nights(), null, null);
        } catch (Problem e) {
            d.run.watch = null;
            stop(d.run, "NO_DEAL", e.getMessage());
            return d;
        }
        if (u instanceof Found f) {
            d.run.product = f.item();
            Offer best = Pricing.best(x.catalogue().offers(f.item().store()), f.item().listMinor());
            if (best != null && x.catalogue().least(f.item(), f.category()) <= w.maxPayMinor()) {
                RunDoc now = new RunDoc();
                now.run = new Run();
                now.run.id = d.run.id;
                now.run.ask = d.run.ask;
                now.run.product = f.item();
                now.run.watch = looked;
                found(now, f);
                plan(sub, now);
                if (!"NO_DEAL".equals(now.run.state)) return now;
            }
        }
        d.run.watch = looked;
        return d;
    }

    /** The budget did not cover it after all: the shopper is told why and can still approve it themselves. */
    private void handOver(String sub, String id, Store.Versioned v, String why) {
        RunDoc d = x.read(v.doc(), RunDoc.class);
        d.run.goesAtMs = null;
        step(d.run, "agent", "Your agent needs you", why, false, null);
        if (x.store().updateRun(sub, id, x.json(d), v.version())) x.notify(sub, d.run.product.name() + " needs you: " + why);
    }

    private void buyInBudget(String sub, String id, RunDoc d) {
        AllowanceRow a = allowances.need(sub, d.allowanceId);
        Allowances.BudgetDoc b = allowances.budget(sub, a).filter(Allowances.BudgetDoc::ready)
                .orElseThrow(() -> new Problem(409, "Your card's approval of the budget has ended, so this one waits for you."));
        draft(sub, id, b.addressId(), b.cardRef());
        place(sub, id, null, b.cardMandateId());
    }

    private Understood understand(String sub, AskIn in) {
        if (in == null) throw new Problem(422, "Tell your agent what to buy.");
        int given = (in.text() != null ? 1 : 0) + (in.productId() != null ? 1 : 0) + (in.link() != null ? 1 : 0);
        if (given != 1) throw new Problem(422, "Ask with words, a product or a link: one of them.");
        if (in.productId() == null && (in.date() != null || in.people() != null || in.nights() != null)) throw new Problem(422, "A day and people go with a booking.");
        if (in.text() != null) {
            if (in.title() != null || in.listMinor() != null || in.deliveryMinor() != null) throw new Problem(422, "A title and price go with a link.");
            String t = in.text().strip();
            if (t.isEmpty() || t.length() > MAX_ASK || t.codePoints().anyMatch(c -> Character.isISOControl(c)))
                throw new Problem(422, "Ask in up to " + MAX_ASK + " characters.");
            return x.catalogue().text(t, allowances.active(sub).flatMap(a -> allowances.budget(sub, a)).map(Allowances.BudgetDoc::rules).map(Rules::stores).orElse(null));
        }
        if (in.productId() != null) {
            if (in.title() != null || in.listMinor() != null || in.deliveryMinor() != null) throw new Problem(422, "A title and price go with a link.");
            Understood u = x.catalogue().product(in.productId(), in.date(), in.people(), in.nights(), in.account(), in.amountMinor());
            if (u instanceof Found f && f.item().booking() != null && Bookings.selfOnly(f.item().booking()))
                throw new Problem(422, "Train tickets need your own railway account, so you book them yourself. Your agent finds the best price and the card to use.");
            return u;
        }
        if (in.listMinor() == null) throw new Problem(422, "Enter the price the store shows.");
        return x.catalogue().link(in.link(), in.title(), in.listMinor(), in.deliveryMinor());
    }

    /** The front door's decision, then the best offer and the exchange route, bounded by what the allowance has left. */
    private void plan(String sub, RunDoc d) {
        Run r = d.run;
        Optional<AllowanceRow> active = allowances.active(sub);
        if (active.isEmpty()) {
            if (allowances.paused(sub)) {
                step(r, "agent", "Checked your budget", "You paused it.", false, null);
                stop(r, "NEEDS_ALLOWANCE", "Your budget is paused. Resume it, then ask your agent again.");
                return;
            }
            step(r, "agent", "Checked your allowance", "Your agent has no allowance yet.", false, null);
            stop(r, "NEEDS_ALLOWANCE", "Set your agent's allowance first: the most it may spend per order and per month. You approve it once.");
            return;
        }
        AllowanceRow a = active.get();
        d.allowanceId = a.mandateId();
        ObjectNode intent = Jose.JSON.createObjectNode()
                .put("intent_id", Ids.uuid7(x.now()))
                .put("open_mandate_id", a.mandateId())
                .put("objective", (r.product.bill() != null ? "Pay " : r.product.booking() == null ? "Buy " : "Book ") + r.product.name() + " from " + storeName(r.product.store()) + " with the best bank offer")
                .put("pack", Context.PACK)
                .put("collateral_bond_minor", 0)
                .put("expires_at", Math.min(x.now() / 1000 + INTENT_TTL_S, a.expiresAt() / 1000))
                .put("buyer", x.cfg().agentWorkload());
        JsonNode fd;
        try {
            fd = x.frontDoor().submit(intent);
        } catch (Ports.Refused e) {
            throw new Ports.Unavailable("the front door refused the agent's intent: " + e.reason());
        }
        if (!"in_house".equals(fd.path("route").asText())) {
            step(r, "front door", "Asked DIFME's front door", fd.path("reason").asText("It could not route this request."), false, null);
            stop(r, "NEEDS_ALLOWANCE", "Your allowance can't be used for this purchase any more. Set it up again.");
            return;
        }
        long headroom = fd.path("in_house").path("headroom_minor").asLong(0);
        long monthLeft = Math.max(0, a.monthly() - allowances.spentThisMonth(sub, a.mandateId()));
        d.limitMinor = Math.min(Math.min(headroom, a.perOrder()), monthLeft);
        String verb = r.product.bill() != null ? "pay" : r.product.booking() != null ? "book" : "buy";
        step(r, "front door", "Routed to " + Character.toUpperCase(verb.charAt(0)) + verb.substring(1) + " It For Me", "DIFME's own agent " + verb + "s this for you under your allowance (fr01-buy).", true,
                List.of(List.of("Route", "in-house agent"), List.of("Allowance left", Pricing.rupees(d.limitMinor))));

        String store = storeName(r.product.store());
        List<Offer> offers = x.catalogue().offers(r.product.store());
        List<Store.Card> cards = ownCards(sub, d, a);
        useCoupon(d, offers, cards == null ? List.of() : cards);
        long list = r.product.listMinor();
        Offer best = Pricing.best(offers, list);
        Route exchange = null;
        if (best == null) {
            step(r, "catalogue", "Checked bank offers", "No bank offer at " + store + " applies at this price.", false, null);
        } else {
            Pricing.Bounds b = Pricing.bounds(best, list, r.product.delivery());
            step(r, "catalogue", "Found the best bank offer", Pricing.bankCard(best.bank()) + "s: " + Pricing.terms(best) + (best.source() == null ? "." : ", from the bank's own offer page."),
                    b != null, List.of(List.of("Offer", best.bank() + ": " + Pricing.terms(best)), List.of("Discount", Pricing.rupees(Pricing.discount(best, list)))));
            String alone = noPartner(r.product);
            if (b != null && alone != null) step(r, "agent", "Buying partners can't take this one", alone, false, null);
            if (b != null && alone == null)
                exchange = new Route("exchange", "exchange-" + best.id(), best, b.discountMinor(), b.feeMinor(), b.maxYieldMinor(), b.payAtMostMinor(),
                        b.saveAtLeastMinor(), null);
        }
        Route own = cards == null ? null : ownCard(d, cards, offers, best);
        if (own == null && exchange == null) {
            stop(r, "NO_DEAL", best != null && noPartner(r.product) != null
                    ? noPartner(r.product) + " None of your cards has an offer here that your agent can use, so " + (r.product.bill() != null ? "pay" : "book") + " it yourself."
                    : best == null ? "No bank offer applies to this at " + store + " right now."
                    : "The bank offer saves too little to share after OfferMate's fee.");
            return;
        }
        if (r.watch != null) {
            long max = r.watch.maxPayMinor(), least = Math.min(own == null ? Long.MAX_VALUE : own.payAtMostMinor(), exchange == null ? Long.MAX_VALUE : exchange.payAtMostMinor());
            step(r, "agent", "Compared it with your price", least <= max ? "You'd pay at most " + Pricing.rupees(least) + ", within the " + Pricing.rupees(max) + " you set."
                    : "You'd pay up to " + Pricing.rupees(least) + " now; you want to pay at most " + Pricing.rupees(max) + ".", least <= max, null);
            if (least > max) {
                stop(r, "NO_DEAL", "It costs more than the price you set.");
                return;
            }
            if (own != null && own.payAtMostMinor() > max) own = null;
            if (exchange != null && exchange.payAtMostMinor() > max) exchange = null;
        }
        List<Route> fit = new ArrayList<>();
        for (Route t : new Route[] {own, exchange}) if (t != null && t.payAtMostMinor() <= d.limitMinor) fit.add(t);
        if (fit.isEmpty()) {
            long least = Math.min(own == null ? Long.MAX_VALUE : own.payAtMostMinor(), exchange == null ? Long.MAX_VALUE : exchange.payAtMostMinor());
            step(r, "agent", "Checked your allowance", "This could cost up to " + Pricing.rupees(least) + "; your allowance has "
                    + Pricing.rupees(d.limitMinor) + " left for it.", false, null);
            stop(r, "NEEDS_ALLOWANCE", "This needs up to " + Pricing.rupees(least) + " of your allowance, which has " + Pricing.rupees(d.limitMinor)
                    + " left. Set a larger allowance to buy it.");
            return;
        }
        fit.sort(Comparator.comparingLong(Route::payAtMostMinor));   // stable: your own card first on a tie
        Route pick = fit.get(0);
        Allowances.BudgetDoc budget = allowances.budget(sub, a).orElse(null);
        Route auto = fit.stream().filter(t -> whyNot(sub, a, budget, d, t) == null).findFirst().orElse(null);
        if (auto != null) {
            pick = auto;
            d.auto = true;
            if (r.watch == null) r.goesAtMs = x.now() + STEP_IN_MS;   // a price waited for may be gone by then: taken at once
        }
        r.routes = fit;
        r.recommended = pick.id();
        if ("own-card".equals(pick.kind()))
            step(r, "agent", "Recommended a way to buy", "Buy it at " + store + " with your own " + Pricing.bankCard(pick.offer().bank()) + ": you pay "
                    + Pricing.rupees(pick.payAtMostMinor()) + " and save " + Pricing.rupees(pick.saveAtLeastMinor()) + ", with no OfferMate fee.", true,
                    List.of(List.of("You pay", Pricing.rupees(pick.payAtMostMinor())), List.of("OfferMate fee", Pricing.rupees(0))));
        else
            step(r, "agent", "Recommended a way to buy", "Partners holding a " + Pricing.bankCard(pick.offer().bank()) + " bid to buy it for you. You pay at most "
                    + Pricing.rupees(pick.payAtMostMinor()) + " and save at least " + Pricing.rupees(pick.saveAtLeastMinor()) + ".", true,
                    List.of(List.of("You pay at most", Pricing.rupees(pick.payAtMostMinor())), List.of("OfferMate fee", Pricing.rupees(pick.feeMinor()))));
        if (budget != null)
            step(r, "agent", auto != null ? "Inside your budget" : "Needs your choice", auto != null
                    ? "You approved this budget, so your agent buys it " + (r.goesAtMs == null ? "now" : "in " + STEP_IN_MS / 1000 + " seconds unless you stop it") + ". You'll get a notice."
                    : !budget.ready() ? "Your card hasn't approved the budget, so you approve this one yourself."
                    : "It isn't covered by your budget (" + whyNot(sub, a, budget, d, pick) + "), so you decide.",
                    auto != null, null);
        r.state = "CHOOSE";
    }

    /** Why no buying partner can take it, for a booking or bill: also when the store's checkout can't carry the day or number to one. Null when one can. */
    private String noPartner(Model.Item p) {
        if (p.booking() == null && p.bill() == null) return null;
        String why = p.booking() == null ? null : Bookings.noPartner(p.booking(), x.now());
        return why != null || x.catalogue().store(p.store()).filter(s -> Boolean.TRUE.equals(s.phoneCheckout())).isPresent() ? why
                : storeName(p.store()) + (p.bill() != null ? " takes no payment for this from a partner." : " takes no bookings from a partner.");
    }

    /** Why the agent may not take this way by itself, for the shopper; null when the budget covers it. */
    private String whyNot(String sub, AllowanceRow a, Allowances.BudgetDoc budget, RunDoc d, Route t) {
        if (budget == null || !budget.ready()) return "your card hasn't approved it";
        if (t.saveAtLeastMinor() < budget.minSaveMinor()) return "it saves less than " + Pricing.rupees(budget.minSaveMinor());
        if (t.card() != null && !t.card().ref().equals(budget.cardRef())) return "it uses another card";
        Model.Item p = d.run.product;
        return budget.rules() == null ? null : budget.rules().outside(new Rules.Buying(p.store(), d.category, p.name(), d.ratingTenths, t.payAtMostMinor()),
                allowances.boughtInPeriod(sub, a, budget.rules()), x.now());
    }

    /** So many of a store's coupons are named in the step that checked them. */
    private static final int SHOWN_COUPONS = 6;

    /**
     * The coupon that makes the cheapest way to buy cheaper still, taken off the product's price. Each one is tried with
     * the ways it would be bought: a smaller price can also fall below a bank offer's minimum, so the largest coupon is
     * not always the best one.
     */
    private void useCoupon(RunDoc d, List<Offer> offers, List<Store.Card> cards) {
        Model.Item p = d.run.product, best = p;
        boolean alone = noPartner(p) != null;
        long least = atMost(p, offers, cards, alone);
        for (Model.Coupon k : x.catalogue().coupons(p, d.category)) {
            Model.Item with = p.with(new Model.CouponUse(k.code(), Pricing.couponOff(k, p.listMinor(), d.category)));
            long pay = atMost(with, offers, cards, alone);
            if (pay < least) {
                least = pay;
                best = with;
            }
        }
        List<Model.Coupon> all = x.catalogue().coupons(p.store());
        if (!all.isEmpty()) {
            String used = best == p ? null : best.coupon().code();
            step(d.run, "catalogue", "Checked " + all.size() + (all.size() == 1 ? " coupon" : " coupons") + " of " + storeName(p.store()),
                    used == null ? "None of them makes the cheapest way cheaper." : used + " with a bank offer comes out cheapest.", used != null,
                    all.stream().sorted(java.util.Comparator.comparing((Model.Coupon k) -> !k.code().equals(used))).limit(SHOWN_COUPONS)
                            .map(k -> List.of(k.code(), k.code().equals(used) ? "used" : Pricing.whyNot(k, p.listMinor(), d.category))).toList());
        }
        if (best == p) return;
        d.run.product = best;
        step(d.run, "catalogue", "Coupon " + best.coupon().code() + " applied", storeName(p.store()) + " takes it together with a bank offer: "
                + Pricing.rupees(p.listMinor()) + " becomes " + Pricing.rupees(best.listMinor()) + ".", true, List.of(List.of("Coupon", "−" + Pricing.rupees(best.coupon().offMinor()))));
    }

    /** The most the shopper would pay the cheapest way, or no limit when there is no way. */
    private static long atMost(Model.Item p, List<Offer> offers, List<Store.Card> cards, boolean alone) {
        long least = Long.MAX_VALUE;
        for (Store.Card c : cards)
            for (Offer o : offers) {
                long dm = o.bank().equals(c.bank()) ? Pricing.discount(o, p.listMinor()) : 0;
                if (dm > 0) least = Math.min(least, p.due() - dm);
            }
        Offer best = Pricing.best(offers, p.listMinor());
        Pricing.Bounds b = best == null || alone ? null : Pricing.bounds(best, p.listMinor(), p.delivery());
        return b == null ? least : Math.min(least, b.payAtMostMinor());
    }

    /**
     * The shopper's enrolled cards, when their agent can pay with one: at the store's UCP endpoint or on its card form, the product is the
     * catalogue's (so the store knows it) and the allowance covers purchases at stores. Null when it can't.
     */
    private List<Store.Card> ownCards(String sub, RunDoc d, AllowanceRow a) {
        Optional<Model.Store> st = x.catalogue().store(d.run.product.store());
        return st.isEmpty() || !carries(st.get(), d.run.product) || d.productId == null || !allows(a, Context.OWN_CARD) ? null : people.enrolledCards(sub);
    }

    /** Whether the agent can pay there itself: a booking needs a cart that takes its day, a bill one that takes its number (and amount). */
    private static boolean carries(Model.Store s, Model.Item p) {
        if (p.booking() != null) return s.ownCardBooks();
        if (p.bill() == null) return s.ownCard();
        return s.cardForm() != null && s.cardForm().cart().contains("{account}") && (!Boolean.TRUE.equals(p.bill().open()) || s.cardForm().cart().contains("{amount}"));
    }

    /** The shopper's card whose bank's offer here saves the most; null when none has one (with a hint which card would). */
    private Route ownCard(RunDoc d, List<Store.Card> cards, List<Offer> offers, Offer best) {
        Run r = d.run;
        String store = storeName(r.product.store());
        long list = r.product.listMinor();
        Route pick = null;
        Store.Card card = null;
        for (Store.Card c : cards)
            for (Offer o : offers) {
                long dm = Pricing.discount(o, list);
                if (o.bank().equals(c.bank()) && dm > 0 && (pick == null || dm > pick.discountMinor())) {
                    pick = new Route("own-card", "own-card-" + o.id(), o, dm, 0, 0, r.product.due() - dm, dm, new Model.CardRef(c.ref(), c.bank(), c.network(), c.last4()));
                    card = c;
                }
            }
        if (pick == null) {
            if (best != null)
                step(r, "agent-psp", "Checked your cards", "Add a " + Pricing.bankCard(best.bank()) + " to buy it at " + store + " yourself and save "
                        + Pricing.rupees(Pricing.discount(best, list)) + ".", false, null);
            return null;
        }
        step(r, "agent-psp", "Checked your cards", "Your " + Pricing.bankCard(card.bank()) + " ending " + card.last4() + " gets " + Pricing.terms(pick.offer()) + ", at "
                + store + ".", true, List.of(List.of("Card", card.bank() + " •••• " + card.last4()), List.of("You pay", Pricing.rupees(pick.payAtMostMinor()))));
        return pick;
    }

    private boolean allows(AllowanceRow a, String counterparty) {
        for (JsonNode c : x.read(a.mandate(), JsonNode.class).path("policy_constraints").path("allowed_counterparties"))
            if (counterparty.equals(c.asText())) return true;
        return false;
    }

    // ---- choose: the exchange intent and its auction -----------------------------------------------------------------

    /**
     * The shopper picks a way. In a run the agent carries on, a way the budget covers is bought like the agent's own pick;
     * one it doesn't cover is the shopper's to approve.
     */
    public Run choose(String sub, String id, String routeId) {
        Store.Versioned v = load(sub, id);
        RunDoc d = x.read(v.doc(), RunDoc.class);
        Long heldUntil = d.run.goesAtMs;
        boolean carried = d.auto;
        if (carried) {
            AllowanceRow a = allowances.active(sub).filter(t -> t.mandateId().equals(d.allowanceId)).orElse(null);
            Allowances.BudgetDoc budget = a == null ? null : allowances.budget(sub, a).orElse(null);
            d.auto = d.run.routes.stream().anyMatch(t -> t.id().equals(routeId) && whyNot(sub, a, budget, d, t) == null);
        }
        Run r = take(sub, id, v, d, routeId);
        if (carried && !d.auto) x.store().endAutoRun(id);
        else if (carried && heldUntil != null) x.store().autoRunDue(id, heldUntil);
        return r;
    }

    private Run take(String sub, String id, Store.Versioned v, RunDoc d, String routeId) {
        Run r = d.run;
        if (!"CHOOSE".equals(r.state)) throw Problem.movedOn();
        Route route = r.routes.stream().filter(t -> t.id().equals(routeId)).findFirst().orElseThrow(() -> Problem.notFound("way to buy"));
        AllowanceRow a = allowances.need(sub, d.allowanceId);
        r.goesAtMs = null;
        if ("own-card".equals(route.kind())) {
            chooseOwnCard(sub, d, route);
            save(sub, id, d, v.version());
            return r;
        }
        Pricing.Bounds b = Pricing.bounds(route.offer(), r.product.listMinor(), r.product.delivery());
        if (b == null || b.payAtMostMinor() != route.payAtMostMinor()) throw Problem.movedOn();
        ObjectNode in = Jose.JSON.createObjectNode()
                .put("riskScore", 0)
                .put("offerSanctioned", true)                    // the offer is the operator's catalogue's, not the shopper's claim
                .put("listMinor", r.product.due())
                .put("discountBps", b.discountBps())
                .put("feeMinor", b.feeMinor())
                .put("maxPriceMinor", b.payAtMostMinor())
                .put("maxYieldMinor", b.maxYieldMinor());
        in.set("fraudFeatures", risk.features(sub, a, b.payAtMostMinor()));
        in.putObject("order").put("merchant", r.product.store()).put("category", d.category).put("area", Areas.of(r.product)).put("quantity", 1);
        r.chosen = routeId;
        try {
            JsonNode opened = x.exchange().openIntent(Context.PACK, in);
            d.auctionId = opened.path("auctionId").asLong();
            step(r, "exchange", "Opened the auction", "Partners with a " + Pricing.bankCard(route.offer().bank()) + " are bidding to buy it for you.", true,
                    List.of(List.of("Auction", "#" + d.auctionId), List.of("Most a partner may earn", Pricing.rupees(opened.path("maxYieldMinor").asLong())),
                            List.of("Risk check", opened.path("riskSource").asText("server"))));
            r.state = "AUCTION";
        } catch (Ports.Refused e) {
            if (e.status != 422) throw new Ports.Unavailable("the exchange refused the intent: HTTP " + e.status);
            JsonNode first = e.body == null ? null : e.body.path("findings").path(0);
            String why = first == null || first.isMissingNode() ? "The exchange didn't take this order." : first.path("message").asText();
            step(r, "exchange", "Asked the exchange", why, false, first == null || first.isMissingNode() ? null : List.of(List.of("Check", first.path("code").asText())));
            stop(r, "NO_DEAL", why);
        }
        save(sub, id, d, v.version());
        return r;
    }

    /** Your own card: no auction; the deal is the store's discounted price, still as the agent found it. */
    private void chooseOwnCard(String sub, RunDoc d, Route route) {
        Run r = d.run;
        Optional<Model.Store> st = x.catalogue().store(r.product.store());
        Store.Card card = people.enrolledCards(sub).stream().filter(c -> c.ref().equals(route.card().ref())).findFirst().orElse(null);
        if (st.isEmpty() || !st.get().ownCard() || card == null || x.catalogue().offers(r.product.store()).stream().noneMatch(o -> o.id().equals(route.offer().id()) && o.bank().equals(route.offer().bank()))
                || Pricing.discount(route.offer(), r.product.listMinor()) != route.discountMinor()) throw Problem.movedOn();
        r.chosen = route.id();
        step(r, "agent", "Chose your own card", "Your agent buys it at " + st.get().name() + " with your " + Pricing.bankCard(card.bank()) + " ending " + card.last4()
                + (d.auto ? ", inside your budget." : ", once you approve it on this phone and with your card's passkey."), true, List.of(List.of("You pay", Pricing.rupees(route.payAtMostMinor()))));
        r.state = "APPROVE";
    }

    // ---- reading a run: the auction's result once it closes ---------------------------------------------------------

    public Run get(String sub, String id) {
        Store.Versioned v = load(sub, id);
        if (x.read(v.doc(), RunDoc.class).auto) {
            carry(sub, id);
            v = load(sub, id);
        }
        RunDoc d = x.read(v.doc(), RunDoc.class);
        if ("AUCTION".equals(d.run.state) && settle(d) && !x.store().updateRun(sub, id, x.json(d), v.version()))
            return x.read(load(sub, id).doc(), RunDoc.class).run;   // moved meanwhile: show what is stored
        return d.run;
    }

    public List<Run> list(String sub) {
        List<Run> out = new ArrayList<>();
        for (String id : x.store().runIds(sub, LIST)) out.add(get(sub, id));
        return out;
    }

    /** True when the auction closed and the run moved on; false while it is open or the exchange cannot be asked. */
    private boolean settle(RunDoc d) {
        Run r = d.run;
        JsonNode res;
        Map<Integer, String> tiers = new HashMap<>();
        try {
            res = x.exchange().result(d.auctionId);
            if ("OPEN".equals(res.path("status").asText())) return false;
            for (JsonNode t : res.path("top")) {
                int node = t.path("nodeRef").asInt();
                if (!tiers.containsKey(node)) tiers.put(node, x.exchange().partner(Context.PACK, node).path("tier").asText("COLD_START"));
            }
        } catch (Ports.Unavailable | Ports.Refused e) {
            return false;                                       // asked again on the next read
        }
        Route route = r.routes.stream().filter(t -> t.id().equals(r.chosen)).findFirst().orElseThrow();
        if (res.path("lost").asBoolean(false)) {
            step(r, "exchange", "The auction was interrupted", "The exchange restarted while it ran.", false, null);
            stop(r, "NO_DEAL", "The auction was interrupted. Please ask again.");
            return true;
        }
        List<Bid> bids = new ArrayList<>();
        for (JsonNode t : res.path("top")) bids.add(bid(t, tiers.get(t.path("nodeRef").asInt())));
        JsonNode aw = res.path("award");
        Award award = null;
        if (aw.isObject()) {
            JsonNode s = aw.path("split");
            Split split = new Split(s.path("list").asLong(), s.path("discount").asLong(), s.path("a").asLong(), s.path("yield").asLong(),
                    s.path("fee").asLong(), s.path("b").asLong(), s.path("buyerSaves").asLong());
            int winner = aw.path("winner").path("nodeRef").asInt();
            award = new Award(bid(aw.path("winner"), aw.path("tier").asText(tiers.getOrDefault(winner, "COLD_START"))), split, aw.path("collateralMinor").asLong());
        }
        r.deal = new Deal(d.auctionId, res.path("closedAtMs").asLong(), bids, award);
        if (award == null) {
            step(r, "exchange", "The auction closed", bids.size() + " bid" + (bids.size() == 1 ? "" : "s") + "; no partner qualified this time.", false, null);
            stop(r, "NO_DEAL", "No partner with a " + Pricing.bankCard(route.offer().bank()) + " could take it this time. Please try again later.");
            return true;
        }
        Split s = award.split();
        if (s.bMinor() > route.payAtMostMinor() || s.listMinor() != r.product.due()) {
            step(r, "exchange", "The auction closed", "The deal came back above the price agreed, so your agent didn't take it.", false, null);
            stop(r, "NO_DEAL", "The deal came back above the price agreed. Please ask again.");
            return true;
        }
        step(r, "exchange", "Found your deal", "Partner #" + award.winner().nodeRef() + " buys it with a " + Pricing.bankCard(route.offer().bank()) + ". You pay "
                + Pricing.rupees(s.bMinor()) + " and save " + Pricing.rupees(s.buyerSavesMinor()) + ".", true,
                List.of(List.of("You pay", Pricing.rupees(s.bMinor())), List.of("You save", Pricing.rupees(s.buyerSavesMinor())),
                        List.of("Partner earns", Pricing.rupees(s.yieldMinor())), List.of("Bids", Integer.toString(bids.size()))));
        r.state = "APPROVE";
        return true;
    }

    private static Bid bid(JsonNode t, String tier) {
        return new Bid(t.path("nodeRef").asInt(), t.path("askMinor").asLong(), t.path("score").asDouble(), tier == null ? "COLD_START" : tier);
    }

    // ---- approval: prepared by the agent, approved only by the shopper ----------------------------------------------

    private static String clip(String s, int most) {
        return s.length() <= most ? s : s.substring(0, s.offsetByCodePoints(0, s.codePointCount(0, most) - 1));
    }

    /** The closed mandate for this deal, to this address, for the shopper's phone to confirm by its digest. */
    public ApprovalDraft draft(String sub, String id, String addressId, String cardRef) {
        Store.Versioned v = load(sub, id);
        RunDoc d = x.read(v.doc(), RunDoc.class);
        Run r = d.run;
        if (!"APPROVE".equals(r.state)) throw Problem.movedOn();
        Route route = chosen(r);
        boolean own = "own-card".equals(route.kind());
        if (!own && (r.deal == null || r.deal.award() == null)) throw Problem.movedOn();
        if (addressId == null) throw new Problem(422, "Choose where to deliver it.");
        Address to = people.address(sub, addressId);
        if (own) {
            if (cardRef != null && !cardRef.equals(route.card().ref())) throw new Problem(422, "This deal is for the card your agent chose. Ask again to use another.");
            if (people.cards(sub).stream().noneMatch(c -> c.ref().equals(route.card().ref()))) throw new Problem(409, "That card was removed. Please ask your agent again.");
        } else if (cardRef == null) {
            // only a development cluster has a card of its own to hold the money on (the rails' simulated buyer card)
            if (!x.cfg().devCluster()) throw new Problem(422, "Choose the card to hold the money on.");
        } else if (people.cards(sub).stream().noneMatch(c -> c.ref().equals(cardRef))) throw Problem.notFound("card");
        AllowanceRow a = allowances.need(sub, d.allowanceId);
        long b = own ? route.payAtMostMinor() : r.deal.award().split().bMinor();
        if (allowances.spentThisMonth(sub, a.mandateId()) + b > a.monthly())
            throw new Problem(409, "This would take you past your monthly allowance of " + Pricing.rupees(a.monthly()) + ".");
        long now = x.now();
        String closedId = Ids.uuid7(now);
        String card = own ? route.card().ref() : cardRef;
        ObjectNode m = Jose.JSON.createObjectNode();
        m.put("type", "difme.mandate.closed.v1").put("mandate_id", closedId).put("open_mandate_id", a.mandateId())
                .put("open_mandate_digest", a.digest()).put("nonce", Ids.token(24));
        ObjectNode action = m.putObject("action").put("kind", "purchase").put("item_ref", own ? "ucp:" + r.product.store() + ":" + d.productId : Context.PACK + ":auction:" + d.auctionId)
                .put("quantity", 1).put("order_ref", r.id).put("merchant", r.product.store()).put("title", clip(r.product.name(), 200))
                .put("saving_minor", own ? route.discountMinor() : r.deal.award().split().buyerSavesMinor());
        if (d.category != null && !d.category.isBlank()) action.put("category", d.category);
        if (d.ratingTenths != null) action.put("rating_tenths", d.ratingTenths);
        m.put("amount_minor", b).put("currency", "INR").put("counterparty", own ? Context.OWN_CARD : Context.COUNTERPARTY);
        m.putObject("document_hashes")
                .put(own ? "route" : "deal", Jose.digest(Jose.JSON.valueToTree(own ? route : r.deal)))
                .put("ship_to", allowances.shipTo(to));
        m.put("iat", now / 1000);
        String digest = Jose.digest(m);
        d.pending = new Pending(closedId, m, digest, addressId, card, now + APPROVAL_TTL_MS);
        save(sub, id, d, v.version());
        return new ApprovalDraft(a.mandateId(), closedId, digest, b);
    }

    /**
     * The shopper confirmed the prepared closed mandate on their phone. The agent signs it, vc-mandate-svc checks it
     * with the confirmation and reserves it against the allowance, and the order is placed for the worker to buy.
     */
    public Order approve(String sub, String id, Proof proof) {
        if (proof == null) throw new Problem(422, "Please approve it on your phone.");
        return place(sub, id, proof, null);
    }

    /** {@code proof}: the shopper's approval of this purchase; null when the agent buys inside their budget. */
    private Order place(String sub, String id, Proof proof, String standingCardMandate) {
        Store.Versioned v = load(sub, id);
        RunDoc d = x.read(v.doc(), RunDoc.class);
        Run r = d.run;
        if ("DONE".equals(r.state) && r.orderId != null) return orders.get(sub, r.orderId);
        if (!"APPROVE".equals(r.state)) throw Problem.movedOn();
        Pending p = d.pending;
        if (p == null || p.expiresAtMs() < x.now()) throw new Problem(409, "That approval has expired. Please review the deal again.");
        if (proof != null) Proofs.require(proof, "approve", d.allowanceId);
        allowances.need(sub, d.allowanceId);
        Address to = people.address(sub, p.addressId());
        ObjectNode header = Jose.JSON.createObjectNode().put("typ", "mandate+jwt");
        String jws = Jose.signEs256(header, p.mandate(), x.keys()::signEs256);

        // the order is kept first (unreserved, held by this request), then the run records it, then vc-mandate-svc
        // checks it: a crash at any point leaves an order the worker carries on, never a reservation nobody knows of
        Order o = orders.open(sub, d, p, jws, proof, to, standingCardMandate);
        r.state = "DONE";
        r.orderId = o.id;
        d.pending = null;
        if (!x.store().updateRun(sub, id, x.json(d), v.version())) {
            orders.abandon(o.id);
            throw Problem.movedOn();
        }
        int version = v.version() + 1;
        Orders.Outcome out = orders.reserve(o.id);
        long amount = p.mandate().path("amount_minor").asLong();
        if (out.kind() == Orders.Kind.REFUSED) {
            orders.abandon(o.id);
            r.state = "APPROVE";
            r.orderId = null;
            step(r, "vc-mandate-svc", proof == null ? "Checked your budget" : "Checked your approval", out.problem().getMessage(), false, null);
            x.store().updateRun(sub, id, x.json(d), version);
            throw out.problem();
        }
        boolean card = "own-card".equals(o.route) || p.cardRef() != null;
        if (proof == null) {
            step(r, "vc-mandate-svc", "Checked your budget", out.kind() == Orders.Kind.RESERVED ? "Your budget covers it. Your agent is buying it now."
                    : "The check against your budget is finishing; your agent buys it right after.", true, List.of(List.of("Spending", Pricing.rupees(amount))));
            x.notify(sub, "Your agent is buying " + r.product.name() + " for " + Pricing.rupees(amount) + ", inside your budget.");
        } else step(r, "vc-mandate-svc", "Checked your approval", out.kind() == Orders.Kind.RESERVED
                ? "Your allowance covers it and your phone approved it. " + (card ? "Next, approve the payment with your card's passkey." : "Your agent is buying it now.")
                : "Your approval is in. The check against your allowance is finishing; " + (card ? "then approve the payment with your card's passkey."
                        : "your agent buys it right after."), true,
                List.of(List.of("Approved", Pricing.rupees(amount))));
        x.store().updateRun(sub, id, x.json(d), version);
        orders.kick(o.id);
        return orders.get(sub, o.id);
    }

    // ---- helpers -----------------------------------------------------------------------------------------------------

    static Route chosen(Run r) {
        return r.routes.stream().filter(t -> t.id().equals(r.chosen)).findFirst().orElseThrow(Problem::movedOn);
    }

    private Store.Versioned load(String sub, String id) {
        return x.store().run(sub, id).orElseThrow(() -> Problem.notFound("request"));
    }

    private void save(String sub, String id, RunDoc d, int version) {
        if (!x.store().updateRun(sub, id, x.json(d), version)) throw Problem.movedOn();
    }

    private String storeName(String id) {
        return x.catalogue().get().stores().stream().filter(s -> s.id().equals(id)).map(Model.Store::name).findFirst().orElse(id);
    }

    private void step(Run r, String service, String title, String detail, boolean ok, List<List<String>> facts) {
        r.steps.add(new Step(Ids.uuid7(x.now()), service, title, detail, ok, x.now(), facts));
    }

    private static void stop(Run r, String state, String note) {
        r.state = state;
        r.note = note;
    }
}
