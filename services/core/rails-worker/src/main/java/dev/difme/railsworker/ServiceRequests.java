package dev.difme.railsworker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.schema.Schemas;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * The bank's side of the service requests that agents start at the open-finance gateway (ADR-040). The gateway holds the
 * grant and the customer's confirmation; this carries the request out in core banking and keeps one row per request
 * (client datatable difme_service_request), which is also the bank's own record of who allowed it.
 *
 * <p>Deposits are Fineract fixed deposits, paid from and back to the customer's own account. Contact details are the
 * Fineract client's. A dispute opens the dispute case that bank staff work in Fluxnova. Fineract 1.16.1 knows no nominee
 * and no cheque book: for those two the row is the record.
 *
 * <p>A request is known by its id, so the gateway may send it again after a lost answer. Each step looks at what core
 * banking already has before it acts. Only one replica may run (as for {@link Delegation}): the lock is in memory.
 */
public final class ServiceRequests {
    /** What this needs of core banking beyond {@link CustomerBank.Cbs}; Fineract implements it. */
    public interface Desk {
        JsonNode serviceRequests(long clientId);
        long addServiceRequest(long clientId, String requestId, String verb, String body, String authority);
        void setServiceRequest(long clientId, long rowId, String state, String result);
        long depositProduct();
        JsonNode deposit(long depositId);
        long applyForDeposit(long clientId, long product, String externalId, long account, long amountMinor, int months, boolean renew);
        void approveDeposit(long depositId);
        void activateDeposit(long depositId);
        /** Takes back an approved application that could not be paid for. */
        void dropDeposit(long depositId);
        void closeDeposit(long depositId, boolean matured, long toAccount);
        void updateContact(long clientId, String email, String mobile);
    }

    /** Where bank staff work a dispute; opening it again under the same key changes nothing. */
    @FunctionalInterface
    public interface Cases { void open(String key, Map<String, String> variables); }

    /** {@code result} for DONE, {@code reason} for REFUSED. */
    public record Answer(String request_id, String verb, String state, JsonNode result, String reason) {}

    /** The bank does not take the gateway's word that nobody needed to be asked, except for these (Actions.UNPROMPTED). */
    static final Set<String> UNPROMPTED = Set.of("raise_dispute", "stop_cheque");
    static final Set<String> VERBS = Set.of("open_deposit", "close_deposit", "update_nominee", "raise_dispute", "stop_cheque", "update_contact");
    private static final String UUID7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(ServiceRequests.class);

    private static final class No extends RuntimeException { No(String m) { super(m, null, false, false); } }

    private final CustomerBank bank;
    private final CustomerBank.Cbs cbs;
    private final Desk desk;
    private final Cases cases;
    private final Clock clock;
    private final Schemas schemas = new Schemas();
    private final Object[] locks = new Object[64];

    public ServiceRequests(CustomerBank bank, CustomerBank.Cbs cbs, Desk desk, Cases cases, Clock clock) {
        this.bank = bank;
        this.cbs = cbs;
        this.desk = desk;
        this.cases = cases;
        this.clock = clock;
        java.util.Arrays.setAll(locks, i -> new Object());
    }

    /**
     * Carries a request out, once. {@code confirmation} is the id of the customer's confirmation on their trusted surface,
     * null when the gateway asked nobody. Throws IllegalStateException when core banking gives no answer: send it again.
     */
    public Answer handle(String account, String id, String verb, JsonNode body, String grantId, String confirmation) {
        if (id == null || !id.matches(UUID7)) throw new CustomerBank.Invalid("id: a UUIDv7");
        if (verb == null || !VERBS.contains(verb)) throw new CustomerBank.Invalid("verb: unknown");
        if (grantId == null || !grantId.matches(UUID7)) throw new CustomerBank.Invalid("grant_id: a UUIDv7");
        if (confirmation != null && !confirmation.matches("[A-Za-z0-9._-]{8,64}")) throw new CustomerBank.Invalid("confirmation: 8 to 64 of A-Z a-z 0-9 . _ -");
        if (confirmation == null && !UNPROMPTED.contains(verb)) throw new CustomerBank.Invalid("confirmation: the customer confirms every " + verb);
        List<String> errors = schemas.validate(Schemas.BASE + "difme.service." + verb.replace('_', '-') + ".v1.json", body);
        if (!errors.isEmpty()) throw new CustomerBank.Invalid(errors.get(0));
        Fineract.Account me = bank.self(account);
        synchronized (locks[(int) (me.clientId() % locks.length)]) {
            JsonNode rows = desk.serviceRequests(me.clientId()), row = null;
            for (JsonNode r : rows) if (id.equals(r.path("request_id").asText())) row = r;
            boolean again = row != null;
            long rowId;
            if (again) {
                if (!verb.equals(row.path("verb").asText()) || !body.equals(read(row.path("body").asText()))) throw new CustomerBank.Refused("this id was used for another request");
                String state = row.path("state").asText();
                if (!state.equals("RECEIVED")) return answer(id, verb, state, read(row.path("result").asText()));
                rowId = row.path("id").asLong();
            } else {
                String authority = grantId + (confirmation == null ? "" : " " + confirmation);
                try {
                    rowId = desk.addServiceRequest(me.clientId(), id, verb, body.toString(), authority);
                } catch (Fineract.Rejected e) {     // not this request's fault: without its table the bank takes none
                    throw new IllegalStateException("the service request was not recorded", e);
                }
            }
            String state = "DONE";
            ObjectNode result;
            try {
                result = act(me, id, verb, body, rows, again);
            } catch (No e) {
                state = "REFUSED";
                result = JSON.createObjectNode().put("reason", e.getMessage());
            } catch (Fineract.Insufficient e) {
                state = "REFUSED";
                result = JSON.createObjectNode().put("reason", "not enough available balance");
            } catch (Fineract.Rejected e) {
                // core banking's own words can name another customer (a mobile number already in use): not for an agent
                LOG.warnf("service request %s (%s) refused by core banking", id, verb);
                state = "REFUSED";
                result = JSON.createObjectNode().put("reason", "the bank could not accept these details");
            }
            desk.setServiceRequest(me.clientId(), rowId, state, result.toString());
            return answer(id, verb, state, result);
        }
    }

    private static Answer answer(String id, String verb, String state, JsonNode r) {
        return state.equals("DONE") ? new Answer(id, verb, state, r, null) : new Answer(id, verb, state, null, r.path("reason").asText("refused"));
    }

    private static JsonNode read(String s) {
        try {
            return JSON.readTree(s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("a service request's record is unreadable", e);
        }
    }

    private ObjectNode act(Fineract.Account me, String id, String verb, JsonNode b, JsonNode rows, boolean again) {
        ObjectNode none = JSON.createObjectNode();
        switch (verb) {
            case "open_deposit": return openDeposit(me, id, b);
            case "close_deposit": return closeDeposit(me, b.path("deposit_ref").asText(), again);
            case "update_contact":
                desk.updateContact(me.clientId(), b.path("email").asText(null), b.path("mobile").asText(null));
                return none;
            case "update_nominee":
                if (own(me, b.path("account_ref").asText()) == null) throw new No("no such account");
                return none;
            case "raise_dispute": return dispute(me, id, b, rows);
            default: return none;                    // stop_cheque: the row is the stop
        }
    }

    /** One of the customer's savings accounts or deposits by its account number, null when it is not theirs. */
    private JsonNode own(Fineract.Account me, String accountNo) {
        for (JsonNode s : cbs.clientAccounts(me.clientId()).path("savingsAccounts")) if (accountNo.equals(s.path("accountNo").asText())) return s;
        return null;
    }

    private ObjectNode openDeposit(Fineract.Account me, String id, JsonNode b) {
        long deposit = 0;
        for (JsonNode s : cbs.clientAccounts(me.clientId()).path("savingsAccounts")) if (id.equals(s.path("externalId").asText())) deposit = s.path("id").asLong();
        long amount = b.path("amount_minor").asLong();
        if (deposit == 0) {
            JsonNode from = cbs.savings(me.id(), false);
            if (from == null) throw new No("the account is closed");
            CustomerBank.Balance have = CustomerBank.balance(from, clock.instant());
            if (!have.currency().equals(b.path("currency").asText())) throw new No("the account is in another currency");
            // a deposit is paid from the customer's own money, never from an overdraft
            if (amount > have.available_spendable_minor() - have.overdraft_headroom_minor()) throw new No("not enough available balance");
            deposit = desk.applyForDeposit(me.clientId(), desk.depositProduct(), id, me.id(), amount, b.path("tenure_months").asInt(), b.path("on_maturity").asText().equals("renew"));
        }
        JsonNode st = desk.deposit(deposit).path("status");
        if (st.path("submittedAndPendingApproval").asBoolean()) desk.approveDeposit(deposit);
        if (st.path("submittedAndPendingApproval").asBoolean() || st.path("approved").asBoolean()) {
            try {
                desk.activateDeposit(deposit);
            } catch (Fineract.Rejected | Fineract.Insufficient e) {   // the money went elsewhere meanwhile
                desk.dropDeposit(deposit);
                throw e;
            }
        }
        JsonNode d = desk.deposit(deposit);
        return JSON.createObjectNode().put("deposit_ref", d.path("accountNo").asText()).put("matures_on", CustomerBank.date(d.path("maturityDate")));
    }

    private ObjectNode closeDeposit(Fineract.Account me, String ref, boolean again) {
        JsonNode s = own(me, ref);
        if (s == null || !CustomerBank.deposit(s)) throw new No("no such deposit");
        long deposit = s.path("id").asLong();
        JsonNode st = desk.deposit(deposit).path("status");
        boolean matured = st.path("matured").asBoolean();
        if (matured || st.path("active").asBoolean()) desk.closeDeposit(deposit, matured, me.id());
        else if (!again) throw new No("the deposit is not open");      // on a second try it is this request that closed it
        return JSON.createObjectNode();
    }

    private ObjectNode dispute(Fineract.Account me, String id, JsonNode b, JsonNode rows) {
        String ref = b.path("transaction_ref").asText();
        for (JsonNode r : rows)
            if (r.path("verb").asText().equals("raise_dispute") && r.path("state").asText().equals("DONE") && ref.equals(read(r.path("body").asText()).path("transaction_ref").asText()))
                throw new No("this transaction is already disputed");
        JsonNode txn = null;
        for (JsonNode s : cbs.clientAccounts(me.clientId()).path("savingsAccounts")) {
            JsonNode a = cbs.savings(s.path("id").asLong(), true);
            if (a != null) for (JsonNode t : a.path("transactions")) if (ref.equals(t.path("id").asText()) && !t.path("reversed").asBoolean()) txn = t;
        }
        if (txn == null) throw new No("no such transaction");
        Map<String, String> v = new java.util.TreeMap<>(Map.of("requestId", id, "clientId", Long.toString(me.clientId()), "transactionRef", ref,
                "amountMinor", Long.toString(CustomerBank.minor(txn.path("amount"))), "reason", b.path("reason").asText()));
        if (b.hasNonNull("note")) v.put("note", b.path("note").asText());
        cases.open(id, v);
        return JSON.createObjectNode();
    }
}
