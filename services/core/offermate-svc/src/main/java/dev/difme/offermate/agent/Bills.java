package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Bill;
import dev.difme.offermate.agent.Model.BillApproval;
import dev.difme.offermate.agent.Model.BillIn;
import dev.difme.offermate.agent.Model.BillLimitIn;
import dev.difme.offermate.agent.Model.BillReturnIn;
import dev.difme.offermate.agent.Model.Biller;
import dev.difme.offermate.agent.Model.Billers;
import dev.difme.offermate.agent.Model.Due;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * Household bills (ADR-043). The shopper names a biller and their account with it, and agrees once, in their bank's app, to
 * a monthly limit for that one account. From then on the agent pays each month's bill inside the limit; the bank's rail
 * enforces it: one payment a month, to that payee only. A bill above the limit is left to the shopper. Billers and rail are
 * simulated, and every answer says so.
 *
 * <p>The account number and the bank's tokens are kept sealed under the address key. What is about to be paid is written
 * down first, and the bank's idempotency key follows from it, so a restart asks about the same payment again.
 */
public final class Bills {
    public static final int MAX_BILLS = 8;
    public static final long MIN_LIMIT = 10_000, MAX_LIMIT = 10_000_000;
    static final long DAY = 86_400_000L, BILLERS_LAST = 600_000L;
    public static final long LATER = 300_000L;
    private static final long VALID_DAYS = 365;
    private static final Pattern ACCOUNT = Pattern.compile("^[A-Za-z0-9-]{4,30}$"), TWELVE = Pattern.compile("\\d{12}"), CODE = Pattern.compile("^[A-Za-z0-9._~-]{16,512}$");
    private static final Logger LOG = Logger.getLogger(Bills.class);

    /** What the store keeps of one bill. */
    public static final class Kept {
        public String billerId, billerName, category, account, accountMasked;
        /** NONE, ACTIVE, or ENDED (expired, or withdrawn at the bank). */
        public String permission = "NONE";
        public Long limitMinor, validUntilMs;
        public Asked asked;
        public Grant grant;
        /** Replaced permissions the bank has not been told to end yet. */
        public List<Grant> old = new ArrayList<>();
        public Due due;
        public String billId, payee;
        public Paying paying;
        /** The month the shopper was told that the bill is above the limit. */
        public String told;
        /** The bill the bank or the biller refused: the agent leaves it to the shopper, and says why. */
        public String refused, refusedWhy;
        /** Payments refused for that bill; each new try is a new payment. */
        public int tries;
    }

    /** {@code verifier}, {@code refresh}: sealed. */
    public record Asked(String verifier, long limitMinor, String payee, long expiresAtMs, long validUntilMs) {}

    public record Grant(String id, String refresh, String mandateId, String payee) {}

    /** {@code grant}: the permission it is paid under, also when another replaces it meanwhile. */
    public record Paying(String billId, long amountMinor, Grant grant) {}

    private final Context x;
    private final Ports.Billing billing;
    private final Ports.Bank bank;
    private final SecureRandom random = new SecureRandom();
    private volatile List<Biller> billers = List.of();
    private volatile long billersAt = Long.MIN_VALUE;

    /** {@code billing}, {@code bank}: null where bills are not switched on. */
    public Bills(Context x, Ports.Billing billing, Ports.Bank bank) {
        this.x = x;
        this.billing = billing;
        this.bank = bank;
    }

    private void on() {
        if (billing == null || bank == null) throw new Problem(404, "Paying bills isn't available here.");
    }

    /** How the bank's gateway registers this agent. */
    public JsonNode client() {
        on();
        return bank.client();
    }

    // ---- what the shopper sees and does ------------------------------------------------------------------------------

    public Billers list(String sub) {
        List<Bill> kept = new ArrayList<>();
        for (Store.KeptBill b : x.store().bills(sub)) kept.add(view(b.id(), b.doc()));
        List<Biller> known = List.of();
        if (billing != null && bank != null) {
            try {
                known = billers();
            } catch (Ports.Unavailable | Ports.Refused e) {
                LOG.warnf("billers not read: %s", e.getMessage());
            }
        }
        return new Billers(!known.isEmpty(), known, kept, true);
    }

    private List<Biller> billers() {
        if (x.now() - billersAt < BILLERS_LAST && !billers.isEmpty()) return billers;
        List<Biller> l = new ArrayList<>();
        for (JsonNode b : billing.billers())
            l.add(new Biller(b.path("biller_id").asText(), b.path("name").asText(), b.path("category").asText(), b.path("account_format").asText()));
        billersAt = x.now();
        return billers = List.copyOf(l);
    }

    public Bill add(String sub, BillIn in) {
        on();
        Biller b = billers().stream().filter(y -> y.id().equals(in.billerId())).findFirst().orElseThrow(() -> Problem.notFound("biller"));
        String account = in.account() == null ? "" : in.account().strip();
        if (TWELVE.matcher(account.replace("-", "")).find())
            throw new Problem(422, "That looks like an identity number. Enter the account number printed on your bill.");
        if (!ACCOUNT.matcher(account).matches()) throw wrongAccount(b);
        Kept k = new Kept();
        k.billerId = b.id();
        k.billerName = b.name();
        k.category = b.category();
        k.accountMasked = "•••• " + account.substring(account.length() - (account.length() < 8 ? 2 : 4));
        fetch(k, b, account);
        String id = Ids.uuid7(x.now());
        k.account = seal(sub, id, account);
        String same = Jose.b64(x.keys().subjectDigest(("bill:" + sub + ":" + b.id() + ":" + account).getBytes(StandardCharsets.UTF_8)));
        switch (x.store().addBill(sub, id, same, k, MAX_BILLS, x.now() + DAY)) {
            case SAME -> throw new Problem(409, "You already added this account.");
            case FULL -> throw new Problem(409, "You can keep up to " + MAX_BILLS + " accounts. Remove one first.");
            default -> { }
        }
        return view(id, k);
    }

    private static Problem wrongAccount(Biller b) {
        return new Problem(422, b.name() + " has no such account. Its numbers look like this: " + b.accountFormat() + ".");
    }

    /** Asks the bank for the monthly limit; the shopper answers in its app, at the address given back. */
    public BillApproval limit(String sub, String id, BillLimitIn in) {
        on();
        if (in.monthlyMaxMinor() < MIN_LIMIT || in.monthlyMaxMinor() > MAX_LIMIT)
            throw new Problem(422, "Choose a monthly limit from " + Pricing.rupees(MIN_LIMIT) + " to " + Pricing.rupees(MAX_LIMIT) + ".");
        return held(sub, id, k -> {
            if (k.payee == null) throw new Problem(409, "Nothing is due on this account yet. Set the limit when the first bill is in.");
            long max = in.monthlyMaxMinor(), until = x.now() + VALID_DAYS * DAY;
            byte[] r = new byte[32], v = new byte[32];
            random.nextBytes(r);
            random.nextBytes(v);
            String state = Jose.b64(r), verifier = Jose.b64(v);
            ObjectNode d = Jose.JSON.createObjectNode().put("type", "payment_initiation").put("mode", "user_consented").put("rail", "recurring").put("payee", k.payee)
                    .put("category", "bills").put("currency", "INR").put("per_payment_minor", max).put("per_period_minor", max).put("period", "month").put("period_count", 1)
                    .put("total_minor", max * 12).put("not_after", until / 1000);
            Ports.Bank.Asked a = bank.ask(d, state, verifier);
            k.asked = new Asked(seal(sub, id, verifier), max, k.payee, a.expiresAtMs(), until);
            x.store().askedBill(id, digest(state));
            return new BillApproval(a.url(), a.expiresAtMs());
        });
    }

    /**
     * The bank sent the shopper back with its answer. Only the shopper who asked can bring it: someone who approves on a
     * stranger's link does not end up paying the stranger's bills. Then this month's bill is paid.
     */
    public Bill back(String sub, BillReturnIn in) {
        on();
        if (in.state() == null || in.state().length() > 100 || !bank.issuer().equals(in.iss())) throw gone();
        String id = x.store().billAsked(sub, digest(in.state())).orElseThrow(Bills::gone);
        held(sub, id, k -> {
            Asked a = k.asked;
            if (a == null) throw gone();
            if (in.code() == null) {
                k.asked = null;
                return null;
            }
            if (!CODE.matcher(in.code()).matches()) throw gone();
            Ports.Bank.Granted g;
            try {
                g = bank.redeem(in.code(), open(sub, id, a.verifier()));
            } catch (Ports.Refused e) {
                k.asked = null;
                throw gone();
            }
            String mandate = null;
            for (JsonNode m : bank.mandates(g.access())) if (a.payee().equals(m.path("payee").asText()) && "ACTIVE".equals(m.path("state").asText("ACTIVE"))) mandate = m.path("mandate_id").asText();
            if (mandate == null) throw new Ports.Unavailable("open-finance gateway: a permission without its mandate");
            if (k.grant != null) k.old.add(k.grant);
            k.grant = new Grant(g.grantId(), seal(sub, id, g.refresh()), mandate, a.payee());
            k.asked = null;
            k.permission = "ACTIVE";
            k.limitMinor = a.limitMinor();
            k.validUntilMs = a.validUntilMs();
            return null;
        });
        if (in.code() == null) return get(sub, id);
        try {
            return pay(sub, id);
        } catch (Ports.Unavailable | Ports.Refused e) {                        // the limit is set; the worker pays
            LOG.warnf("bill %s: to be paid at the next pass: %s", id, e.getMessage());
            return get(sub, id);
        }
    }

    private static Problem gone() {
        return new Problem(404, "That approval isn't yours or has ended. Set the limit again.");
    }

    /** The shopper asks: looks at the bill again and pays it when it is due and inside the limit, also after a refusal. */
    public Bill pay(String sub, String id) {
        on();
        return held(sub, id, k -> {
            carry(sub, id, k, true);
            return view(id, k);
        });
    }

    /** Ends the permission at the bank, then forgets the account. */
    public void remove(String sub, String id) {
        on();
        held(sub, id, k -> {
            if (k.paying != null) throw new Problem(409, "This bill is being paid. Remove the account once that is done.");
            if (k.grant != null) k.old.add(k.grant);
            k.grant = null;
            k.permission = "ENDED";
            endOld(sub, id, k);
            return null;
        });
        x.store().removeBill(sub, id);
    }

    private Bill get(String sub, String id) {
        return x.store().bill(sub, id).map(k -> view(id, k)).orElseThrow(() -> Problem.notFound("bill"));
    }

    // ---- the agent's own work ----------------------------------------------------------------------------------------

    /** The worker's look at one account: once a day, sooner while a payment is under way. */
    public void carry(String sub, String id) {
        if (billing == null || bank == null) return;
        try {
            held(sub, id, k -> {
                carry(sub, id, k, false);
                return null;
            });
        } catch (Problem e) {
            LOG.debugf("bill %s: %s", id, e.getMessage());                    // someone else holds it, or it was removed
        }
    }

    private void carry(String sub, String id, Kept k, boolean asked) {
        if (k.paying == null && !k.old.isEmpty()) {
            try {
                endOld(sub, id, k);
            } catch (Ports.Unavailable | Ports.Refused e) {
                LOG.warnf("bill %s: a replaced permission is not ended yet: %s", id, e.getMessage());
            }
        }
        if (k.paying == null && !due(sub, id, k, asked)) return;
        try {
            settle(sub, id, k);
        } catch (Ports.Refused e) {
            String why = e.body == null ? "" : e.body.path("error").asText();
            // the bank no longer knows the permission: it expired, or the shopper withdrew it there
            if (!"invalid_grant".equals(why) && !"invalid_token".equals(why) && e.status != 404) throw e;
            boolean replaced = !k.paying.grant().equals(k.grant);
            k.paying = null;
            if (replaced) return;
            k.permission = "ENDED";
            x.notify(sub, "Your bank no longer lets your agents pay " + k.billerName + ". Set a new limit to carry on.");
        }
    }

    /** Reads the bill; true when it is to be paid now. */
    private boolean due(String sub, String id, Kept k, boolean asked) {
        fetch(k, new Biller(k.billerId, k.billerName, k.category, ""), open(sub, id, k.account));
        if ("ACTIVE".equals(k.permission) && (x.now() >= k.validUntilMs || k.payee != null && !k.payee.equals(k.grant.payee()))) k.permission = "ENDED";
        if (!"ACTIVE".equals(k.permission) || k.due == null || !"DUE".equals(k.due.state())) return false;
        if (!k.billId.equals(k.refused)) {
            k.refused = k.refusedWhy = null;
            k.tries = 0;
        } else if (!asked) {
            k.due = k.due.because(k.refusedWhy);
            return false;
        }
        if (k.due.amountMinor() > k.limitMinor) {
            k.due = k.due.because("Above your monthly limit");
            if (!k.due.period().equals(k.told)) x.notify(sub, "Your " + k.billerName + " bill of " + Pricing.rupees(k.due.amountMinor()) + " is above your monthly limit, so your agents didn't pay it.");
            k.told = k.due.period();
            return false;
        }
        k.paying = new Paying(k.billId, k.due.amountMinor(), k.grant);
        x.store().keepBill(id, k);                                             // before any money moves
        return true;
    }

    private void settle(String sub, String id, Kept k) {
        Paying p = k.paying;
        String mandate = p.grant().mandateId(), access = bank.session(open(sub, id, p.grant().refresh()));
        String key = "bill-" + Jose.b64(Jose.sha256((mandate + "\n" + p.billId() + "\n" + p.amountMinor() + (k.tries == 0 ? "" : "\n" + k.tries)).getBytes(StandardCharsets.UTF_8)));
        JsonNode paid = bank.pay(access, key, Jose.JSON.createObjectNode().put("mandate_id", mandate).put("amount_minor", p.amountMinor())
                .put("payee", p.grant().payee()).put("category", "bills"));
        switch (paid.path("state").asText()) {
            case "SETTLED" -> { }
            case "HELD" -> {
                k.due = k.due.is("WAITING", null, "Your bank asks you to confirm this payment in its app");
                return;
            }
            case "REFUSED" -> {
                refused(sub, k, "Your bank didn't allow this payment", "Your bank didn't allow the payment of your " + k.billerName + " bill. You can try again under Bills.");
                return;
            }
            default -> throw new Ports.Unavailable("open-finance gateway: no outcome for a payment");
        }
        try {
            read(k, billing.pay(p.billId(), mandate, paid.path("payment_id").asText()));
        } catch (Ports.Refused e) {                                            // the engine sends money it can't use back
            LOG.warnf("bill %s: not taken: %s", id, e.reason());
            sentBack(sub, k);
            return;
        }
        if ("PAYING".equals(k.due.state())) return;
        if (!"PAID".equals(k.due.state())) {
            sentBack(sub, k);
            return;
        }
        k.paying = null;
        x.notify(sub, "Your agent paid your " + k.billerName + " bill of " + Pricing.rupees(p.amountMinor()) + " (simulated).");
    }

    private void sentBack(String sub, Kept k) {
        refused(sub, k, "The biller didn't take it; the money goes back to your account",
                k.billerName + " didn't take this month's payment. The money goes back to your account. You can try again under Bills.");
    }

    /** Told once; the agent doesn't move the money out and back every day. The shopper may ask for another try. */
    private void refused(String sub, Kept k, String why, String notice) {
        k.refused = k.paying.billId();
        k.refusedWhy = why;
        k.tries++;
        k.paying = null;
        k.due = k.due.is("DUE", null, why);
        x.notify(sub, notice);
    }

    private void endOld(String sub, String id, Kept k) {
        while (!k.old.isEmpty()) {
            Grant g = k.old.get(0);
            try {
                bank.end(bank.session(open(sub, id, g.refresh())), g.id());
            } catch (Ports.Refused e) {
                if (e.status >= 500 || e.status == 429) throw e;                // anything else: it has already ended
            }
            k.old.remove(0);
        }
    }

    private void fetch(Kept k, Biller b, String account) {
        try {
            read(k, billing.fetch(b.id(), account));
        } catch (Ports.Refused e) {
            switch (e.reason()) {
                case "nothing_due" -> k.due = null;
                case "invalid_account", "unknown_biller" -> throw wrongAccount(b);
                default -> throw e;
            }
        }
    }

    private static void read(Kept k, JsonNode b) {
        String state = b.path("state").asText();
        if (!List.of("DUE", "PAYING", "PAID", "REFUSED").contains(state) || !b.path("amount_minor").isIntegralNumber()) throw new Ports.Unavailable("commerce engine: not a bill");
        k.billId = b.path("bill_id").asText();
        k.payee = b.path("payee").asText();
        k.due = new Due(b.path("period").asText(), b.path("amount_minor").asLong(), b.path("due_on").asText(), state, b.path("receipt").asText(null), b.path("reason").asText(null));
    }

    // ---- keeping -----------------------------------------------------------------------------------------------------

    /** Works on a bill nobody else is working on, and keeps what became of it, also when the work fails part way. */
    private <T> T held(String sub, String id, Function<Kept, T> work) {
        if (x.store().bill(sub, id).isEmpty()) throw Problem.notFound("bill");
        if (!x.store().leaseBill(id, x.now())) throw new Problem(409, "Your agents are busy with this bill. Please try again in a moment.");
        long next = x.now() + LATER;
        try {
            Kept k = x.store().bill(sub, id).orElseThrow(() -> Problem.notFound("bill"));
            boolean done = false;
            try {
                T r = work.apply(k);
                done = true;
                return r;
            } finally {
                x.store().keepBill(id, k);
                if (done && k.paying == null && k.old.isEmpty()) next = x.now() + DAY;
            }
        } finally {
            x.store().unleaseBill(id, next);
        }
    }

    private Bill view(String id, Kept k) {
        boolean asked = k.asked != null && k.asked.expiresAtMs() > x.now();
        String permission = "ACTIVE".equals(k.permission) && x.now() < k.validUntilMs ? "ACTIVE" : asked ? "ASKED" : "ACTIVE".equals(k.permission) ? "ENDED" : k.permission;
        boolean active = permission.equals("ACTIVE");
        return new Bill(id, k.billerId, k.billerName, k.category, k.accountMasked, permission, active ? k.limitMinor : null, active ? k.validUntilMs : null, k.due, true);
    }

    private static String digest(String state) {
        return Jose.b64(Jose.sha256(state.getBytes(StandardCharsets.UTF_8)));
    }

    private String seal(String sub, String id, String plain) {
        return Jose.b64(x.keys().seal(plain.getBytes(StandardCharsets.UTF_8), aad(sub, id)));
    }

    private String open(String sub, String id, String sealed) {
        return new String(x.keys().open(Jose.unb64(sealed), aad(sub, id)), StandardCharsets.UTF_8);
    }

    private static byte[] aad(String sub, String id) {
        return ("offermate:bill:" + sub + ":" + id).getBytes(StandardCharsets.UTF_8);
    }
}
