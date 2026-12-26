package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Activity;
import dev.difme.offermate.agent.Model.CardApproval;
import dev.difme.offermate.agent.Model.CardRef;
import dev.difme.offermate.agent.Model.Kyc;
import dev.difme.offermate.agent.Model.KycRequest;
import dev.difme.offermate.agent.Model.MandateIn;
import dev.difme.offermate.agent.Model.Partner;
import dev.difme.offermate.agent.Model.PartnerMandate;
import dev.difme.offermate.agent.Model.RuleCheck;
import dev.difme.offermate.agent.Model.RuleOutcome;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The buying partner's side (Investor AI): a partner lends its own card's bank offers to shoppers and earns a yield.
 * <ul>
 *   <li>Who: the partner presents a KYC credential from the wallet (OpenID4VP, purpose partner_kyc: an adult and a
 *       masked UID; never an Aadhaar number). Only the verifier's subject digest is kept, so one person is one partner.</li>
 *   <li>What the agent may do: a mandate at the exchange (budget, per-order maximum, minimum yield, validity, the
 *       partner's own rules), registered PAUSED. The partner's own agent (partner agent) then asks the agent PSP for the
 *       standing autonomous card mandate on the partner's enrolled card, which the partner approves with the card's
 *       passkey on the PSP's page. Only then does the exchange mandate turn ACTIVE and bid. The agent never approves it.</li>
 *   <li>Afterwards: pause and resume (resume only while the card mandate stands), revoke (final; the card mandate is
 *       cancelled too). A card mandate that ends (expired, cancelled at the PSP) revokes the exchange mandate, so the
 *       exchange can never buy for this partner without a card mandate the partner approved.</li>
 * </ul>
 * The exchange's own records give the tier, reputation, verified deliveries, budget left, awards and yield.
 */
public final class Partners {
    public static final String KYC_PURPOSE = "partner_kyc";
    static final List<String> KYC_CLAIMS = List.of("AgeAbove18", "MaskedUID");
    /** The merchant every exchange purchase is charged under (exchange-svc's PartnerAgentCredential). */
    static final String MERCHANT = "DIFME marketplace";
    static final int MAX_OPEN_KYC = 3;
    static final long CARD_APPROVAL_TTL_MS = 15 * 60_000L;
    static final long LOCK_STALE_MS = 60_000L;
    static final long MAX_PER_ORDER_MINOR = 2_500_000L;     // ₹25,000: the exchange's per-order cap (mandate_validation)
    static final long MAX_LIMIT_MINOR = 20_000_000L;        // ₹2,00,000
    static final int MAX_VALIDITY_DAYS = 7;
    /** What a partner accepts before each mandate. Change the version with the words, so everyone reads the new ones. */
    static final Model.PartnerNotice NOTICE = new Model.PartnerNotice("2026-12-26.7", List.of(
            "Your bank decides how your card may be used. Many card terms allow personal use only, and some offers exclude buying for others. Your bank may block the card, or take back rewards and discounts.",
            "The shop's bill is in your name, because your card pays. You may be asked for it if the shopper needs a repair or a return.",
            "What you earn may be taxable, and tax may be deducted before it is paid to you. Large card spending is reported to the tax department, so keep records of these orders.",
            "You are repaid only after delivery and the 7-day dispute window; for a recharge or a bill, one day after the biller confirms it. If the shopper asks to return it, you wait up to 14 more days for the shop to confirm. If they prove they sent it back and the shop still says nothing, we may refund them; you then claim your money back from the shop or your bank. Your card bill may fall due before that, and it stays yours to pay.",
            "Some stores only take a payment from the cardholder in person. You then get 30 minutes to start the order on your own phone, see the shopper's name, address and phone number for that order only, and confirm the payment to your bank yourself. Use them for nothing else.",
            "If your card is declined on an order you won, or you don't buy one you were asked to, part of your deposit goes to the partner who buys it instead, or to the shopper if nobody does. The rest comes back when your card budget has ended and none of your orders is waiting."));
    private static final Set<String> CARD_ENDED = Set.of("CANCELLED", "EXPIRED", "REVOKED", "REJECTED", "EXHAUSTED");

    /** What OfferMate keeps of a mandate beside the exchange's record. */
    record Terms(String cardRef, String bank, String network, String last4, long limitMinor, long maxPerOrderMinor, double minYieldPct,
                 long depositMinor, int validityDays, String cardMandateId, String approvalUrl, long approvalExpiresAtMs,
                 String noticeVersion, long noticeAcceptedAtMs, List<String> areas) {
        Terms approved() {
            return new Terms(cardRef, bank, network, last4, limitMinor, maxPerOrderMinor, minYieldPct, depositMinor, validityDays, cardMandateId, null, 0,
                    noticeVersion, noticeAcceptedAtMs, areas);
        }
    }

    private final Context x;
    private final People people;

    public Partners(Context x, People people) {
        this.x = x;
        this.people = people;
    }

    // ---- KYC -------------------------------------------------------------------------------------------------------

    /** An OpenID4VP request for the KYC credential; the wallet answers it at the verifier. */
    public KycRequest startKyc(String sub) {
        if (verified(sub)) throw new Problem(409, "You're already verified.");
        if (x.store().openKycRequests(sub, x.now()) >= MAX_OPEN_KYC)
            throw new Problem(409, "Finish the request that's already open in your wallet, or try again in a few minutes.");
        JsonNode r = x.verifier().request(KYC_PURPOSE, Ids.uuid7(x.now()));   // the verifier takes UUIDv7 keys only
        String id = r.path("request_id").asText(""), link = r.path("authorization_request").asText("");
        long expiresAtMs = r.path("expires_at").asLong(0) * 1000;
        if (!id.matches("^[A-Za-z0-9-]{1,64}$") || !link.startsWith("openid4vp://") || expiresAtMs <= x.now())
            throw new Ports.Unavailable("verifier: an unusable request");
        x.store().addKycRequest(sub, id, expiresAtMs);
        return new KycRequest(id, link);
    }

    /**
     * The request's outcome. Pending: the partner as before (the app asks again). Verified: an adult with a masked UID,
     * recorded by the verifier's subject digest; the same person on another account is refused.
     */
    public Partner kycResult(String sub, String requestId) {
        if (x.store().kycRequest(sub, requestId).isEmpty()) {
            if (verified(sub)) return partner(sub);  // already collected (a repeated poll)
            throw Problem.notFound("request");
        }
        JsonNode r;
        try {
            r = x.verifier().result(requestId);
        } catch (Ports.Refused e) {
            x.store().removeKycRequest(sub, requestId);
            throw new Problem(422, "That request can't be used any more. Please start again.");
        }
        switch (r.path("status").asText("")) {
            case "pending" -> {
                return partner(sub);
            }
            case "verified" -> {
                x.store().removeKycRequest(sub, requestId);
                JsonNode res = r.path("result"), claims = res.path("claims");
                String digest = res.path("subject_digest").asText("");
                if (!res.path("verified").asBoolean(false) || !claims.path("AgeAbove18").asBoolean(false) || !claims.path("MaskedUID").isTextual()
                        || !digest.matches("^[A-Za-z0-9_-]{16,64}$"))
                    throw new Problem(422, "Your credential didn't show an adult with a verified ID, so you can't be a partner with it.");
                if (!x.store().verifyPartner(sub, digest, String.join(",", KYC_CLAIMS), x.now()))
                    throw new Problem(409, "This person is already a buying partner on another OfferMate account.");
                event(sub, null, "Verified with your wallet credential: adult, ID checked. No ID number was shared.", null);
                return partner(sub);
            }
            default -> {
                x.store().removeKycRequest(sub, requestId);
                throw new Problem(422, "Your wallet didn't share the credential in time. Please start again.");
            }
        }
    }

    private boolean verified(String sub) {
        return x.store().partner(sub).map(p -> p.kycDigest() != null).orElse(false);
    }

    // ---- rules -----------------------------------------------------------------------------------------------------

    /** Checks the partner's rules table at the exchange and shows what it decides for a sample order. */
    public RuleCheck checkRules(JsonNode table, JsonNode order) {
        if (table == null || !table.isObject()) throw new Problem(422, "Add your rules first.");
        if (order != null && !order.isNull() && !order.isObject()) throw new Problem(422, "The sample order isn't readable.");
        JsonNode r;
        try {
            r = x.exchange().checkRules(Context.PACK, table, order == null || order.isNull() ? null : order);
        } catch (Ports.Refused e) {
            return new RuleCheck(false, List.of(e.reason().isEmpty() ? "The exchange couldn't read these rules." : e.reason()), null);
        }
        List<String> problems = new ArrayList<>();
        r.path("problems").forEach(p -> problems.add(p.asText()));
        JsonNode o = r.path("outcome");
        RuleOutcome outcome = o.isObject() ? new RuleOutcome(o.path("action").asText(), o.path("message").asText(""), o.path("rule").asInt()) : null;
        return new RuleCheck(r.path("ok").asBoolean(false), problems.isEmpty() ? null : problems, outcome);
    }

    // ---- mandates --------------------------------------------------------------------------------------------------

    public PartnerMandate createMandate(String sub, MandateIn in) {
        List<String> bad = check(in);
        if (!bad.isEmpty()) throw new Problem(422, bad.get(0), bad);
        if (!verified(sub)) throw new Problem(403, "Verify yourself with your wallet first.");
        Store.Card card = people.enrolledCards(sub).stream().filter(c -> c.ref().equals(in.cardRef())).findFirst()
                .orElseThrow(() -> new Problem(422, "Choose one of your cards."));
        long now = x.now();
        if (!x.store().lockPartner(sub, now, now - LOCK_STALE_MS)) throw new Problem(409, "Your agent is already setting up a mandate.");
        try {
            if (x.store().partnerMandates(sub).stream().anyMatch(m -> !"REVOKED".equals(m.state())))
                throw new Problem(409, "Your agent already has a mandate. Revoke it to set up a new one.");
            return create(sub, in, card, now);
        } finally {
            x.store().unlockPartner(sub);
        }
    }

    private PartnerMandate create(String sub, MandateIn in, Store.Card card, long now) {
        Model.Catalog cat = x.catalogue().get();
        ObjectNode m = Jose.JSON.createObjectNode().put("partnerRef", partnerRef(sub)).put("limitMinor", in.limitMinor())
                .put("maxPerOrderMinor", in.maxPerOrderMinor()).put("minYieldPct", in.minYieldPct()).put("depositMinor", 0)
                .put("budgetTotalMinor", in.limitMinor()).put("merchantCount", cat.stores().size())
                .put("goodsCount", (int) cat.products().stream().map(Model.Product::category).distinct().count())
                .put("validityDays", in.validityDays()).put("cardJurisdiction", "IN_DOMESTIC_AFA");
        JsonNode rules = Areas.rules(in.areas(), in.customRules());
        if (rules != null) m.set("customRules", rules);
        JsonNode reg;
        try {
            reg = x.exchange().registerMandate(Context.PACK, m, true);
        } catch (Ports.Refused e) {
            List<String> why = new ArrayList<>();
            e.body.path("findings").forEach(f -> { if ("BLOCK".equals(f.path("severity").asText())) why.add(f.path("message").asText()); });
            e.body.path("problems").forEach(p -> why.add(p.asText()));
            if (why.isEmpty()) why.add(e.reason().isEmpty() ? "The exchange didn't accept this mandate." : e.reason());
            throw new Problem(422, why.get(0), why);
        }
        long id = reg.path("mandateId").asLong(0);
        int node = reg.path("nodeRef").asInt(0);
        if (id <= 0 || node <= 0) throw new Ports.Unavailable("exchange: no mandate id or node in its answer");
        x.store().setNodeRef(sub, node);
        Terms t = new Terms(card.ref(), card.bank(), card.network(), card.last4(), in.limitMinor(), in.maxPerOrderMinor(), in.minYieldPct(),
                reg.path("depositMinor").asLong(0), in.validityDays(), null, null, 0, in.noticeVersion(), now,
                in.areas() == null || in.areas().size() == Areas.ALL.size() ? null : List.copyOf(in.areas()));
        x.store().insertPartnerMandate(sub, id, x.json(t), "AWAITING_CARD", now);
        // the partner's own agent at the PSP asks for the standing card mandate; on any failure the exchange mandate goes
        JsonNode cm;
        try {
            x.partnerAgents().enrol(node, "OfferMate buying partner agent");
            ObjectNode q = Jose.JSON.createObjectNode().put("cardholderId", people.cardholder(sub)).put("cardRef", card.ref())
                    .put("description", "Orders for OfferMate shoppers, shipped to each shopper").put("limit", Orders.major(in.limitMinor()))
                    .put("currency", "INR").put("validDays", in.validityDays())
                    .put("maxPerPurchase", Orders.major(in.maxPerOrderMinor())).put("quantity", 1).put("merchantCategory", Areas.names(in.areas()));
            q.putArray("merchants").add(MERCHANT);
            cm = x.partnerAgents().requestMandate(node, q);
        } catch (RuntimeException e) {
            end(sub, id, "AWAITING_CARD", t, 0, 0, false);
            if (e instanceof Ports.Refused r) throw new Problem(422, "Your card's payment service didn't accept this mandate" + (r.reason().isEmpty() ? "." : ": " + r.reason()));
            throw e;
        }
        String url = cm.path("consentUrl").asText(""), cardMandateId = cm.path("mandateId").asText("");
        if (!Orders.consentPage(url) || cardMandateId.isEmpty()) {
            end(sub, id, "AWAITING_CARD", t, 0, 0, false);
            throw new Ports.Unavailable("partner agent: no mandate or consent page in its answer");
        }
        Terms waiting = new Terms(t.cardRef(), t.bank(), t.network(), t.last4(), t.limitMinor(), t.maxPerOrderMinor(), t.minYieldPct(), t.depositMinor(),
                t.validityDays(), cardMandateId, url, now + CARD_APPROVAL_TTL_MS, t.noticeVersion(), t.noticeAcceptedAtMs(), t.areas());
        x.store().savePartnerMandate(sub, id, "AWAITING_CARD", x.json(waiting), "AWAITING_CARD", 0, 0);
        event(sub, id, "Mandate set up for " + Pricing.rupees(in.limitMinor()) + ". Approve it with your " + Pricing.bankCard(card.bank()) + "'s passkey to start.", null);
        return view(new Store.PartnerMandateRow(id, x.json(waiting), "AWAITING_CARD", 0, 0, now), exchangeMandate(id));
    }

    static List<String> check(MandateIn in) {
        List<String> bad = new ArrayList<>();
        if (in == null) return List.of("Set your mandate's limits.");
        if (in.cardRef() == null || in.cardRef().isBlank()) bad.add("Choose one of your cards.");
        if (in.limitMinor() < 100_000 || in.limitMinor() > MAX_LIMIT_MINOR) bad.add("Set a budget between ₹1,000 and ₹2,00,000.");
        if (in.maxPerOrderMinor() < 10_000 || in.maxPerOrderMinor() > Math.min(in.limitMinor(), MAX_PER_ORDER_MINOR))
            bad.add("Set a per-order maximum between ₹100 and the smaller of your budget and ₹25,000.");
        if (!(in.minYieldPct() >= 2 && in.minYieldPct() <= 50)) bad.add("Set a minimum yield between 2% and 50%.");
        if (Areas.problem(in.areas()) != null) bad.add(Areas.problem(in.areas()));
        if (in.validityDays() < 1 || in.validityDays() > MAX_VALIDITY_DAYS) bad.add("A mandate lasts 1 to 7 days; then you approve a new one.");
        if (!NOTICE.version().equals(in.noticeVersion())) bad.add("Read and accept what buying for others means for you and your card.");
        return bad;
    }

    /** Pause, resume (only while the card mandate stands) or revoke (final; the card mandate is cancelled too). */
    public PartnerMandate setStatus(String sub, long mandateId, String status) {
        if (!Set.of("ACTIVE", "PAUSED", "REVOKED").contains(status == null ? "" : status)) throw new Problem(422, "Choose ACTIVE, PAUSED or REVOKED.");
        Store.PartnerMandateRow row = x.store().partnerMandates(sub).stream().filter(m -> m.id() == mandateId).findFirst()
                .orElseThrow(() -> Problem.notFound("mandate"));
        Integer node = x.store().partner(sub).map(Store.PartnerRow::nodeRef).orElse(null);
        JsonNode ex = exchangeMandate(mandateId);
        String was = row.state();
        row = settle(sub, node, row, ex);
        if (!row.state().equals(was)) ex = exchangeMandate(mandateId);
        Terms t = x.read(row.doc(), Terms.class);
        if (row.state().equals(status)) return view(row, ex);
        switch (row.state()) {
            case "REVOKED" -> throw new Problem(409, "This mandate has ended. Set up a new one.");
            case "AWAITING_CARD" -> {
                if (!"REVOKED".equals(status)) throw new Problem(409, "Approve the mandate with your card's passkey first.");
            }
            default -> { }
        }
        if ("REVOKED".equals(status)) {
            end(sub, mandateId, row.state(), t, row.awards(), row.yieldMinor(), true);
            event(sub, mandateId, "Mandate revoked. Your agent stopped bidding and your card mandate was cancelled.", null);
        } else {
            if ("ACTIVE".equals(status) && !cardMandateActive(node)) throw new Problem(409, "Your card mandate has ended. Set up a new mandate.");
            x.exchange().mandateStatus(Context.PACK, mandateId, status);
            if (!x.store().savePartnerMandate(sub, mandateId, row.state(), row.doc(), status, row.awards(), row.yieldMinor())) throw Problem.movedOn();
            event(sub, mandateId, "ACTIVE".equals(status) ? "Resumed: your agent is bidding again." : "Paused: your agent stopped bidding.", null);
        }
        Store.PartnerMandateRow now = x.store().partnerMandates(sub).stream().filter(m -> m.id() == mandateId).findFirst().orElseThrow();
        return view(now, exchangeMandate(mandateId));
    }

    // ---- the partner -----------------------------------------------------------------------------------------------

    public Partner partner(String sub) {
        Optional<Store.PartnerRow> p = x.store().partner(sub);
        boolean kyc = p.map(r -> r.kycDigest() != null).orElse(false);
        Integer node = p.map(Store.PartnerRow::nodeRef).orElse(null);
        List<PartnerMandate> mandates = new ArrayList<>();
        for (Store.PartnerMandateRow row : x.store().partnerMandates(sub)) {
            JsonNode ex = exchangeMandate(row.id());
            Store.PartnerMandateRow now = settle(sub, node, row, ex);
            mandates.add(view(now, now.state().equals(row.state()) ? ex : exchangeMandate(row.id())));   // it moved: read it again
        }
        String tier = "COLD_START";
        Double reputation = null;
        int deliveries = 0;
        if (node != null) {
            JsonNode s = x.exchange().partner(Context.PACK, node);
            tier = s.path("tier").asText(tier);
            reputation = s.path("reputation").isNumber() ? s.path("reputation").asDouble() : null;
            deliveries = s.path("verifiedDeliveries").asInt(0);
        }
        List<Activity> activity = x.store().partnerEvents(sub, 30).stream().map(e -> new Activity(e.at(), e.text(), e.yieldMinor())).toList();
        return new Partner(new Kyc(kyc, kyc ? KYC_CLAIMS : List.of()), node, tier, reputation, deliveries, mandates, activity, NOTICE);
    }

    /**
     * Brings a mandate up to date with the card mandate at the PSP and the exchange's record: approved → ACTIVE at the
     * exchange; approval lapsed or the card mandate ended → REVOKED everywhere; new awards → activity. Unreachable
     * services leave it as it is (read again next time).
     */
    private Store.PartnerMandateRow settle(String sub, Integer node, Store.PartnerMandateRow row, JsonNode ex) {
        if ("REVOKED".equals(row.state()) || node == null) return row;
        Terms t = x.read(row.doc(), Terms.class);
        String card;
        try {
            card = x.partnerAgents().mandate(node).path("status").asText("");
        } catch (Ports.Refused e) {
            card = "GONE";        // the partner agent has no agent or no mandate for this partner (any more)
        } catch (Ports.Unavailable e) {
            return row;
        }
        int awards = ex.path("awards").asInt(row.awards());
        long earned = ex.path("yieldEarnedMinor").asLong(row.yieldMinor());
        if (awards > row.awards()) {
            int n = awards - row.awards();
            event(sub, row.id(), "Your agent won " + n + (n == 1 ? " order" : " orders") + " with your " + Pricing.bankCard(t.bank()) + ".", Math.max(0, earned - row.yieldMinor()));
        }
        if ("AWAITING_CARD".equals(row.state())) {
            if ("ACTIVE".equals(card)) {
                x.exchange().mandateStatus(Context.PACK, row.id(), "ACTIVE");
                Terms done = t.approved();
                if (!x.store().savePartnerMandate(sub, row.id(), row.state(), x.json(done), "ACTIVE", awards, earned)) return row;
                event(sub, row.id(), "Approved with your " + Pricing.bankCard(t.bank()) + "'s passkey: your agent is bidding.", null);
                x.notify(sub, "Your buying agent is live with your " + Pricing.bankCard(t.bank()) + ".");
                return new Store.PartnerMandateRow(row.id(), x.json(done), "ACTIVE", awards, earned, row.createdAt());
            }
            if (CARD_ENDED.contains(card) || "GONE".equals(card) || x.now() > t.approvalExpiresAtMs()) {
                end(sub, row.id(), row.state(), t, awards, earned, !CARD_ENDED.contains(card) && !"GONE".equals(card));
                event(sub, row.id(), "The mandate wasn't approved in time, so it was dropped. Set up a new one when you're ready.", null);
                return new Store.PartnerMandateRow(row.id(), row.doc(), "REVOKED", awards, earned, row.createdAt());
            }
            return row;
        }
        String exStatus = ex.path("status").asText(row.state());
        if (!"ACTIVE".equals(card) || "REVOKED".equals(exStatus)) {
            end(sub, row.id(), row.state(), t, awards, earned, "ACTIVE".equals(card));
            event(sub, row.id(), "Your mandate has ended" + (row.state().equals("ACTIVE") ? "; your agent stopped bidding." : "."), null);
            x.notify(sub, "Your buying agent's mandate has ended. Set up a new one to keep earning.");
            return new Store.PartnerMandateRow(row.id(), row.doc(), "REVOKED", awards, earned, row.createdAt());
        }
        String state = "PAUSED".equals(exStatus) ? "PAUSED" : "ACTIVE".equals(exStatus) ? "ACTIVE" : row.state();
        if (!state.equals(row.state()) || awards != row.awards() || earned != row.yieldMinor()) {
            if (!x.store().savePartnerMandate(sub, row.id(), row.state(), row.doc(), state, awards, earned)) return row;
            return new Store.PartnerMandateRow(row.id(), row.doc(), state, awards, earned, row.createdAt());
        }
        return row;
    }

    /** Revokes at the exchange (stops bids at once), cancels the card mandate when asked (best effort), records REVOKED. */
    private void end(String sub, long id, String from, Terms t, int awards, long earned, boolean cancelCard) {
        try {
            x.exchange().mandateStatus(Context.PACK, id, "REVOKED");
        } catch (Ports.Refused e) {
            if (e.status != 409 && e.status != 404) throw e;   // already revoked, or gone
        }
        if (cancelCard) {
            x.store().partner(sub).map(Store.PartnerRow::nodeRef).ifPresent(node -> {
                try {
                    x.partnerAgents().cancelMandate(node);
                } catch (Ports.Refused | Ports.Unavailable e) {
                    // the card mandate ends at its validity anyway, and the exchange no longer awards this mandate
                }
            });
        }
        x.store().savePartnerMandate(sub, id, from, x.json(t), "REVOKED", awards, earned);
    }

    private boolean cardMandateActive(Integer node) {
        if (node == null) return false;
        try {
            return "ACTIVE".equals(x.partnerAgents().mandate(node).path("status").asText(""));
        } catch (Ports.Refused e) {
            return false;
        }
    }

    private JsonNode exchangeMandate(long id) {
        try {
            return x.exchange().mandate(Context.PACK, id);
        } catch (Ports.Refused e) {
            return Jose.JSON.createObjectNode();      // not known at the exchange (any more): the stored figures
        }
    }

    /** So many of a mandate's last events are shown, oldest first. */
    private static final int HISTORY = 50;

    private PartnerMandate view(Store.PartnerMandateRow row, JsonNode ex) {
        Terms t = x.read(row.doc(), Terms.class);
        Map<String, Long> byDay = new LinkedHashMap<>();
        ex.path("yieldByDay").properties().forEach(e -> byDay.put(e.getKey(), e.getValue().asLong()));
        CardApproval approval = "AWAITING_CARD".equals(row.state()) && t.approvalUrl() != null ? new CardApproval(t.approvalUrl(), t.approvalExpiresAtMs()) : null;
        return new PartnerMandate(row.id(), new CardRef(t.cardRef(), t.bank(), t.network(), t.last4()), row.state(),
                ex.path("budgetTotalMinor").asLong(t.limitMinor()), ex.path("budgetLeftMinor").asLong(t.limitMinor()), t.maxPerOrderMinor(),
                t.minYieldPct(), t.depositMinor(), ex.path("depositLeftMinor").asLong(0), ex.path("awards").asInt(row.awards()), ex.path("yieldEarnedMinor").asLong(row.yieldMinor()),
                ex.path("ageDays").asInt((int) ((x.now() - row.createdAt()) / 86_400_000L)), t.validityDays(), byDay, approval,
                x.store().mandateEvents(row.id(), HISTORY).reversed().stream().map(e -> new Activity(e.at(), e.text(), e.yieldMinor())).toList(), t.areas());
    }

    private void event(String sub, Long mandateId, String text, Long yieldMinor) {
        x.store().partnerEvent(sub, mandateId, Ids.uuid7(x.now()), text, yieldMinor, x.now());
    }

    /** The partner's name at the exchange: a keyed pseudonym of the subject, never who they are. */
    String partnerRef(String sub) {
        return "omp-" + Jose.b64(x.keys().subjectDigest(("offermate:partner:" + sub).getBytes(StandardCharsets.UTF_8))).substring(0, 32);
    }
}
