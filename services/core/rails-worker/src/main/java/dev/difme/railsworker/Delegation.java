package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The bank app's delegation to the task exchange (ADR-038 B7), for the customer the gateway named
 * ({@code X-Difme-Account}). The bank's facade is the TaskSpec buyer, but it never signs: each customer's own device key
 * signs their TaskSpec (owner decision 2026-12-13), and the exchange verifies it under {@code <buyer>#<kid>}.
 *
 * <ul>
 *   <li>Keys: the device's public JWK is registered at the exchange for the customer's principal reference, an opaque
 *       digest of the account (never the account itself).</li>
 *   <li>Opening: the JWS must carry the device key's kid, and its open mandate must be the customer's own (the mandate's
 *       holder key thumbprint equals the kid); afterwards the exchange must name this customer as the task's principal.</li>
 *   <li>Every other call checks ownership through the exchange ({@code GET /v1/tasks/{id}/principal}); another
 *       customer's task is "not found".</li>
 *   <li>Limit ({@link TaskLimits}): a task is opened and funded under the open mandate the customer signed on the
 *       phone; each funding is a closed mandate vc-mandate-svc reserves against it.</li>
 *   <li>Money (owner decision 2026-12-13, option A): the fee ceiling is held on the customer's own savings account
 *       (Fineract holdAmount) before the exchange funds the task, recorded in the datatable {@code difme_task_hold}.
 *       When the task ends, {@link #reconcile} releases the hold and moves what the provider was paid from the
 *       customer's account to the bank's task escrow account, or credits a slashed bond back; a sweep runs it for every
 *       open hold, so a customer who never opens the app is settled too.</li>
 * </ul>
 */
public final class Delegation {
    private static final Logger LOG = Logger.getLogger(Delegation.class);
    static final ObjectMapper JSON = new ObjectMapper();
    static final Pattern UUID7 = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    static final Pattern THUMBPRINT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Set<String> INTENT_FIELDS = Set.of("intent_id", "open_mandate_id", "objective", "pack", "template", "params",
            "collateral_bond_minor", "expires_at");

    /** The states of a hold that is not finished (see {@link #fund} and {@link #reconcile}). */
    private static final List<String> LIVE = List.of("RELEASING", "HELD", "OPEN", "PAYING");

    /** Core banking under the bank facade's own identity. */
    public interface Ledger {
        long holdAmount(long accountId, long amountMinor, String reason);
        void releaseAmount(long accountId, long holdTxnId);
        JsonNode taskHolds(long clientId);
        JsonNode taskHoldsIn(String state);
        /** A new row in state HELD: the money is held, nothing else has happened. */
        long addTaskHold(long clientId, String taskId, long accountId, long holdTxn, long amountMinor);
        void setTaskHoldState(long clientId, long rowId, String state);
        JsonNode taskLimits(long clientId);
        void addTaskLimit(long clientId, String mandateId, String digest, String salt, long expiresAt);
        void setTaskLimitState(long clientId, long rowId, String state);
        JsonNode client(long clientId);
        long transfer(String idempotencyKey, Fineract.Account from, Fineract.Account to, long amountMinor, String note);
    }

    /** Calls to the platform inside the mesh (the mesh proves the facade's workload identity). */
    public interface Platform {
        Reply call(String method, String url, String body, String idempotencyKey);
    }

    public record Reply(int status, String body) {}

    public record Config(String specCompiler, String exchange, String mandates) {}

    /** Refused or failed, with the status for the bank app. */
    public static final class Failed extends RuntimeException {
        final int status;

        Failed(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final CustomerBank bank;
    private final Ledger ledger;
    private final Platform platform;
    private final Config cfg;
    private final TaskLimits limits;
    private final Supplier<Fineract.Account> escrow;

    Delegation(CustomerBank bank, Ledger ledger, Platform platform, Config cfg, TaskLimits limits, Supplier<Fineract.Account> escrow) {
        this.bank = bank;
        this.ledger = ledger;
        this.platform = platform;
        this.cfg = cfg;
        this.limits = limits;
        this.escrow = escrow;
    }

    /** The customer's opaque principal reference at the exchange: base64url(SHA-256(account)), never the account. */
    static String principal(String account) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(("difme-bank-principal:" + account).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- the customer's limit --------------------------------------------------------------------------------------------

    public JsonNode limit(String account) {
        return limits.current(bank.self(account));
    }

    public JsonNode draftLimit(String account, JsonNode jwk, long perTaskMinor, long totalMinor, long validDays) {
        return limits.draft(bank.self(account), account, jwk, perTaskMinor, totalMinor, validDays);
    }

    public synchronized JsonNode registerLimit(String account, String mandateId, String jws, String eventJws, String deviceEat) {
        return limits.register(bank.self(account), mandateId, jws, eventJws, deviceEat);
    }

    public synchronized JsonNode revokeLimit(String account, String mandateId, String eventJws, String deviceEat) {
        return limits.revoke(bank.self(account), mandateId, eventJws, deviceEat);
    }

    // ---- keys, templates, intents -------------------------------------------------------------------------------------

    /** Registers the device's public key for this customer; answers the kid the device signs with. */
    public JsonNode registerKey(String account, String idempotencyKey, JsonNode jwk) {
        bank.self(account);
        if (jwk == null || !jwk.isObject()) throw new Failed(400, "jwk: the device's public key");
        if (jwk.has("d")) throw new Failed(400, "jwk: a private key must never be sent");
        ObjectNode b = JSON.createObjectNode();
        b.put("principal", principal(account)).set("jwk", jwk);
        return ok(platform.call("POST", cfg.exchange() + "/v1/tasks/principals", b.toString(), key(idempotencyKey)), "register the device key");
    }

    public JsonNode templates(String account) {
        bank.self(account);
        return ok(platform.call("GET", cfg.specCompiler() + "/v1/templates", null, null), "templates");
    }

    /** The front door drafts (or routes in-house); the facade is the buyer, the customer's fields pass as sent. */
    public JsonNode intent(String account, JsonNode body) {
        bank.self(account);
        if (body == null || !body.isObject()) throw new Failed(400, "a JSON object");
        for (Iterator<String> it = body.fieldNames(); it.hasNext();) {
            String f = it.next();
            if (!INTENT_FIELDS.contains(f)) throw new Failed(400, "unexpected field " + f);   // never "buyer"
        }
        return ok(platform.call("POST", cfg.specCompiler() + "/v1/intents", body.toString(), null), "the front door");
    }

    // ---- tasks --------------------------------------------------------------------------------------------------------

    /** Opens a task from the TaskSpec the customer's device signed. */
    public JsonNode open(String account, String idempotencyKey, String jws) {
        Fineract.Account me = bank.self(account);
        String[] p = jws == null ? new String[0] : jws.split("\\.", -1);
        if (p.length != 3) throw new Failed(400, "jws: the signed TaskSpec");
        JsonNode header = part(p[0]), spec = part(p[1]);
        String kid = header.path("kid").asText("");
        if (!THUMBPRINT.matcher(kid).matches()) throw new Failed(422, "the TaskSpec must be signed on your device (no kid)");
        String mandate = spec.path("open_mandate_id").asText("");
        if (!UUID7.matcher(mandate).matches()) throw new Failed(422, "open_mandate_id: a UUIDv7");
        Reply m = platform.call("GET", cfg.mandates() + "/v1/mandates/" + mandate, null, null);
        if (m.status() == 404) throw new Failed(422, "no open mandate " + mandate);
        if (!kid.equals(ok(m, "the open mandate").path("holder_jkt").asText()))
            throw new Failed(403, "the open mandate is not yours: it is held by another key");
        limits.own(me, mandate);
        ObjectNode b = JSON.createObjectNode();
        b.put("jws", jws);
        JsonNode view = ok(platform.call("POST", cfg.exchange() + "/v1/tasks", b.toString(), key(idempotencyKey)), "the exchange");
        owned(account, view.path("task_id").asText());
        return view;
    }

    /** The task, its receipts, and (once it has ended) its hold settled. */
    public JsonNode task(String account, String taskId) {
        Fineract.Account me = owned(account, taskId).customer();
        JsonNode row = liveHold(me, taskId);
        if (row != null) reconcile(me.clientId(), row);
        ObjectNode out = JSON.createObjectNode();
        out.set("task", ok(platform.call("GET", cfg.exchange() + "/v1/tasks/" + taskId, null, null), "the exchange"));
        out.set("validations", ok(platform.call("GET", cfg.exchange() + "/v1/tasks/" + taskId + "/validations", null, null), "the exchange"));
        return out;
    }

    public JsonNode award(String account, String idempotencyKey, String taskId) {
        owned(account, taskId);
        return ok(platform.call("POST", cfg.exchange() + "/v1/tasks/" + taskId + "/award", "", key(idempotencyKey)), "the exchange");
    }

    /**
     * Holds the fee ceiling on the customer's savings account, reserves it against their limit, then funds the task at
     * the exchange. The hold's row says how far that got, so a retry goes on from there:
     *
     * <ul>
     *   <li>HELD: the money is held; the exchange has not been asked, so everything can still be undone;</li>
     *   <li>OPEN: the limit has reserved it and the exchange may have funded the task; settled when the task ends;</li>
     *   <li>RELEASING: being undone (a refusal); finished by the next attempt or the sweep, before any new hold.</li>
     * </ul>
     *
     * A refusal undoes the hold and the reservation. An unknown outcome leaves them for a retry or, once the task has
     * ended, for the sweep.
     */
    public synchronized JsonNode fund(String account, String idempotencyKey, String taskId, long fromAccountId, long maxFeeMinor, String specDigest, String provider) {
        String fundKey = key(idempotencyKey);
        Owned o = owned(account, taskId);
        long client = o.customer().clientId();
        if (maxFeeMinor <= 0) throw new Failed(400, "expected_max_fee_minor: positive");
        boolean mine = bank.accounts(account).savings().stream().anyMatch(s -> s.id() == fromAccountId && s.active());
        if (!mine) throw new Failed(404, "no such account");
        JsonNode limit = limits.own(o.customer(), o.mandate());
        JsonNode row = liveHold(o.customer(), taskId);
        if (row != null && "RELEASING".equals(state(row))) {
            undo(client, row, o.mandate());
            row = null;
        }
        if (row != null && (accountOf(row) != fromAccountId || row.path("amount_minor").asLong() != maxFeeMinor))
            throw new Failed(409, "this task's fee is already locked with another amount or account");
        if (row == null) {
            long holdTxn;
            try {
                holdTxn = ledger.holdAmount(fromAccountId, maxFeeMinor, "difme-task:" + taskId);
            } catch (Fineract.Insufficient e) {
                throw new Failed(422, "not enough available balance to lock the fee");
            }
            long id = ledger.addTaskHold(client, taskId, fromAccountId, holdTxn, maxFeeMinor);
            row = JSON.createObjectNode().put("id", id).put("task_id", taskId).put("account_id", Long.toString(fromAccountId))
                    .put("hold_txn", Long.toString(holdTxn)).put("amount_minor", Long.toString(maxFeeMinor)).put("state", "HELD");
        }
        boolean first = "HELD".equals(state(row));
        if (first) {
            String refused = limits.reserve(limit, taskId, row.path("id").asLong(), specDigest, maxFeeMinor);
            if (refused != null) {
                undo(client, row, o.mandate());
                throw new Failed(422, refused);
            }
            ledger.setTaskHoldState(client, row.path("id").asLong(), "OPEN");
        }
        ObjectNode b = JSON.createObjectNode();
        b.put("expected_max_fee_minor", maxFeeMinor).put("expected_spec_digest", specDigest).put("provider", provider);
        Reply r = platform.call("POST", cfg.exchange() + "/v1/tasks/" + taskId + "/fund", b.toString(), fundKey);
        // only a first attempt's refusal is certain to mean "not funded": a later one may refuse because it already is
        if (r.status() >= 400 && r.status() < 500 && first) undo(client, row, o.mandate());
        return ok(r, "the exchange");
    }

    /** Gives back the reservation, then the held money; the row keeps saying so until both are done. */
    private void undo(long clientId, JsonNode row, String mandate) {
        long rowId = row.path("id").asLong();
        if (!"RELEASING".equals(state(row))) ledger.setTaskHoldState(clientId, rowId, "RELEASING");
        limits.release(mandate, row.path("task_id").asText(), rowId, "order_cancelled");
        releaseHold(row);
        ledger.setTaskHoldState(clientId, rowId, "RELEASED");
    }

    private void releaseHold(JsonNode row) {
        try {
            ledger.releaseAmount(accountOf(row), row.path("hold_txn").asLong());
        } catch (Fineract.Rejected e) {
            LOG.infof("task hold %s: release refused (%s); continuing as released", row.path("task_id").asText(), e.getMessage());
        }
    }

    /** The task's hold that is not finished yet, if any (at most one: a new one is made only after the last was undone). */
    private JsonNode liveHold(Fineract.Account me, String taskId) {
        for (JsonNode row : ledger.taskHolds(me.clientId()))
            if (taskId.equals(row.path("task_id").asText()) && LIVE.contains(state(row))) return row;
        return null;
    }

    private static String state(JsonNode row) { return row.path("state").asText(); }

    private static long accountOf(JsonNode row) { return row.path("account_id").asLong(); }

    /** Anyone may ask for the refund after expiry; the hold is released here or by the sweep. */
    public JsonNode refund(String account, String idempotencyKey, String taskId) {
        owned(account, taskId);
        JsonNode v = ok(platform.call("POST", cfg.exchange() + "/v1/tasks/" + taskId + "/refund", "", key(idempotencyKey)), "the exchange");
        task(account, taskId);
        return v;
    }

    // ---- settlement -----------------------------------------------------------------------------------------------------

    /** Every hold that is not finished (scheduled). */
    public int sweep() {
        int n = 0;
        for (String state : LIVE) {
            for (JsonNode row : ledger.taskHoldsIn(state)) {
                try {
                    if (reconcile(row.path("client_id").asLong(), row)) n++;
                } catch (RuntimeException e) {
                    LOG.warnf("task hold %s: not settled yet (%s)", row.path("task_id").asText(), e.getMessage());
                }
            }
        }
        return n;
    }

    /**
     * Settles one hold once its task has ended. COMPLETED: release, then the paid fee from the customer's account to the
     * bank's account for tasks. REJECTED (a counterexample): release, and the slashed bond to the customer once the
     * exchange has paid it into that account, never out of what other tasks left there. EXPIRED: release.
     * Work that was not paid for gives its amount back to the customer's limit. PAYING marks a hold released whose
     * transfer may not have happened; every step is idempotent by task.
     */
    synchronized boolean reconcile(long clientId, JsonNode seen) {
        // as it is now: a funding may have moved the row since it was listed
        long rowId = seen.path("id").asLong();
        JsonNode row = null;
        for (JsonNode x : ledger.taskHolds(clientId)) if (x.path("id").asLong() == rowId && LIVE.contains(state(x))) row = x;
        if (row == null) return false;
        String taskId = row.path("task_id").asText();
        if ("RELEASING".equals(state(row))) {
            undo(clientId, row, mandateOf(taskId));
            return true;
        }
        Reply r = platform.call("GET", cfg.exchange() + "/v1/tasks/" + taskId, null, null);
        if (r.status() == 404) return false;
        JsonNode t = ok(r, "the exchange");
        String s = t.path("state").asText();
        if (!Set.of("COMPLETED", "REJECTED", "EXPIRED").contains(s)) return false;
        if ("HELD".equals(state(row))) {                 // never sent to the exchange
            undo(clientId, row, mandateOf(taskId));
            return true;
        }
        if ("OPEN".equals(state(row))) {
            ledger.setTaskHoldState(clientId, rowId, "PAYING");
            releaseHold(row);
        }
        long office = ledger.client(clientId).path("officeId").asLong(1);
        Fineract.Account customer = new Fineract.Account(accountOf(row), clientId, office, "", 0);
        long paid = t.path("paid_minor").asLong(0), slashed = t.path("slashed_minor").asLong(0);
        if ("REJECTED".equals(s) && slashed > 0 && !t.path("slash_paid_out").asBoolean(false)) return false;   // PAYING: the next sweep
        if ("COMPLETED".equals(s) && paid > 0) ledger.transfer("task-" + taskId + "-fee", customer, escrow.get(), paid, "Task " + taskId + ": provider fee");
        if ("REJECTED".equals(s) && slashed > 0) ledger.transfer("task-" + taskId + "-bond", escrow.get(), customer, slashed, "Task " + taskId + ": provider's bond");
        if (!"COMPLETED".equals(s)) limits.release(mandateOf(taskId), taskId, rowId, "REJECTED".equals(s) ? "payment_reversed" : "order_cancelled");
        ledger.setTaskHoldState(clientId, rowId, "SETTLED");
        return true;
    }

    // ---- helpers --------------------------------------------------------------------------------------------------------

    /** A customer's own task: the customer, and the open mandate its TaskSpec names. */
    private record Owned(Fineract.Account customer, String mandate) {}

    /** The customer, if the exchange names them as the task's principal; "not found" otherwise. */
    private Owned owned(String account, String taskId) {
        Fineract.Account me = bank.self(account);
        if (taskId == null || !UUID7.matcher(taskId).matches()) throw new Failed(404, "no such task");
        Reply r = platform.call("GET", cfg.exchange() + "/v1/tasks/" + taskId + "/principal", null, null);
        JsonNode p = json(r.body());
        if (r.status() != 200 || !principal(account).equals(p.path("principal").asText())) throw new Failed(404, "no such task");
        return new Owned(me, p.path("open_mandate_id").asText());
    }

    private String mandateOf(String taskId) {
        return ok(platform.call("GET", cfg.exchange() + "/v1/tasks/" + taskId + "/principal", null, null), "the exchange").path("open_mandate_id").asText();
    }

    private static String key(String k) {
        if (k == null || !UUID7.matcher(k).matches()) throw new Failed(400, "Idempotency-Key: a UUIDv7");
        return k;
    }

    static JsonNode ok(Reply r, String what) {
        JsonNode n = json(r.body());
        if (r.status() >= 200 && r.status() < 300) return n;
        String why = n.path("title").asText(n.path("detail").asText(n.path("error").asText("HTTP " + r.status())));
        if (r.status() >= 500) throw new Failed(503, what + " is unavailable: " + why);
        throw new Failed(r.status(), why);
    }

    private static JsonNode part(String b64) {
        try {
            return json(new String(Base64.getUrlDecoder().decode(b64), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new Failed(400, "jws: not base64url");
        }
    }

    static JsonNode json(String s) {
        try {
            return s == null || s.isBlank() ? JSON.createObjectNode() : JSON.readTree(s);
        } catch (java.io.IOException e) {
            return JSON.createObjectNode();
        }
    }
}
