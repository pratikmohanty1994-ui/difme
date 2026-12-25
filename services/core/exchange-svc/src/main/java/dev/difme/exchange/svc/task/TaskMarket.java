package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.Canonical;
import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.rails.EscrowPort;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToDoubleFunction;
import org.jboss.logging.Logger;

/**
 * The TaskSpec job machine (ADR-036, api/openapi/taskspec.openapi.yaml), specified by
 * specs/tla/TaskVerificationClearing.tla: {@code OPEN → FUNDED → SUBMITTED → COMPLETED | REJECTED | EXPIRED}.
 *
 * <ul>
 *   <li>Open: a TaskSpec ({@code difme.task.spec.v1}) signed by the buyer's registered key, with the spec compiler's
 *       audit (at least two translators agreed, ADR-038). Its spec digest is the base64url SHA-256 of its JCS form.
 *   <li>Sealed bids: a provider commits {@code b64u(SHA-256(JCS{bond_minor, fee_minor, salt}))} while the bid window
 *       is open and reveals after it; the award ranks the revealed bids with the kernel's {@link BidBook} (fee against
 *       the buyer's ceiling, the provider's reputation). A bid over the ceiling, or with less bond than the TaskSpec
 *       asks, never ranks.
 *   <li>Fund: the buyer names the budget, spec digest and provider it expects; any drift is refused. Dual lock: the
 *       buyer's {@code max_fee_minor} and the provider's {@code collateral_bond_minor} are held together, or neither
 *       is (a failed second hold voids the first).
 *   <li>Submit: the awarded provider's artifact digest with an explicit nonce; a nonce is used once per open mandate,
 *       so one mandate fans out sub-tasks that settle in any order without replay. Hooks may veto.
 *   <li>Receipt: only one the {@link ReceiptCheck} finds signed by a verifier node whose EAT appraises as affirming,
 *       naming this task, its spec digest, the kernel digest the TaskSpec pins and the submitted artifact
 *       (NoSettlementWithoutAffirmedReceipt), and whose EAT nonce is the verifier challenge recorded for the current
 *       run ({@link #challenged}), so a receipt from an earlier run or another task cannot settle this one. Affirmed: hooks may veto; else the provider is paid the fee it bid, or the
 *       metered amount when the receipt states a lower one; the rest goes back and the bond returns (COMPLETED). Counterexample: the buyer's fee
 *       comes back and the bond is forfeited to the buyer in the same step, never hookable (REJECTED,
 *       AtomicSlashingOnCounterexample). Inconclusive: nothing moves.
 *   <li>Expiry: after {@code expires_at} anyone may end a job that is not over; both legs go back to their owners.
 *       No hook is consulted (NonHookableExpiryLiveness).
 * </ul>
 * Money is only moved between the two holds and their owners (EscrowConservation): {@code paid + refunded =
 * max_fee} and the bond goes either back to the provider or to the buyer, whole.
 */
public final class TaskMarket {
    public enum State { OPEN, FUNDED, SUBMITTED, COMPLETED, REJECTED, EXPIRED }

    static final String UUID7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    static final String SPIFFE = "spiffe://[a-z0-9.-]+/ns/[a-z0-9-]+/sa/[a-z0-9-]+";
    static final String DIGEST = "sha256:[0-9a-f]{64}";
    static final String SHA256 = "[A-Za-z0-9_-]{43}";
    static final Set<String> HOOKS = Set.of("reputation", "compliance");

    /** A refusal with the HTTP status the API answers with. */
    public static final class Refused extends RuntimeException {
        public final int status;

        public Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** A hook the TaskSpec names (reputation, compliance): a veto reason, or null. Asked on submit and settle only. */
    public interface Hook {
        String veto(String transition, View task);
    }

    /** Checks a receipt's signature (the verifier node's key) and appraises the node's EAT (ADR-036 §5, ADR-037). */
    public interface ReceiptCheck {
        Appraisal appraise(String receiptJws, String eat);

        /** Until the verifier and its appraisal are wired: every receipt is refused, so nothing can settle. */
        ReceiptCheck NONE = (r, e) -> new Appraisal(false, Map.of(), "no verifier is configured");
    }

    /** @param receipt the receipt's payload (difme.verification.receipt.v1), trusted only when {@code affirming} */
    public record Appraisal(boolean affirming, Map<String, Object> receipt, String reason, String nonce) {
        public Appraisal(boolean affirming, Map<String, Object> receipt, String reason) { this(affirming, receipt, reason, null); }
    }

    /** What the verifier node is sent for a submission: the TaskSpec's JCS bytes, the artifact and where to fetch it. */
    public record Job(String taskId, byte[] specJcs, String artifactDigest, String artifactUri) {}

    /** Every change is saved; every state change is also a {@code tasks.events.v1} TaskTransitioned event. */
    public interface Listener {
        void saved(Snapshot s);

        void transitioned(Transition t);

        /** Every receipt presented for an existing task, whatever became of it (validation registry). */
        default void validated(Registries.Validation v) {}

        Listener NONE = new Listener() {
            public void saved(Snapshot s) {}

            public void transitioned(Transition t) {}
        };
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Transition(String taskId, State from, State to, String buyer, String provider, long paidMinor, long slashedMinor,
                             String receiptId, String hookVeto, long atMs) {}

    /** {@code provider} is the awarded one from the award on, and {@code feeMinor} the fee it bid (null before the award).
     * {@code slashPaidOut}: whether the slashed bond has reached the buyer's account; null when nothing was slashed. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record View(String taskId, State state, String specDigest, String provider, Long feeMinor, long maxFeeMinor, long collateralBondMinor,
                       long paidMinor, long refundedMinor, long slashedMinor, Boolean slashPaidOut, long expiresAt, String receiptId, List<String> hookVetoes) {}

    /**
     * A task as one party sees it listed: {@code bids} is how many were committed, {@code bid} the party's own (or null).
     * {@code changedAtMs}: when the state last changed.
     */
    public record Entry(View view, String buyer, long bidsCloseAtMs, String awarded, int bids, Bid bid, long changedAtMs) {}

    public record Bid(String provider, String commitment, Long feeMinor, Long bondMinor) {}

    /** A task's whole state (StateStore), read back at start. */
    public record Snapshot(String taskId, Map<String, Object> spec, String specDigest, long openedAtMs, long bidsCloseAtMs, State state,
                           List<Bid> bids, String awarded, String provider, String artifactDigest, String nonce, long paidMinor,
                           long refundedMinor, long slashedMinor, String receiptId, List<String> hookVetoes, String artifactUri,
                           String challenge, String verificationId, Long changedAtMs, Integer fundings) {
        /** The escrow holds that belong to the task now. */
        public List<String> holds() { return List.of(TaskMarket.hold(taskId, "fee", fundings), TaskMarket.hold(taskId, "bond", fundings)); }
    }

    /** Each attempt to fund has holds of its own: one that was refunded holds nothing, however often it is asked for again. */
    private static String hold(String task, String leg, Integer fundings) {
        return "task-" + task + "-" + leg + (fundings == null || fundings == 0 ? "" : "-" + (fundings + 1));
    }

    private static final class Task {
        final String id;
        final Map<String, Object> spec;
        final String digest, buyer, mandate, currency, kernel;
        final long maxFee, bond, expiresAt, openedAtMs, bidsCloseAtMs;
        final List<String> hooks;
        final List<Bid> bids = new ArrayList<>();
        State state = State.OPEN;
        String awarded, provider, artifact, artifactUri, nonce, receiptId;
        /** The verifier's challenge nonce (base64url) for the current run, and that run's verification id. */
        String challenge, verification;
        long paid, refunded, slashed, changedAtMs;
        /** Attempts to fund that failed. */
        int fundings;
        final List<String> vetoes = new ArrayList<>();

        @SuppressWarnings("unchecked")
        Task(Map<String, Object> spec, String digest, long openedAtMs, long bidsCloseAtMs) {
            this.spec = spec;
            this.digest = digest;
            this.id = (String) spec.get("task_id");
            this.buyer = (String) spec.get("buyer");
            this.mandate = (String) spec.get("open_mandate_id");
            this.currency = (String) spec.get("currency");
            this.kernel = (String) ((Map<String, Object>) spec.get("verification")).get("kernel_digest");
            this.maxFee = ((Number) spec.get("max_fee_minor")).longValue();
            this.bond = ((Number) spec.get("collateral_bond_minor")).longValue();
            this.expiresAt = ((Number) spec.get("expires_at")).longValue();
            this.hooks = spec.get("hooks") instanceof List<?> l ? (List<String>) l : List.of();
            this.openedAtMs = openedAtMs;
            this.changedAtMs = openedAtMs;
            this.bidsCloseAtMs = bidsCloseAtMs;
        }

        String feeHold() { return hold(id, "fee", fundings); }

        String bondHold() { return hold(id, "bond", fundings); }
    }

    private static final Logger LOG = Logger.getLogger(TaskMarket.class);
    private static final Weights WEIGHTS = new Weights(0.6, 0.4, 0.0);

    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    /** open mandate id + nonce: a submission nonce is used once per mandate, whichever sub-task used it. */
    private final Set<String> nonces = ConcurrentHashMap.newKeySet();
    private final Set<String> receipts = ConcurrentHashMap.newKeySet();
    private final EscrowPort escrow;
    private final Function<String, PublicKey> keys;
    private final ReceiptCheck receiptCheck;
    private final Map<String, Hook> hooks;
    private final ToDoubleFunction<String> reputation;
    private final LongSupplier clock;
    private final long bidWindowMs;
    private volatile Listener listener = Listener.NONE;
    private volatile Integrity.Port integrity = Integrity.Port.NONE;
    private volatile String marketDomain;
    private volatile java.util.function.Predicate<String> settled = move -> true;

    /**
     * @param keys        registered keys by name; the buyer's under its SPIFFE ID
     * @param hooks       the hook implementations by name (reputation, compliance); a TaskSpec naming one absent here is refused
     * @param reputation  a provider's reputation in [0, 100] (identity and reputation registries)
     * @param bidWindowMs how long commitments are taken after the task opens
     */
    public TaskMarket(EscrowPort escrow, Function<String, PublicKey> keys, ReceiptCheck receiptCheck, Map<String, Hook> hooks,
                      ToDoubleFunction<String> reputation, LongSupplier clock, long bidWindowMs) {
        this.escrow = escrow;
        this.keys = keys;
        this.receiptCheck = receiptCheck == null ? ReceiptCheck.NONE : receiptCheck;
        this.hooks = Map.copyOf(hooks);
        this.reputation = reputation;
        this.clock = clock;
        this.bidWindowMs = bidWindowMs;
    }

    /** Tells whether an escrow movement is in the books of those who keep the money (they are written after the decision). */
    public void settledBy(java.util.function.Predicate<String> books) { this.settled = books; }

    public void listen(Listener l) { this.listener = l == null ? Listener.NONE : l; }

    /**
     * Agent integrity (ADR-037 §1): {@code p} is told of every award with its {@link Integrity.Context}; it never
     * affects the award. {@code marketDomain} is the market's own SPIFFE trust domain.
     */
    public void watchAwards(Integrity.Port p, String marketDomain) {
        this.marketDomain = marketDomain;
        this.integrity = p == null ? Integrity.Port.NONE : p;
    }

    // ---- open ------------------------------------------------------------------------------------------------------

    /** Opens a job from the buyer-signed TaskSpec. */
    public View open(String jws) {
        Map<String, Object> spec = TaskSpecs.verified(jws, keys);
        TaskSpecs.check(spec, clock.getAsLong() / 1000);
        for (Object h : spec.get("hooks") instanceof List<?> l ? l : List.of())
            if (!hooks.containsKey(String.valueOf(h))) throw new Refused(422, "hooks: " + h + " is not available here");
        String digest = b64(sha256(Canonical.json(spec)));
        long now = clock.getAsLong();
        Task t = new Task(spec, digest, now, now + bidWindowMs);
        Task prior = tasks.putIfAbsent(t.id, t);
        if (prior != null) {
            if (prior.digest.equals(digest)) return view(prior);
            throw new Refused(409, "task " + t.id + " already exists with another spec");
        }
        synchronized (t) {
            save(t);
            listener.transitioned(new Transition(t.id, null, State.OPEN, t.buyer, null, 0, 0, null, null, now));
            return view(t);
        }
    }

    // ---- sealed bids -----------------------------------------------------------------------------------------------

    public View commit(String id, String provider, String commitment) {
        Task t = task(id);
        if (provider == null || !provider.matches(SPIFFE)) throw new Refused(422, "provider: a SPIFFE ID");
        if (commitment == null || !commitment.matches(SHA256)) throw new Refused(422, "commitment: base64url SHA-256");
        if (provider.equals(t.buyer)) throw new Refused(422, "the buyer cannot bid on its own task");
        synchronized (t) {
            if (t.state != State.OPEN || clock.getAsLong() >= t.bidsCloseAtMs) throw new Refused(409, "the bid window is closed");
            t.bids.removeIf(b -> b.provider().equals(provider));   // a provider's latest commitment stands
            t.bids.add(new Bid(provider, commitment, null, null));
            save(t);
            return view(t);
        }
    }

    /** After the window: the bid behind a commitment. A reveal that does not match the commitment is refused. */
    public View reveal(String id, String provider, long feeMinor, long bondMinor, String salt) {
        Task t = task(id);
        if (salt == null || salt.length() < 16 || salt.length() > 64) throw new Refused(422, "salt: 16 to 64 characters");
        synchronized (t) {
            if (t.state != State.OPEN || t.awarded != null) throw new Refused(409, "the task is no longer taking reveals");
            if (clock.getAsLong() < t.bidsCloseAtMs) throw new Refused(409, "bids are revealed after the window closes");
            int i = indexOf(t, provider);
            if (i < 0) throw new Refused(404, "no commitment from " + provider);
            Map<String, Object> opened = new LinkedHashMap<>();
            opened.put("bond_minor", bondMinor);
            opened.put("fee_minor", feeMinor);
            opened.put("salt", salt);
            if (!MessageDigest.isEqual(b64(sha256(Canonical.json(opened))).getBytes(StandardCharsets.US_ASCII),
                    t.bids.get(i).commitment().getBytes(StandardCharsets.US_ASCII)))
                throw new Refused(422, "the reveal does not match the commitment");
            t.bids.set(i, new Bid(provider, t.bids.get(i).commitment(), feeMinor, bondMinor));
            save(t);
            return view(t);
        }
    }

    /** Ranks the revealed bids (kernel BidBook); the best one is awarded. Bids over the ceiling or short of the bond never rank. */
    public View award(String id) {
        Task t = task(id);
        Integrity.Award award;
        View result;
        synchronized (t) {
            if (t.state != State.OPEN) throw new Refused(409, "task is " + t.state);
            if (t.awarded != null) return view(t);
            if (clock.getAsLong() < t.bidsCloseAtMs) throw new Refused(409, "the bid window is still open");
            List<Bid> valid = t.bids.stream().filter(b -> b.feeMinor() != null && b.feeMinor() >= 0 && b.feeMinor() <= t.maxFee
                    && b.bondMinor() >= t.bond).toList();
            if (valid.isEmpty()) throw new Refused(409, "no revealed bid within the ceiling and the bond");
            BidBook book = new BidBook(valid.size());
            for (int i = 0; i < valid.size(); i++)
                book.add(i, valid.get(i).feeMinor(), Math.max(0, Math.min(100, reputation.applyAsDouble(valid.get(i).provider()))), 0);
            book.rank(t.maxFee, WEIGHTS, 1);
            Bid won = valid.get(book.node(book.atRank(0)));
            t.awarded = won.provider();
            save(t);
            award = new Integrity.Award(t.id, t.buyer, won.provider(), won.feeMinor(), t.currency,
                    t.bids.stream().map(Bid::provider).toList(), t.bidsCloseAtMs);
            result = view(t);
        }
        // Outside the task's lock: the context reads every task under its own lock, one at a time.
        Integrity.Port p = integrity;
        if (p != Integrity.Port.NONE) {
            try {
                p.awarded(award, Integrity.context(award, facts(), marketDomain));
            } catch (RuntimeException e) {
                LOG.warnf("tasks: integrity context for %s not sent: %s", id, e.toString());
            }
        }
        return result;
    }

    /** What the market knows about each task, each read under its own lock. */
    private List<Integrity.Fact> facts() {
        List<Integrity.Fact> out = new ArrayList<>(tasks.size());
        for (Task x : tasks.values()) {
            synchronized (x) {
                out.add(new Integrity.Fact(x.buyer, x.awarded, x.bidsCloseAtMs, x.provider, x.state));
            }
        }
        return out;
    }

    // ---- fund (dual lock) ------------------------------------------------------------------------------------------

    public View fund(String id, long expectedMaxFee, String expectedSpecDigest, String provider) {
        Task t = task(id);
        synchronized (t) {
            if (t.state == State.FUNDED && t.provider.equals(provider) && expectedMaxFee == t.maxFee && t.digest.equals(expectedSpecDigest)) return view(t);
            if (t.state != State.OPEN) throw new Refused(409, "task is " + t.state);
            if (expectedMaxFee != t.maxFee || !t.digest.equals(expectedSpecDigest))
                throw new Refused(409, "the terms drifted from what the buyer expects (max_fee_minor " + t.maxFee + ", spec digest " + t.digest + ")");
            if (t.awarded == null || !t.awarded.equals(provider)) throw new Refused(409, "provider: not the awarded provider");
            if (clock.getAsLong() / 1000 >= t.expiresAt) throw new Refused(409, "the task has expired");
            escrow.hold(t.feeHold(), t.buyer, t.maxFee);
            try {
                if (t.bond > 0) escrow.hold(t.bondHold(), provider, t.bond);
            } catch (RuntimeException e) {
                escrow.refund(t.feeHold());   // both legs or neither
                try {
                    escrow.refund(t.bondHold());
                } catch (IllegalArgumentException neverHeld) {
                    // the usual case
                }
                t.fundings++;
                save(t);
                if (e instanceof IllegalStateException) throw new Refused(409, "the provider's bond could not be held: " + e.getMessage());
                throw e;   // the escrow is away or broken: not the provider's doing
            }
            t.provider = provider;
            move(t, State.FUNDED, null, null);
            return view(t);
        }
    }

    // ---- submit ----------------------------------------------------------------------------------------------------

    public View submit(String id, String provider, String artifactDigest, String artifactUri, String nonce) {
        Task t = task(id);
        if (artifactDigest == null || !artifactDigest.matches(DIGEST)) throw new Refused(422, "artifact_digest: sha256:<64 hex>");
        if (artifactUri == null || artifactUri.isBlank() || artifactUri.length() > 2048) throw new Refused(422, "artifact_uri required");
        if (nonce == null || nonce.length() < 16 || nonce.length() > 64) throw new Refused(422, "nonce: 16 to 64 characters");
        synchronized (t) {
            if (t.state == State.SUBMITTED && artifactDigest.equals(t.artifact) && nonce.equals(t.nonce)) return view(t);
            if (t.state != State.FUNDED) throw new Refused(409, "task is " + t.state);
            if (!t.provider.equals(provider)) throw new Refused(403, "only the funded provider submits");
            if (clock.getAsLong() / 1000 >= t.expiresAt) throw new Refused(409, "the task has expired");
            String veto = veto(t, "submit");
            if (veto != null) return view(t);
            if (!nonces.add(t.mandate + "|" + nonce)) throw new Refused(409, "nonce already used under this open mandate");
            t.artifact = artifactDigest;
            t.artifactUri = artifactUri;
            t.nonce = nonce;
            move(t, State.SUBMITTED, null, null);
            return view(t);
        }
    }

    // ---- dispatch to the verifier node ------------------------------------------------------------------------------

    /** Submitted tasks no verifier run has accepted yet (the dispatcher's sweep). */
    public List<String> undispatched() {
        List<String> ids = new ArrayList<>();
        for (Task t : tasks.values()) {
            synchronized (t) {
                if (t.state == State.SUBMITTED && t.verification == null) ids.add(t.id);
            }
        }
        return ids;
    }

    /** The verifier job for a submitted task; null when a run the node accepted is already under way. */
    public Job job(String id) {
        Task t = task(id);
        synchronized (t) {
            if (t.state != State.SUBMITTED) throw new Refused(409, "task is " + t.state);
            if (t.verification != null) return null;
            return new Job(t.id, Canonical.json(t.spec).getBytes(StandardCharsets.UTF_8), t.artifact, t.artifactUri);
        }
    }

    /**
     * Records the verifier's challenge nonce (base64url) for a new run on a submitted task, before the run is asked
     * for; a receipt then settles only if its EAT carries this nonce. A new challenge supersedes the last.
     */
    public void challenged(String id, String nonce) {
        if (nonce == null || !nonce.matches("[A-Za-z0-9_-]{22,128}")) throw new Refused(422, "challenge nonce: base64url, 16 to 96 bytes");
        Task t = task(id);
        synchronized (t) {
            if (t.state != State.SUBMITTED) throw new Refused(409, "task is " + t.state);
            t.challenge = nonce;
            t.verification = null;
            save(t);
        }
    }

    /** The verifier accepted the run for this challenge. A run for a superseded challenge is not recorded. */
    public boolean dispatched(String id, String nonce, String verificationId) {
        Task t = task(id);
        synchronized (t) {
            if (t.state != State.SUBMITTED || !nonce.equals(t.challenge)) return false;
            t.verification = verificationId;
            save(t);
            return true;
        }
    }

    // ---- receipt: settle or slash ----------------------------------------------------------------------------------

    /**
     * A verifier receipt for the task. Whatever becomes of it is reported to {@link Listener#validated} (validation
     * registry), decided under the task's lock: {@code accepted} (it settled or slashed the job), {@code replayed} (the
     * receipt that already did), {@code vetoed} (affirmed, but a settle hook said no), {@code held} (inconclusive) or
     * {@code refused}.
     */
    public View receipt(String id, String receiptJws, String eat) {
        Task t = task(id);
        Appraisal a = receiptCheck.appraise(receiptJws, eat);
        Map<String, Object> r = a == null || a.receipt() == null ? Map.of() : a.receipt();
        String hash = receiptJws == null ? null : b64(sha256(receiptJws));
        synchronized (t) {
            String outcome = "refused", reason = null;
            try {
                outcome = clear(t, a, r);
                return view(t);
            } catch (Refused e) {
                reason = e.getMessage();
                throw e;
            } finally {
                listener.validated(new Registries.Validation(t.id, hash, str(r, "receipt_id"), str(r, "verdict"),
                        a != null && a.affirming(), outcome, reason, clock.getAsLong()));
            }
        }
    }

    /** Settles, slashes or holds the job on an appraised receipt; the caller holds the task's lock. Returns the outcome. */
    private String clear(Task t, Appraisal a, Map<String, Object> r) {
        if (a == null || !a.affirming()) throw new Refused(403, "receipt refused: " + (a == null ? "no appraisal" : a.reason()));
        String rid = str(r, "receipt_id");
        if (rid != null && rid.equals(t.receiptId)) return "replayed";
        if (t.state != State.SUBMITTED) throw new Refused(409, "task is " + t.state);
        if (t.challenge == null || !t.challenge.equals(a.nonce()))
            throw new Refused(403, "the receipt's EAT nonce is not the verifier challenge issued for this submission");
        if (!"difme.verification.receipt.v1".equals(r.get("type"))) throw new Refused(422, "not a difme.verification.receipt.v1");
        if (rid == null || !rid.matches(UUID7)) throw new Refused(422, "receipt_id: a UUIDv7");
        if (!t.id.equals(r.get("task_id"))) throw new Refused(422, "the receipt is for another task");
        if (!t.digest.equals(r.get("spec_digest"))) throw new Refused(422, "the receipt names another spec digest");
        if (!t.kernel.equals(r.get("kernel_digest"))) throw new Refused(403, "the receipt's kernel digest is not the one the TaskSpec pins");
        if (!t.artifact.equals(r.get("artifact_digest"))) throw new Refused(422, "the receipt is for another artifact");
        String verdict = str(r, "verdict");
        switch (verdict == null ? "" : verdict) {
            case "affirmed" -> {
                long bid = agreedFee(t), metered = r.get("metered_minor") instanceof Number n ? n.longValue() : bid;
                if (metered < 0 || metered > t.maxFee) throw new Refused(422, "metered_minor must be within 0.." + t.maxFee);
                if (veto(t, "settle") != null) return "vetoed";
                if (!receipts.add(rid)) throw new Refused(409, "receipt already used");
                long pay = Math.min(metered, bid);   // never more than the provider bid
                if (pay > 0) escrow.release(t.feeHold(), "metered", t.provider, pay);
                if (t.maxFee > pay) escrow.refund(t.feeHold(), "unspent", t.maxFee - pay);
                if (t.bond > 0) escrow.refund(t.bondHold());   // the bond goes back to the provider
                t.paid = pay;
                t.refunded = t.maxFee - pay;
                t.receiptId = rid;
                move(t, State.COMPLETED, rid, null);
                return "accepted";
            }
            case "counterexample" -> {
                if (!(r.get("counterexample_witness_digest") instanceof String w) || !w.matches(SHA256))
                    throw new Refused(422, "a counterexample needs counterexample_witness_digest");
                if (!receipts.add(rid)) throw new Refused(409, "receipt already used");
                slash(t);
                t.receiptId = rid;
                move(t, State.REJECTED, rid, null);
                return "accepted";
            }
            case "inconclusive" -> {
                return "held";   // nothing moves; a later receipt or the expiry ends the job
            }
            default -> throw new Refused(422, "verdict: affirmed, counterexample or inconclusive");
        }
    }

    /** The buyer's fee back and the bond to the buyer, together (AtomicSlashingOnCounterexample). Never hookable. */
    private void slash(Task t) {
        escrow.refund(t.feeHold());
        if (t.bond > 0) escrow.release(t.bondHold(), "slash", t.buyer, t.bond);
        t.refunded = t.maxFee;
        t.slashed = t.bond;
    }

    // ---- expiry ----------------------------------------------------------------------------------------------------

    /** After expires_at: both legs go back. No hook is asked (NonHookableExpiryLiveness). */
    public View expire(String id) {
        Task t = task(id);
        synchronized (t) {
            if (t.state == State.EXPIRED) return view(t);
            if (t.state == State.COMPLETED || t.state == State.REJECTED) throw new Refused(409, "task is " + t.state);
            if (clock.getAsLong() / 1000 < t.expiresAt) throw new Refused(409, "the task expires at " + t.expiresAt);
            if (t.state != State.OPEN) {
                escrow.refund(t.feeHold());
                if (t.bond > 0) escrow.refund(t.bondHold());
                t.refunded = t.maxFee;
            }
            move(t, State.EXPIRED, null, null);
            return view(t);
        }
    }

    /** The expiry timer: ends every job past its expiry. Returns how many. */
    public int expireDue() {
        long now = clock.getAsLong() / 1000;
        int n = 0;
        for (Task t : tasks.values()) {
            if (now >= t.expiresAt && (t.state == State.OPEN || t.state == State.FUNDED || t.state == State.SUBMITTED)) {
                expire(t.id);
                n++;
            }
        }
        return n;
    }

    // ---- reads and restore -----------------------------------------------------------------------------------------

    public View view(String id) { return view(task(id)); }

    /** A task as {@code party} (a SPIFFE ID) sees it. */
    public Entry entry(String id, String party) { return entry(task(id), party); }

    /** Every task as {@code party} sees it, each read under its own lock. */
    public List<Entry> entries(String party) { return tasks.values().stream().map(t -> entry(t, party)).toList(); }

    private Entry entry(Task t, String party) {
        synchronized (t) {
            int i = indexOf(t, party);
            return new Entry(view(t), t.buyer, t.bidsCloseAtMs, t.awarded, t.bids.size(), i < 0 ? null : t.bids.get(i), t.changedAtMs);
        }
    }

    public Map<String, Object> spec(String id) { return task(id).spec; }

    public void restore(Snapshot s) {
        Task t = new Task(s.spec(), s.specDigest(), s.openedAtMs(), s.bidsCloseAtMs());
        t.state = s.state();
        if (s.bids() != null) t.bids.addAll(s.bids());
        t.awarded = s.awarded();
        t.provider = s.provider();
        t.artifact = s.artifactDigest();
        t.artifactUri = s.artifactUri();
        t.challenge = s.challenge();
        t.verification = s.verificationId();
        t.nonce = s.nonce();
        t.paid = s.paidMinor();
        t.refunded = s.refundedMinor();
        t.slashed = s.slashedMinor();
        t.receiptId = s.receiptId();
        if (s.changedAtMs() != null) t.changedAtMs = s.changedAtMs();   // absent in tasks stored before 2026-12-24
        if (s.fundings() != null) t.fundings = s.fundings();
        if (s.hookVetoes() != null) t.vetoes.addAll(s.hookVetoes());
        tasks.put(t.id, t);
        if (t.nonce != null) nonces.add(t.mandate + "|" + t.nonce);
        if (t.receiptId != null) receipts.add(t.receiptId);
    }

    private String veto(Task t, String transition) {
        for (String h : t.hooks) {
            String why = hooks.get(h).veto(transition, view(t));
            if (why != null) {
                String v = h + ": " + why;
                if (!t.vetoes.contains(v)) t.vetoes.add(v);
                save(t);
                listener.transitioned(new Transition(t.id, t.state, t.state, t.buyer, t.provider, t.paid, t.slashed, null, v, clock.getAsLong()));
                return v;
            }
        }
        return null;
    }

    private void move(Task t, State to, String receiptId, String veto) {
        State from = t.state;
        t.state = to;
        t.changedAtMs = clock.getAsLong();
        save(t);
        listener.transitioned(new Transition(t.id, from, to, t.buyer, t.provider, t.paid, t.slashed, receiptId, veto, clock.getAsLong()));
    }

    private void save(Task t) {
        listener.saved(new Snapshot(t.id, t.spec, t.digest, t.openedAtMs, t.bidsCloseAtMs, t.state, List.copyOf(t.bids), t.awarded, t.provider,
                t.artifact, t.nonce, t.paid, t.refunded, t.slashed, t.receiptId, List.copyOf(t.vetoes), t.artifactUri, t.challenge,
                t.verification, t.changedAtMs, t.fundings));
    }

    private View view(Task t) {
        synchronized (t) {
            return new View(t.id, t.state, t.digest, t.awarded, t.awarded == null ? null : agreedFee(t), t.maxFee, t.bond, t.paid, t.refunded, t.slashed,
                    t.slashed > 0 ? settled.test("rel-" + t.bondHold() + "-slash") : null, t.expiresAt, t.receiptId,
                    List.copyOf(t.vetoes));
        }
    }

    /** The awarded provider's revealed fee: the price of the job. */
    private static long agreedFee(Task t) { return t.bids.get(indexOf(t, t.awarded)).feeMinor(); }

    private Task task(String id) {
        Task t = id == null ? null : tasks.get(id);
        if (t == null) throw new Refused(404, "no task " + id);
        return t;
    }

    private static int indexOf(Task t, String provider) {
        for (int i = 0; i < t.bids.size(); i++) if (t.bids.get(i).provider().equals(provider)) return i;
        return -1;
    }

    private static String str(Map<String, Object> m, String k) { return m.get(k) instanceof String s ? s : null; }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    /** The commitment a provider sends for a bid (also used by tests and the simulated providers). */
    public static String commitment(long feeMinor, long bondMinor, String salt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bond_minor", bondMinor);
        m.put("fee_minor", feeMinor);
        m.put("salt", salt);
        return b64(sha256(Canonical.json(m)));
    }
}
