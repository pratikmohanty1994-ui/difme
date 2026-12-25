package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.CardRef;
import dev.difme.offermate.agent.Model.DeclineIn;
import dev.difme.offermate.agent.Model.PartnerPurchase;
import dev.difme.offermate.agent.Model.PlacedIn;
import dev.difme.offermate.agent.Model.ShipTo;
import dev.difme.offermate.store.Store;
import dev.difme.offermate.store.Work;
import java.util.List;

/**
 * Orders a buying partner pays for in person, on their own phone (ADR-042, decision 16, routes 3 and 4): the store has no
 * agent protocol and the partner's bank wants its cardholder. The exchange names one partner at a time; that partner has
 * {@link #ANSWER_MS} to start and then {@link #BUY_MS} to buy, else the next one is asked ({@link Orders} tells the exchange).
 * The shopper's address is given to nobody but the partner who started, and only while they buy. The bank's code never
 * comes here: it is typed on the bank's page, on the cardholder's phone.
 */
public final class Purchases {
    static final long ANSWER_MS = 30 * 60_000L;
    static final long BUY_MS = 20 * 60_000L;
    /** ISO 8583 field 39, as the exchange's failover reads it: the first two cost the partner part of the deposit. */
    static final String DECLINED = "05", NO_ANSWER = "68", NOT_ASKED = "91";

    private final Context x;
    private final People people;
    private final Orders orders;

    public Purchases(Context x, People people, Orders orders) {
        this.x = x;
        this.people = people;
        this.orders = orders;
    }

    public List<PartnerPurchase> open(String sub) {
        return x.store().openPurchases(sub, x.now()).stream().map(this::view).toList();
    }

    /** The partner starts buying: from here on they see where it goes, and have {@link #BUY_MS}. */
    public PartnerPurchase start(String sub, String id) {
        Store.PurchaseRow t = mine(sub, id);
        if ("STARTED".equals(t.state()) && t.expiresAt() >= x.now()) return view(t);
        if (address(t) == null) {                                 // the shopper removed it since: nobody can deliver it
            if (x.store().answerPurchase(id, NOT_ASKED, null, x.now())) orders.kick(t.orderId());
            throw new Problem(409, "The shopper no longer wants this delivered, so there's nothing to buy. It costs you nothing.");
        }
        if (!x.store().startPurchase(id, x.now(), Math.max(t.expiresAt(), x.now() + BUY_MS))) throw over();
        return view(mine(sub, id));
    }

    /** Bought, with the store's order number: the partner is paid after the proof of delivery and the dispute window. */
    public List<PartnerPurchase> placed(String sub, String id, PlacedIn in) {
        String ref = in == null || in.storeOrderId() == null ? "" : in.storeOrderId().strip();
        if (!ref.matches("[A-Za-z0-9#/_-]{3,64}")) throw new Problem(422, "Enter the store's order number.");
        Store.PurchaseRow t = mine(sub, id);
        if ("WAITING".equals(t.state())) throw new Problem(409, "Start the order first, so you know where it goes.");
        return answer(sub, t, "00", ref, "You bought an order at the store (" + ref + "). You're repaid after delivery and the dispute window.");
    }

    public List<PartnerPurchase> decline(String sub, String id, DeclineIn in) {
        String reason = in == null || in.reason() == null ? "" : in.reason();
        String code = switch (reason) {
            case "CARD", "OTHER" -> DECLINED;
            case "STORE" -> NOT_ASKED;                            // the price or stock changed there: not the partner's doing
            default -> throw new Problem(422, "Say why: CARD, STORE or OTHER.");
        };
        return answer(sub, mine(sub, id), code, null, "STORE".equals(reason) ? "You passed on an order because the store changed it." : "You passed on an order you won.");
    }

    private List<PartnerPurchase> answer(String sub, Store.PurchaseRow t, String code, String ref, String event) {
        if (!x.store().answerPurchase(t.id(), code, ref, x.now())) throw over();
        x.store().partnerEvent(sub, x.store().partnerMandates(sub).stream().findFirst().map(Store.PartnerMandateRow::id).orElse(null), Ids.uuid7(x.now()), event, null, x.now());
        orders.kick(t.orderId());
        return open(sub);
    }

    private Store.PurchaseRow mine(String sub, String id) {
        return x.store().purchase(sub, id).orElseThrow(() -> Problem.notFound("order"));
    }

    private static Problem over() {
        return new Problem(409, "This order is closed or its time is over, so it isn't yours to buy any more. If you've just bought it, cancel it at the store.");
    }

    private Address address(Store.PurchaseRow t) {
        Store.OrderRow o = x.store().orderForWork(t.orderId()).orElseThrow();
        String id = Work.read(o.work()).addressId();
        return people.addresses(o.customer()).stream().filter(a -> a.id().equals(id)).findFirst().orElse(null);
    }

    private PartnerPurchase view(Store.PurchaseRow t) {
        Store.OrderRow row = x.store().orderForWork(t.orderId()).orElseThrow();
        Model.Order o = x.read(row.doc(), Model.Order.class);
        Work w = Work.read(row.work());
        Model.Store st = x.catalogue().store(o.product.store()).orElse(null);
        String url = w.productUrl() != null ? w.productUrl() : x.catalogue().get().products().stream()
                .filter(p -> p.id().equals(w.productId()) && p.store().equals(o.product.store())).map(Model.Product::url).filter(java.util.Objects::nonNull).findFirst()
                .orElse(st == null || st.hosts() == null || st.hosts().isEmpty() ? null : "https://" + st.hosts().getFirst() + "/");
        CardRef card = x.store().partnerMandates(t.customer()).stream().findFirst().map(m -> x.read(m.doc(), Partners.Terms.class))
                .map(m -> new CardRef(m.cardRef(), m.bank(), m.network(), m.last4())).orElse(null);
        Address a = "STARTED".equals(t.state()) ? address(t) : null;
        return new PartnerPurchase(t.id(), t.state(), o.product.name(), st == null ? o.product.store() : st.name(), url, t.amountMinor(),
                o.product.coupon() == null ? null : o.product.coupon().code(), card, t.expiresAt(),
                a == null || o.product.bill() != null ? null : o.product.booking() == null ? new ShipTo(a.name(), a.line(), a.city(), a.pincode(), a.phone()) : new ShipTo(a.name(), "", "", "", a.phone()),
                w.account() != null && "STARTED".equals(t.state()) ? people.account(row.customer(), w.runId(), w.account()) : null);
    }
}
