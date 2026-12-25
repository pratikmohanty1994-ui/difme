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
     * The entity's security module (emulated TEE): the agent's ES256 key, its Ed25519 web key (request signatures at
     * stores), the AES-GCM key addresses are sealed with, and the HMAC key for subject digests. No key leaves it; this
     * service only sees public keys, signatures, ciphertexts and MACs.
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

        /** The web key's public half as SubjectPublicKeyInfo DER (what the card network's agent registry files). */
        byte[] webPublicKey();

        /** Ed25519 under the web key: the 64-byte signature. */
        byte[] signEd25519(byte[] input);
    }

    /** spec-compiler's front door (ADR-038): {@code POST /v1/intents}. */
    /** The banks' live offers (ADR-045); null when no feed is set up. */
    public interface OfferFeed {
        JsonNode read();
    }

    public interface FrontDoor {
        JsonNode submit(ObjectNode intent);
    }

    /** exchange-svc's FR-01 endpoints (api/openapi/difme.openapi.yaml, /v1/exchange). */
    public interface Exchange {
        JsonNode openIntent(String pack, ObjectNode intent);

        /** {@code {"status":"OPEN"}} while the batch window is open, then the auction's result. */
        JsonNode result(long auctionId);

        JsonNode partner(String pack, int nodeRef);

        /** The award's outcome, or {@code status: PARTNER_BUYS} with the partner who buys in person next. */
        JsonNode execute(long auctionId, ObjectNode body);

        /** What that partner did ("00": bought); answers as {@link #execute}. */
        JsonNode purchased(long auctionId, int partner, String responseCode, String reference);

        /** The checked proof of delivery; {@link Refused} 404 before one exists. */
        JsonNode fulfilment(long auctionId);

        JsonNode simDelivery(long auctionId);

        /** Opens a return: {fractionBps, openedAtMs, confirmByMs, state}. Nothing is refunded until the store confirms. */
        JsonNode requestReturn(long auctionId, int fractionBps);

        /** {request, refund}: refund is null until the store confirmed; {@link Refused} 404 when none was asked for. */
        JsonNode returned(long auctionId);

        JsonNode withdrawReturn(long auctionId);

        /** The shopper sent it back and the store doesn't confirm: the return waits for the store or the exchange's operator. */
        JsonNode disputeReturn(long auctionId, String carrier, String trackingRef);

        /** Development clusters: the simulated store takes the goods back and signs its credit note. */
        JsonNode simReturn(long auctionId);

        JsonNode evidence(long auctionId);

        /** The pay-out after capture; {@link Refused} 404 before it. */
        JsonNode payout(long auctionId);

        /** A buying partner's standing mandate: {mandateId, nodeRef, depositMinor, status, findings}; 422 with findings. */
        JsonNode registerMandate(String pack, ObjectNode mandate, boolean paused);

        /** The mandate's state at the exchange: status, budget left, awards, yield by day, tier. */
        JsonNode mandate(String pack, long mandateId);

        /** ACTIVE, PAUSED or REVOKED (final); 409 to reactivate a revoked one. */
        JsonNode mandateStatus(String pack, long mandateId, String status);

        /** Checks a custom rules table and, given a sample order, what it decides: {ok, problems | outcome}. */
        JsonNode checkRules(String pack, JsonNode table, JsonNode order);
    }

    /** vc-mandate-svc's OpenID4VP verifier (ADR-039): a request for one purpose, then its verified outcome, once. */
    public interface Verifier {
        /** {request_id, client_id, authorization_request (the openid4vp:// link), expires_at}. */
        JsonNode request(String purpose, String idempotencyKey);

        /** {status: pending | verified | expired | failed, result: {verified, claims, subject_digest}}; 410 once collected. */
        JsonNode result(String requestId);
    }

    /**
     * The buying partners' agents (scheme-sim partner-agent, ADR-031): each partner's own agent identity at the agent PSP,
     * its key sealed by that service's security module, its standing autonomous card mandate, and the one network
     * credential per awarded purchase that exchange-svc asks it for. The partner id is the exchange node ref.
     */
    public interface PartnerAgents {
        /** Enrols the partner's agent at the agent PSP (idempotent): {partnerId, agentId}. */
        JsonNode enrol(int nodeRef, String name);

        /** Asks the PSP for the standing card mandate: {mandateId, status, consentUrl, ...} (the partner approves it). */
        JsonNode requestMandate(int nodeRef, ObjectNode request);

        /** The standing mandate as the PSP has it; {@link Refused} 404 (no agent) or 409 (no mandate). */
        JsonNode mandate(int nodeRef);

        void cancelMandate(int nodeRef);
    }

    /** vc-mandate-svc's mandate endpoints (api/openapi/vc-mandate.openapi.yaml). */
    public interface Mandates {
        JsonNode register(String jws, String eventJws, String deviceEat, String idempotencyKey);

        JsonNode revoke(String mandateId, String eventJws, String deviceEat, String idempotencyKey);

        /** Pauses the mandate or resumes it, on the human's own confirmation. */
        JsonNode pause(String mandateId, boolean paused, String eventJws, String deviceEat, String idempotencyKey);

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

    /**
     * The agent's own side of the agent PSP (its agent API key): mandates on a shopper's enrolled card, each approved
     * by the shopper with the card's passkey on the PSP's page, and UCP credentials under them (dev.difme.agentpay).
     */
    public interface CardAgent {
        /** The agent's id at the PSP, which is also its id in the card network's agent registry. */
        String agentId();

        /** A mandate awaiting the cardholder's approval: {mandateId, status, consentUrl, …}. */
        JsonNode requestMandate(ObjectNode request);

        /** {mandateId, status (PENDING_APPROVAL, ACTIVE, STEP_UP_REQUIRED, CANCELLED), …}. */
        JsonNode mandate(String mandateId);

        void cancel(String mandateId);

        /** A purchase approval the PSP asked of the cardholder: {approvalId, status (PENDING, APPROVED, USED), …}. */
        JsonNode approval(String approvalId);

        /**
         * A credential for this checkout: {handler_id, credential, credentialRef}; or, when the cardholder must approve
         * this purchase first, {status: APPROVAL_REQUIRED, approvalId, approvalUrl}. Both are answers.
         */
        JsonNode ucpCredential(String mandateId, JsonNode checkout, String approvalId);

        /**
         * A credential for one payment to a merchant the mandate names: {credentialRef, token, tokenExpirationMonth,
         * tokenExpirationYear, cryptogram, eci}, or the same APPROVAL_REQUIRED answer. {@code reference} is this
         * purchase's own id: asked again with it, the PSP answers the same credential.
         */
        JsonNode credential(String mandateId, String merchant, String merchantId, long amountMinor, String reference, String approvalId);

        /**
         * The same for a store's own card form: {@code oneTimeCode} (three digits, typed as the card's security code)
         * instead of the cryptogram. {@code merchantId} may be null: the network then matches the store by its name.
         */
        JsonNode cardForm(String mandateId, String merchant, String merchantId, long amountMinor, String reference, String approvalId);

        /** Whether the card network reported an approved payment with this credential. */
        boolean charged(String mandateId, String credentialRef);

        /** Tells the PSP how the payment ended: APPROVED, or CANCELLED, which gives the amount back to the mandate. */
        void confirm(String credentialRef, String status);
    }

    /** Stores the agent buys at over UCP (dev.ucp.shopping), every request signed with its web key (WebBotAuth). */
    public interface Stores {
        /** A checkout session at the store's UCP endpoint: {id, status, totals, merchant, …}. */
        JsonNode checkout(String endpoint, ObjectNode session, String idempotencyKey);

        /** Pays and completes it: {status: completed, order: {id}}; {@link Refused} 402 when the payment is declined. */
        JsonNode complete(String endpoint, String checkoutId, ObjectNode payment, String idempotencyKey);

        /** Files the agent's web key in the card network's registry, where stores check who signed a request. */
        void identify();
    }

    /** The agent's browser (services/checkout-browser): one purchase on a store's card form per reference, never repeated. */
    public interface Browser {
        /** Starts it; {@link Refused} when it takes no such job. After {@link Unavailable} it may have started all the same. */
        void start(ObjectNode job);

        /** {status: running | placed | declined | challenge | refused | unknown, storeOrderId?}; {@link Refused} 404 when it has no such job (any more). */
        JsonNode outcome(String reference);
    }

    /**
     * Bills at the commerce engine (ADR-043); its billers are simulated. A tool that refuses throws {@link Refused} with the
     * engine's {@code error} code and {@code message}.
     */
    public interface Payouts {
        /** Sends money from the operator's cashback account; repeating an id pays nothing twice. Refused with 400 or 422: it was not paid. */
        void pay(String id, String upiId, long amountMinor);
    }

    public interface Billing {
        /** [{biller_id, name, category, account_format}] */
        JsonNode billers();

        /** What an account owes this month: {bill_id, period, amount_minor, due_on, state, receipt?, payee}. */
        JsonNode fetch(String biller, String account);

        /** Pays the bill with a settled payment on the shopper's mandate; repeating it answers what became of the bill. */
        JsonNode pay(String bill, String mandate, String payment);
    }

    /** The shopper's bank. They agree to a limit in the bank's own app; inside it the agent pays without asking again. */
    public interface Bank {
        /** {@code url}: where the shopper answers. */
        record Asked(String url, long expiresAtMs) {}

        record Granted(String grantId, String refresh, String access) {}

        /** Whose answers come back with {@code iss}. */
        String issuer();

        /** How the gateway's operator registers this agent: {client_id, name, jwk, redirect_uris}. */
        JsonNode client();

        /** Asks for one payment permission (an authorization detail of type payment_initiation). */
        Asked ask(ObjectNode payment, String state, String verifier);

        Granted redeem(String code, String verifier);

        /** An access token for a permission; {@link Refused} with {@code invalid_grant} once it has ended. */
        String session(String refresh);

        JsonNode mandates(String access);

        /** {payment_id, state: SETTLED, HELD (the bank asks the shopper) or REFUSED, limit?}; the same key is the same payment. */
        JsonNode pay(String access, String key, ObjectNode payment);

        void end(String access, String grantId);
    }
}
