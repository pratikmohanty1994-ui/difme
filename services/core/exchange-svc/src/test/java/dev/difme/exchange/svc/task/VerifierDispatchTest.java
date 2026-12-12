package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each submission goes to the verifier node once, with its challenge recorded first; refusals and outages. */
class VerifierDispatchTest {
    final TaskMarketTest fx;
    final List<String> calls = new ArrayList<>();
    RuntimeException challengeFails, submitFails;
    int nonces;

    final VerifierDispatch.Port port = new VerifierDispatch.Port() {
        public byte[] challenge(String taskId) {
            calls.add("challenge " + taskId);
            if (challengeFails != null) throw challengeFails;
            byte[] n = new byte[32];
            java.util.Arrays.fill(n, (byte) ++nonces);
            return n;
        }

        public String submit(TaskMarket.Job job, byte[] nonce) {
            calls.add("submit " + job.taskId() + " " + TaskMarket.b64(nonce));
            if (submitFails != null) throw submitFails;
            return "run-" + nonces;
        }
    };

    VerifierDispatchTest() throws Exception { fx = new TaskMarketTest(); }

    TaskMarket.View submitted(TaskMarket m, int n) throws Exception {
        TaskMarket.View v = fx.awarded(m, n, null);
        m.fund(v.taskId(), TaskMarketTest.FEE, v.specDigest(), TaskMarketTest.P2);
        return m.submit(v.taskId(), TaskMarketTest.P2, TaskMarketTest.ARTIFACT, "oci://registry.difme.local/artifacts/x", "nonce-" + n + "-0123456789");
    }

    @Test
    void aSubmissionIsSentOnceAndOnlyItsRunsReceiptSettles() throws Exception {
        TaskMarket m = fx.market();
        VerifierDispatch d = new VerifierDispatch(m, port);
        TaskMarket.View v = submitted(m, 1);
        assertTrue(d.dispatch(v.taskId()));
        String nonce = TaskMarket.b64(new byte[32]);
        byte[] one = new byte[32];
        java.util.Arrays.fill(one, (byte) 1);
        assertEquals(List.of("challenge " + v.taskId(), "submit " + v.taskId() + " " + TaskMarket.b64(one)), calls, "challenge first, then the run");
        assertFalse(d.dispatch(v.taskId()), "a repeated submission does not start a second run");
        assertEquals(0, d.sweep());
        assertEquals(2, calls.size());
        fx.appraisal = new TaskMarket.Appraisal(true, fx.receipt(v, "affirmed", null), "affirming", nonce);
        assertEquals(403, assertThrows(TaskMarket.Refused.class, () -> m.receipt(v.taskId(), "r", "e")).status, "not this run's nonce");
        fx.appraisal = new TaskMarket.Appraisal(true, fx.receipt(v, "affirmed", null), "affirming", TaskMarket.b64(one));
        assertEquals(TaskMarket.State.COMPLETED, m.receipt(v.taskId(), "r", "e").state());
    }

    @Test
    void anOutageIsRetriedByTheSweepAndARefusalIsNot() throws Exception {
        TaskMarket m = fx.market();
        VerifierDispatch d = new VerifierDispatch(m, port);
        TaskMarket.View v = submitted(m, 2);
        challengeFails = new IllegalStateException("verifier node: UNAVAILABLE");
        assertThrows(IllegalStateException.class, () -> d.dispatch(v.taskId()));
        assertEquals(0, d.sweep(), "still down: logged, not sent");
        challengeFails = null;
        submitFails = new IllegalStateException("verifier node: DEADLINE_EXCEEDED");
        assertEquals(0, d.sweep());
        assertEquals(List.of(v.taskId()), m.undispatched(), "challenged but not accepted: sent again");
        submitFails = null;
        assertEquals(1, d.sweep());
        assertTrue(m.undispatched().isEmpty());

        TaskMarket.View w = submitted(m, 3);
        submitFails = new VerifierDispatch.Rejected("INVALID_ARGUMENT: no kernel with that digest on this node");
        assertFalse(d.dispatch(w.taskId()));
        submitFails = null;
        int before = calls.size();
        assertEquals(0, d.sweep(), "refused outright: not sent again");
        assertEquals(before, calls.size());
        assertTrue(d.rejection(w.taskId()).contains("no kernel"));
        assertNull(d.rejection(v.taskId()));
        fx.now.addAndGet(3_600_000);
        assertEquals(TaskMarket.State.EXPIRED, m.expire(w.taskId()).state(), "the expiry refunds both legs");
    }
}
