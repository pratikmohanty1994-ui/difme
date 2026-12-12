package dev.difme.exchange.svc.task;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.logging.Logger;

/**
 * Sends each submitted task to the verifier node (ADR-037): a fresh challenge nonce, recorded on the task before the
 * run is asked for, then the run itself ({@code Challenge}, then {@code Submit}). The node delivers its receipt to
 * {@code POST /v1/tasks/{id}/receipts}; the market settles it only if its EAT carries that nonce. A submission the
 * node could not take is sent again by the sweep; one it refused outright (bad request, unknown kernel) is not, and the
 * task ends at its expiry with both legs refunded.
 */
public final class VerifierDispatch {
    private static final Logger LOG = Logger.getLogger(VerifierDispatch.class);

    /** The node's gRPC service, {@code difme.verifier.v1.VerifierService}. */
    public interface Port {
        byte[] challenge(String taskId);

        /** The run's verification id. */
        String submit(TaskMarket.Job job, byte[] nonce);
    }

    /** The node refused the submission itself; sending it again would not help. */
    public static final class Rejected extends RuntimeException {
        public Rejected(String message) { super(message); }
    }

    private final TaskMarket market;
    private final Port port;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Map<String, String> rejected = new ConcurrentHashMap<>();

    public VerifierDispatch(TaskMarket market, Port port) {
        this.market = market;
        this.port = port;
    }

    /** Sends one submitted task; false when it is being sent or already with the node, was refused before, or went stale. */
    public boolean dispatch(String taskId) {
        if (rejected.containsKey(taskId) || !running.add(taskId)) return false;
        try {
            TaskMarket.Job job = market.job(taskId);
            if (job == null) return false;   // a repeated submission: the run under way stands
            byte[] nonce = port.challenge(taskId);
            String n = TaskMarket.b64(nonce);
            market.challenged(taskId, n);
            return market.dispatched(taskId, n, port.submit(job, nonce));
        } catch (Rejected e) {
            rejected.put(taskId, e.getMessage());
            LOG.warnf("task %s: the verifier node refused the submission: %s", taskId, e.getMessage());
            return false;
        } finally {
            running.remove(taskId);
        }
    }

    /** Sends every submitted task no run has accepted yet. Returns how many were sent. */
    public int sweep() {
        int sent = 0;
        for (String id : market.undispatched()) {
            try {
                if (dispatch(id)) sent++;
            } catch (RuntimeException e) {
                LOG.warnf("task %s: not sent to the verifier node yet: %s", id, e.toString());
            }
        }
        return sent;
    }

    /** Why the node refused a task's submission, if it did. */
    public String rejection(String taskId) { return rejected.get(taskId); }
}
