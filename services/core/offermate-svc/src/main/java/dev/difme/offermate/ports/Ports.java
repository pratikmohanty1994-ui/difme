package dev.difme.offermate.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What the shopping agent asks of the rest of DIFME. Each port has an HTTP client (Clients) and, in tests, an
 * in-memory stand-in. A downstream that answers 4xx throws {@link Refused} with its status and body; one that cannot
 * be reached, times out or answers 5xx throws {@link Unavailable}: the caller answers 503 and nothing is half done.
 */
public final class Ports {
    private Ports() {}

    public static final class Unavailable extends RuntimeException {
        public Unavailable(String m) { super(m); }
    }

    public static final class Refused extends RuntimeException {
        public final int status;
        public final JsonNode body;

        public Refused(int status, JsonNode body) {
            super("HTTP " + status);
            this.status = status;
            this.body = body;
        }

        /** The service's own one-line reason ({@code error}, {@code detail} or {@code title}), or empty. */
        public String reason() {
            for (String f : new String[] {"error", "detail", "title"}) if (body != null && body.path(f).isTextual()) return body.path(f).textValue();
            return "";
        }
    }

    /**
     * The entity's security module (emulated TEE): the agent's ES256 key, the AES-GCM key addresses are sealed with,
     * and the HMAC key for subject digests. No key leaves it; this service only sees signatures, ciphertexts and MACs.
     */
    public interface Keys {
        /** The agent key's public JWK (the open mandate's cnf and agent principal). */
        ObjectNode agentJwk();

        /** ES256 over {@code input}: the 64-byte r‖s signature. */
        byte[] signEs256(byte[] input);

        byte[] seal(byte[] plain, byte[] aad);

        byte[] open(byte[] sealed, byte[] aad);

        /** HMAC-SHA256 under the subject key: a salted digest that names a person without revealing who. */
        byte[] subjectDigest(byte[] data);
    }

    /** spec-compiler's front door (ADR-038): {@code POST /v1/intents}. */
    public interface FrontDoor {
        JsonNode submit(ObjectNode intent);
    }

    /** exchange-svc's FR-01 endpoints (api/openapi/difme.openapi.yaml, /v1/exchange). */
    public interface Exchange {
        JsonNode openIntent(String pack, ObjectNode intent);

        /** {@code {"status":"OPEN"}} while the batch window is open, then the auction's result. */
        JsonNode result(long auctionId);

        JsonNode partner(String pack, int nodeRef);

        JsonNode execute(long auctionId, ObjectNode body);

        /** The checked proof of delivery; {@link Refused} 404 before one exists. */
        JsonNode fulfilment(long auctionId);

        JsonNode simDelivery(long auctionId);

        JsonNode returnOrder(long auctionId, int fractionBps);

        JsonNode evidence(long auctionId);

        /** The pay-out after capture; {@link Refused} 404 before it. */
        JsonNode payout(long auctionId);
    }

    /** vc-mandate-svc's mandate endpoints (api/openapi/vc-mandate.openapi.yaml). */
    public interface Mandates {
        JsonNode register(String jws, String eventJws, String deviceEat, String idempotencyKey);

        JsonNode revoke(String mandateId, String eventJws, String deviceEat, String idempotencyKey);

        /** The check of a closed mandate: allowed or the reasons (both are answers, neither throws). */
        JsonNode closed(String mandateId, String jws, String eventJws, String deviceEat, String idempotencyKey);

        JsonNode release(String mandateId, String closedMandateId, String reason, String idempotencyKey);
    }

    /** The agent PSP's owner API (agent-psp): hosted card enrolment for one cardholder. */
    public interface AgentPsp {
        /** Opens a card page: {enrolmentId, status, consentUrl, expiresAt}. */
        JsonNode startEnrolment(String cardholderId);

        /** The page's state and, once added, its card: {cardRef, bin, last4, network, passkey}. */
        JsonNode enrolment(String enrolmentId);
    }
}
