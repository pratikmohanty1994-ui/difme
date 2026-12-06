package dev.difme.core.saga.lending;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** The run against Fineract. */
public final class PortfolioActivities implements PortfolioWorkflow.Activities, PortfolioWorkflow.Settlement, PortfolioWorkflow.Refresh {
    private final LendingPolicy configured;
    private final FineractBook.Api api;
    private final String currency;
    private LendingPolicy policy;
    private FineractBook book;

    public PortfolioActivities(LendingPolicy policy, FineractBook.Api api, String currency) {
        this.configured = policy;
        this.api = api;
        this.currency = currency;
    }

    @Override
    public PortfolioRun.Output runDay(String date, PortfolioWorkflow.State s) {
        LocalDate today = LocalDate.parse(date);
        try {
            // GL ids by code, read each run: accounts created after the worker started are picked up
            policy = configured.glCodes().isEmpty() ? configured : configured.resolved(FineractBook.glIds(api));
            book = new FineractBook(api, policy.gl());
            var read = book.read(today);
            var loans = read.loans();
            Map<String, Collections.Promise> promises = new HashMap<>(s.promises());
            // a promise is kept once the loan is no longer overdue (Fineract applies the payment to the arrears first)
            for (var l : loans) {
                Collections.Promise p = promises.get(l.id());
                if (p != null && l.dpd() == 0) promises.put(l.id(), new Collections.Promise(p.amountMinor(), p.by(), p.amountMinor()));
            }
            PortfolioRun.Output out = new PortfolioRun(policy).run(new PortfolioRun.Input(loans, s.npaSince(), promises, s.provisionHeldMinor(), s.assets()), today);
            var provisionGl = policy.gl().provisionReserve();
            if (!book.postedToday(provisionGl, today).contains("IRAC-" + date))   // a retried run does not post twice
                book.postProvision(out.provisionDeltaMinor(), currency, today, "IRAC-" + date);
            writeOff(out, today);
            return out.with(coLend(read, s.coLending(), today));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("portfolio run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public PortfolioRun.Output refresh(java.util.List<String> loanIds, PortfolioWorkflow.State s) {
        LocalDate today = LocalDate.now(PortfolioWorkflowImpl.ZONE);
        try {
            FineractBook b = new FineractBook(api, configured.gl());
            java.util.List<Irac.Loan> loans = new java.util.ArrayList<>();
            for (String id : loanIds) {
                Irac.Loan l = b.loan(id, today);
                if (l != null) loans.add(l);
            }
            return new PortfolioRun(configured).run(new PortfolioRun.Input(loans, s.npaSince(), s.promises(), 0, s.assets()), today);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("refresh: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Charges today's loss assets off in Fineract, then books each write-off against the provision used, and books what
     * was recovered on written-off loans. A retried run skips the journals it already posted (by reference); a loan
     * already charged off reads as such and is not in the list again.
     */
    void writeOff(PortfolioRun.Output out, LocalDate today) throws java.io.IOException, InterruptedException {
        if (out.chargeOffs().isEmpty() && out.recoveredMinor() == 0) return;
        var done = book.postedToday(policy.gl().writtenOff(), today);
        long reason = out.chargeOffs().isEmpty() ? 0 : FineractBook.codeValueId(api, "ChargeOffReasons", policy.writeOff().reason());
        for (var c : out.chargeOffs()) {
            book.chargeOff(c.loanId(), today, reason);
            String ref = "WRITEOFF-" + c.loanId();
            if (!done.contains(ref))
                book.postWriteOff(c.outstandingMinor(), c.provisionMinor(), currency, today, ref, "IRAC loss asset written off, loan " + c.loanId());
        }
        String ref = "RECOVERY-" + today;
        if (out.recoveredMinor() > 0 && !done.contains(ref))
            book.postRecovery(out.recoveredMinor(), currency, today, ref, "recovered on written-off loans " + today);
    }

    /** Splits the day's new repayments on co-lent loans and posts each partner's share (skipping what a retry already posted). */
    CoLendingRun.Result coLend(FineractBook.Book read, CoLendingRun.State before, LocalDate today) throws java.io.IOException, InterruptedException {
        Map<String, java.util.List<FineractBook.Repayment>> repayments = new HashMap<>();
        for (var e : read.funds().entrySet())
            if (policy.coLending().partners().containsKey(e.getValue())) repayments.put(e.getKey(), book.repayments(e.getKey()));
        CoLendingRun.Result r = new CoLendingRun(policy).plan(read.funds(), repayments, before);
        var done = r.postings().isEmpty() ? java.util.Set.<String>of() : book.postedToday(policy.gl().partnerPayable(), today);
        for (var p : r.postings())
            if (!done.contains(p.reference()))
                book.postPartnerShare(p.amountMinor(), currency, today, p.reference(), "co-lending " + p.partner() + " share of repayment " + p.repaymentId()
                        + " on loan " + p.loanId());
        return r;
    }


    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
    private final String cmdUrl = System.getenv().getOrDefault("CMD_SVC_URL", "http://quarkus-cmd-svc.core-platform.svc:8080");
    private final String qryUrl = System.getenv().getOrDefault("QRY_SVC_URL", "http://quarkus-qry-svc.core-platform.svc:8081");

    @Override
    public PortfolioWorkflow.Payout pay(String idempotencyKey, String partner, long amountMinor, String reference) {
        LendingPolicy.PartnerSettlement a = configured.coLending().settlement().get(partner);
        if (a == null) return null;
        var body = LendingPolicy.JSON.createObjectNode().put("debitAccountId", a.escrowLedgerId().toString()).put("creditAccountId", a.partnerLedgerId().toString())
                .put("channel", "co-lending-settlement").put("targetBank", a.targetBank());
        body.putObject("amount").put("amountMinor", amountMinor).put("currency", currency);
        try {
            var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(cmdUrl + "/v1/transfers")).timeout(java.time.Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body.toString())).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 422) return null;                                     // rejected (fraud, limits): carried
            if (r.statusCode() != 202) throw new IllegalStateException("cmd-svc transfer " + reference + ": HTTP " + r.statusCode());   // retried
            var n = LendingPolicy.JSON.readTree(r.body());
            return new PortfolioWorkflow.Payout(n.path("paymentId").asText(null), n.path("status").asText(null));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cmd-svc transfer " + reference + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public java.util.List<String> ledgerAccounts() {
        return configured.coLending().settlement().values().stream().flatMap(a -> a.businessKeys().stream()).distinct().sorted().toList();
    }

    @Override
    public String status(String paymentId) {
        try {
            var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(qryUrl + "/v1/payments/" + paymentId)).timeout(java.time.Duration.ofSeconds(10))
                    .GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 404) return null;
            if (r.statusCode() != 200) throw new IllegalStateException("qry-svc payment " + paymentId + ": HTTP " + r.statusCode());
            return LendingPolicy.JSON.readTree(r.body()).path("status").asText(null);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("qry-svc payment " + paymentId + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String book(String partner, long amountMinor, String date, String reference, String paymentId) {
        LocalDate day = LocalDate.parse(date);
        try {
            LendingPolicy p = configured.glCodes().isEmpty() ? configured : configured.resolved(FineractBook.glIds(api));
            FineractBook b = new FineractBook(api, p.gl());
            if (b.postedToday(p.gl().partnerPayable(), day).contains(reference)) return reference;   // a retry: already booked
            return b.postPartnerSettlement(amountMinor, currency, day, reference, "co-lending " + partner + " payable paid out of escrow, payment "
                    + paymentId);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("co-lending settlement booking: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
