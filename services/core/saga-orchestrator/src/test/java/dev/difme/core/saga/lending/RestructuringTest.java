package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** ADR-025: restructuring through Fineract's reschedule, and RBI's NPA rule for restructured loans. */
class RestructuringTest {
    static final LendingPolicy P = LendingTest.P;
    static final LocalDate TODAY = LocalDate.of(2026, 12, 6);

    PortfolioRun.Output run(Irac.Loan l, Map<String, String> npaSince, String restructuredOn, LocalDate day) {
        return new PortfolioRun(P).run(new PortfolioRun.Input(List.of(l), npaSince, Map.of(), 0,
                new AssetState(Set.of(), Map.of(), Map.of(l.id(), restructuredOn))), day);
    }

    @Test
    void aRestructuredStandardLoanIsAnNpaUntilTheSpecifiedPeriodEnds() {
        var l = LendingTest.loan("7", "x", 100_000, 0, 0);                    // paying on time under the new terms
        var during = run(l, Map.of(), "2026-10-01", TODAY);
        assertEquals(Irac.Asset.SUBSTANDARD, during.results().get(0).asset(), "an NPA from its restructuring, though paying");
        assertEquals("2026-10-01", during.npaSince().get("7"));
        assertEquals(Map.of("7", "2026-10-01"), during.assets().restructuredOn());
        var after = run(l, during.npaSince(), "2026-10-01", LocalDate.of(2027, 10, 1));
        assertEquals(Irac.Asset.STANDARD, after.results().get(0).asset(), "upgraded after 12 months with nothing overdue");
        assertEquals(Map.of(), after.assets().restructuredOn(), "done with");
        var overdue = run(LendingTest.loan("7", "x", 100_000, 0, 10), during.npaSince(), "2026-10-01", LocalDate.of(2027, 10, 1));
        assertTrue(overdue.results().get(0).asset().npa(), "not upgraded while anything is overdue");
    }

    @Test
    void anNpaRestructuredKeepsItsNpaDate() {
        var l = LendingTest.loan("8", "y", 100_000, 0, 0);
        var out = run(l, Map.of("8", "2025-06-01"), "2026-11-01", TODAY);
        assertEquals("2025-06-01", out.npaSince().get("8"), "ageing continues from the original NPA date");
        assertEquals(Irac.Asset.DOUBTFUL_1, out.results().get(0).asset());
    }

    @Test
    void fineractGetsTheRescheduleThenItsApproval() throws Exception {
        var calls = new ArrayList<String>();
        var bodies = new ArrayList<JsonNode>();
        FineractBook.Api api = (m, path, body) -> {
            calls.add(m + " " + path);
            bodies.add(body);
            return LendingPolicy.JSON.readTree(path.equals("rescheduleloans") ? "{\"resourceId\":31}" : "{}");
        };
        String id = new FineractBook(api, P.gl()).restructure("42", new FineractBook.Restructure(LocalDate.of(2027, 1, 5), 6, 2, null, null, "job loss"),
                9, TODAY);
        assertEquals("31", id);
        assertEquals(List.of("POST rescheduleloans", "POST rescheduleloans/31?command=approve"), calls);
        assertEquals(42, bodies.get(0).path("loanId").asLong());
        assertEquals("05 January 2027", bodies.get(0).path("rescheduleFromDate").asText());
        assertEquals(6, bodies.get(0).path("extraTerms").asInt());
        assertEquals(9, bodies.get(0).path("rescheduleReasonId").asLong());
        assertFalse(bodies.get(0).has("newInterestRate"));
        assertEquals("06 December 2026", bodies.get(1).path("approvedOnDate").asText());
    }

    @Test
    void aSignalledRestructuringReachesTheNextRun() throws Exception {
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        List<PortfolioWorkflow.State> seen = new CopyOnWriteArrayList<>();
        try {
            var w = env.newWorker(PortfolioWorkflow.TASK_QUEUE);
            w.registerWorkflowImplementationTypes(PortfolioWorkflowImpl.class);
            w.registerActivitiesImplementations((PortfolioWorkflow.Activities) (date, s) -> {
                seen.add(s);
                return new PortfolioRun(P).run(new PortfolioRun.Input(List.of(LendingTest.loan("5", "z", 100_000, 0, 0)), s.npaSince(), s.promises(),
                        s.provisionHeldMinor(), s.assets()), LocalDate.parse(date));
            });
            env.start();
            var wf = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(PortfolioWorkflow.TASK_QUEUE).setWorkflowId(PortfolioWorkflow.ID + "-restructure").build());
            WorkflowClient.start(wf::run, (PortfolioWorkflow.State) null);
            env.sleep(Duration.ofHours(1));
            wf.restructured("5", "2026-12-01");
            wf.identifyLoss("99");
            env.sleep(Duration.ofDays(1).plusHours(2));
            assertTrue(seen.size() >= 2);
            assertEquals(Map.of("5", "2026-12-01"), seen.get(1).assets().restructuredOn());
            assertEquals(Set.of("99"), seen.get(1).assets().lossIdentified());
            var stub = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class, PortfolioWorkflow.ID + "-restructure");
            assertTrue(stub.last().results().get(0).asset().npa(), "an NPA once restructured");
        } finally {
            env.close();
        }
    }
}
