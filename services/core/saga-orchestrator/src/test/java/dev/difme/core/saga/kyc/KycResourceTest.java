package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.common.process.KycApplication;
import dev.difme.core.common.process.KycOnboardingWorkflow;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.WebApplicationException;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** The officer's side of the KYC routes: who may decide, what waits for them, and (with a real Temporal) the list. */
class KycResourceTest {
    static String token(String claims) {
        return "Bearer e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".s";
    }

    static final String OFFICER = token("{\"preferred_username\":\"asha\",\"groups\":[\"kyc-officers\"]}");

    static KycResource as(String authorization, WorkflowClient client) {
        KycResource r = new KycResource();
        r.authorization = authorization;
        r.temporal = new dev.difme.core.saga.WorkerSetup() {
            @Override
            public WorkflowClient client() { return client; }
        };
        return r;
    }

    static KycOnboardingWorkflow.State state(String status, boolean esigned, boolean vcipDone, boolean address) {
        return new KycOnboardingWorkflow.State("", status, "", "", esigned, vcipDone, 0, 0, "", 0, "", "", address, null);
    }

    @Test
    void onlyASignedInOfficerDecides() {
        for (String t : new String[] {null, token("{\"preferred_username\":\"x\",\"groups\":[\"customers\"]}"),
                token("{\"preferred_username\":\"asha\",\"groups\":[\"kyc-officers\"],\"act\":{\"sub\":\"agent\"}}")}) {
            KycResource r = as(t, null);
            assertThrows(ForbiddenException.class, () -> r.vcip("app1", new KycResource.Vcip(false, "", null)));
            assertThrows(ForbiddenException.class, () -> r.review("app1", new KycResource.Review(true, "")));
            assertThrows(ForbiddenException.class, () -> r.address("app1", new KycResource.Address("delivery")));
            assertThrows(ForbiddenException.class, r::list);
            assertThrows(ForbiddenException.class, () -> r.get("app1"));
        }
        assertEquals(400, assertThrows(WebApplicationException.class,
                () -> as(OFFICER, null).vcip("app1", new KycResource.Vcip(false, "saw 2345 6789 0123", null))).getResponse().getStatus());
    }

    @Test
    void theListNamesWhatWaitsForAnOfficer() {
        assertEquals("vcip", KycResource.waitingFor(state("AWAITING_VCIP", false, false, false)));
        assertEquals("", KycResource.waitingFor(state("AWAITING_VCIP", false, true, false)), "now the customer signs");
        assertEquals("review", KycResource.waitingFor(state("AWAITING_REVIEW", false, false, false)));
        assertEquals("", KycResource.waitingFor(state("CAPPED", false, false, false)));
        assertEquals("vcip", KycResource.waitingFor(state("CAPPED", true, false, false)), "an OTP e-KYC customer who signed for full KYC");
        assertEquals("address", KycResource.waitingFor(state("AWAITING_FIRST_CREDIT", false, false, false)));
        assertEquals("", KycResource.waitingFor(state("AWAITING_FIRST_CREDIT", false, false, true)));
        assertEquals("", KycResource.waitingFor(state("CLOSING", true, false, false)));
    }

    /** TEMPORAL_TEST_TARGET=127.0.0.1:7233 (temporal server start-dev): the in-memory test server has no listing. */
    @Test
    @EnabledIfEnvironmentVariable(named = "TEMPORAL_TEST_TARGET", matches = ".+")
    void anOfficerSeesTheApplicationAndDecidesUnderTheirOwnName() throws Exception {
        var stubs = WorkflowServiceStubs.newServiceStubs(WorkflowServiceStubsOptions.newBuilder().setTarget(System.getenv("TEMPORAL_TEST_TARGET")).build());
        WorkflowClient client = WorkflowClient.newInstance(stubs);
        var events = new java.util.concurrent.CopyOnWriteArrayList<java.util.Map<String, Object>>();
        var factory = io.temporal.worker.WorkerFactory.newInstance(client);
        factory.newWorker(KycOnboardingWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(KycOnboardingWorkflowImpl.class);
        factory.newWorker(dev.difme.core.common.process.KycActivities.TASK_QUEUE).registerActivitiesImplementations(
                new KycActivitiesImpl((m, p, b) -> new com.fasterxml.jackson.databind.ObjectMapper().readTree("{}"), "http://vc.invalid", "p", events::add).screenedBy(a -> "NO_ALERT"));
        factory.start();
        try {
            String id = "t" + System.currentTimeMillis();
            KycOnboardingWorkflow wf = client.newWorkflowStub(KycOnboardingWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId("kyc-" + id).build());
            WorkflowClient.start(wf::run, new KycApplication(id, "sd_ABCDEFGHIJKLMNOPQRSTUVWXYZ", "FULL_KYC_VCIP", false, "a", null, "Priya Sharma", "Priya Sharma"));
            KycResource officer = as(OFFICER, client);
            List<KycResource.Item> mine = List.of();
            for (int i = 0; i < 60 && mine.isEmpty(); i++) {
                Thread.sleep(250);
                mine = officer.list().items().stream().filter(x -> x.applicationId().equals(id)).toList();
            }
            assertEquals("vcip", mine.getFirst().waitingFor());
            assertEquals("Priya Sharma", mine.getFirst().holderName());
            assertFalse(officer.list().more());
            assertEquals(202, officer.vcip(id, new KycResource.Vcip(false, "the picture was not live", null)).getStatus());
            assertEquals("REJECTED", io.temporal.client.WorkflowStub.fromTyped(wf).getResult(KycOnboardingWorkflow.State.class).status());
            assertEquals("asha", events.getLast().get("officer"));
            assertTrue(events.getLast().get("reason").toString().contains("did not approve"));
        } finally {
            factory.shutdown();
            stubs.shutdown();
        }
    }
}
