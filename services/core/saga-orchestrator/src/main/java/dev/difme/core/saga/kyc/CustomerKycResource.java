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
        return new CustomerApplications(vcUrl, redirect);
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

    /** The customer's own application only: another customer's (or a staff-started one) reads as not found. */
    @GET
    @Path("/applications/{id}")
    public Response get(@HeaderParam("X-Difme-Investor") String subject, @PathParam("id") String id) {
        try {
            CustomerApplications.subject(subject);
            if (!id.matches("c-" + CustomerApplications.UUID)) throw new CustomerApplications.Refused(404, "no such application");
            KycOnboardingWorkflow wf = client().newWorkflowStub(KycOnboardingWorkflow.class, "kyc-" + id);
            if (!subject.equals(wf.applicant())) throw new CustomerApplications.Refused(404, "no such application");
            KycOnboardingWorkflow.State st = wf.state();
            return Response.ok(Map.of("applicationId", id, "status", st.status(), "path", st.path(), "reason", st.reason())).build();
        } catch (CustomerApplications.Refused e) {
            return refused(e);
        } catch (WorkflowNotFoundException e) {
            return refused(new CustomerApplications.Refused(404, "no such application"));
        } catch (WorkflowServiceException e) {
            return refused(new CustomerApplications.Refused(404, "no such application"));
        }
    }
}
