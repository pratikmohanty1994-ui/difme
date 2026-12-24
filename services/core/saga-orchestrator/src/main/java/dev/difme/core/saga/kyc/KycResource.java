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
import java.time.LocalDate;
import java.util.function.Consumer;

/**
 * Account opening by KYC route (ADR-035), behind the bank's back-office route: start an application, record the V-CIP
 * officer's decision and the customer's eSign, report credits, read the state. Each is a Temporal start, signal or query.
 */
@Path("/v1/kyc/applications")
@Produces(MediaType.APPLICATION_JSON)
public class KycResource {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    public record Start(String applicationId, String customerRef, String path, Boolean vcipOffered, String accountName, String offerId, String holderName,
                        String verifiedName, String loginSubject, String openMandateId, String closedMandate, Boolean otpDeclaration) {}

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
        if ("CAPPED_OTP_EKYC".equals(s.path()) && !Boolean.TRUE.equals(s.otpDeclaration()))
            throw new WebApplicationException("otpDeclaration: OTP e-KYC needs the customer's consent to it and the declaration that no other account is opened that way", 400);
        if (s.offerId() != null && !s.offerId().matches(ID)) throw new WebApplicationException("offerId: " + ID, 400);
        for (String[] n : new String[][] {{"holderName", s.holderName()}, {"verifiedName", s.verifiedName()}})
            if (n[1] == null || n[1].isBlank() || n[1].length() > 80 || n[1].matches(".*\\d.*"))
                throw new WebApplicationException(n[0] + ": required, up to 80 characters, no digits", 400);
        if (s.loginSubject() != null && !s.loginSubject().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new WebApplicationException("loginSubject: the applicant's sign-in id (a UUID)", 400);
        // an agent's opening (ADR-035 §1): both or neither; the content is checked by vc-mandate-svc in the workflow
        if ((s.openMandateId() == null) != (s.closedMandate() == null)) throw new WebApplicationException("openMandateId and closedMandate go together", 400);
        if (s.openMandateId() != null && (!s.openMandateId().matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || s.closedMandate().length() > 16384 || !s.closedMandate().matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")))
            throw new WebApplicationException("openMandateId: a UUIDv7; closedMandate: a compact JWS", 400);
        KycApplication app = new KycApplication(s.applicationId(), s.customerRef(), s.path(), Boolean.TRUE.equals(s.vcipOffered()),
                s.accountName(), s.offerId(), s.holderName(), s.verifiedName(), s.loginSubject(), s.openMandateId(), s.closedMandate(), null, s.otpDeclaration());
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
        if (v.approved()) {
            LocalDate obtained;
            try {
                obtained = LocalDate.parse(v.identityObtainedOn() == null ? "" : v.identityObtainedOn());
            } catch (java.time.format.DateTimeParseException e) {
                throw new WebApplicationException("identityObtainedOn: the day (yyyy-mm-dd) the identity data used in the call was obtained", 400);
            }
            if (!KycPolicy.identityFresh(obtained, LocalDate.now(KycPolicy.ZONE)))
                throw new WebApplicationException("identityObtainedOn: the identity data must be at most " + KycPolicy.IDENTITY_WORKING_DAYS
                        + " working days old at the video call; obtain it again", 422);
        }
        return signal(id, w -> w.vcip(v));
    }

    /** A fraud analyst's decision on an opening the screen alerted on. */
    @POST
    @Path("/{id}/review")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response review(@PathParam("id") String id, KycOnboardingWorkflow.Review r) {
        if (r == null || r.officerId() == null || !r.officerId().matches(ID)) throw new WebApplicationException("officerId: " + ID, 400);
        return signal(id, w -> w.review(r));
    }

    /** An officer's confirmation of an EDD customer's address. */
    @POST
    @Path("/{id}/address")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response address(@PathParam("id") String id, KycOnboardingWorkflow.Address a) {
        if (a == null || a.officerId() == null || !a.officerId().matches(ID)) throw new WebApplicationException("officerId: " + ID, 400);
        if (!KycPolicy.ADDRESS_METHODS.contains(a.method()))
            throw new WebApplicationException("method: one of " + new java.util.TreeSet<>(KycPolicy.ADDRESS_METHODS), 400);
        return signal(id, w -> w.address(a));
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
