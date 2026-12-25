package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The customer's own account application (ADR-035 §1), reached from the bank app through the edge (route
 * bank-app-apply: any signed-in bank-app user, since an applicant is not yet in the customers group). The edge sets
 * {@code X-Difme-Investor} from the token's subject and strips any copy a client sent. See {@link CustomerApplications}.
 */
@Path("/v1/kyc/customer")
@Produces(MediaType.APPLICATION_JSON)
public class CustomerKycResource {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    @ConfigProperty(name = "difme.kyc.vc-url", defaultValue = "http://vc-mandate-svc.vc.svc:8095")
    String vcUrl;

    @ConfigProperty(name = "difme.kyc.customer-redirect", defaultValue = "https://bank.difme.local/kyc/presented")
    String redirect;

    public record Submit(String requestId, String responseCode, JsonNode form) {}

    private CustomerApplications apps() {
        return new CustomerApplications(vcUrl, redirect, temporal.identities());
    }

    private static Response refused(CustomerApplications.Refused e) {
        return Response.status(e.status).entity(Map.of("title", e.getMessage())).build();
    }

    private WorkflowClient client() {
        WorkflowClient c = temporal.client();
        if (c == null) throw new CustomerApplications.Refused(503, "temporal not connected");
        return c;
    }

    @POST
    @Path("/presentations")
    public Response presentation(@HeaderParam("X-Difme-Investor") String subject, @HeaderParam("Idempotency-Key") String key) {
        try {
            return Response.status(201).entity(apps().presentation(subject, key)).build();
        } catch (CustomerApplications.Refused e) {
            return refused(e);
        }
    }

    @POST
    @Path("/applications")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response submit(@HeaderParam("X-Difme-Investor") String subject, Submit s) {
        try {
            if (s == null) throw new CustomerApplications.Refused(400, "body required");
            String id = apps().submit(subject, s.requestId(), s.responseCode(), s.form(), app -> {
                KycOnboardingWorkflow wf = client().newWorkflowStub(KycOnboardingWorkflow.class, WorkflowOptions.newBuilder()
                        .setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + app.applicationId()).build());
                try {
                    WorkflowClient.start(wf::run, app);
                    return true;
                } catch (WorkflowExecutionAlreadyStarted e) {
                    return false;
                }
            });
            return Response.status(202).entity(Map.of("applicationId", id)).build();
        } catch (CustomerApplications.Refused e) {
            return refused(e);
        }
    }

    /** The customer's own application only: another customer's reads as not found. */
    private Response own(String subject, String id, java.util.function.Function<KycOnboardingWorkflow, Response> use) {
        try {
            CustomerApplications.subject(subject);
            if (!id.matches("[A-Za-z0-9_-]{4,64}")) throw new CustomerApplications.Refused(404, "no such application");
            KycOnboardingWorkflow wf = client().newWorkflowStub(KycOnboardingWorkflow.class, "kyc-" + id);
            if (!subject.equals(wf.applicant())) throw new CustomerApplications.Refused(404, "no such application");
            return use.apply(wf);
        } catch (CustomerApplications.Refused e) {
            return refused(e);
        } catch (WorkflowNotFoundException | WorkflowServiceException e) {
            return refused(new CustomerApplications.Refused(404, "no such application"));
        }
    }

    /** Whether the documents wait for the customer: full KYC in progress, or an OTP e-KYC account that wants it. */
    static boolean toSign(KycOnboardingWorkflow.State s) {
        return !s.esigned() && java.util.Set.of("AWAITING_VCIP", "CAPPED", "FROZEN").contains(s.status());
    }

    @GET
    @Path("/applications/{id}")
    public Response get(@HeaderParam("X-Difme-Investor") String subject, @PathParam("id") String id) {
        return own(subject, id, wf -> {
            KycOnboardingWorkflow.State st = wf.state();
            Map<String, Object> v = new java.util.LinkedHashMap<>(Map.of("applicationId", id, "status", st.status(), "path", st.path(), "reason", st.reason(),
                    "esigned", st.esigned(), "toSign", toSign(st)));
            if (st.message() != null) v.put("message", st.message());   // for the phone to send, from the SIM of the number given
            return Response.ok(v).build();
        });
    }

    /**
     * The simulated phone network: the SIM of the applicant's number sends the message, as their phone would. With a real
     * network behind {@link OutsideChecks} there is nothing to simulate, and this only looks for the message at once.
     */
    @POST
    @Path("/applications/{id}/message")
    public Response message(@HeaderParam("X-Difme-Investor") String subject, @PathParam("id") String id) {
        return own(subject, id, wf -> {
            KycOnboardingWorkflow.Message m = wf.state().message();
            if (m == null) throw new CustomerApplications.Refused(409, "this application waits for no message");
            boolean simulated = temporal.outside() instanceof OutsideChecks.Simulated;
            try {
                if (simulated) temporal.outside().send(temporal.identities().read(id).mobile(), m.text());
            } catch (java.io.IOException | RuntimeException e) {
                throw new CustomerApplications.Refused(503, "the phone network is not reachable; try again");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CustomerApplications.Refused(503, "interrupted");
            }
            wf.messageSent();
            return Response.accepted(Map.of("simulated", simulated)).build();
        });
    }

    /** The documents to sign, as the phone shows them. */
    @GET
    @Path("/applications/{id}/documents")
    public Response documents(@HeaderParam("X-Difme-Investor") String subject, @PathParam("id") String id) {
        return own(subject, id, wf -> {
            String text = AccountDocuments.text(wf.application());
            return Response.ok(Map.of("reference", CustomerApplications.signReference(id), "text", text, "digest", AccountDocuments.digest(text))).build();
        });
    }

    /** {@code txnId} alone asks again after a signature its provider had not finished. */
    public record Sign(JsonNode holderJwk, JsonNode surfaceEvent, String txnId) {}

    /**
     * The customer's eSign of the documents, confirmed on their phone. The route is told only once the eSign service says
     * it is signed, so neither staff nor an agent can record one.
     */
    @POST
    @Path("/applications/{id}/esign")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response esign(@HeaderParam("X-Difme-Investor") String subject, @PathParam("id") String id, Sign s) {
        return own(subject, id, wf -> {
            if (s == null) throw new CustomerApplications.Refused(400, "body required");
            KycOnboardingWorkflow.State st = wf.state();
            if (st.esigned()) return Response.ok(Map.of("state", "signed")).build();
            if (!toSign(st)) throw new CustomerApplications.Refused(409, "this application has nothing to sign now");
            String text = AccountDocuments.text(wf.application());
            CustomerApplications.Signature r = s.txnId() != null ? apps().signature(id, s.txnId()) : apps().sign(id, text, s.holderJwk(), s.surfaceEvent());
            if ("failed".equals(r.state())) throw new CustomerApplications.Refused(422, "the eSign provider refused the signature (code " + r.error() + "); try again");
            if (!"signed".equals(r.state())) return Response.status(202).entity(Map.of("state", r.state(), "txnId", r.txnId())).build();
            wf.esign(AccountDocuments.digest(text));
            return Response.ok(Map.of("state", "signed")).build();
        });
    }
}
