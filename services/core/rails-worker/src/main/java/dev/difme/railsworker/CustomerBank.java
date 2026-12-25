package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The bank app's accounts facade (ADR-035/039). Apache Fineract 1.16.1 has no self-service API, so the app does not
 * talk to Fineract: it calls this, through the edge gateway, which checks the customer's token and copies its
 * {@code difme_account} claim into {@code X-Difme-Account} (client-sent copies are removed first). That name is the
 * external id of the customer's savings account; its Fineract client is the customer. Everything here is scoped to
 * that client: an account id, transaction list or payee of another client answers "not found", never "forbidden", so
 * ids cannot be probed. Fineract is called with the worker's own service identity.
 */
public final class CustomerBank {
    /** What the facade needs from the CBS (Fineract implements it). */
    public interface Cbs {
        Fineract.Account existing(String name);
        JsonNode client(long clientId);
        JsonNode clientAccounts(long clientId);
        JsonNode savings(long accountId, boolean transactions);
        JsonNode deposit(long depositId);
        JsonNode payees(long clientId);
        long addPayee(long clientId, String label, String accountName, long limitMinor);
        long transfer(String idempotencyKey, Fineract.Account from, Fineract.Account to, long amountMinor, String note);
    }

    public static final class NotFound extends RuntimeException { NotFound(String m) { super(m); } }
    public static final class Invalid extends RuntimeException { Invalid(String m) { super(m); } }
    /** Allowed in form but refused by a limit or the balance. */
    public static final class Refused extends RuntimeException { Refused(String m) { super(m); } }

    public record Me(long client_id, String display_name, String account) {}
    /** {@code difme.balance.v1}: one balance model in minor units for every account source. */
    public record Balance(String account_ref, String currency, long ledger_minor, long available_spendable_minor,
                          long held_minor, long overdraft_headroom_minor, String as_of) {}
    public record Savings(long id, String account_no, String product, String currency, boolean active, Balance balance) {}
    public record Loan(long id, String account_no, String product, String currency, boolean active, long principal_minor, long outstanding_minor) {}
    /** A term deposit; its money is not spendable, so it is never among the savings. */
    public record Deposit(long id, String account_no, String product, String currency, boolean active, long amount_minor, String matures_on) {}
    public record Accounts(List<Savings> savings, List<Loan> loans, List<Deposit> deposits) {}
    public record Txn(long id, String date, String type, long amount_minor, long running_balance_minor, String description) {}
    public record Payee(long id, String label, String account, long limit_minor) {}
    public record Transfer(long transfer_id, long from_account_id, long payee_id, long amount_minor) {}

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    static final int MAX_PAYEES = 20;

    private final Cbs cbs;
    private final long maxPayeeLimitMinor;
    private final Clock clock;

    public CustomerBank(Cbs cbs, long maxPayeeLimitMinor, Clock clock) {
        this.cbs = cbs;
        this.maxPayeeLimitMinor = maxPayeeLimitMinor;
        this.clock = clock;
    }

    /** The customer behind the gateway's identity header. Settlement and unknown accounts are nobody's. */
    Fineract.Account self(String account) {
        if (account == null || !NAME.matcher(account).matches()) throw new NotFound("no customer for this sign-in");
        if (Fineract.settlement(account)) throw new NotFound("no customer for this sign-in");
        Fineract.Account a = cbs.existing(account);
        if (a == null) throw new NotFound("no customer for this sign-in");
        return a;
    }

    public Me me(String account) {
        Fineract.Account a = self(account);
        JsonNode c = cbs.client(a.clientId());
        if (c == null) throw new NotFound("no customer for this sign-in");
        return new Me(a.clientId(), c.path("displayName").asText(""), account);
    }

    public Accounts accounts(String account) {
        Fineract.Account a = self(account);
        JsonNode all = cbs.clientAccounts(a.clientId());
        List<Savings> savings = new ArrayList<>();
        List<Loan> loans = new ArrayList<>();
        List<Deposit> deposits = new ArrayList<>();
        if (all != null) {
            for (JsonNode s : all.path("savingsAccounts")) {
                if (deposit(s)) {
                    boolean open = s.path("status").path("active").asBoolean(false) || s.path("status").path("matured").asBoolean(false);
                    if (!open) continue;
                    JsonNode d = cbs.deposit(s.path("id").asLong());
                    deposits.add(new Deposit(s.path("id").asLong(), s.path("accountNo").asText(), s.path("productName").asText(),
                            s.path("currency").path("code").asText("INR"), true, minor(d == null ? s.path("accountBalance") : d.path("depositAmount")),
                            d == null ? "" : date(d.path("maturityDate"))));
                    continue;
                }
                JsonNode detail = cbs.savings(s.path("id").asLong(), false);
                savings.add(new Savings(s.path("id").asLong(), s.path("accountNo").asText(), s.path("productName").asText(),
                        s.path("currency").path("code").asText("INR"), s.path("status").path("active").asBoolean(false),
                        balance(detail == null ? s : detail, clock.instant())));
            }
            for (JsonNode l : all.path("loanAccounts")) {
                loans.add(new Loan(l.path("id").asLong(), l.path("accountNo").asText(), l.path("productName").asText(),
                        l.path("currency").path("code").asText("INR"), l.path("status").path("active").asBoolean(false),
                        minor(l.path("originalLoan")), minor(l.path("loanBalance"))));
            }
        }
        return new Accounts(savings, loans, deposits);
    }

    public List<Txn> transactions(String account, long accountId) {
        own(self(account), accountId);
        JsonNode s = cbs.savings(accountId, true);
        List<Txn> out = new ArrayList<>();
        if (s == null) return out;
        for (JsonNode t : s.path("transactions")) {
            if (t.path("reversed").asBoolean(false)) continue;
            JsonNode ty = t.path("transactionType");
            boolean out_ = ty.path("withdrawal").asBoolean(false) || ty.path("feeDeduction").asBoolean(false)
                    || ty.path("withdrawalFee").asBoolean(false) || ty.path("annualFee").asBoolean(false);
            String type = t.path("transfer").isObject() ? (out_ ? "transfer-out" : "transfer-in") : (out_ ? "withdrawal" : "deposit");
            out.add(new Txn(t.path("id").asLong(), date(t.path("date")), type, minor(t.path("amount")), minor(t.path("runningBalance")),
                    ty.path("value").asText(out_ ? "Withdrawal" : "Deposit")));
        }
        return out;
    }

    public List<Payee> payees(String account) {
        return payees(self(account).clientId());
    }

    private List<Payee> payees(long clientId) {
        List<Payee> out = new ArrayList<>();
        for (JsonNode r : cbs.payees(clientId)) {
            long limit;
            try { limit = Long.parseLong(r.path("limit_minor").asText("0")); } catch (NumberFormatException e) { continue; }
            out.add(new Payee(r.path("id").asLong(), r.path("label").asText(), r.path("account_name").asText(), limit));
        }
        return out;
    }

    /** Registers a payee: an existing DIFME customer account, under a per-payee limit no higher than the bank's cap. */
    public Payee addPayee(String account, String label, String payeeAccount, long limitMinor) {
        Fineract.Account me = self(account);
        String l = label == null ? "" : label.strip();
        if (l.isEmpty() || l.length() > 64 || l.chars().anyMatch(Character::isISOControl)) throw new Invalid("label: 1 to 64 printable characters");
        if (payeeAccount == null || !NAME.matcher(payeeAccount).matches()) throw new Invalid("account: a DIFME account name");
        if (limitMinor <= 0) throw new Invalid("limit_minor must be positive");
        if (limitMinor > maxPayeeLimitMinor) throw new Refused("a payee's limit can be at most " + maxPayeeLimitMinor + " minor units");
        if (payeeAccount.equals(account)) throw new Invalid("that is your own account");
        if (Fineract.settlement(payeeAccount) || cbs.existing(payeeAccount) == null) throw new Invalid("no such account");
        List<Payee> have = payees(me.clientId());
        if (have.size() >= MAX_PAYEES) throw new Refused("at most " + MAX_PAYEES + " payees");
        if (have.stream().anyMatch(p -> p.account().equals(payeeAccount))) throw new Refused("that payee is already registered");
        cbs.addPayee(me.clientId(), l, payeeAccount, limitMinor);
        // the row id is read back (an account appears once per customer), not taken from the create answer
        return payees(me.clientId()).stream().filter(p -> p.account().equals(payeeAccount)).findFirst()
                .orElseThrow(() -> new IllegalStateException("payee not recorded"));
    }

    /**
     * Moves money from one of the customer's savings accounts to a registered payee, within the payee's limit and the
     * available balance. The idempotency key is scoped to the customer, so one customer's key never answers for
     * another's transfer.
     */
    public Transfer transfer(String account, String idempotencyKey, long fromAccountId, long payeeId, long amountMinor, String note) {
        Fineract.Account me = self(account);
        if (idempotencyKey == null || !KEY.matcher(idempotencyKey).matches()) throw new Invalid("Idempotency-Key: 8 to 128 of [A-Za-z0-9._:-]");
        if (amountMinor <= 0) throw new Invalid("amount_minor must be positive");
        String n = note == null ? "" : note.strip();
        if (n.length() > 140 || n.chars().anyMatch(Character::isISOControl)) throw new Invalid("note: at most 140 printable characters");
        JsonNode from = own(me, fromAccountId);
        if (deposit(from)) throw new NotFound("no such account");
        Payee p = payees(me.clientId()).stream().filter(x -> x.id() == payeeId).findFirst().orElseThrow(() -> new NotFound("no such payee"));
        if (amountMinor > p.limit_minor()) throw new Refused("above this payee's limit of " + p.limit_minor() + " minor units");
        Balance b = balance(cbs.savings(fromAccountId, false), clock.instant());
        if (amountMinor > b.available_spendable_minor()) throw new Refused("not enough available balance");
        Fineract.Account to = cbs.existing(p.account());
        if (to == null) throw new Refused("the payee's account is closed");
        long office = from.path("officeId").asLong(0);
        Fineract.Account src = new Fineract.Account(fromAccountId, me.clientId(), office == 0 ? me.officeId() : office, "", 0);
        long id = cbs.transfer("bank-" + me.clientId() + "-" + idempotencyKey, src, to, amountMinor,
                n.isEmpty() ? "To " + p.label() : "To " + p.label() + ": " + n);
        return new Transfer(id, fromAccountId, payeeId, amountMinor);
    }

    /** The savings account if it is this customer's; otherwise "not found" (ids of other customers are not revealed). */
    private JsonNode own(Fineract.Account me, long accountId) {
        JsonNode all = cbs.clientAccounts(me.clientId());
        if (all != null) for (JsonNode s : all.path("savingsAccounts")) if (s.path("id").asLong() == accountId) return s;
        throw new NotFound("no such account");
    }

    /** Fineract lists term deposits among a client's savings accounts; {@code depositType} tells them apart. */
    static boolean deposit(JsonNode s) { return s.path("depositType").path("id").asInt(100) != 100; }

    /** Fineract's savings view to the canonical balance (ledger, available, held, overdraft headroom). */
    static Balance balance(JsonNode s, Instant now) {
        JsonNode sum = s.path("summary");
        long ledger = minor(sum.has("accountBalance") ? sum.path("accountBalance") : s.path("accountBalance"));
        long held = Math.max(minor(s.path("savingsAmountOnHold")), minor(s.path("onHoldFunds")));
        long headroom = 0;
        if (s.path("allowOverdraft").asBoolean(false)) headroom = Math.max(0, minor(s.path("overdraftLimit")) - Math.max(0, -ledger));
        long available = sum.has("availableBalance") ? minor(sum.path("availableBalance")) : ledger - held;
        long spendable = Math.max(0, available) + headroom;
        String ref = s.path("accountNo").asText(Long.toString(s.path("id").asLong()));
        return new Balance(ref, s.path("currency").path("code").asText("INR"), ledger, spendable, held, headroom, now.toString());
    }

    static long minor(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return 0;
        BigDecimal v = n.isNumber() ? n.decimalValue() : new BigDecimal(n.asText("0"));
        return v.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_EVEN).longValueExact();
    }

    static String date(JsonNode d) {
        if (d.isArray() && d.size() == 3) return String.format("%04d-%02d-%02d", d.get(0).asInt(), d.get(1).asInt(), d.get(2).asInt());
        return d.asText("");
    }
}
