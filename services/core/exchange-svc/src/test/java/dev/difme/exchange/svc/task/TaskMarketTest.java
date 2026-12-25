package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.exchange.rails.EscrowPort;
import dev.difme.exchange.rails.sim.SimEscrow;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** One test per property of specs/tla/TaskVerificationClearing.tla, plus the guards ADR-036 names. */
class TaskMarketTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String BUYER = "spiffe://difme.local/ns/agents/sa/buyer-agent";
    static final String P1 = "spiffe://difme.local/ns/partners/sa/provider-one";
    static final String P2 = "spiffe://difme.local/ns/partners/sa/provider-two";
    static final String KERNEL = "sha256:" + "ab".repeat(32);
    static final String ARTIFACT = "sha256:" + "cd".repeat(32);
    static final long FEE = 100_000, BOND = 20_000;

    final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    final Map<String, Long> balance = new HashMap<>();
    final Map<String, PublicKey> keys = new HashMap<>();
    final SimEscrow escrow = new SimEscrow();
    final List<TaskMarket.Transition> events = new ArrayList<>();
    final Map<String, TaskMarket.Hook> hooks = new HashMap<>();
    TaskMarket.Appraisal appraisal;
    /** The verifier challenge the tests record on each submission; an appraisal without a nonce of its own carries it. */
    static final String CHALLENGE = "WlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlo";

    static TaskMarket.Appraisal fresh(TaskMarket.Appraisal a) {
        return a == null || a.nonce() != null ? a : new TaskMarket.Appraisal(a.affirming(), a.receipt(), a.reason(), CHALLENGE);
    }
    KeyPair buyerKey;
    int mandate = 1;

    TaskMarketTest() throws Exception {
        buyerKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        keys.put(BUYER, buyerKey.getPublic());
        balance.put(BUYER, FEE);
        balance.put(P1, BOND);
        balance.put(P2, BOND);
        escrow.mirrorTo(new SimEscrow.Mirror() {
            public void hold(String h, String p, long a) { move(p, "escrow", a); }
            public void release(String h, String r, String p, long a) { move("escrow", p, a); }
            public void refund(String h, String r, String p, long a) { move("escrow", p, a); }
        });
    }

    void move(String from, String to, long a) {
        balance.merge(from, -a, Long::sum);
        balance.merge(to, a, Long::sum);
    }

    long total() { return balance.values().stream().mapToLong(Long::longValue).sum(); }

    TaskMarket market() { return market(escrow); }

    TaskMarket market(EscrowPort e) {
        TaskMarket m = new TaskMarket(e, keys::get, (r, eat) -> fresh(appraisal), hooks, p -> 80.0, now::get, 1_000);
        m.listen(new TaskMarket.Listener() {
            public void saved(TaskMarket.Snapshot s) {}

            public void transitioned(TaskMarket.Transition t) { events.add(t); }
        });
        return m;
    }

    static String uuid7(int n) { return String.format("0190a5e4-0000-7000-8000-%012d", n); }

    Map<String, Object> spec(int n, List<String> hookNames) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "difme.task.spec.v1");
        s.put("task_id", uuid7(n));
        s.put("buyer", BUYER);
        s.put("open_mandate_id", uuid7(900 + mandate));
        s.put("objective", "Port the parser to Rust; all public and sealed tests pass");
        s.put("verification", Map.of("tier", 2, "kernel_digest", KERNEL));
        s.put("audit", Map.of("translators_agreed", 2, "counterexamples_resolved", 0, "caveat", TaskSpecs.CAVEAT));
        s.put("max_fee_minor", FEE);
        s.put("collateral_bond_minor", BOND);
        s.put("currency", "INR");
        s.put("expires_at", now.get() / 1000 + 3600);
        if (hookNames != null) s.put("hooks", hookNames);
        return s;
    }

    static String sign(Map<String, Object> payload, PrivateKey k) throws Exception {
        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        String h = b.encodeToString("{\"alg\":\"EdDSA\",\"typ\":\"taskspec+jwt\"}".getBytes(StandardCharsets.UTF_8));
        String p = b.encodeToString(JSON.writeValueAsBytes(payload));
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(k);
        s.update((h + "." + p).getBytes(StandardCharsets.US_ASCII));
        return h + "." + p + "." + b.encodeToString(s.sign());
    }

    /** Opens, takes two sealed bids, awards; returns the task view. */
    TaskMarket.View awarded(TaskMarket m, int n, List<String> hookNames) throws Exception {
        TaskMarket.View v = m.open(sign(spec(n, hookNames), buyerKey.getPrivate()));
        m.commit(v.taskId(), P1, TaskMarket.commitment(90_000, BOND, "salt-one-0123456789"));
        m.commit(v.taskId(), P2, TaskMarket.commitment(60_000, BOND, "salt-two-0123456789"));
        now.addAndGet(1_001);
        m.reveal(v.taskId(), P1, 90_000, BOND, "salt-one-0123456789");
        m.reveal(v.taskId(), P2, 60_000, BOND, "salt-two-0123456789");
        return m.award(v.taskId());
    }

    TaskMarket.View submitted(TaskMarket m, int n, List<String> hookNames) throws Exception {
        TaskMarket.View v = awarded(m, n, hookNames);
        m.fund(v.taskId(), FEE, v.specDigest(), P2);
        TaskMarket.View s = m.submit(v.taskId(), P2, ARTIFACT, "oci://registry.difme.local/artifacts/x", "nonce-" + n + "-0123456789");
        if (s.state() == TaskMarket.State.SUBMITTED) m.challenged(s.taskId(), CHALLENGE);
        return s;
    }

    Map<String, Object> receipt(TaskMarket.View v, String verdict, Long metered) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", "difme.verification.receipt.v1");
        r.put("receipt_id", uuid7(5000 + events.size()));
        r.put("task_id", v.taskId());
        r.put("spec_digest", v.specDigest());
        r.put("kernel_digest", KERNEL);
        r.put("artifact_digest", ARTIFACT);
        r.put("verdict", verdict);
        if (metered != null) r.put("metered_minor", metered);
        if ("counterexample".equals(verdict)) r.put("counterexample_witness_digest", "w".repeat(43));
        return r;
    }

    @Test
    void sealedBidsAreAwardedOnPriceAndReputationAndTheDualLockHoldsBothLegs() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = awarded(m, 1, null);
        assertEquals(TaskMarket.State.OPEN, v.state());
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.fund(v.taskId(), FEE - 1, v.specDigest(), P2)).status, "budget drift");
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.fund(v.taskId(), FEE, "x".repeat(43), P2)).status, "spec drift");
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.fund(v.taskId(), FEE, v.specDigest(), P1)).status, "not the awarded provider");
        TaskMarket.View f = m.fund(v.taskId(), FEE, v.specDigest(), P2);
        assertEquals(403, assertThrows(TaskMarket.Refused.class, () -> m.submit(v.taskId(), P1, ARTIFACT, "oci://x", "nonce-p1-0123456789")).status,
                "only the funded provider submits");
        assertEquals(TaskMarket.State.FUNDED, f.state());
        assertEquals(FEE + BOND, balance.get("escrow"));
        assertEquals(0L, balance.get(BUYER));
        assertEquals(0L, balance.get(P2));
        assertEquals(f, m.fund(v.taskId(), FEE, v.specDigest(), P2), "a retried fund is answered, not held twice");
        assertEquals(FEE + BOND, balance.get("escrow"));
    }

    @Test
    void escrowConservationAndMeteredSettlementOnAnAffirmedReceipt() throws Exception {
        TaskMarket m = market();
        long before = total();
        TaskMarket.View v = submitted(m, 2, null);
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", 50_000L), "affirming");
        TaskMarket.View done = m.receipt(v.taskId(), "r.jws", "eat");
        assertEquals(TaskMarket.State.COMPLETED, done.state());
        assertEquals(50_000, done.paidMinor());
        assertEquals(50_000, done.refundedMinor());
        assertEquals(FEE - 50_000, balance.get(BUYER));
        assertEquals(BOND + 50_000, balance.get(P2), "paid the metered amount, bond back");
        assertEquals(0L, balance.get("escrow"));
        assertEquals(before, total(), "EscrowConservation");
        assertEquals(done, m.receipt(v.taskId(), "r.jws", "eat"), "the same receipt again is answered, nothing moves twice");
        assertEquals(List.of(TaskMarket.State.OPEN, TaskMarket.State.FUNDED, TaskMarket.State.SUBMITTED, TaskMarket.State.COMPLETED),
                events.stream().map(TaskMarket.Transition::to).toList());
    }

    /** The winner bid 60 000 under a ceiling of 100 000: that is the price, whatever a receipt meters above it. */
    @Test
    void theProviderIsPaidWhatItBidNotTheCeiling() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = submitted(m, 21, null);
        assertEquals(60_000L, v.feeMinor());
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", null), "affirming");
        TaskMarket.View done = m.receipt(v.taskId(), "r.jws", "eat");
        assertEquals(60_000, done.paidMinor());
        assertEquals(FEE - 60_000, done.refundedMinor());
        assertEquals(FEE - 60_000, balance.get(BUYER));
        assertEquals(0L, balance.get("escrow"));

        TaskMarket over = market();
        mandate++;
        balance.put(BUYER, FEE);
        balance.put(P2, BOND);
        TaskMarket.View w = submitted(over, 22, null);
        appraisal = new TaskMarket.Appraisal(true, receipt(w, "affirmed", 70_000L), "affirming");
        assertEquals(60_000, over.receipt(w.taskId(), "r2.jws", "eat").paidMinor(), "metered above the bid");
    }

    @Test
    void aFreeJobSettlesToo() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = m.open(sign(spec(23, null), buyerKey.getPrivate()));
        m.commit(v.taskId(), P2, TaskMarket.commitment(0, BOND, "salt-two-0123456789"));
        now.addAndGet(1_001);
        m.reveal(v.taskId(), P2, 0, BOND, "salt-two-0123456789");
        assertEquals(P2, m.award(v.taskId()).provider(), "the buyer learns whom to fund from the award");
        m.fund(v.taskId(), FEE, v.specDigest(), P2);
        TaskMarket.View s = m.submit(v.taskId(), P2, ARTIFACT, "oci://x", "nonce-23-0123456789");
        m.challenged(s.taskId(), CHALLENGE);
        appraisal = new TaskMarket.Appraisal(true, receipt(s, "affirmed", null), "affirming");
        TaskMarket.View done = m.receipt(v.taskId(), "r.jws", "eat");
        assertEquals(List.of(TaskMarket.State.COMPLETED, 0L, FEE), List.of(done.state(), done.paidMinor(), done.refundedMinor()));
        assertEquals(0L, balance.get("escrow"));
    }

    @Test
    void noSettlementWithoutAnAffirmedReceiptForThePinnedKernel() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = submitted(m, 3, null);
        appraisal = new TaskMarket.Appraisal(false, receipt(v, "affirmed", null), "EAT not affirming: measurement");
        assertEquals(403, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status);
        Map<String, Object> other = receipt(v, "affirmed", null);
        other.put("kernel_digest", "sha256:" + "ee".repeat(32));
        appraisal = new TaskMarket.Appraisal(true, other, "affirming");
        assertEquals(403, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status, "kernel digest not pinned");
        Map<String, Object> art = receipt(v, "affirmed", null);
        art.put("artifact_digest", "sha256:" + "00".repeat(32));
        appraisal = new TaskMarket.Appraisal(true, art, "affirming");
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status, "another artifact");
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", FEE + 1), "affirming");
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status, "metered over the ceiling");
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "inconclusive", null), "affirming");
        assertEquals(TaskMarket.State.SUBMITTED, m.receipt(v.taskId(), "r", "e").state());
        assertEquals(FEE + BOND, balance.get("escrow"), "nothing moved");
        TaskMarket none = new TaskMarket(escrow, keys::get, null, Map.of(), p -> 80, now::get, 1_000);
        mandate++;
        TaskMarket.View w = submitted(none, 4, null);
        assertTrue(assertThrows(TaskMarket.Refused.class, () -> none.receipt(w.taskId(), "r", "e")).getMessage().contains("no verifier"));
    }

    /** A receipt settles only if its EAT nonce is the challenge recorded for the current verifier run. */
    @Test
    void onlyTheCurrentChallengeSettles() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = awarded(m, 10, null);
        m.fund(v.taskId(), FEE, v.specDigest(), P2);
        m.submit(v.taskId(), P2, ARTIFACT, "oci://registry.difme.local/artifacts/x", "nonce-10-0123456789");
        assertEquals(List.of(v.taskId()), m.undispatched());
        TaskMarket.Job job = m.job(v.taskId());
        assertEquals("oci://registry.difme.local/artifacts/x", job.artifactUri());
        assertEquals(v.specDigest(), TaskMarket.b64(TaskMarket.sha256(new String(job.specJcs(), StandardCharsets.UTF_8))),
                "the node is sent the exact JCS bytes the spec digest names");
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", null), "affirming");
        assertTrue(assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).getMessage().contains("challenge"),
                "no run was challenged yet");
        String second = "c2Vjb25kLWNoYWxsZW5nZS1ub25jZS0wMTIzNDU2Nzg5";
        m.challenged(v.taskId(), CHALLENGE);
        m.challenged(v.taskId(), second);   // a new run supersedes the first
        assertFalse(m.dispatched(v.taskId(), CHALLENGE, "run-1"), "a run for the superseded challenge is not recorded");
        assertTrue(m.dispatched(v.taskId(), second, "run-2"));
        assertTrue(m.undispatched().isEmpty());
        assertNull(m.job(v.taskId()), "a repeated submission does not start a second run");
        assertEquals(403, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status, "the first run's receipt");
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", null), "affirming", second);
        assertEquals(TaskMarket.State.COMPLETED, m.receipt(v.taskId(), "r2", "e2").state());
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.challenged(v.taskId(), second)).status);
    }

    @Test
    void atomicSlashingOnACounterexample() throws Exception {
        hooks.put("reputation", (t, task) -> "settle".equals(t) ? "always vetoes settle" : null);   // a hook cannot stop a slash
        TaskMarket m = market();
        long before = total();
        TaskMarket.View v = submitted(m, 5, List.of("reputation"));
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "counterexample", null), "affirming");
        TaskMarket.View r = m.receipt(v.taskId(), "r", "e");
        assertEquals(TaskMarket.State.REJECTED, r.state());
        assertEquals(BOND, r.slashedMinor());
        assertEquals(FEE + BOND, balance.get(BUYER), "fee back and the bond to the buyer, together");
        assertEquals(0L, balance.get(P2));
        assertEquals(0L, balance.get("escrow"));
        assertEquals(before, total());
        assertTrue(r.hookVetoes().isEmpty(), "the slash never asked the hook");
    }

    @Test
    void expiryRefundsWhateverTheHooksSay() throws Exception {
        hooks.put("compliance", (t, task) -> "always");
        TaskMarket m = market();
        long before = total();
        TaskMarket.View v = awarded(m, 6, List.of("compliance"));
        m.fund(v.taskId(), FEE, v.specDigest(), P2);
        TaskMarket.View s = m.submit(v.taskId(), P2, ARTIFACT, "oci://x", "nonce-6-0123456789");
        assertEquals(TaskMarket.State.FUNDED, s.state(), "the hook vetoed the submission");
        assertEquals(List.of("compliance: always"), s.hookVetoes());
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.expire(v.taskId())).status, "not before expires_at");
        now.addAndGet(3_600_000);
        assertEquals(1, m.expireDue());
        TaskMarket.View e = m.view(v.taskId());
        assertEquals(TaskMarket.State.EXPIRED, e.state());
        assertEquals(FEE, balance.get(BUYER));
        assertEquals(BOND, balance.get(P2));
        assertEquals(0L, balance.get("escrow"));
        assertEquals(before, total());
        assertEquals(e, m.expire(v.taskId()), "idempotent");
    }

    @Test
    void aSettleVetoLeavesTheJobToTheExpiry() throws Exception {
        hooks.put("reputation", (t, task) -> "settle".equals(t) ? "provider under review" : null);
        TaskMarket m = market();
        TaskMarket.View v = submitted(m, 7, List.of("reputation"));
        appraisal = new TaskMarket.Appraisal(true, receipt(v, "affirmed", null), "affirming");
        TaskMarket.View r = m.receipt(v.taskId(), "r", "e");
        assertEquals(TaskMarket.State.SUBMITTED, r.state());
        assertEquals(List.of("reputation: provider under review"), r.hookVetoes());
        assertEquals("reputation: provider under review", events.get(events.size() - 1).hookVeto());
        now.addAndGet(3_600_000);
        assertEquals(TaskMarket.State.EXPIRED, m.expire(v.taskId()).state());
        assertEquals(FEE, balance.get(BUYER));
    }

    @Test
    void aNonceIsUsedOncePerOpenMandate() throws Exception {
        TaskMarket m = market();
        balance.merge(BUYER, FEE, Long::sum);
        balance.merge(P2, BOND, Long::sum);
        TaskMarket.View a = awarded(m, 8, null);
        m.fund(a.taskId(), FEE, a.specDigest(), P2);
        m.submit(a.taskId(), P2, ARTIFACT, "oci://a", "shared-nonce-0123456789");
        TaskMarket.View b = awarded(m, 9, null);   // a second sub-task of the same open mandate
        m.fund(b.taskId(), FEE, b.specDigest(), P2);
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.submit(b.taskId(), P2, ARTIFACT, "oci://b", "shared-nonce-0123456789")).status);
        assertEquals(TaskMarket.State.SUBMITTED, m.submit(b.taskId(), P2, ARTIFACT, "oci://b", "other-nonce-0123456789").state());
    }

    @Test
    void sealedBidRules() throws Exception {
        TaskMarket m = market();
        TaskMarket.View v = m.open(sign(spec(10, null), buyerKey.getPrivate()));
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.commit(v.taskId(), BUYER, TaskMarket.commitment(1, BOND, "s".repeat(16)))).status);
        m.commit(v.taskId(), P1, TaskMarket.commitment(FEE + 1, BOND, "salt-over-0123456789"));
        m.commit(v.taskId(), P2, TaskMarket.commitment(80_000, BOND - 1, "salt-short-0123456789"));
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.reveal(v.taskId(), P1, FEE + 1, BOND, "salt-over-0123456789")).status, "not before the window closes");
        now.addAndGet(1_001);
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.commit(v.taskId(), P1, TaskMarket.commitment(1, BOND, "s".repeat(16)))).status, "window closed");
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.reveal(v.taskId(), P1, 1, BOND, "salt-over-0123456789")).status, "reveal must match");
        m.reveal(v.taskId(), P1, FEE + 1, BOND, "salt-over-0123456789");
        m.reveal(v.taskId(), P2, 80_000, BOND - 1, "salt-short-0123456789");
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.award(v.taskId())).status, "over the ceiling or short of the bond never ranks");
    }

    @Test
    void theBuyersSignatureAndTheAuditAreRequired() throws Exception {
        TaskMarket m = market();
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.open(sign(spec(11, null), other.getPrivate()))).status);
        Map<String, Object> noAudit = spec(12, null);
        noAudit.remove("audit");
        assertTrue(assertThrows(TaskMarket.Refused.class, () -> m.open(sign(noAudit, buyerKey.getPrivate()))).getMessage().contains("audit"));
        Map<String, Object> oneTranslator = spec(13, null);
        oneTranslator.put("audit", Map.of("translators_agreed", 1, "caveat", TaskSpecs.CAVEAT));
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.open(sign(oneTranslator, buyerKey.getPrivate()))).status);
        Map<String, Object> unknownHook = spec(14, List.of("reputation"));
        assertEquals(422, assertThrows(TaskMarket.Refused.class, () -> m.open(sign(unknownHook, buyerKey.getPrivate()))).status, "a hook not offered here");
        Map<String, Object> badProblem = spec(16, null);
        badProblem.put("verification", Map.of("tier", 1, "kernel_digest", KERNEL, "problem_digest", "sha256:" + "ab".repeat(32)));
        assertTrue(assertThrows(TaskMarket.Refused.class, () -> m.open(sign(badProblem, buyerKey.getPrivate()))).getMessage().contains("problem_digest"),
                "problem_digest is base64url SHA-256, as spec digests are");
        Map<String, Object> pinnedProblem = spec(17, null);
        pinnedProblem.put("verification", Map.of("tier", 1, "kernel_digest", KERNEL, "problem_digest", "A".repeat(43)));
        assertNotNull(m.open(sign(pinnedProblem, buyerKey.getPrivate())));
        Map<String, Object> s = spec(15, null);
        TaskMarket.View v = m.open(sign(s, buyerKey.getPrivate()));
        assertEquals(v, m.open(sign(s, buyerKey.getPrivate())), "the same spec again is the same task");
        s.put("objective", "changed");
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.open(sign(s, buyerKey.getPrivate()))).status);
        assertNull(v.provider());
    }

    @Test
    void aBondThatCannotBeHeldVoidsTheFeeHold() throws Exception {
        SimEscrow inner = escrow;
        RuntimeException[] why = {new java.io.UncheckedIOException(new java.io.IOException("escrow away"))};
        EscrowPort failing = new EscrowPort() {
            public Hold hold(String id, String payer, long a) {
                if (id.contains("-bond") && why[0] != null) throw why[0];
                return inner.hold(id, payer, a);
            }
            public Hold release(String h, String r, String p, long a) { return inner.release(h, r, p, a); }
            public Hold refund(String h) { return inner.refund(h); }
            public Hold refund(String h, String r, long a) { return inner.refund(h, r, a); }
            public Hold get(String h) { return inner.get(h); }
        };
        TaskMarket m = market(failing);
        long before = total();
        TaskMarket.View v = awarded(m, 16, null);
        assertThrows(java.io.UncheckedIOException.class, () -> m.fund(v.taskId(), FEE, v.specDigest(), P2), "an outage is not a refusal");
        assertEquals(FEE, balance.get(BUYER));
        why[0] = new IllegalStateException("provider has no funds");
        assertEquals(409, assertThrows(TaskMarket.Refused.class, () -> m.fund(v.taskId(), FEE, v.specDigest(), P2)).status);
        assertEquals(TaskMarket.State.OPEN, m.view(v.taskId()).state());
        assertEquals(FEE, balance.get(BUYER), "both legs or neither");
        assertEquals(0L, balance.getOrDefault("escrow", 0L));
        assertEquals(before, total());
        why[0] = null;
        m.fund(v.taskId(), FEE, v.specDigest(), P2);
        assertEquals(0L, balance.get(BUYER), "funded for real, not by the hold that was refunded");
        assertEquals(FEE + BOND, balance.get("escrow"));
    }

    @Test
    void awardTellsIntegrityOnceAndNeverDependsOnIt() throws Exception {
        TaskMarket m = market();
        List<Integrity.Award> seen = new java.util.ArrayList<>();
        m.watchAwards((a, c) -> {
            seen.add(a);
            assertEquals(1, c.providerAwards24h());
            throw new IllegalStateException("Tazama down");
        }, "difme.local");
        TaskMarket.View v = awarded(m, 71, null);
        assertEquals(P2, seen.get(0).winner(), "the lower fee wins");
        assertEquals(List.of(P1, P2), seen.get(0).bidders());
        m.award(v.taskId());
        assertEquals(1, seen.size(), "a repeated award is not re-sent");
        assertEquals(TaskMarket.State.FUNDED, m.fund(v.taskId(), FEE, v.specDigest(), P2).state(), "the award stood although the port failed");
    }
}
