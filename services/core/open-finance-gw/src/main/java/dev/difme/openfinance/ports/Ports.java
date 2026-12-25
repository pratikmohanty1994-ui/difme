package dev.difme.openfinance.ports;

import com.fasterxml.jackson.databind.JsonNode;

/** What the gateway needs from the platform. */
public final class Ports {
    private Ports() {}

    /** The customer's confirmation, checked and spent by vc-mandate-svc (the one place that verifies surface events). */
    @FunctionalInterface
    public interface Surface {
        /** Returns the signer's key thumbprint and the event's id. */
        Confirmed confirm(String action, String subjectId, String digest, JsonNode holderJwk, String eventJws, String deviceEat);
    }

    public record Confirmed(String holderJkt, String jti) {}

    /** The customer's own accounts at the bank ({@code difme.balance.v1}); {@code account} is the customer the edge named. */
    public interface Accounts {
        JsonNode balances(String account);

        /** null when the account is not the customer's. */
        JsonNode transactions(String account, String accountRef);
    }

    /** The bank's side of a service request (rails-worker, ServiceRequests): it acts on one id once, however often it is asked. */
    @FunctionalInterface
    public interface Bank {
        /** {@code confirmation}: the customer's surface event, null when the grant let the agent ask alone. Unavailable: ask again. */
        Answer carryOut(String account, String id, String verb, JsonNode request, String grantId, String confirmation);
    }

    /** {@code result} when done, {@code reason} when not. */
    public record Answer(boolean done, JsonNode result, String reason) {}

    /** The other side said no, for a reason the caller may see. */
    public static final class Refused extends RuntimeException {
        public final int status;
        public Refused(int status, String m) {
            super(m);
            this.status = status;
        }
    }

    /** No answer from the other side: nothing is known to have happened. */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String m, Throwable cause) { super(m, cause); }
    }
}
