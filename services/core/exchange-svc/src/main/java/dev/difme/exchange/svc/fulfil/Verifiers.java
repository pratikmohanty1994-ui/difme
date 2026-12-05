package dev.difme.exchange.svc.fulfil;

import java.security.PublicKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The fulfilment verifier of each vertical (vertical.yaml {@code settlement.trigger}; ADR-020: "the one piece of new code
 * per vertical"). A proof is a set of signed attestations; each verifier says which statements, from which kind of
 * party, with which claims, prove that the awarded provider did the task. The request's own terms (what was asked for:
 * a fare, a test-suite hash, an ISIN and quantity, allowed TEE measurements, the checks to run) are the {@code spec}.
 * Every attestation must be about this auction and verify under the issuer's registered key; amounts are minor units.
 */
public final class Verifiers {
    private Verifiers() {}

    /** What the verifier checks a proof against. {@code provider}: the awarded party's id ("provider:<n>"). */
    public record Context(String pack, long auctionId, String provider, long principalMinor, Map<String, Object> spec, long nowMs,
                          Function<String, PublicKey> keys) {
        Object spec(String k) { return spec == null ? null : spec.get(k); }
        String specText(String k) { Object v = spec(k); return v == null ? null : v.toString(); }
    }

    public interface Verifier {
        /** Problems found; empty means the proof holds. */
        List<String> check(List<Attestation> proof, Context c);
    }

    static final Map<String, Verifier> BY_PACK = Map.of(
            "fr02-book", Verifiers::book,
            "fr03-build", Verifiers::build,
            "fr04-sell", Verifiers::sell,
            "fr05-grow", Verifiers::grow,
            "fr06-rent", Verifiers::rent,
            "fr07-run", Verifiers::run,
            "fr08-hold", Verifiers::hold,
            "fr09-check", Verifiers::check);

    public static Verifier of(String pack) { return BY_PACK.get(pack); }

    public static Set<String> packs() { return BY_PACK.keySet(); }

    /** Runs the pack's verifier after the checks every proof shares (auction, signature, issuer role). */
    public static List<String> verify(List<Attestation> proof, Context c) {
        Verifier v = of(c.pack());
        if (v == null) return List.of("no fulfilment verifier for " + c.pack());
        if (proof == null || proof.isEmpty()) return List.of("no attestations");
        List<String> p = new ArrayList<>();
        for (Attestation a : proof) {
            if (a.auctionId() != c.auctionId()) p.add(a.type() + " by " + a.issuer() + " is for another auction");
            if (!a.verifies(c.keys().apply(a.issuer()))) p.add(a.type() + " signature does not verify against " + a.issuer());
            if (a.issuedAtMs() > c.nowMs() + 300_000) p.add(a.type() + " is dated in the future");
        }
        if (!p.isEmpty()) return p;
        return v.check(proof, c);
    }

    // ---- the verticals ----

    /** FR-02: the PNR the carrier (issuer node) issued, ticketed, for the fare paid, for the passenger profile asked. */
    static List<String> book(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation t = one(proof, "PNR", "carrier", p);
        if (t == null) return p;
        if (t.text("pnr") == null || !t.text("pnr").matches("[A-Z0-9]{6}")) p.add("PNR must be 6 letters or digits");
        if (!"TICKETED".equals(t.text("status"))) p.add("booking status is " + t.text("status") + ", not TICKETED");
        if (t.number("fareMinor") != c.principalMinor()) p.add("fare " + t.number("fareMinor") + " differs from the amount paid " + c.principalMinor());
        same(p, "passenger profile", c.specText("passengerRef"), t.text("passengerRef"));
        same(p, "booking agent", c.provider(), t.text("bookedBy"));
        return p;
    }

    /** FR-03: software — the CI runner reports the requester's test suite passing on the delivered artefact; or a factory QC credential. */
    static List<String> build(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation ci = find(proof, "TEST_SUITE", "ci");
        Attestation qc = find(proof, "QC_CREDENTIAL", "qc");
        if (ci == null && qc == null) return List.of("a TEST_SUITE attestation by ci:* or a QC_CREDENTIAL by qc:* is required");
        if (ci != null) {
            same(p, "test suite", c.specText("testSuiteSha256"), ci.text("testSuiteSha256"));
            if (!"PASS".equals(ci.text("result"))) p.add("test suite result is " + ci.text("result"));
            if (ci.text("artifactSha256") == null || !ci.text("artifactSha256").matches("[0-9a-f]{64}")) p.add("artefact hash missing");
            same(p, "builder", c.provider(), ci.text("builtBy"));
        } else {
            same(p, "part", c.specText("partNumber"), qc.text("partNumber"));
            if (!"PASS".equals(qc.text("result"))) p.add("QC result is " + qc.text("result"));
            if (qc.number("quantity") < number(c.spec("quantity"))) p.add("QC passed " + qc.number("quantity") + " parts, " + c.spec("quantity") + " ordered");
            same(p, "manufacturer", c.provider(), qc.text("manufacturer"));
        }
        return p;
    }

    /** FR-04: the carrier delivered the sold item to the buyer, and the return window has run out without a return. */
    static List<String> sell(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation d = one(proof, "DELIVERY", "carrier", p);
        if (d == null) return p;
        if (!"DELIVERED".equals(d.text("status"))) p.add("carrier status is " + d.text("status") + ", not DELIVERED");
        same(p, "listing", c.specText("listingId"), d.text("listingId"));
        long window = number(c.spec("returnWindowDays")) * 86_400_000L;
        if (d.number("deliveredAtMs") + Math.max(0, window) > c.nowMs()) p.add("return window still open");
        if (find(proof, "RETURN", "carrier") != null) p.add("the item was returned");
        return p;
    }

    /** FR-05: the depository confirms the securities credited to the owner's account at the price paid. */
    static List<String> grow(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation d = one(proof, "DEPOSITORY_CONFIRMATION", "depository", p);
        if (d == null) return p;
        same(p, "ISIN", c.specText("isin"), d.text("isin"));
        if (d.text("isin") != null && !d.text("isin").matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) p.add("ISIN malformed");
        if (d.number("quantity") != number(c.spec("quantity"))) p.add("quantity " + d.number("quantity") + " differs from " + c.spec("quantity"));
        same(p, "beneficiary account", c.specText("accountRef"), d.text("accountRef"));
        if (d.number("considerationMinor") > c.principalMinor()) p.add("consideration above the amount paid");
        if (!"CREDITED".equals(d.text("status"))) p.add("depository status is " + d.text("status"));
        return p;
    }

    /** FR-06: both ends sign the same telemetry handshake for the whole window; or the provider's HTTP 402 receipt. */
    static List<String> rent(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation receipt = find(proof, "HTTP402_RECEIPT", "provider");
        if (receipt != null) {
            same(p, "provider", c.provider(), receipt.issuer());
            if (receipt.number("amountMinor") != c.principalMinor()) p.add("402 receipt amount differs from the amount paid");
            same(p, "resource", c.specText("resource"), receipt.text("resource"));
            return p;
        }
        Attestation prov = find(proof, "TELEMETRY", "provider"), cons = find(proof, "TELEMETRY", "consumer");
        if (prov == null || cons == null) return List.of("TELEMETRY from both provider:* and consumer:*, or an HTTP402_RECEIPT, is required");
        same(p, "provider", c.provider(), prov.issuer());
        same(p, "consumer", c.specText("consumer"), cons.issuer());
        for (String k : List.of("sessionId", "digest")) same(p, "handshake " + k, prov.text(k), cons.text(k));
        long from = number(c.spec("fromMs")), to = number(c.spec("toMs"));
        for (Attestation a : List.of(prov, cons))
            if (a.number("fromMs") > from || a.number("toMs") < to) p.add(a.issuer() + " telemetry does not cover the rented window");
        return p;
    }

    /** FR-07: an attestation verifier vouches for the TEE quote (allowed measurement) binding the result hash the provider returned. */
    static List<String> run(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation q = one(proof, "TEE_QUOTE", "attestation", p);
        Attestation r = one(proof, "RESULT", "provider", p);
        if (q == null || r == null) return p;
        same(p, "provider", c.provider(), r.issuer());
        if (!Set.of("SEV-SNP", "TDX").contains(q.text("tee"))) p.add("TEE " + q.text("tee") + " not accepted");
        Object allowed = c.spec("measurements");
        if (!(allowed instanceof List<?> l) || !l.contains(q.text("measurement"))) p.add("measurement " + q.text("measurement") + " not allowed for this job");
        same(p, "result hash in the quote's report data", r.text("resultSha256"), q.text("reportData"));
        same(p, "job", c.specText("jobSha256"), r.text("jobSha256"));
        return p;
    }

    /** FR-08: release by both signatures, a time lock that has expired, or an oracle's condition proof; always with the custodian. */
    static List<String> hold(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation custody = one(proof, "CUSTODY", "custodian", p);
        if (custody == null) return p;
        sameParty(p, "custodian", c.provider(), custody.issuer());
        if (custody.number("amountMinor") != c.principalMinor()) p.add("custody amount differs from the amount held");
        String mode = c.specText("release");
        switch (mode == null ? "" : mode) {
            case "DUAL_SIGN" -> {
                Set<String> signers = new HashSet<>();
                for (Attestation a : proof) if (a.type().equals("RELEASE")) signers.add(a.issuer());
                Object need = c.spec("signers");
                if (!(need instanceof List<?> l) || !signers.containsAll(l)) p.add("release not signed by every required signer " + need);
            }
            case "TIME_LOCK" -> {
                if (custody.number("unlockAtMs") != number(c.spec("unlockAtMs"))) p.add("custody time lock differs from the request");
                if (c.nowMs() < number(c.spec("unlockAtMs"))) p.add("time lock has not expired");
            }
            case "CONDITION" -> {
                Attestation o = one(proof, "CONDITION_MET", "oracle", p);
                if (o != null) same(p, "condition", c.specText("conditionId"), o.text("conditionId"));
            }
            default -> p.add("release mode must be DUAL_SIGN, TIME_LOCK or CONDITION");
        }
        return p;
    }

    /** FR-09: the qualified verifier's presentation: every requested check run on the subject, with its audit trail. */
    static List<String> check(List<Attestation> proof, Context c) {
        List<String> p = new ArrayList<>();
        Attestation vp = one(proof, "VERIFIABLE_PRESENTATION", "verifier", p);
        if (vp == null) return p;
        sameParty(p, "verifier", c.provider(), vp.issuer());
        same(p, "subject", c.specText("subjectRef"), vp.text("subjectRef"));
        Object asked = c.spec("checks"), done = vp.claim("checks");
        if (!(asked instanceof List<?> a) || !(done instanceof List<?> d) || !d.containsAll(a)) p.add("checks done " + done + " do not cover " + asked);
        Object trail = vp.claim("auditTrail");
        if (!(trail instanceof List<?> t) || t.isEmpty()) p.add("no audit trail");
        if (!"VERIFIED".equals(vp.text("outcome")) && !"FAILED".equals(vp.text("outcome"))) p.add("outcome must be VERIFIED or FAILED");
        return p;
    }

    // ---- helpers ----

    static Attestation find(List<Attestation> proof, String type, String role) {
        for (Attestation a : proof) if (type.equals(a.type()) && role.equals(a.role())) return a;
        return null;
    }

    static Attestation one(List<Attestation> proof, String type, String role, List<String> problems) {
        Attestation a = find(proof, type, role);
        if (a == null) problems.add("a " + type + " attestation by " + role + ":* is required");
        return a;
    }

    static void same(List<String> p, String what, String want, String got) {
        if (want == null || !want.equals(got)) p.add(what + ": " + got + " is not " + want);
    }

    /** The awarded provider acting in another role (custodian:12 is provider:12): the same party id. */
    static void sameParty(List<String> p, String what, String provider, String issuer) {
        String want = provider == null ? null : provider.substring(provider.indexOf(':') + 1);
        String got = issuer == null ? null : issuer.substring(issuer.indexOf(':') + 1);
        if (want == null || !want.equals(got)) p.add(what + ": " + issuer + " is not the awarded " + provider);
    }

    static long number(Object v) {
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? 0 : Long.parseLong(v.toString()); } catch (NumberFormatException e) { return 0; }
    }
}
