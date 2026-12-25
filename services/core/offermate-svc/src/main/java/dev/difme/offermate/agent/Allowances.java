package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.Allowance;
import dev.difme.offermate.agent.Model.AllowanceDraft;
import dev.difme.offermate.agent.Model.AllowanceIn;
import dev.difme.offermate.agent.Model.Proof;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store.AllowanceRow;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * The shopper's allowance for their agent: a vc-mandate-svc open mandate (ADR-034 §3) for purchases on the FR-01
 * exchange. The service drafts it; the shopper's phone signs it with the holder key and confirms it on the trusted
 * surface; vc-mandate-svc verifies both and registers it. Every purchase is then a closed mandate checked against it.
 *
 * <p>With a budget (ADR-027, human not present) the one approval covers what it describes: how much per order and per
 * month, the least a purchase must save, the card, the delivery address and until when. The shopper approves it with
 * the phone's key and with the card's passkey (a standing card mandate at the agent PSP); inside it the agent buys on
 * its own, and vc-mandate-svc still refuses any other address without the shopper's approval. Without a budget, the
 * "passkey" step-up makes vc-mandate-svc require the shopper's approval of every purchase.
 */
public final class Allowances {
    /** A consumer allowance: at least ₹500 an order, at most ₹5,00,000 a month (so per order too). */
    public static final long MIN_PER_ORDER_MINOR = 50_000L;
    public static final long MAX_MONTHLY_MINOR = 50_000_000L;
    public static final int MAX_DAYS = 365;
    /** The agent PSP takes at most 20 merchants in a mandate; one is OfferMate itself. */
    static final int MAX_STORES = 19;
    static final long DRAFT_TTL_MS = 86_400_000L;
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    /** What the shopper reads before setting an allowance up; its digest is in the mandate they sign. */
    public static final String TERMS = """
            OfferMate's shopping agent may look for bank-offer deals and prepare purchases for you, on the DIFME exchange or \
            at a store with your own enrolled card, within the limits you set here. It never pays on its own: every purchase \
            waits for your approval on this phone, and a purchase with your own card also for your card's passkey. Your address \
            goes only to whoever buys the item (the partner, or the store), when you approve it. You can revoke this at any time.""";

    /** The same, for an allowance with a budget. */
    public static final String BUDGET_TERMS = """
            Inside this budget OfferMate's shopping agent buys what you ask for without asking you again: on the DIFME \
            exchange, where a partner buys it and the shop's bill is in the partner's name, or at a store with your own card. It \
            keeps to every limit you set here: the amounts, the stores, the products, how often, the least saving, the card, the delivery address and the dates. It tells you of \
            every purchase. You approve the budget once, on this phone and with your card's passkey. Anything outside it waits \
            for you, and your bank may still ask you to approve a payment. Your address goes only to whoever buys the item. You \
            can revoke this at any time; orders already placed go on.""";

    /** A budget as kept: the shopper's choices, and the standing card mandate once the agent PSP opened it. */
    record BudgetDoc(String addressId, String cardRef, long minSaveMinor, String cardMandateId, String cardStatus, String approvalUrl, Rules rules) {
        boolean ready() {
            return "ACTIVE".equals(cardStatus);
        }
    }

    private final Context x;
    private final People people;

    public Allowances(Context x, People people) {
        this.x = x;
        this.people = people;
    }

    /** The shopper's allowance as they see it: active or revoked; one past its expiry is no allowance. */
    public Allowance view(String sub) {
        return x.store().latestAllowance(sub).filter(a -> a.expiresAt() > x.now()).map(a -> view(sub, a)).orElse(null);
    }

    /** The allowance purchases may be made under now, if any. */
    public Optional<AllowanceRow> active(String sub) {
        return inForce(sub).filter(a -> "ACTIVE".equals(a.state()));
    }

    /** The allowance the shopper has now, also while they paused it. */
    private Optional<AllowanceRow> inForce(String sub) {
        return x.store().latestAllowance(sub).filter(a -> !"REVOKED".equals(a.state()) && a.expiresAt() > x.now());
    }

    public boolean paused(String sub) {
        return inForce(sub).filter(a -> "PAUSED".equals(a.state())).isPresent();
    }

    /** The allowance {@code mandateId} a purchase was prepared under, still in force; else why it can't go on. */
    AllowanceRow need(String sub, String mandateId) {
        return active(sub).filter(a -> a.mandateId().equals(mandateId)).orElseThrow(() -> new Problem(409, paused(sub)
                ? "Your budget is paused. Resume it to go on." : "Your allowance changed. Please ask your agent again."));
    }

    /** What the allowance has reserved this calendar month (India time): its monthly limit is OfferMate's to keep. */
    public long spentThisMonth(String sub, String mandateId) {
        long from = Instant.ofEpochMilli(x.now()).atZone(INDIA).withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).toInstant().toEpochMilli();
        return x.store().reservedSince(sub, mandateId, from);
    }

    /** The purchases kept under the allowance in the period its budget counts them in; 0 when it doesn't. */
    int boughtInPeriod(String sub, AllowanceRow a, Rules rules) {
        return rules == null || rules.often() == null ? 0 : x.store().purchasesSince(sub, a.mandateId(), rules.periodStart(x.now()));
    }

    private Allowance view(String sub, AllowanceRow a) {
        BudgetDoc b = budget(sub, a).orElse(null);
        return new Allowance(a.mandateId(), a.state(), a.perOrder(), a.monthly(), spentThisMonth(sub, a.mandateId()), a.expiresAt(),
                b == null ? null : new Model.Budget(b.addressId(), b.cardRef(), b.minSaveMinor(), b.cardStatus(), b.approvalUrl(), b.rules()));
    }

    // ---- the budget: what the agent may buy on its own ------------------------------------------------------------------

    /**
     * The allowance's budget with its card mandate's state as the agent PSP gives it now, asking for that mandate if it
     * was not yet opened; as last known when the PSP can't be reached. Empty for an allowance without a budget.
     */
    Optional<BudgetDoc> budget(String sub, AllowanceRow a) {
        String doc = x.store().budget(a.mandateId()).orElse(null);
        if (doc == null) return Optional.empty();
        BudgetDoc b = x.read(doc, BudgetDoc.class);
        if (!"ACTIVE".equals(a.state()) || "ENDED".equals(b.cardStatus())) return Optional.of(b);
        BudgetDoc now;
        try {
            now = b.cardMandateId() == null ? askCard(sub, a, b) : withStatus(b, x.cardAgent().mandate(b.cardMandateId()));
        } catch (Ports.Unavailable e) {
            return Optional.of(b);
        } catch (Ports.Refused e) {
            now = new BudgetDoc(b.addressId(), b.cardRef(), b.minSaveMinor(), b.cardMandateId(), "ENDED", null, b.rules());
        }
        if (now.equals(b)) return Optional.of(b);
        if (x.store().moveBudget(a.mandateId(), doc, x.json(now))) {
            if (!now.cardStatus().equals(b.cardStatus())) x.store().allowanceEvent(a.mandateId(), now.ready() ? "CARD_APPROVED" : "CARD_ENDED", x.now());
            return Optional.of(now);
        }
        // another request moved it first; a card mandate this one opened is never approved, so it is withdrawn
        if (b.cardMandateId() == null && now.cardMandateId() != null) cancelCard(now.cardMandateId());
        return x.store().budget(a.mandateId()).map(d -> x.read(d, BudgetDoc.class));
    }

    /** The standing mandate on the shopper's card: the budget's whole amount, until it ends, paying on its own. */
    private BudgetDoc askCard(String sub, AllowanceRow a, BudgetDoc b) {
        long days = Math.max(1, (a.expiresAt() - x.now()) / 86_400_000L);
        ObjectNode q = Jose.JSON.createObjectNode().put("cardholderId", people.cardholder(sub)).put("cardRef", b.cardRef())
                .put("description", "Your OfferMate budget: up to " + Pricing.rupees(a.perOrder()) + " an order" + (b.rules() == null ? "" : b.rules().text()))
                .put("limit", Orders.major(cap(a))).put("currency", "INR").put("validDays", days).put("autonomous", true)
                .put("maxPerPurchase", Orders.major(a.perOrder())).put("quantity", 1);
        Rules rules = b.rules();
        if (rules != null && rules.often() != null) q.putObject("recurrence").put("every", rules.often().every()).put("purchases", rules.often().purchases());
        if (rules != null && rules.categories() != null) q.put("merchantCategory", String.join(", ", rules.categories()));
        ArrayNode merchants = q.putArray("merchants").add(Orders.HOLDS_AS);
        x.catalogue().get().stores().stream().filter(Model.Store::ownCard)
                .filter(s -> rules == null || rules.stores() == null || rules.stores().contains(s.id())).limit(MAX_STORES).forEach(s -> merchants.add(s.name()));
        JsonNode m = x.cardAgent().requestMandate(q);
        String id = m.path("mandateId").asText(""), url = m.path("consentUrl").asText("");
        if (id.isEmpty() || !Orders.consentPage(url)) throw new Ports.Unavailable("agent PSP: no mandate or consent page in its answer");
        return new BudgetDoc(b.addressId(), b.cardRef(), b.minSaveMinor(), id, "WAITING", url, b.rules());
    }

    private static BudgetDoc withStatus(BudgetDoc b, JsonNode m) {
        String status = switch (m.path("status").asText("")) {
            case "ACTIVE" -> "ACTIVE";
            case "PENDING_APPROVAL", "STEP_UP_REQUIRED" -> "WAITING";
            default -> "ENDED";
        };
        String url = m.path("consentUrl").asText("");
        return new BudgetDoc(b.addressId(), b.cardRef(), b.minSaveMinor(), b.cardMandateId(), status,
                !"WAITING".equals(status) ? null : Orders.consentPage(url) ? url : b.approvalUrl(), b.rules());
    }

    private long cap(AllowanceRow a) {
        return x.read(a.mandate(), JsonNode.class).path("policy_constraints").path("cap_minor").asLong();
    }

    /** Best effort: nothing can be bought under a revoked allowance, whatever becomes of its card mandate. */
    private void cancelCard(String cardMandateId) {
        try {
            x.cardAgent().cancel(cardMandateId);
        } catch (Ports.Unavailable | Ports.Refused e) {
            // vc-mandate-svc refuses every purchase already
        }
    }

    /** A keyed digest of where an order goes (not of its label, or whether it is the default), for the mandates. */
    String shipTo(Address a) {
        ObjectNode n = Jose.JSON.createObjectNode().put("name", a.name()).put("line", a.line()).put("city", a.city()).put("pincode", a.pincode())
                .put("phone", a.phone());
        return Jose.b64(x.keys().subjectDigest(("offermate:ship-to:" + Jose.digest(n)).getBytes(StandardCharsets.UTF_8)));
    }

    public AllowanceDraft draft(String sub, AllowanceIn in) {
        if (inForce(sub).isPresent()) throw new Problem(409, "You already have an allowance. Revoke it first to set a new one.");
        if (in == null) throw new Problem(422, "Please set the limits.");
        if (in.perOrderMaxMinor() < MIN_PER_ORDER_MINOR || in.perOrderMaxMinor() > MAX_MONTHLY_MINOR)
            throw new Problem(422, "The most per order is between " + Pricing.rupees(MIN_PER_ORDER_MINOR) + " and " + Pricing.rupees(MAX_MONTHLY_MINOR) + ".");
        if (in.monthlyMaxMinor() < in.perOrderMaxMinor() || in.monthlyMaxMinor() > MAX_MONTHLY_MINOR)
            throw new Problem(422, "The most per month is at least the most per order, and at most " + Pricing.rupees(MAX_MONTHLY_MINOR) + ".");
        if (in.validDays() < 1 || in.validDays() > MAX_DAYS) throw new Problem(422, "An allowance lasts between 1 and " + MAX_DAYS + " days.");
        Address to = null;
        Rules rules = null;
        if (in.budget() != null) {
            if (in.budget().minSaveMinor() < 0 || in.budget().minSaveMinor() >= in.perOrderMaxMinor())
                throw new Problem(422, "The least a purchase must save is less than the most per order.");
            if (in.budget().addressId() == null || in.budget().cardRef() == null)
                throw new Problem(422, "Choose the card and the delivery address your agent may use.");
            to = people.address(sub, in.budget().addressId());
            if (people.cards(sub).stream().noneMatch(c -> c.ref().equals(in.budget().cardRef()))) throw Problem.notFound("card");
            rules = Rules.checked(in.budget().rules(), in.perOrderMaxMinor(), x.now(), x.now() + 86_400_000L * in.validDays(), x.catalogue().get());
        }
        ObjectNode holder;
        try {
            holder = Jose.jwk(Jose.key(in.holder() == null ? null : in.holder().jwk()));
        } catch (IllegalArgumentException e) {
            throw new Problem(422, "This phone's key couldn't be read. Please update the app.");
        }
        String iss = Jose.THUMB_URI + Jose.thumbprint(holder);
        if (!iss.equals(in.holder().iss())) throw new Problem(422, "This phone's key couldn't be read. Please update the app.");
        ObjectNode agent = x.keys().agentJwk();
        if (Jose.thumbprint(agent).equals(Jose.thumbprint(holder))) throw new Problem(422, "This phone's key can't be the agent's key.");

        long now = x.now(), iat = now / 1000, exp = iat + 86_400L * in.validDays();
        long periods = Math.ceilDiv(in.validDays(), 30);
        String id = Ids.uuid7(now);
        ObjectNode m = Jose.JSON.createObjectNode();
        m.put("type", "difme.mandate.open.v1").put("mandate_id", id).put("iss", iss);
        ObjectNode principals = m.putObject("principals");
        principals.putObject("human").<ObjectNode>set("holder_jwk", holder)
                .put("foundational_vc_digest", Jose.b64(x.keys().subjectDigest(("offermate:" + sub).getBytes(StandardCharsets.UTF_8))));
        principals.putObject("agent").put("workload", x.cfg().agentWorkload()).set("agent_jwk", agent.deepCopy());
        principals.put("platform", x.cfg().platformDid());
        m.putObject("cnf").set("jwk", agent.deepCopy());
        m.put("max_delegation_depth", 0).put("vertical", Context.PACK).put("action_schema", Context.PURCHASE);
        ObjectNode pc = m.putObject("policy_constraints");
        pc.put("currency", "INR").put("max_order_minor", in.perOrderMaxMinor()).put("cap_minor", Math.multiplyExact(in.monthlyMaxMinor(), periods))
                .put("monthly_cap_minor", in.monthlyMaxMinor());
        pc.putArray("allowed_counterparties").add(Context.COUNTERPARTY).add(Context.OWN_CARD);
        if (to != null) pc.put("ship_to", shipTo(to)).put("min_saving_minor", in.budget().minSaveMinor()).put("payment_card", in.budget().cardRef());
        if (to != null) pc.put("max_quantity", 1);
        if (rules != null) rules.sign(pc);
        m.putObject("disclosure_hashes").put("offermate-terms", Jose.b64(Jose.sha256((to == null ? TERMS : BUDGET_TERMS).getBytes(StandardCharsets.UTF_8))));
        ArrayNode stepUp = m.putArray("step_up_triggers");
        if (to == null) stepUp.add("passkey");
        m.put("iat", iat).put("exp", exp);
        m.putObject("status").putObject("status_list").put("idx", Ids.below(x.cfg().statusSize())).put("uri", x.cfg().statusUri());
        x.store().draft(sub, new AllowanceRow(id, "DRAFT", x.json(m), Jose.digest(m), in.perOrderMaxMinor(), in.monthlyMaxMinor(), exp * 1000, now));
        if (to != null) x.store().addBudget(id, x.json(new BudgetDoc(in.budget().addressId(), in.budget().cardRef(), in.budget().minSaveMinor(), null, "WAITING", null, rules)));
        return new AllowanceDraft(id, m);
    }

    /** The device signed the draft ({@code jws}) and confirmed it ({@code proof}); vc-mandate-svc checks both. */
    public Allowance register(String sub, String mandateId, String jws, Proof proof) {
        AllowanceRow a = x.store().allowance(sub, mandateId).orElseThrow(() -> Problem.notFound("allowance"));
        if ("ACTIVE".equals(a.state())) return view(sub, a);
        if (!"DRAFT".equals(a.state())) throw Problem.movedOn();
        if (a.createdAt() + DRAFT_TTL_MS < x.now()) throw new Problem(409, "That set-up has expired. Please start again.");
        if (inForce(sub).isPresent()) throw new Problem(409, "You already have an allowance. Revoke it first to set a new one.");
        Proofs.require(proof, "register", mandateId);
        JsonNode signed;
        try {
            signed = Jose.payload(jws);
        } catch (IllegalArgumentException e) {
            throw new Problem(422, "The signed allowance couldn't be read. Please try again.");
        }
        if (!Jose.canonicalize(signed).equals(Jose.canonicalize(x.read(a.mandate(), JsonNode.class))))
            throw new Problem(422, "What your phone signed isn't the allowance you set up. Please try again.");
        try {
            x.mandates().register(jws, proof.eventJws(), proof.deviceEat(), "om-register-" + mandateId);
        } catch (Ports.Refused e) {
            if (e.status != 409) throw Proofs.refusal(e, "DIFME's mandate service didn't accept the allowance");
        }
        if (!x.store().moveAllowance(sub, mandateId, "DRAFT", "ACTIVE", "SIGNED", x.now())) throw Problem.movedOn();
        x.notify(sub, "Your agent's allowance is set: up to " + Pricing.rupees(a.perOrder()) + " an order, " + Pricing.rupees(a.monthly()) + " a month.");
        return view(sub, x.store().allowance(sub, mandateId).orElseThrow());
    }

    /**
     * Pauses the allowance or resumes it, confirmed on the phone and enforced by vc-mandate-svc: while it is paused nothing is
     * bought under it, not even with the shopper's approval. What the agent waits for goes on waiting; orders already placed go on.
     */
    public Allowance pause(String sub, String mandateId, boolean pause, Proof proof) {
        String to = pause ? "PAUSED" : "ACTIVE";
        AllowanceRow a = x.store().allowance(sub, mandateId).filter(r -> !"DRAFT".equals(r.state())).orElseThrow(() -> Problem.notFound("allowance"));
        if ("REVOKED".equals(a.state()) || a.expiresAt() <= x.now()) throw new Problem(409, "This budget has ended. Set a new one.");
        if (to.equals(a.state())) return view(sub, a);
        Proofs.require(proof, pause ? "pause" : "resume", mandateId);
        try {
            x.mandates().pause(mandateId, pause, proof.eventJws(), proof.deviceEat(), "om-pause-" + Jose.digest(Jose.JSON.getNodeFactory().textNode(proof.eventJws())));
        } catch (Ports.Refused e) {
            throw Proofs.refusal(e, "DIFME's mandate service didn't accept the " + (pause ? "pause" : "resumption"));
        }
        if (!x.store().moveAllowance(sub, mandateId, a.state(), to, pause ? "PAUSED" : "RESUMED", x.now())) throw Problem.movedOn();
        x.notify(sub, pause ? "Your budget is paused. Your agent buys nothing until you resume it." : "Your budget is on again. Your agent can buy inside it.");
        return view(sub, x.store().allowance(sub, mandateId).orElseThrow());
    }

    /** Every allowance the shopper signed, newest first, with what happened to it and what was bought under it. */
    public java.util.List<Model.AllowanceRecord> records(String sub) {
        return x.store().allowances(sub, 20).stream().map(a -> {
            Allowance v = view(sub, a);
            boolean over = a.expiresAt() <= x.now() && !"REVOKED".equals(a.state());
            java.util.List<Model.AllowanceEvent> events = new java.util.ArrayList<>(x.store().allowanceEvents(a.mandateId()).stream()
                    .map(e -> new Model.AllowanceEvent(e.atMs(), e.kind())).toList());
            if (over) events.add(new Model.AllowanceEvent(a.expiresAt(), "EXPIRED"));
            java.util.List<Model.Bought> bought = x.store().ordersUnder(sub, a.mandateId(), a.createdAt(), 50).stream().map(o -> {
                Model.Order d = x.read(o.doc(), Model.Order.class);
                return new Model.Bought(o.id(), d.product.name(), d.product.store(), o.state(), dev.difme.offermate.store.Work.read(o.work()).amountMinor(), o.createdAt());
            }).toList();
            return new Model.AllowanceRecord(over ? new Allowance(v.mandateId(), "EXPIRED", v.perOrderMaxMinor(), v.monthlyMaxMinor(), v.spentMinor(), v.expiresAtMs(), v.budget()) : v,
                    a.createdAt(), cap(a), x.store().reservedSince(sub, a.mandateId(), a.createdAt()), events, bought);
        }).toList();
    }

    /** Tells each shopper whose allowance ends within three days, once. */
    public void remind() {
        for (var e : x.store().endingAllowances(x.now(), x.now() + 3 * 86_400_000L, 100)) {
            x.store().allowanceEvent(e.mandateId(), "REMINDED", x.now());
            x.notify(e.customer(), "Your budget ends on " + Instant.ofEpochMilli(e.expiresAt()).atZone(INDIA).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM", java.util.Locale.ENGLISH))
                    + ". Renew it to let your agent go on buying for you.");
        }
    }

    public Allowance revoke(String sub, String mandateId, Proof proof) {
        AllowanceRow a = x.store().allowance(sub, mandateId).filter(r -> !"DRAFT".equals(r.state())).orElseThrow(() -> Problem.notFound("allowance"));
        if ("REVOKED".equals(a.state())) return view(sub, a);
        Proofs.require(proof, "revoke", mandateId);
        try {
            x.mandates().revoke(mandateId, proof.eventJws(), proof.deviceEat(), "om-revoke-" + mandateId);
        } catch (Ports.Refused e) {
            if (e.status != 409) throw Proofs.refusal(e, "DIFME's mandate service didn't accept the revocation");
        }
        if (!x.store().moveAllowance(sub, mandateId, a.state(), "REVOKED", "REVOKED", x.now())) {
            // paused or resumed by another request since it was read: ended all the same
            for (String from : new String[] {"ACTIVE", "PAUSED"}) if (x.store().moveAllowance(sub, mandateId, from, "REVOKED", "REVOKED", x.now())) break;
        }
        x.store().budget(mandateId).map(d -> x.read(d, BudgetDoc.class).cardMandateId()).ifPresent(this::cancelCard);
        x.notify(sub, "Your agent's allowance is revoked. It can't prepare purchases until you set a new one.");
        return view(sub, x.store().allowance(sub, mandateId).orElseThrow());
    }
}
