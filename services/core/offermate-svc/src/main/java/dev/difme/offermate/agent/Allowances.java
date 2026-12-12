package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * surface; vc-mandate-svc verifies both and registers it. Every purchase is then a closed mandate checked against it,
 * and the "passkey" step-up makes vc-mandate-svc require the shopper's own approval of each one: the agent prepares,
 * only the shopper approves.
 */
public final class Allowances {
    /** A consumer allowance: at least ₹500 an order, at most ₹5,00,000 a month (so per order too). */
    public static final long MIN_PER_ORDER_MINOR = 50_000L;
    public static final long MAX_MONTHLY_MINOR = 50_000_000L;
    public static final int MAX_DAYS = 365;
    static final long DRAFT_TTL_MS = 86_400_000L;
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    /** What the shopper reads before setting an allowance up; its digest is in the mandate they sign. */
    public static final String TERMS = """
            OfferMate's shopping agent may look for bank-offer deals and prepare purchases for you, on the DIFME exchange or \
            at a store with your own enrolled card, within the limits you set here. It never pays on its own: every purchase \
            waits for your approval on this phone, and a purchase with your own card also for your card's passkey. Your address \
            goes only to whoever buys the item (the partner, or the store), when you approve it. You can revoke this at any time.""";

    private final Context x;

    public Allowances(Context x) {
        this.x = x;
    }

    /** The shopper's allowance as they see it: active or revoked; one past its expiry is no allowance. */
    public Allowance view(String sub) {
        return x.store().latestAllowance(sub).filter(a -> a.expiresAt() > x.now()).map(a -> view(sub, a)).orElse(null);
    }

    /** The allowance purchases may be made under now, if any. */
    public Optional<AllowanceRow> active(String sub) {
        return x.store().latestAllowance(sub).filter(a -> "ACTIVE".equals(a.state()) && a.expiresAt() > x.now());
    }

    /** What the allowance has reserved this calendar month (India time): its monthly limit is OfferMate's to keep. */
    public long spentThisMonth(String sub, String mandateId) {
        long from = Instant.ofEpochMilli(x.now()).atZone(INDIA).withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).toInstant().toEpochMilli();
        return x.store().reservedSince(sub, mandateId, from);
    }

    private Allowance view(String sub, AllowanceRow a) {
        return new Allowance(a.mandateId(), a.state(), a.perOrder(), a.monthly(), spentThisMonth(sub, a.mandateId()), a.expiresAt());
    }

    public AllowanceDraft draft(String sub, AllowanceIn in) {
        if (active(sub).isPresent()) throw new Problem(409, "You already have an allowance. Revoke it first to set a new one.");
        if (in == null) throw new Problem(422, "Please set the limits.");
        if (in.perOrderMaxMinor() < MIN_PER_ORDER_MINOR || in.perOrderMaxMinor() > MAX_MONTHLY_MINOR)
            throw new Problem(422, "The most per order is between " + Pricing.rupees(MIN_PER_ORDER_MINOR) + " and " + Pricing.rupees(MAX_MONTHLY_MINOR) + ".");
        if (in.monthlyMaxMinor() < in.perOrderMaxMinor() || in.monthlyMaxMinor() > MAX_MONTHLY_MINOR)
            throw new Problem(422, "The most per month is at least the most per order, and at most " + Pricing.rupees(MAX_MONTHLY_MINOR) + ".");
        if (in.validDays() < 1 || in.validDays() > MAX_DAYS) throw new Problem(422, "An allowance lasts between 1 and " + MAX_DAYS + " days.");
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
        m.putObject("disclosure_hashes").put("offermate-terms", Jose.b64(Jose.sha256(TERMS.getBytes(StandardCharsets.UTF_8))));
        m.putArray("step_up_triggers").add("passkey");
        m.put("iat", iat).put("exp", exp);
        m.putObject("status").putObject("status_list").put("idx", Ids.below(x.cfg().statusSize())).put("uri", x.cfg().statusUri());
        x.store().draft(sub, new AllowanceRow(id, "DRAFT", x.json(m), Jose.digest(m), in.perOrderMaxMinor(), in.monthlyMaxMinor(), exp * 1000, now));
        return new AllowanceDraft(id, m);
    }

    /** The device signed the draft ({@code jws}) and confirmed it ({@code proof}); vc-mandate-svc checks both. */
    public Allowance register(String sub, String mandateId, String jws, Proof proof) {
        AllowanceRow a = x.store().allowance(sub, mandateId).orElseThrow(() -> Problem.notFound("allowance"));
        if ("ACTIVE".equals(a.state())) return view(sub, a);
        if (!"DRAFT".equals(a.state())) throw Problem.movedOn();
        if (a.createdAt() + DRAFT_TTL_MS < x.now()) throw new Problem(409, "That set-up has expired. Please start again.");
        if (active(sub).isPresent()) throw new Problem(409, "You already have an allowance. Revoke it first to set a new one.");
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
        if (!x.store().moveAllowance(sub, mandateId, "DRAFT", "ACTIVE")) throw Problem.movedOn();
        x.notify(sub, "Your agent's allowance is set: up to " + Pricing.rupees(a.perOrder()) + " an order, " + Pricing.rupees(a.monthly()) + " a month.");
        return view(sub, x.store().allowance(sub, mandateId).orElseThrow());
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
        x.store().moveAllowance(sub, mandateId, "ACTIVE", "REVOKED");
        x.notify(sub, "Your agent's allowance is revoked. It can't prepare purchases until you set a new one.");
        return view(sub, x.store().allowance(sub, mandateId).orElseThrow());
    }
}
