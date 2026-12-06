package dev.difme.core.saga.kyc;

import dev.difme.core.common.process.KycApplication;
import dev.difme.core.common.process.KycOnboardingWorkflow;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowServiceException;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.function.Consumer;

/**
 * Account opening by KYC route (ADR-035), behind the bank's back-office route: start an application, record the V-CIP
 * officer's decision and the customer's eSign, report credits, read the state. Each is a Temporal start, signal or query.
 */
@Path("/v1/kyc/applications")
@Produces(MediaType.APPLICATION_JSON)
public class KycResource {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    public record Start(String applicationId, String customerRef, String path, Boolean vcipOffered, String accountName, String offerId, String holderName) {}

    public record Esign(String documentDigest) {}

    private static final String ID = "[A-Za-z0-9_-]{4,64}";

    private WorkflowClient client() {
        WorkflowClient c = temporal.client();
        if (c == null) throw new WebApplicationException("temporal not connected", 503);
        return c;
    }

    private KycOnboardingWorkflow stub(String id) {
        if (!id.matches(ID)) throw new WebApplicationException("application id: " + ID, 404);
        return client().newWorkflowStub(KycOnboardingWorkflow.class, "kyc-" + id);
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response start(Start s) {
        if (s == null || s.applicationId() == null || !s.applicationId().matches(ID)) throw new WebApplicationException("applicationId: " + ID, 400);
        try {
            KycPolicy.checkRef(s.customerRef());
            KycPolicy.path(s.path());
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(e.getMessage(), 400);
        }
        if (s.offerId() != null && !s.offerId().matches(ID)) throw new WebApplicationException("offerId: " + ID, 400);
        if (s.holderName() != null && (s.holderName().length() > 80 || s.holderName().matches(".*\\d{4}.*")))
            throw new WebApplicationException("holderName: up to 80 characters, no long digit runs", 400);
        KycApplication app = new KycApplication(s.applicationId(), s.customerRef(), s.path(), Boolean.TRUE.equals(s.vcipOffered()),
                s.accountName(), s.offerId(), s.holderName());
        KycOnboardingWorkflow wf = client().newWorkflowStub(KycOnboardingWorkflow.class, WorkflowOptions.newBuilder()
                .setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + s.applicationId()).build());
        try {
            WorkflowClient.start(wf::run, app);
            return Response.status(202).entity(java.util.Map.of("applicationId", s.applicationId())).build();
        } catch (WorkflowExecutionAlreadyStarted e) {
            return Response.status(200).entity(java.util.Map.of("applicationId", s.applicationId())).build();
        }
    }

    @GET
    @Path("/{id}")
    public KycOnboardingWorkflow.State get(@PathParam("id") String id) {
        try {
            return stub(id).state();
        } catch (WorkflowNotFoundException e) {
            throw new WebApplicationException("no application " + id, 404);
        }
    }

    @POST
    @Path("/{id}/vcip")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response vcip(@PathParam("id") String id, KycOnboardingWorkflow.Vcip v) {
        if (v == null || v.officerId() == null || !v.officerId().matches(ID)) throw new WebApplicationException("officerId: " + ID, 400);
        return signal(id, w -> w.vcip(v));
    }

    @POST
    @Path("/{id}/esign")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response esign(@PathParam("id") String id, Esign e) {
        if (e == null || e.documentDigest() == null || !e.documentDigest().matches("[A-Za-z0-9_-]{43}"))
            throw new WebApplicationException("documentDigest: base64url SHA-256 (43 characters)", 400);
        return signal(id, w -> w.esign(e.documentDigest()));
    }

    @POST
    @Path("/{id}/credits")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response credit(@PathParam("id") String id, @jakarta.ws.rs.HeaderParam("Idempotency-Key") String key, KycOnboardingWorkflow.Credit c) {
        if (c == null || c.amountMinor() <= 0 || c.amountMinor() > 10_000_000_000L) throw new WebApplicationException("amountMinor: positive", 400);
        // the credit's own reference dedupes it; without one, the Idempotency-Key does
        String ref = c.sourceRef() != null && !c.sourceRef().isBlank() ? c.sourceRef() : key;
        if (ref == null || !ref.matches("[A-Za-z0-9_.:-]{1,128}")) throw new WebApplicationException("sourceRef or Idempotency-Key required", 400);
        KycOnboardingWorkflow.Credit credit = new KycOnboardingWorkflow.Credit(c.amountMinor(), c.fromOwnKycAccount(), ref);
        return signal(id, w -> w.credit(credit));
    }

    private Response signal(String id, Consumer<KycOnboardingWorkflow> s) {
        try {
            s.accept(stub(id));
            return Response.accepted().build();
        } catch (WorkflowNotFoundException e) {
            throw new WebApplicationException("no open application " + id, 409);
        } catch (WorkflowServiceException e) {
            throw new WebApplicationException("application " + id + ": " + e.getMessage(), 409);
        }
    }
}
