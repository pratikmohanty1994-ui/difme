package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import dev.difme.exchange.kernel.Reputation;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The ADR-036 registries, kept by exchange-svc in its StateStore (YugabyteDB):
 * <ul>
 *   <li><b>Identity.</b> One agent card per workload: agent id, SPIFFE ID, operating platform (did:web), MCP and A2A
 *       endpoints, the verification tiers it takes on. An agent registers only itself.</li>
 *   <li><b>Reputation.</b> The kernel's value-weighted asymmetric EWMA ({@link Reputation#update}), fed only by money
 *       that moved: a settled task (score 100, weighted by what was paid), a slash (score 0, weighted by fee + bond),
 *       a funded task the provider let expire (score 0). The buyer of a closed task may add one review of its
 *       provider, weighted by the buyer's own standing (reviewer trust). No other feedback is taken, and nobody reviews
 *       themself.</li>
 *   <li><b>Validation.</b> Every receipt presented for a task: its SHA-256, receipt id, verdict, whether the appraisal
 *       affirmed it, and what the market did with it.</li>
 * </ul>
 * Each change goes to the {@link Journal}; {@link #restore} reads them back at start.
 */
public final class Registries {
    public static final double ALPHA = 0.2;
    static final String AGENT_ID = "[a-z0-9][a-z0-9._-]{2,63}";
    static final String SPIFFE = "spiffe://[a-z0-9.-]+(/[A-Za-z0-9._-]+)+";

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AgentCard(String agentId, String spiffeId, String platform, String mcpEndpoint, String a2aEndpoint, List<Integer> tiers,
                            String erc8004Mirror, long registeredAtMs) {}

    /** A provider's standing; {@code score} in [0, 100]. */
    public record Standing(String spiffeId, double score, long jobs, long slashes, List<String> reviewed) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Validation(String taskId, String receiptSha256, String receiptId, String verdict, boolean affirming, String outcome,
                             String reason, long atMs) {}

    /** Where registry changes are kept (StateStore kinds agent, standing, validation). */
    public interface Journal {
        void agent(AgentCard c);

        void standing(Standing s);

        void validation(String key, Validation v);

        Journal NONE = new Journal() {
            public void agent(AgentCard c) {}

            public void standing(Standing s) {}

            public void validation(String key, Validation v) {}
        };
    }

    private final Map<String, AgentCard> agents = new ConcurrentHashMap<>();       // agent id
    private final Map<String, String> bySpiffe = new ConcurrentHashMap<>();         // SPIFFE ID -> agent id
    private final Map<String, Standing> standing = new ConcurrentHashMap<>();       // SPIFFE ID
    private final Map<String, List<Validation>> validations = new ConcurrentHashMap<>();   // task id
    private final LongSupplier clock;
    private final long referenceMinor;
    private volatile Journal journal = Journal.NONE;

    /** @param referenceMinor V_ref of the EWMA weight: a task worth this much moves the score by α·ln 2 */
    public Registries(LongSupplier clock, long referenceMinor) {
        if (referenceMinor <= 0) throw new IllegalArgumentException("referenceMinor");
        this.clock = clock;
        this.referenceMinor = referenceMinor;
    }

    public void journal(Journal j) { this.journal = j == null ? Journal.NONE : j; }

    // ---- identity --------------------------------------------------------------------------------------------------

    /** Registers or updates the caller's own card. {@code caller} is the mesh identity, or null where none is required. */
    public synchronized AgentCard register(String agentId, AgentCard in, String caller) {
        if (agentId == null || !agentId.matches(AGENT_ID)) throw new TaskMarket.Refused(422, "agent_id: " + AGENT_ID);
        if (in == null) throw new TaskMarket.Refused(400, "agent card required");
        if (in.agentId() != null && !in.agentId().equals(agentId)) throw new TaskMarket.Refused(422, "agent_id differs from the path");
        if (in.spiffeId() == null || !in.spiffeId().matches(SPIFFE)) throw new TaskMarket.Refused(422, "spiffe_id: a SPIFFE ID");
        if (caller != null && !caller.equals(in.spiffeId())) throw new TaskMarket.Refused(403, "an agent registers only its own workload identity");
        if (in.platform() == null || !in.platform().matches("did:web:[A-Za-z0-9.%:-]+")) throw new TaskMarket.Refused(422, "platform: a did:web");
        String mcp = endpoint("mcp_endpoint", in.mcpEndpoint()), a2a = endpoint("a2a_endpoint", in.a2aEndpoint());
        if (mcp == null && a2a == null) throw new TaskMarket.Refused(422, "an MCP or A2A endpoint is required");
        List<Integer> tiers = in.tiers() == null ? List.of() : in.tiers();
        if (tiers.isEmpty() || tiers.stream().anyMatch(t -> t == null || t < 1 || t > 4) || new TreeSet<>(tiers).size() != tiers.size())
            throw new TaskMarket.Refused(422, "tiers: distinct values 1 to 4");
        if (in.erc8004Mirror() != null && in.erc8004Mirror().length() > 128) throw new TaskMarket.Refused(422, "erc8004_mirror too long");
        AgentCard prior = agents.get(agentId);
        if (prior != null && !prior.spiffeId().equals(in.spiffeId())) throw new TaskMarket.Refused(409, "agent " + agentId + " belongs to another workload");
        String other = bySpiffe.get(in.spiffeId());
        if (other != null && !other.equals(agentId)) throw new TaskMarket.Refused(409, "this workload is already agent " + other);
        AgentCard c = new AgentCard(agentId, in.spiffeId(), in.platform(), mcp, a2a, List.copyOf(new TreeSet<>(tiers)), in.erc8004Mirror(),
                prior == null ? clock.getAsLong() : prior.registeredAtMs());
        agents.put(agentId, c);
        bySpiffe.put(c.spiffeId(), agentId);
        journal.agent(c);
        return c;
    }

    private static String endpoint(String field, String v) {
        if (v == null) return null;
        try {
            URI u = URI.create(v);
            if (!"https".equals(u.getScheme()) || u.getHost() == null || v.length() > 2048) throw new IllegalArgumentException();
            return v;
        } catch (IllegalArgumentException e) {
            throw new TaskMarket.Refused(422, field + ": an https URI");
        }
    }

    public AgentCard agent(String agentId) {
        AgentCard c = agentId == null ? null : agents.get(agentId);
        if (c == null) throw new TaskMarket.Refused(404, "no agent " + agentId);
        return c;
    }

    /** The card of a workload, or null. */
    public AgentCard cardOf(String spiffeId) {
        String id = spiffeId == null ? null : bySpiffe.get(spiffeId);
        return id == null ? null : agents.get(id);
    }

    public Collection<AgentCard> agents() { return List.copyOf(agents.values()); }

    // ---- reputation ------------------------------------------------------------------------------------------------

    /** A workload's score in [0, 100]: the prior until money has moved for it. */
    public double score(String spiffeId) {
        Standing s = spiffeId == null ? null : standing.get(spiffeId);
        return s == null ? Reputation.PRIOR_UNVERIFIED : s.score();
    }

    public Standing standing(String spiffeId) {
        Standing s = standing.get(spiffeId);
        return s == null ? new Standing(spiffeId, Reputation.PRIOR_UNVERIFIED, 0, 0, List.of()) : s;
    }

    /** The market's outcomes: the only automatic signal, and each is backed by an escrow movement. */
    public synchronized void outcome(TaskMarket.Transition t, long maxFeeMinor, long bondMinor) {
        if (t.provider() == null || t.from() == t.to()) return;
        Standing s = standing(t.provider());
        switch (t.to()) {
            case COMPLETED -> put(new Standing(s.spiffeId(), Reputation.update(s.score(), 100, t.paidMinor(), referenceMinor, ALPHA), s.jobs() + 1,
                    s.slashes(), s.reviewed()));
            case REJECTED -> put(new Standing(s.spiffeId(), Reputation.update(s.score(), 0, maxFeeMinor + bondMinor, referenceMinor, ALPHA),
                    s.jobs() + 1, s.slashes() + 1, s.reviewed()));
            // Funded and never delivered: the provider's failure. Expiry after a submission is not (the verifier may not have answered).
            case EXPIRED -> {
                if (t.from() == TaskMarket.State.FUNDED)
                    put(new Standing(s.spiffeId(), Reputation.update(s.score(), 0, maxFeeMinor, referenceMinor, ALPHA), s.jobs() + 1,
                            s.slashes(), s.reviewed()));
            }
            default -> { }
        }
    }

    /**
     * The buyer's one review of the provider of a closed task, score 0 to 100. Payment-proof-gated: only a task that
     * settled or was slashed, only its buyer, once per task, never about oneself. Weighted by the task's value and by
     * the reviewer's own standing.
     */
    public synchronized Standing review(TaskMarket.View task, String buyer, String reviewer, int score) {
        if (score < 0 || score > 100) throw new TaskMarket.Refused(422, "score: 0 to 100");
        if (task.state() != TaskMarket.State.COMPLETED && task.state() != TaskMarket.State.REJECTED)
            throw new TaskMarket.Refused(409, "only a settled or slashed task can be reviewed; this one is " + task.state());
        if (reviewer == null || !reviewer.equals(buyer)) throw new TaskMarket.Refused(403, "only the task's buyer reviews it");
        if (reviewer.equals(task.provider())) throw new TaskMarket.Refused(403, "no self-feedback");
        Standing s = standing(task.provider());
        if (s.reviewed().contains(task.taskId())) throw new TaskMarket.Refused(409, "this task was already reviewed");
        long value = task.state() == TaskMarket.State.COMPLETED ? task.paidMinor() : task.maxFeeMinor();
        double trust = score(reviewer) / 100.0;
        List<String> reviewed = new ArrayList<>(s.reviewed());
        reviewed.add(task.taskId());
        Standing next = new Standing(s.spiffeId(), Reputation.update(s.score(), score, value, referenceMinor, ALPHA * trust), s.jobs(),
                s.slashes(), List.copyOf(reviewed));
        put(next);
        return next;
    }

    private void put(Standing s) {
        standing.put(s.spiffeId(), s);
        journal.standing(s);
    }

    // ---- validation ------------------------------------------------------------------------------------------------

    public void validated(Validation v) {
        List<Validation> l = validations.computeIfAbsent(v.taskId(), k -> new java.util.concurrent.CopyOnWriteArrayList<>());
        l.add(v);
        journal.validation(v.taskId() + "/" + l.size(), v);
    }

    public List<Validation> validations(String taskId) {
        return List.copyOf(validations.getOrDefault(taskId, List.of()));
    }

    // ---- restore ---------------------------------------------------------------------------------------------------

    public void restore(AgentCard c) {
        agents.put(c.agentId(), c);
        bySpiffe.put(c.spiffeId(), c.agentId());
    }

    public void restore(Standing s) { standing.put(s.spiffeId(), s); }

    public void restore(Validation v) {
        validations.computeIfAbsent(v.taskId(), k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(v);
    }
}
