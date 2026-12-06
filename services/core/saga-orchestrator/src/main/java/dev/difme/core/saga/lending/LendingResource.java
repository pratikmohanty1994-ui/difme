package dev.difme.core.saga.lending;

import io.temporal.client.WorkflowClient;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * Back-office collections (ADR-025), behind the edge route back-office-lending (JWT, groups collections / ops): the
 * queue from the portfolio workflow's last run (a Temporal query, nothing stored here) and recording a borrower's
 * promise to pay (a signal: the next daily run pauses contact until the date, then marks it kept or broken).
 */
@Path("/v1/lending/collections")
@Produces(MediaType.APPLICATION_JSON)
public class LendingResource {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    public record PromiseRequest(long amountMinor, String by) {}

    /** New terms: from the instalment due on {@code from} (yyyy-MM-dd); the rest optional. */
    public record RestructureRequest(String from, Integer extraTerms, Integer graceOnPrincipal, Integer graceOnInterest,
                                     java.math.BigDecimal newInterestRate, String comment) {}

    private PortfolioWorkflow portfolio() {
        WorkflowClient c = temporal.client();
        if (c == null) throw new WebApplicationException("temporal not connected", 503);
        return c.newWorkflowStub(PortfolioWorkflow.class, PortfolioWorkflow.ID);
    }

    @GET
    public CollectionsQueue.View queue() {
        return CollectionsQueue.of(portfolio().last());
    }

    @POST
    @Path("/{loanId}/promise")
    @Consumes(MediaType.APPLICATION_JSON)
    public void promise(@PathParam("loanId") String loanId, PromiseRequest r) {
        if (r == null || !loanId.matches("[A-Za-z0-9_-]{1,64}") || r.amountMinor() <= 0) throw new WebApplicationException("loan id and a positive amount", 400);
        LocalDate by;
        try {
            by = LocalDate.parse(r.by());
        } catch (DateTimeParseException | NullPointerException e) {
            throw new WebApplicationException("by: yyyy-MM-dd", 400);
        }
        if (by.isBefore(LocalDate.now(PortfolioWorkflowImpl.ZONE))) throw new WebApplicationException("by: not in the past", 400);
        portfolio().promise(loanId, r.amountMinor(), by.toString());
    }

    /**
     * Restructures a loan in difficulty (ADR-025): the reschedule is made and approved in Fineract, then the portfolio run
     * is told, so the loan is an NPA through the policy's specified period (RBI's rule for restructured accounts).
     * Fineract's refusal (dates, loan state) comes back as 422 with its message.
     */
    @POST
    @Path("/{loanId}/restructure")
    @Consumes(MediaType.APPLICATION_JSON)
    public java.util.Map<String, String> restructure(@PathParam("loanId") String loanId, RestructureRequest r) {
        if (r == null || !loanId.matches("[0-9]{1,18}")) throw new WebApplicationException("a Fineract loan id and the new terms", 400);
        LocalDate from;
        try {
            from = LocalDate.parse(r.from());
        } catch (DateTimeParseException | NullPointerException e) {
            throw new WebApplicationException("from: yyyy-MM-dd", 400);
        }
        if (r.extraTerms() == null && r.graceOnPrincipal() == null && r.graceOnInterest() == null && r.newInterestRate() == null)
            throw new WebApplicationException("no new terms", 400);
        if (r.extraTerms() != null && (r.extraTerms() < 1 || r.extraTerms() > 120) || r.graceOnPrincipal() != null && (r.graceOnPrincipal() < 1 || r.graceOnPrincipal() > 24)
                || r.graceOnInterest() != null && (r.graceOnInterest() < 1 || r.graceOnInterest() > 24)
                || r.newInterestRate() != null && (r.newInterestRate().signum() < 0 || r.newInterestRate().compareTo(java.math.BigDecimal.valueOf(50)) > 0))
            throw new WebApplicationException("terms out of range", 400);
        FineractBook.Api api = temporal.fineract();
        LendingPolicy p = temporal.policy();
        if (api == null || p == null) throw new WebApplicationException("not started", 503);
        PortfolioWorkflow wf = portfolio();
        LocalDate today = LocalDate.now(PortfolioWorkflowImpl.ZONE);
        String id;
        try {
            long reason = FineractBook.codeValueId(api, "LoanRescheduleReason", p.restructuring().reason());
            if (reason == 0) throw new WebApplicationException("no LoanRescheduleReason " + p.restructuring().reason() + " in Fineract", 503);
            String comment = r.comment() == null ? null : r.comment().substring(0, Math.min(500, r.comment().length()));
            id = new FineractBook(api, p.gl()).restructure(loanId, new FineractBook.Restructure(from, r.extraTerms(), r.graceOnPrincipal(),
                    r.graceOnInterest(), r.newInterestRate(), comment), reason, today);
        } catch (java.io.IOException e) {
            throw new WebApplicationException(jakarta.ws.rs.core.Response.status(422).entity(java.util.Map.of("error", String.valueOf(e.getMessage())))
                    .type(MediaType.APPLICATION_JSON).build());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException(503);
        }
        wf.restructured(loanId, today.toString());
        return java.util.Map.of("rescheduleId", id, "loanId", loanId, "npaThrough", today.plusMonths(p.restructuring().specifiedPeriodMonths()).toString());
    }

    /**
     * Records that a loan was identified as loss (by the bank's officers, an auditor or an RBI inspection): from the next
     * daily run it is a LOSS asset and is charged off in Fineract and written off against its provision (ADR-025).
     */
    @POST
    @Path("/{loanId}/loss")
    public void loss(@PathParam("loanId") String loanId) {
        if (!loanId.matches("[A-Za-z0-9_-]{1,64}")) throw new WebApplicationException("loan id", 400);
        portfolio().identifyLoss(loanId);
    }
}
