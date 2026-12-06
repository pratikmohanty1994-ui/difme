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
