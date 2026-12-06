package dev.difme.core.saga.lending;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The loan book in Fineract: active loans with their outstanding balance, days past due (from the overdue-since date,
 * else Fineract's delinquency) and collateral value; and the provision posted as a balanced journal entry (debit the
 * provision expense GL, credit the provision reserve GL; reversed when the requirement falls).
 */
public final class FineractBook {
    /** The Fineract REST call (LoanActivitiesImpl.call: auth, tenant header, JSON). */
    public interface Api { JsonNode call(String method, String path, JsonNode body) throws IOException, InterruptedException; }

    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH);
    private final Api api;
    private final LendingPolicy.Gl gl;

    public FineractBook(Api api, LendingPolicy.Gl gl) {
        this.api = api;
        this.gl = gl;
    }

    /** The active book: loans, and the Fineract fund (co-lending partner) of each loan that carries one. */
    public record Book(List<Irac.Loan> loans, java.util.Map<String, String> funds) {}

    /** A repayment on a loan (principal and interest portions); reversed when undone in Fineract. */
    public record Repayment(String id, long principalMinor, long interestMinor, boolean reversed) {}

    public List<Irac.Loan> loans(LocalDate today) throws IOException, InterruptedException {
        return read(today).loans();
    }

    public Book read(LocalDate today) throws IOException, InterruptedException {
        List<Irac.Loan> out = new ArrayList<>();
        java.util.Map<String, String> funds = new java.util.HashMap<>();
        for (int offset = 0; ; offset += 200) {
            JsonNode page = api.call("GET", "loans?limit=200&offset=" + offset + "&loanStatus=300&associations=collateral", null);
            JsonNode items = page.path("pageItems");
            for (JsonNode l : items) {
                Irac.Loan loan = loan(l, today);
                if (loan == null) continue;
                out.add(loan);
                String fund = l.path("fundName").asText("");
                if (!fund.isEmpty()) funds.put(l.path("id").asText(), fund);
            }
            if (items.size() < 200) return new Book(out, funds);
        }
    }

    /** One loan as the daily run reads it; null when it is not active or nothing is outstanding. */
    public Irac.Loan loan(String loanId, LocalDate today) throws IOException, InterruptedException {
        return loan(api.call("GET", "loans/" + loanId + "?associations=collateral", null), today);
    }

    static Irac.Loan loan(JsonNode l, LocalDate today) {
        if (!l.path("status").path("active").asBoolean(true)) return null;
        JsonNode s = l.path("summary");
        long outstanding = minor(s.path("totalOutstanding"));
        if (outstanding <= 0) return null;
        int dpd;
        JsonNode since = s.path("overdueSinceDate");
        if (since.isArray() && since.size() == 3)
            dpd = (int) ChronoUnit.DAYS.between(LocalDate.of(since.get(0).asInt(), since.get(1).asInt(), since.get(2).asInt()), today);
        else dpd = l.path("delinquent").path("delinquentDays").asInt(0);
        long security = 0;
        for (JsonNode c : l.path("collateral")) security += minor(c.path("value"));
        return new Irac.Loan(l.path("id").asText(), l.path("clientId").asText(), outstanding, security, Math.max(0, dpd), null,
                false, l.path("chargedOff").asBoolean(false));
    }

    /** Posts the provision delta; returns the journal transaction id, or null when nothing moved or GLs are not configured. */
    public String postProvision(long deltaMinor, String currency, LocalDate today, String reference) throws IOException, InterruptedException {
        if (deltaMinor == 0 || gl.provisionExpense() == 0 || gl.provisionReserve() == 0) return null;
        long debit = deltaMinor > 0 ? gl.provisionExpense() : gl.provisionReserve(), credit = deltaMinor > 0 ? gl.provisionReserve() : gl.provisionExpense();
        return journal(debit, credit, Math.abs(deltaMinor), currency, today, reference, "IRAC provision " + today);
    }

    /** Fineract's chart of accounts: GL code to id. */
    public static java.util.Map<String, Long> glIds(Api api) throws IOException, InterruptedException {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        for (JsonNode g : api.call("GET", "glaccounts?manualEntriesAllowed=true", null)) out.put(g.path("glCode").asText(), g.path("id").asLong());
        return out;
    }

    /** The loan's repayments (other transaction types are not split). */
    public List<Repayment> repayments(String loanId) throws IOException, InterruptedException {
        List<Repayment> out = new ArrayList<>();
        for (JsonNode t : api.call("GET", "loans/" + loanId + "?associations=transactions", null).path("transactions"))
            if (t.path("type").path("repayment").asBoolean(false))
                out.add(new Repayment(t.path("id").asText(), minor(t.path("principalPortion")), minor(t.path("interestPortion")),
                        t.path("manuallyReversed").asBoolean(false)));
        return out;
    }

    /**
     * Moves a partner's share of one repayment from co-lending clearing to the partner payable (negative: the reversal);
     * returns the journal transaction id, or null when the GLs are not configured or the amount is zero.
     */
    public String postPartnerShare(long amountMinor, String currency, LocalDate today, String reference, String comment)
            throws IOException, InterruptedException {
        if (amountMinor == 0 || gl.coLendingClearing() == 0 || gl.partnerPayable() == 0) return null;
        return journal(amountMinor > 0 ? gl.coLendingClearing() : gl.partnerPayable(), amountMinor > 0 ? gl.partnerPayable() : gl.coLendingClearing(),
                Math.abs(amountMinor), currency, today, reference, comment);
    }

    /**
     * A partner's payable paid out of escrow (ADR-025): payable → escrow bank; null when the GLs are not configured.
     */
    public String postPartnerSettlement(long amountMinor, String currency, LocalDate today, String reference, String comment)
            throws IOException, InterruptedException {
        if (amountMinor <= 0 || gl.partnerPayable() == 0 || gl.escrowBank() == 0) return null;
        return journal(gl.partnerPayable(), gl.escrowBank(), amountMinor, currency, today, reference, comment);
    }

    /**
     * Charges a loan off in Fineract (ADR-025, LOSS assets): the loan stays open for recoveries, interest stops. The
     * external id makes a repeat a no-op for Fineract's own duplicate check; {@code reasonId} 0 = no reason.
     */
    public String chargeOff(String loanId, LocalDate today, long reasonId) throws IOException, InterruptedException {
        ObjectNode b = LendingPolicy.JSON.createObjectNode();
        b.put("transactionDate", D.format(today)).put("dateFormat", "dd MMMM yyyy").put("locale", "en").put("externalId", "CHARGEOFF-" + loanId)
                .put("note", "IRAC loss asset charged off " + today);
        if (reasonId != 0) b.put("chargeOffReasonId", reasonId);
        return api.call("POST", "loans/" + loanId + "/transactions?command=chargeOff", b).path("resourceId").asText(null);
    }

    /** New terms for a loan in difficulty (any may be absent): from which instalment, extra instalments, grace, new rate. */
    public record Restructure(LocalDate from, Integer extraTerms, Integer graceOnPrincipal, Integer graceOnInterest, java.math.BigDecimal newInterestRate,
                              String comment) {}

    /**
     * Restructures a loan in Fineract (a reschedule request, then its approval): returns the request id. Fineract checks
     * the dates and the loan (active, the date an instalment's due date after disbursement).
     */
    public String restructure(String loanId, Restructure r, long reasonId, LocalDate today) throws IOException, InterruptedException {
        ObjectNode b = LendingPolicy.JSON.createObjectNode();
        b.put("loanId", Long.parseLong(loanId)).put("rescheduleFromDate", D.format(r.from())).put("submittedOnDate", D.format(today))
                .put("rescheduleReasonId", reasonId).put("dateFormat", "dd MMMM yyyy").put("locale", "en");
        if (r.comment() != null) b.put("rescheduleReasonComment", r.comment());
        if (r.extraTerms() != null) b.put("extraTerms", r.extraTerms());
        if (r.graceOnPrincipal() != null) b.put("graceOnPrincipal", r.graceOnPrincipal());
        if (r.graceOnInterest() != null) b.put("graceOnInterest", r.graceOnInterest());
        if (r.newInterestRate() != null) b.put("newInterestRate", r.newInterestRate());
        String id = api.call("POST", "rescheduleloans", b).path("resourceId").asText(null);
        if (id == null) throw new IOException("reschedule of loan " + loanId + ": no request id");
        ObjectNode a = LendingPolicy.JSON.createObjectNode();
        a.put("approvedOnDate", D.format(today)).put("dateFormat", "dd MMMM yyyy").put("locale", "en");
        api.call("POST", "rescheduleloans/" + id + "?command=approve", a);
        return id;
    }

    /** The id of a code value (e.g. a charge-off reason) by code and value name; 0 when either is missing. */
    public static long codeValueId(Api api, String code, String value) throws IOException, InterruptedException {
        if (value == null || value.isBlank()) return 0;
        for (JsonNode c : api.call("GET", "codes", null))
            if (code.equals(c.path("name").asText()))
                for (JsonNode v : api.call("GET", "codes/" + c.path("id").asLong() + "/codevalues", null))
                    if (value.equals(v.path("name").asText())) return v.path("id").asLong();
        return 0;
    }

    /**
     * The write-off of a charged-off loan: its outstanding leaves the book against the provision held for it (provision
     * reserve), any shortfall as expense, credited to the written-off loans account. Null when the GLs are not configured.
     */
    public String postWriteOff(long outstandingMinor, long provisionUsedMinor, String currency, LocalDate today, String reference, String comment)
            throws IOException, InterruptedException {
        if (outstandingMinor <= 0 || gl.writtenOff() == 0 || gl.provisionReserve() == 0 || gl.provisionExpense() == 0) return null;
        long used = Math.min(outstandingMinor, Math.max(0, provisionUsedMinor)), shortfall = outstandingMinor - used;
        ObjectNode b = head(currency, today, reference, comment);
        var debits = b.putArray("debits");
        if (used > 0) debits.addObject().put("glAccountId", gl.provisionReserve()).put("amount", BigDecimal.valueOf(used, 2));
        if (shortfall > 0) debits.addObject().put("glAccountId", gl.provisionExpense()).put("amount", BigDecimal.valueOf(shortfall, 2));
        b.putArray("credits").addObject().put("glAccountId", gl.writtenOff()).put("amount", BigDecimal.valueOf(outstandingMinor, 2));
        return api.call("POST", "journalentries", b).path("transactionId").asText(null);
    }

    /** Amounts recovered on written-off loans: out of the written-off account, into recovery income. */
    public String postRecovery(long amountMinor, String currency, LocalDate today, String reference, String comment) throws IOException, InterruptedException {
        if (amountMinor <= 0 || gl.writtenOff() == 0 || gl.recoveryIncome() == 0) return null;
        return journal(gl.writtenOff(), gl.recoveryIncome(), amountMinor, currency, today, reference, comment);
    }

    /** References of the manual journal entries posted today on a GL: a retried run skips what it already posted. */
    public java.util.Set<String> postedToday(long glAccountId, LocalDate today) throws IOException, InterruptedException {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (glAccountId == 0) return out;
        String d = today.toString();
        for (int offset = 0; ; offset += 500) {
            JsonNode items = api.call("GET", "journalentries?glAccountId=" + glAccountId + "&manualEntriesOnly=true&submittedOnDateFrom=" + d
                    + "&submittedOnDateTo=" + d + "&dateFormat=yyyy-MM-dd&locale=en&limit=500&offset=" + offset, null).path("pageItems");
            for (JsonNode j : items) out.add(j.path("referenceNumber").asText(""));
            if (items.size() < 500) return out;
        }
    }

    private String journal(long debit, long credit, long amountMinor, String currency, LocalDate today, String reference, String comment)
            throws IOException, InterruptedException {
        ObjectNode b = head(currency, today, reference, comment);
        b.putArray("debits").addObject().put("glAccountId", debit).put("amount", BigDecimal.valueOf(amountMinor, 2));
        b.putArray("credits").addObject().put("glAccountId", credit).put("amount", BigDecimal.valueOf(amountMinor, 2));
        return api.call("POST", "journalentries", b).path("transactionId").asText(null);
    }

    private ObjectNode head(String currency, LocalDate today, String reference, String comment) {
        ObjectNode b = LendingPolicy.JSON.createObjectNode();
        b.put("officeId", gl.officeId()).put("currencyCode", currency).put("transactionDate", D.format(today)).put("dateFormat", "dd MMMM yyyy")
                .put("locale", "en").put("referenceNumber", reference).put("comments", comment);
        return b;
    }

    static long minor(JsonNode n) {
        return n.isMissingNode() || n.isNull() ? 0 : new BigDecimal(n.asText()).movePointRight(2).longValueExact();
    }
}
