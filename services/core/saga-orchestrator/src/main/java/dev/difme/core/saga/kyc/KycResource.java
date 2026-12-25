package dev.difme.core.saga.kyc;

import dev.difme.core.common.Caller;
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
import jakarta.ws.rs.HeaderParam;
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
 * Account opening by KYC route (ADR-035), behind the bank's back-office route: the applications that wait for an officer,
 * their decisions (video call, fraud alert, address), an application staff start, and an EDD customer's first credit. Each
 * is a Temporal query, signal or start. Who decided is the signed-in officer, never a name in the request. The customer's
 * eSign is not here: only the customer makes it ({@link CustomerKycResource}).
 */
@Path("/v1/kyc/applications")
@Produces(MediaType.APPLICATION_JSON)
public class KycResource {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    public record Start(String applicationId, String customerRef, String path, Boolean vcipOffered, String accountName, String offerId, String holderName,
                        String verifiedName, String loginSubject, String openMandateId, String closedMandate, Boolean otpDeclaration,
                        String pan, String dateOfBirth, String mobile) {
        @Override
        public String toString() { return "Start[" + applicationId + "]"; }   // never the PAN, the birthday or the number
    }

    public record Vcip(boolean approved, String note, String identityObtainedOn) {}

    public record Review(boolean cleared, String note) {}

    public record Address(String method) {}

    /** One application as the officer's list shows it; {@code waitingFor}: vcip, review, address, or empty. */
    public record Item(String applicationId, String path, String status, String holderName, String startedAt, boolean esigned, String waitingFor, String reason) {}

    /** {@code more}: there are open applications beyond the newest {@link #LIST}; they open by their id. */
    public record Items(java.util.List<Item> items, boolean more) {}

    static final int LIST = 200;
    private static final String[] OFFICERS = {"kyc-officers", "ops"};

    @HeaderParam("Authorization") String authorization;

    private String officer() { return Caller.from(authorization).person(OFFICERS); }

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
        officer();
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
        IdentityFile.Identity who;
        try {
            who = IdentityFile.checked(s.pan(), s.dateOfBirth(), s.mobile());
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(e.getMessage(), 400);
        }
        // an agent's opening (ADR-035 §1): both or neither; the content is checked by vc-mandate-svc in the workflow
        if ((s.openMandateId() == null) != (s.closedMandate() == null)) throw new WebApplicationException("openMandateId and closedMandate go together", 400);
        if (s.openMandateId() != null && (!s.openMandateId().matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || s.closedMandate().length() > 16384 || !s.closedMandate().matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")))
            throw new WebApplicationException("openMandateId: a UUIDv7; closedMandate: a compact JWS", 400);
        KycApplication app = new KycApplication(s.applicationId(), s.customerRef(), s.path(), Boolean.TRUE.equals(s.vcipOffered()),
                s.accountName(), s.offerId(), s.holderName(), s.verifiedName(), s.loginSubject(), s.openMandateId(), s.closedMandate(), null, s.otpDeclaration());
        try {
            if (!temporal.identities().keep(s.applicationId(), s.holderName(), who)) throw new WebApplicationException("this application was made with other details", 409);
        } catch (IllegalStateException e) {
            throw new WebApplicationException("the core did not keep the application; try again", 503);
        }
        KycOnboardingWorkflow wf = client().newWorkflowStub(KycOnboardingWorkflow.class, WorkflowOptions.newBuilder()
                .setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + s.applicationId()).build());
        try {
            WorkflowClient.start(wf::run, app);
            return Response.status(202).entity(java.util.Map.of("applicationId", s.applicationId())).build();
        } catch (WorkflowExecutionAlreadyStarted e) {
            return Response.status(200).entity(java.util.Map.of("applicationId", s.applicationId())).build();
        }
    }

    /** What an officer has to do now, by the state of the route; empty when it waits for nobody or for the customer. */
    static String waitingFor(KycOnboardingWorkflow.State s) {
        return switch (s.status()) {
            case "AWAITING_REVIEW" -> "review";
            case "AWAITING_VCIP" -> s.vcipDone() ? "" : "vcip";
            case "CAPPED", "FROZEN" -> s.esigned() && !s.vcipDone() ? "vcip" : "";   // an OTP e-KYC customer who signed for full KYC
            case "AWAITING_FIRST_CREDIT" -> s.addressConfirmed() ? "" : "address";
            default -> "";
        };
    }

    /** The open applications that wait for an officer, newest first. */
    @GET
    public Items list() {
        officer();
        WorkflowClient c = client();
        java.util.List<Item> out = new java.util.ArrayList<>();
        java.util.Iterator<io.temporal.client.WorkflowExecutionMetadata> open;
        int seen = 0;
        try (var found = c.listExecutions("WorkflowType = 'KycOnboardingWorkflow' AND ExecutionStatus = 'Running'")) {
            open = found.iterator();
            for (; open.hasNext() && seen < LIST; seen++) {
                var x = open.next();
                String wid = x.getExecution().getWorkflowId();
                try {
                    KycOnboardingWorkflow wf = c.newWorkflowStub(KycOnboardingWorkflow.class, wid);
                    KycOnboardingWorkflow.State s = wf.state();
                    String waits = waitingFor(s);
                    if (!waits.isEmpty()) out.add(new Item(wid.substring("kyc-".length()), s.path(), s.status(), wf.application().holderName(),
                            x.getStartTime().toString(), s.esigned(), waits, s.reason()));
                } catch (WorkflowServiceException e) {
                    // ended, or not answering now: it is left out, and opens by its id
                }
            }
            return new Items(out, open.hasNext());
        }
    }

    @GET
    @Path("/{id}")
    public KycOnboardingWorkflow.State get(@PathParam("id") String id) {
        officer();
        try {
            return stub(id).state();
        } catch (WorkflowNotFoundException e) {
            throw new WebApplicationException("no application " + id, 404);
        }
    }

    @POST
    @Path("/{id}/vcip")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response vcip(@PathParam("id") String id, Vcip v) {
        String officer = officer();
        if (v == null) throw new WebApplicationException("body required", 400);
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
        String note = note(v.note());
        return signal(id, w -> w.vcip(new KycOnboardingWorkflow.Vcip(officer, v.approved(), note, v.identityObtainedOn())));
    }

    /** An officer's decision on an opening that waits for one: a fraud alert, another name at the PAN authority, or a registry entry that differs. */
    @POST
    @Path("/{id}/review")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response review(@PathParam("id") String id, Review r) {
        String officer = officer();
        if (r == null) throw new WebApplicationException("body required", 400);
        String note = note(r.note());
        return signal(id, w -> w.review(new KycOnboardingWorkflow.Review(officer, r.cleared(), note)));
    }

    /** An officer's note goes into the workflow's history, so it is short and may not carry an identity number. */
    static String note(String n) {
        if (n == null) return "";
        if (n.length() > 500) throw new WebApplicationException("note: up to 500 characters", 400);
        if (n.replaceAll("[\\s-]", "").matches("(?s).*\\d{12}.*")) throw new WebApplicationException("note: looks like it holds an Aadhaar number; refused", 400);
        return n;
    }

    /** An officer's confirmation of an EDD customer's address. */
    @POST
    @Path("/{id}/address")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response address(@PathParam("id") String id, Address a) {
        String officer = officer();
        if (a == null || a.method() == null || !KycPolicy.ADDRESS_METHODS.contains(a.method()))
            throw new WebApplicationException("method: one of " + new java.util.TreeSet<>(KycPolicy.ADDRESS_METHODS), 400);
        return signal(id, w -> w.address(new KycOnboardingWorkflow.Address(officer, a.method())));
    }

    @POST
    @Path("/{id}/credits")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response credit(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key, KycOnboardingWorkflow.Credit c) {
        officer();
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
