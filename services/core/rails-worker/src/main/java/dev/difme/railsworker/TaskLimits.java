package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.railsworker.Delegation.Failed;
import dev.difme.railsworker.Delegation.Reply;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.store.Ids;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;

/**
 * The customer's limit for tasks on the exchange (ADR-038): an open mandate (ADR-034 §3) whose action is funding a
 * task. The facade drafts it, the customer's phone signs it and confirms it on the trusted surface, and vc-mandate-svc
 * checks both and registers it. Every funding is then a closed mandate for the task's fee ceiling, signed with the
 * bank's agent key (which stays in the bank's security module) and reserved against the limit before any money is
 * held for good, so the per-task limit, the total and the customer's revocation hold whatever the app or this facade
 * asks for.
 *
 * <p>A limit is one row of the datatable {@code difme_task_limit}: DRAFT (what the phone was asked to sign, by its
 * digest), ACTIVE, or REVOKED. What is spent and whether it is still usable is vc-mandate-svc's answer, never the row's.
 */
final class TaskLimits {
    static final String ACTION = "https://schemas.difme.local/difme.action.task.v1.json";
    /** The one counterparty of these mandates: the exchange's escrow for tasks. */
    static final String COUNTERPARTY = "exchange:tasks";
    static final String CURRENCY = "INR";
    static final long MAX_TOTAL_MINOR = 50_000_000L;
    static final int MAX_DAYS = 365;

    /** What the customer reads before signing; its digest is in the mandate. */
    static final String TERMS = """
            Within this limit DIFME may lock money on your savings account for work you ask for on the exchange. You sign \
            every request on this phone and choose when to fund it. The most the work can cost counts against the limit \
            when you fund it, and is given back if the work is refused or runs out of time. A provider is paid only after \
            the work is verified. You can revoke the limit at any time; work already funded goes on.""";

    record Config(String mandates, String workload, String platformDid, String statusUri, int statusSize) {}

    /** The bank's agent key: signatures from the security module, and its public half. */
    record AgentKey(Signer signer, Supplier<PublicKey> publicKey) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Delegation.Ledger ledger;
    private final Delegation.Platform platform;
    private final Config cfg;
    private final AgentKey agent;
    private final Clock clock;

    TaskLimits(Delegation.Ledger ledger, Delegation.Platform platform, Config cfg, AgentKey agent, Clock clock) {
        this.ledger = ledger;
        this.platform = platform;
        this.cfg = cfg;
        this.agent = agent;
        this.clock = clock;
    }

    // ---- setting a limit ------------------------------------------------------------------------------------------------

    /** The mandate for the phone to show and sign. Nothing can be funded under it until it is registered. */
    ObjectNode draft(Fineract.Account me, String account, JsonNode holderJwk, long perTaskMinor, long totalMinor, long validDays) {
        if (perTaskMinor <= 0 || totalMinor < perTaskMinor || totalMinor > MAX_TOTAL_MINOR)
            throw new Failed(422, "the limit per task is above zero and no more than the total, which is at most ₹5,00,000");
        if (validDays < 1 || validDays > MAX_DAYS) throw new Failed(422, "a limit lasts between 1 and " + MAX_DAYS + " days");
        if (!current(me).path("limit").isNull()) throw new Failed(409, "you already have a limit: revoke it first to set a new one");
        ObjectNode holder, agentJwk = Jwk.fromKey(agent.publicKey().get());
        try {
            holder = Jwk.fromKey(Jwk.toKey(holderJwk));
        } catch (IllegalArgumentException e) {
            throw new Failed(400, "jwk: the device's public key (P-256)");
        }
        if (!"EC".equals(holder.path("kty").asText())) throw new Failed(400, "jwk: the device's public key (P-256)");
        if (Jwk.thumbprint(holder).equals(Jwk.thumbprint(agentJwk))) throw new Failed(422, "the device's key cannot be the bank's");

        long iat = clock.instant().getEpochSecond(), exp = iat + 86_400L * validDays;
        String id = Ids.uuid7(), salt = random();
        ObjectNode m = JSON.createObjectNode();
        m.put("type", "difme.mandate.open.v1").put("mandate_id", id).put("iss", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:" + Jwk.thumbprint(holder));
        ObjectNode principals = m.putObject("principals");
        // a commitment to the customer's record: the salt stays in the bank's row, so the mandate alone names nobody
        principals.putObject("human").put("foundational_vc_digest", digest(salt + ":" + account)).set("holder_jwk", holder);
        principals.putObject("agent").put("workload", cfg.workload()).set("agent_jwk", agentJwk);
        principals.put("platform", cfg.platformDid());
        m.putObject("cnf").set("jwk", agentJwk.deepCopy());
        m.put("max_delegation_depth", 0).put("vertical", "task-market").put("action_schema", ACTION);
        ObjectNode pc = m.putObject("policy_constraints");
        pc.put("currency", CURRENCY).put("max_order_minor", perTaskMinor).put("cap_minor", totalMinor);
        pc.putArray("allowed_counterparties").add(COUNTERPARTY);
        m.putObject("disclosure_hashes").put("task-limit-terms", digest(TERMS));
        m.putArray("step_up_triggers");
        m.put("iat", iat).put("exp", exp);
        m.putObject("status").putObject("status_list").put("idx", RANDOM.nextInt(cfg.statusSize())).put("uri", cfg.statusUri());
        ledger.addTaskLimit(me.clientId(), id, digest(Jcs.canonicalize(m)), salt, exp);
        ObjectNode out = JSON.createObjectNode().put("mandate_id", id).put("terms", TERMS);
        out.set("mandate", m);
        return out;
    }

    /** The phone signed the draft and its owner confirmed it; vc-mandate-svc checks the signature, the event and the device. */
    JsonNode register(Fineract.Account me, String mandateId, String jws, String eventJws, String deviceEat) {
        JsonNode row = row(me, mandateId);
        if (row == null || "REVOKED".equals(state(row))) throw new Failed(404, "no such limit");
        if ("DRAFT".equals(state(row))) {
            ObjectNode signed;
            try {
                signed = Jws.parse(jws).payload();
            } catch (IllegalArgumentException e) {
                throw new Failed(400, "jws: the signed limit");
            }
            if (!same(row.path("digest").asText(), digest(Jcs.canonicalize(signed)))) throw new Failed(422, "what the phone signed is not the limit you set up");
            if (!current(me).path("limit").isNull()) throw new Failed(409, "you already have a limit: revoke it first to set a new one");
            ObjectNode b = JSON.createObjectNode().put("jws", jws);
            b.putObject("surface_event").put("event_jws", eventJws).put("device_eat", deviceEat);
            Reply r = platform.call("POST", cfg.mandates() + "/v1/mandates/open", b.toString(), Ids.uuid7());
            // 409: an earlier attempt registered it and its answer was lost; the digest above says it is the same mandate
            if (r.status() != 409) Delegation.ok(r, "the mandate service");
            ledger.setTaskLimitState(me.clientId(), row.path("id").asLong(), "ACTIVE");
        }
        return current(me);
    }

    JsonNode revoke(Fineract.Account me, String mandateId, String eventJws, String deviceEat) {
        JsonNode row = row(me, mandateId);
        if (row == null || "DRAFT".equals(state(row))) throw new Failed(404, "no such limit");
        if ("ACTIVE".equals(state(row))) {
            ObjectNode b = JSON.createObjectNode().put("event_jws", eventJws).put("device_eat", deviceEat);
            Delegation.ok(platform.call("POST", cfg.mandates() + "/v1/mandates/" + mandateId + "/revoke", b.toString(), Ids.uuid7()), "the mandate service");
            ledger.setTaskLimitState(me.clientId(), row.path("id").asLong(), "REVOKED");
        }
        return current(me);
    }

    /** {@code {"limit": …}}: the limit tasks can be funded under now, as vc-mandate-svc has it, or null. */
    ObjectNode current(Fineract.Account me) {
        ObjectNode out = JSON.createObjectNode().putNull("limit");
        long now = clock.instant().getEpochSecond();
        for (JsonNode row : ledger.taskLimits(me.clientId())) {
            if (!"ACTIVE".equals(state(row)) || Long.parseLong(row.path("expires_at").asText("0")) <= now) continue;
            String id = row.path("mandate_id").asText();
            JsonNode v = Delegation.ok(platform.call("GET", cfg.mandates() + "/v1/mandates/" + id, null, null), "the mandate service");
            if (!"registered".equals(v.path("state").asText())) {
                // revoked elsewhere (the kill switch): never ask again
                if ("revoked".equals(v.path("state").asText())) ledger.setTaskLimitState(me.clientId(), row.path("id").asLong(), "REVOKED");
                continue;
            }
            long cap = v.path("cap_minor").asLong(), spent = v.path("spent_minor").asLong();
            out.putObject("limit").put("mandate_id", id).put("currency", v.path("currency").asText()).put("per_task_minor", v.path("max_order_minor").asLong())
                    .put("total_minor", cap).put("used_minor", spent).put("left_minor", Math.max(0, cap - spent)).put("expires_at", v.path("exp").asLong());
        }
        return out;
    }

    // ---- spending under it ----------------------------------------------------------------------------------------------

    /** The customer's own limit row for {@code mandateId}; anyone else's, or one never registered here, is refused. */
    JsonNode own(Fineract.Account me, String mandateId) {
        JsonNode row = row(me, mandateId);
        if (row == null || "DRAFT".equals(state(row))) throw new Failed(403, "the task is not under a limit you set up");
        return row;
    }

    /**
     * Reserves {@code maxFeeMinor} for the task against the limit: null when it is reserved, otherwise why not. The
     * closed mandate's id and nonce come from the hold's row, so asking twice for one hold reserves once.
     */
    String reserve(JsonNode limit, String taskId, long holdRow, String specDigest, long maxFeeMinor) {
        String mandateId = limit.path("mandate_id").asText(), closedId = closedId(taskId, holdRow);
        ObjectNode m = JSON.createObjectNode().put("type", "difme.mandate.closed.v1").put("mandate_id", closedId).put("open_mandate_id", mandateId)
                .put("open_mandate_digest", limit.path("digest").asText()).put("nonce", digest("nonce:" + closedId));
        m.putObject("action").put("kind", "task_fund").put("task_id", taskId).put("spec_digest", specDigest).put("max_fee_minor", maxFeeMinor).put("currency", CURRENCY);
        m.put("amount_minor", maxFeeMinor).put("currency", CURRENCY).put("counterparty", COUNTERPARTY);
        m.putObject("document_hashes").put("task-spec", specDigest);
        m.put("iat", clock.instant().getEpochSecond());
        String jws = Jws.sign(JSON.createObjectNode().put("typ", "mandate+jwt"), m, agent.signer());
        Reply r = platform.call("POST", cfg.mandates() + "/v1/mandates/" + mandateId + "/closed", JSON.createObjectNode().put("jws", jws).toString(), Ids.uuid7());
        if (r.status() == 200) return null;
        if (r.status() >= 500) Delegation.ok(r, "the mandate service");
        List<String> why = new java.util.ArrayList<>();
        Delegation.json(r.body()).path("reasons").forEach(x -> why.add(x.asText()));
        // this hold's own nonce: an earlier attempt reserved it and its answer was lost
        if (why.equals(List.of("nonce_reused"))) return null;
        if (why.contains("revoked")) return "your limit is revoked: set a new one to fund work";
        if (why.contains("expired")) return "your limit has ended: set a new one to fund work";
        if (why.contains("over_order_cap")) return "the fee ceiling is above your limit per task";
        if (why.contains("over_cumulative_cap")) return "the fee ceiling is more than what is left of your limit";
        return "the mandate service refused the funding" + (why.isEmpty() ? "" : ": " + String.join(", ", why));
    }

    /** Gives back what {@link #reserve} took for this hold; nothing to do when it never did, or already gave it back. */
    void release(String mandateId, String taskId, long holdRow, String reason) {
        ObjectNode b = JSON.createObjectNode().put("closed_mandate_id", closedId(taskId, holdRow)).put("reason", reason);
        Reply r = platform.call("POST", cfg.mandates() + "/v1/mandates/" + mandateId + "/release", b.toString(), Ids.uuid7());
        if (r.status() != 404) Delegation.ok(r, "the mandate service");
    }

    /** A UUIDv7 fixed by the task and the hold's row: the task's own time, the rest from a digest of both. */
    static String closedId(String taskId, long holdRow) {
        String h = java.util.HexFormat.of().formatHex(B64.sha256(("difme-task-fund:" + taskId + ":" + holdRow).getBytes(StandardCharsets.UTF_8)));
        return taskId.substring(0, 13) + "-7" + h.substring(0, 3) + "-" + "89ab".charAt(Character.digit(h.charAt(3), 16) & 3) + h.substring(4, 7) + "-" + h.substring(8, 20);
    }

    private JsonNode row(Fineract.Account me, String mandateId) {
        for (JsonNode row : ledger.taskLimits(me.clientId())) if (row.path("mandate_id").asText().equals(mandateId)) return row;
        return null;
    }

    private static String state(JsonNode row) { return row.path("state").asText(); }

    private static String digest(String s) { return B64.enc(B64.sha256(s.getBytes(StandardCharsets.UTF_8))); }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private static String random() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return B64.enc(b);
    }
}
