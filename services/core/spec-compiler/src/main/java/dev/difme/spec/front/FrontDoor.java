package dev.difme.spec.front;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.spec.audit.Audit;
import dev.difme.spec.expr.Expr;
import dev.difme.spec.pack.Packs;
import dev.difme.spec.pack.Template;
import dev.difme.spec.store.Intents;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The delegation front door (ADR-038 §1): one intake, two routes.
 * <ol>
 *   <li>The open mandate must be registered and usable (vc-mandate-svc).</li>
 *   <li><b>In-house:</b> a live pack that names an action schema (a mandate pack, or an exchange vertical such as
 *       fr01-buy whose purchases DIFME's shopping agent makes) when it is the mandate's. DIFME's own agent does the
 *       work as closed mandates; nothing is drafted.</li>
 *   <li><b>Market:</b> a live pack's template, under a mandate whose action schema is task funding, with a verifier
 *       kernel pinned and at least one provider serving the tier. The template is bound to the principal's values and
 *       audited ({@link Audit}); a clean audit gives a draft {@code difme.task.spec.v1} (checked against its JSON
 *       Schema) with its JCS form and digest, for the principal to sign on the trusted surface and fund.</li>
 *   <li>Otherwise the route is {@code none} and the answer says what is missing.</li>
 * </ol>
 * Every submission is a round of its intent, recorded with its route and reason, whatever the outcome. The same body
 * again returns the recorded answer. A round with counterexamples asks the principal to tighten the parameters; the
 * counterexamples of earlier rounds that the final draft no longer has are counted in its audit.
 */
public final class FrontDoor {
    public static final String TASK_ACTION = "https://schemas.difme.local/difme.action.task.v1.json";
    static final String UUID7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    static final String SPIFFE = "spiffe://[a-z0-9.-]+/ns/[a-z0-9-]+/sa/[a-z0-9-]+";
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Intent(String intentId, String openMandateId, String objective, String pack, String template, Map<String, Long> params,
                         long collateralBondMinor, long expiresAt) {}

    /** A request that cannot be decided as sent (400, 409, 422); nothing is recorded for it. */
    public static final class Refused extends RuntimeException {
        public final int status;

        public Refused(int status, String m) {
            super(m);
            this.status = status;
        }
    }

    /** @param kernels which kernel of the exchange's verifier a draft pins, asked for each one */
    public record Config(Ports.Kernels kernels, long maxTtlSeconds) {}

    private final Packs packs;
    private final Ports.Mandates mandates;
    private final Ports.Providers providers;
    private final Audit audit;
    private final Intents store;
    private final Function<Map<String, Object>, List<String>> schema;
    private final Config cfg;
    private final LongSupplier now;

    public FrontDoor(Packs packs, Ports.Mandates mandates, Ports.Providers providers, Audit audit, Intents store,
                     Function<Map<String, Object>, List<String>> taskSpecSchema, Config cfg, LongSupplier nowSeconds) {
        this.packs = packs;
        this.mandates = mandates;
        this.providers = providers;
        this.audit = audit;
        this.store = store;
        this.schema = taskSpecSchema;
        this.cfg = cfg;
        this.now = nowSeconds;
    }

    /** Decides one submission. {@link Ports.Unavailable} is recorded as a deferred round and rethrown. */
    public Map<String, Object> submit(Intent in, String buyer, String bodyHash) {
        if (!in.intentId().matches(UUID7)) throw new Refused(400, "intent_id: a UUIDv7");
        if (!in.openMandateId().matches(UUID7)) throw new Refused(400, "open_mandate_id: a UUIDv7");
        if (buyer == null || !buyer.matches(SPIFFE)) throw new Refused(400, "buyer: the caller's SPIFFE ID");
        List<Intents.Round> rounds = store.rounds(in.intentId());
        if (!rounds.isEmpty()) {
            Intents.Round first = rounds.get(0), last = rounds.get(rounds.size() - 1);
            if (!first.openMandateId().equals(in.openMandateId()) || !first.buyer().equals(buyer) || !first.pack().equals(in.pack()))
                throw new Refused(409, "intent " + in.intentId() + " was submitted with another mandate, buyer or pack");
            if (last.bodyHash().equals(bodyHash) && !"deferred".equals(last.status())) return read(last.response());
        }
        int round = rounds.isEmpty() ? 1 : rounds.get(rounds.size() - 1).round() + 1;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("intent_id", in.intentId());
        out.put("round", round);
        Decision d;
        try {
            d = decide(in, buyer, rounds);
        } catch (Ports.Unavailable e) {
            out.put("route", "none");
            out.put("status", "deferred");
            out.put("reason", "the route could not be decided: " + e.getMessage());
            out.put("missing", List.of(e.getMessage()));
            record(in, buyer, bodyHash, round, out, null, Set.of());
            throw e;
        }
        out.putAll(d.fields);
        // the answer is what was recorded, so a repeat of this submission gets exactly the same document
        return read(record(in, buyer, bodyHash, round, out, d.specDigest, d.counterexamples));
    }

    /** Every round of an intent, oldest first: the evidence of how it was routed. */
    public List<Map<String, Object>> history(String intentId) {
        if (!intentId.matches(UUID7)) throw new Refused(400, "intent_id: a UUIDv7");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Intents.Round r : store.rounds(intentId)) out.add(read(r.response()));
        if (out.isEmpty()) throw new Refused(404, "no intent " + intentId);
        return out;
    }

    // ---- routing ------------------------------------------------------------------------------------------------

    private record Decision(Map<String, Object> fields, String specDigest, Set<String> counterexamples) {}

    private static Decision none(String reason, List<String> missing) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("route", "none");
        f.put("status", "refused");
        f.put("reason", reason);
        f.put("missing", List.copyOf(missing));
        return new Decision(f, null, Set.of());
    }

    private Decision decide(Intent in, String buyer, List<Intents.Round> earlier) {
        Ports.Mandate m = mandates.get(in.openMandateId()).orElse(null);
        if (m == null) return none("the open mandate is not registered", List.of("a registered open mandate " + in.openMandateId()));
        if (!m.usable())
            return none("the open mandate is " + m.state() + (m.needsEsign() && "registered".equals(m.state()) ? " and awaits its eSign" : ""),
                    List.of("a signed, unrevoked, unexpired open mandate"));
        Packs.Pack pack = packs.pack(in.pack()).filter(Packs.Pack::live).orElse(null);
        if (pack == null)
            return none("no live pack " + in.pack(), List.of("a live pack; templates that can be drafted: " + String.join(", ", packs.templates())));

        // in-house: DIFME's own agent, as closed mandates under this open mandate
        if (pack.mandate() || pack.actionSchema() != null) {
            if (pack.actionSchema() == null) return none(pack.id() + " is not offered through the front door", List.of("an in-house pack with an action schema"));
            if (!pack.actionSchema().equals(m.actionSchema()))
                return none("the open mandate's action schema is " + m.actionSchema() + "; " + pack.id() + " acts under " + pack.actionSchema(),
                        List.of("an open mandate for " + pack.actionSchema()));
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("route", "in_house");
            f.put("status", "in_house");
            f.put("reason", "DIFME's own agent does " + pack.name() + " (" + pack.id() + ") as closed mandates under open mandate " + m.mandateId());
            f.put("missing", List.of());
            f.put("in_house", Map.of("pack", pack.id(), "action_schema", pack.actionSchema(), "closed_mandates", "/v1/mandates/" + m.mandateId() + "/closed",
                    "headroom_minor", m.headroomMinor(), "currency", m.currency()));
            return new Decision(f, null, Set.of());
        }

        // market: a template of this pack, drafted and audited
        Template t = in.template() == null ? null : pack.templates().get(in.template());
        if (t == null)
            return none("no template " + in.template() + " in " + pack.id(),
                    List.of("one of " + pack.id() + "'s templates: " + String.join(", ", new TreeSet<>(pack.templates().keySet()))));
        if (!TASK_ACTION.equals(m.actionSchema()))
            return none("the open mandate does not allow funding tasks on the exchange (its action schema is " + m.actionSchema() + ")",
                    List.of("an open mandate for " + TASK_ACTION));
        String kernel = cfg.kernels().digest("smt-model");
        if (kernel == null || !kernel.matches("sha256:[0-9a-f]{64}"))
            return none("the exchange's verifier has no smt-model kernel", List.of("a verifier on the exchange that serves smt-model"));
        if (providers.serving(1) == 0) return none("no provider on the exchange serves Tier 1 yet", List.of("a registered agent serving Tier 1"));
        long t0 = now.getAsLong();
        if (in.expiresAt() <= t0 || in.expiresAt() > Math.min(m.exp(), t0 + cfg.maxTtlSeconds()))
            return refused(t, "expires_at must be in the future, no later than the open mandate's expiry and at most "
                    + cfg.maxTtlSeconds() + " s ahead");
        if (in.collateralBondMinor() < 0 || in.collateralBondMinor() > Jcs.MAX_SAFE) return refused(t, "collateral_bond_minor: a whole amount, 0 or more");
        Template.Bound bound;
        try {
            bound = t.bind(in.params());
        } catch (Expr.Invalid e) {
            return refused(t, e.getMessage());
        }
        Audit.Report r;
        try {
            r = audit.run(bound, m.headroomMinor());
        } catch (Expr.Invalid e) {
            return refused(t, e.getMessage()); // values whose arithmetic leaves 64 bits in a translation
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Intents.Round e : earlier) seen.addAll(readList(e.counterexamples()));
        Set<String> current = new LinkedHashSet<>();
        r.counterexamples().forEach(c -> current.add(c.id()));
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("route", "market");
        f.put("template", t.pack() + "/" + t.id() + "@" + t.version());
        if (!r.clean()) {
            f.put("status", "needs_changes");
            f.put("reason", "the audit found " + r.findings().size() + " issue(s); tighten the parameters and submit again");
            f.put("missing", r.findings());
            f.put("audit", report(r, 0));
            return new Decision(f, null, current);
        }
        int resolved = (int) seen.stream().filter(id -> !current.contains(id)).count();
        Map<String, Object> spec = spec(in, buyer, m, bound, r, resolved, kernel);
        List<String> errors = schema.apply(spec);
        if (!errors.isEmpty()) throw new IllegalStateException("the draft does not conform to difme.task.spec.v1: " + errors);
        String jcs = Jcs.canonicalize(spec);
        byte[] bytes = jcs.getBytes(StandardCharsets.UTF_8);
        String digest = b64(sha256(bytes));
        f.put("status", "draft");
        f.put("reason", "drafted from " + t.pack() + "/" + t.id() + "; sign it on the trusted surface, then fund it under open mandate " + m.mandateId());
        f.put("missing", List.of());
        f.put("spec", spec);
        f.put("spec_jcs", b64(bytes));
        f.put("spec_digest", digest);
        f.put("audit", report(r, resolved));
        return new Decision(f, digest, current);
    }

    private static Decision refused(Template t, String why) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("route", "market");
        f.put("template", t.pack() + "/" + t.id() + "@" + t.version());
        f.put("status", "refused");
        f.put("reason", why);
        f.put("missing", List.of(why));
        return new Decision(f, null, Set.of());
    }

    private Map<String, Object> spec(Intent in, String buyer, Ports.Mandate m, Template.Bound b, Audit.Report r, int resolved, String kernel) {
        Map<String, Object> verification = new LinkedHashMap<>();
        verification.put("tier", 1);
        verification.put("kernel_digest", kernel);
        verification.put("formal_constraints", r.formalConstraints());
        Map<String, Object> au = new LinkedHashMap<>();
        au.put("translators_agreed", r.translators().size());
        au.put("counterexamples_resolved", resolved);
        au.put("caveat", Audit.CAVEAT);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "difme.task.spec.v1");
        s.put("task_id", in.intentId());
        s.put("buyer", buyer);
        s.put("open_mandate_id", in.openMandateId());
        s.put("objective", in.objective());
        s.put("verification", verification);
        s.put("audit", au);
        s.put("max_fee_minor", b.params().get(b.template().budgetParam()));
        s.put("collateral_bond_minor", in.collateralBondMinor());
        s.put("currency", m.currency());
        s.put("expires_at", in.expiresAt());
        return s;
    }

    private static Map<String, Object> report(Audit.Report r, int resolved) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("translators", r.translators().stream().map(t -> Map.of("name", t.name(), "assertions", t.assertions())).toList());
        a.put("agreement", refutation(r.agreement()));
        a.put("example", r.example());
        a.put("headroom_minor", r.headroomMinor());
        a.put("within_mandate", refutation(r.withinMandate()));
        if (!r.overMandate().isEmpty()) a.put("over_mandate", r.overMandate());
        a.put("adversary", r.adversary().stream().map(FrontDoor::refutation).toList());
        a.put("counterexamples", r.counterexamples().stream().map(c -> Map.of("id", c.id(), "description", c.description(), "model", c.model())).toList());
        a.put("counterexamples_resolved", resolved);
        a.put("findings", r.findings());
        a.put("caveat", Audit.CAVEAT);
        return a;
    }

    private static Map<String, Object> refutation(Audit.Refutation f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("claim", f.claim());
        m.put("holds", f.holds());
        m.put("z3", f.z3Unsat() ? "unsat" : "not unsat");
        m.put("proof_checked", f.proofChecked());
        if (f.proofSha256() != null) m.put("proof_sha256", f.proofSha256());
        m.put("detail", f.detail());
        return m;
    }

    // ---- recording ----------------------------------------------------------------------------------------------

    private String record(Intent in, String buyer, String bodyHash, int round, Map<String, Object> out, String digest, Set<String> counter) {
        long at = now.getAsLong();
        out.put("recorded_at", at);
        String response = write(out);
        store.append(new Intents.Round(in.intentId(), round, in.openMandateId(), buyer, in.pack(), bodyHash, (String) out.get("route"),
                (String) out.get("status"), (String) out.get("reason"), digest, write(List.copyOf(counter)), response, at));
        return response;
    }

    private static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> read(String s) {
        try {
            return JSON.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> readList(String s) {
        try {
            return JSON.readValue(s, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
