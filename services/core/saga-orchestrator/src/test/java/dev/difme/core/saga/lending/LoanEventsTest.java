package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** ADR-025: Fineract's loan events refresh the collections queue between daily runs. */
class LoanEventsTest {
    static void varlong(ByteArrayOutputStream o, long v) {
        long z = (v << 1) ^ (v >> 63);
        while ((z & ~0x7fL) != 0) { o.write((int) ((z & 0x7f) | 0x80)); z >>>= 7; }
        o.write((int) z);
    }

    static void string(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        varlong(o, b.length);
        o.writeBytes(b);
    }

    /** A MessageV1 as Fineract's Avro writer encodes it. */
    static byte[] message(long id, String type, String category) {
        var o = new ByteArrayOutputStream();
        o.writeBytes(new byte[] {(byte) 0xC3, 1, 11, 12, 13, 14, 15, 16, 17, 18});   // the marker and the schema's fingerprint
        varlong(o, id);
        string(o, "fineract");
        string(o, type);
        string(o, category);
        string(o, "2026-12-06T10:15:30");
        string(o, "2026-12-06");
        string(o, "default");
        string(o, "k-" + id);
        string(o, "org.apache.fineract.avro.loan.v1.LoanTransactionDataV1");
        varlong(o, 3);
        o.writeBytes(new byte[] {1, 2, 3});
        return o.toByteArray();
    }

    static byte[] key(long loan) { return ByteBuffer.allocate(8).putLong(loan).array(); }

    @Test
    void theEnvelopeIsReadWithoutAnAvroLibrary() {
        var e = LoanEvents.envelope(message(1_234_567_890_123L, "LoanTransactionMakeRepaymentPostBusinessEvent", "LOAN"));
        assertEquals(new LoanEvents.Envelope(1_234_567_890_123L, "fineract", "LoanTransactionMakeRepaymentPostBusinessEvent", "LOAN"), e);
        assertEquals("42", LoanEvents.refreshes(key(42), message(1, "LoanDelinquencyRangeChangeBusinessEvent", "LOAN")));
        assertNull(LoanEvents.refreshes(key(42), message(1, "LoanApprovedBusinessEvent", "LOAN")), "does not change the queue");
        assertNull(LoanEvents.refreshes(key(42), message(1, "ClientCreatedBusinessEvent", "CLIENT")));
        assertNull(LoanEvents.refreshes(key(-1), message(1, "LoanChargeOffPostBusinessEvent", "LOAN")), "no aggregate root");
        assertEquals("7", LoanEvents.deposited(key(7), message(1, "SavingsDepositBusinessEvent", "Savings")));
        assertNull(LoanEvents.deposited(key(7), message(1, "SavingsWithdrawalBusinessEvent", "Savings")));
        assertNull(LoanEvents.refreshes(key(7), message(1, "SavingsDepositBusinessEvent", "Savings")));
        byte[] framed = message(5, "SavingsDepositBusinessEvent", "Savings");
        assertEquals(5, LoanEvents.envelope(java.util.Arrays.copyOfRange(framed, 10, framed.length)).id(), "without the marker too");
        assertNull(LoanEvents.envelope(new byte[] {(byte) 0xff, (byte) 0xff}), "not a message");
        assertNull(LoanEvents.envelope(new byte[] {2, 100, 65}), "a string longer than the bytes");
    }

    @Test
    void aRefreshReplacesTheLoansRowsAndKeepsTheTotals() {
        var run = new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(List.of(LendingTest.loan("1", "a", 100_000, 0, 45),
                LendingTest.loan("2", "b", 50_000, 0, 10)), java.util.Map.of(), java.util.Map.of(), 0), LendingTest.TODAY);
        var partial = new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(List.of(LendingTest.loan("1", "a", 100_000, 0, 0)),
                java.util.Map.of(), java.util.Map.of(), 0), LendingTest.TODAY);
        var after = run.refreshed(List.of("1"), partial);
        assertEquals(Irac.Asset.STANDARD, after.results().stream().filter(r -> r.id().equals("1")).findFirst().orElseThrow().asset());
        assertTrue(after.cases().stream().noneMatch(c -> c.loanId().equals("1")), "paid up: out of the queue");
        assertTrue(after.cases().stream().anyMatch(c -> c.loanId().equals("2")));
        assertEquals(run.bookMinor(), after.bookMinor());
        assertEquals(run.provisionRequiredMinor(), after.provisionRequiredMinor());
    }

    @Test
    void signalledLoansAreRefreshedBeforeTheNextRun() throws Exception {
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        List<List<String>> refreshed = new CopyOnWriteArrayList<>();
        try {
            var w = env.newWorker(PortfolioWorkflow.TASK_QUEUE);
            w.registerWorkflowImplementationTypes(PortfolioWorkflowImpl.class);
            w.registerActivitiesImplementations((PortfolioWorkflow.Activities) (date, s) ->
                    new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(List.of(LendingTest.loan("7", "a", 100_000, 0, 45)), s.npaSince(),
                            s.promises(), s.provisionHeldMinor(), s.assets()), LocalDate.parse(date)),
                    (PortfolioWorkflow.Refresh) (ids, s) -> {
                        refreshed.add(ids);
                        return new PortfolioRun(LendingTest.P).run(new PortfolioRun.Input(List.of(LendingTest.loan("7", "a", 100_000, 0, 0)),
                                s.npaSince(), s.promises(), 0, s.assets()), LendingTest.TODAY);
                    });
            env.start();
            var wf = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(PortfolioWorkflow.TASK_QUEUE).setWorkflowId(PortfolioWorkflow.ID + "-events").build());
            WorkflowClient.start(wf::run, (PortfolioWorkflow.State) null);
            env.sleep(Duration.ofHours(1));
            var stub = env.getWorkflowClient().newWorkflowStub(PortfolioWorkflow.class, PortfolioWorkflow.ID + "-events");
            assertEquals(1, CollectionsQueue.of(stub.last()).open(), "45 DPD: in the queue");
            stub.loansChanged(List.of("7", "7", "not-a-loan"));
            env.sleep(Duration.ofMinutes(1));
            assertEquals(List.of(List.of("7")), refreshed, "one refresh for the batch, ids checked");
            assertEquals(0, CollectionsQueue.of(stub.last()).open(), "repaid: out of the queue within a minute");
        } finally {
            env.close();
        }
    }
}
