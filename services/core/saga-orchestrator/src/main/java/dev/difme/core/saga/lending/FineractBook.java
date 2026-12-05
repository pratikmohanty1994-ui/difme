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

    public List<Irac.Loan> loans(LocalDate today) throws IOException, InterruptedException {
        List<Irac.Loan> out = new ArrayList<>();
        for (int offset = 0; ; offset += 200) {
            JsonNode page = api.call("GET", "loans?limit=200&offset=" + offset + "&loanStatus=300&associations=collateral", null);
            JsonNode items = page.path("pageItems");
            for (JsonNode l : items) {
                if (!l.path("status").path("active").asBoolean(true)) continue;
                JsonNode s = l.path("summary");
                long outstanding = minor(s.path("totalOutstanding"));
                if (outstanding <= 0) continue;
                int dpd = 0;
                JsonNode since = s.path("overdueSinceDate");
                if (since.isArray() && since.size() == 3)
                    dpd = (int) ChronoUnit.DAYS.between(LocalDate.of(since.get(0).asInt(), since.get(1).asInt(), since.get(2).asInt()), today);
                else dpd = l.path("delinquent").path("delinquentDays").asInt(0);
                long security = 0;
                for (JsonNode c : l.path("collateral")) security += minor(c.path("value"));
                out.add(new Irac.Loan(l.path("id").asText(), l.path("clientId").asText(), outstanding, security, Math.max(0, dpd), null,
                        l.path("chargedOff").asBoolean(false)));
            }
            if (items.size() < 200) return out;
        }
    }

    /** Posts the provision delta; returns the journal transaction id, or null when nothing moved or GLs are not configured. */
    public String postProvision(long deltaMinor, String currency, LocalDate today, String reference) throws IOException, InterruptedException {
        if (deltaMinor == 0 || gl.provisionExpense() == 0 || gl.provisionReserve() == 0) return null;
        ObjectNode b = LendingPolicy.JSON.createObjectNode();
        long amt = Math.abs(deltaMinor);
        long debit = deltaMinor > 0 ? gl.provisionExpense() : gl.provisionReserve(), credit = deltaMinor > 0 ? gl.provisionReserve() : gl.provisionExpense();
        b.put("officeId", gl.officeId()).put("currencyCode", currency).put("transactionDate", D.format(today)).put("dateFormat", "dd MMMM yyyy")
                .put("locale", "en").put("referenceNumber", reference).put("comments", "IRAC provision " + today);
        b.putArray("debits").addObject().put("glAccountId", debit).put("amount", BigDecimal.valueOf(amt, 2));
        b.putArray("credits").addObject().put("glAccountId", credit).put("amount", BigDecimal.valueOf(amt, 2));
        return api.call("POST", "journalentries", b).path("transactionId").asText(null);
    }

    static long minor(JsonNode n) {
        return n.isMissingNode() || n.isNull() ? 0 : new BigDecimal(n.asText()).movePointRight(2).longValueExact();
    }
}
