package dev.difme.core.common.process;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * An account opening under one of the three KYC routes (ADR-035), as a Temporal workflow: the human steps (the V-CIP
 * officer's decision, the customer's eSign, credits into the account) arrive as signals (who may send one is checked by
 * the API in front: an officer by their sign-in, an eSign only once the eSign service says it is signed); the 365-day upgrade window of an
 * OTP e-KYC account is a durable timer. Workflow id = "kyc-" + application id.
 */
@WorkflowInterface
public interface KycOnboardingWorkflow {
    String TASK_QUEUE = "kyc-onboarding";

    /**
     * The V-CIP officer's decision (officer id, approved or not, a short note) and the day the identity data used in the
     * call was obtained (yyyy-mm-dd), which an approval must give: it may not be older than the rule allows.
     */
    record Vcip(String officerId, boolean approved, String note, String identityObtainedOn) {
        public Vcip(String officerId, boolean approved, String note) {
            this(officerId, approved, note, null);
        }
    }

    /** A credit into the account: amount, whether it came from an account of the same customer that is KYC-complete, its reference. */
    record Credit(long amountMinor, boolean fromOwnKycAccount, String sourceRef) {}

    /** A fraud analyst's decision on an opening the fraud screen alerted on. */
    record Review(String officerId, boolean cleared, String note) {}

    /** An officer's confirmation of an EDD customer's address, and how it was confirmed (KycPolicy.ADDRESS_METHODS). */
    record Address(String officerId, String method) {}

    /** What the workflow holds now. */
    record State(String path, String status, String accountId, String ckycr, boolean esigned, boolean vcipDone,
                 long balanceMinor, long creditsThisYearMinor, String financialYear, long upgradeDueEpochMs, String reason,
                 String screening, boolean addressConfirmed, Message message) {}

    /** The message the applicant's phone is to send, and to whom, to prove their number. */
    record Message(String to, String text) {}

    @WorkflowMethod
    State run(KycApplication app);

    @SignalMethod
    void vcip(Vcip outcome);

    @SignalMethod
    void esign(String documentDigest);

    @SignalMethod
    void credit(Credit credit);

    @SignalMethod
    void debit(long amountMinor);

    @SignalMethod
    void review(Review decision);

    @SignalMethod
    void address(Address confirmation);

    /** A deposit reached the account in the core: the limits of a capped account are checked now, not at the next daily check. */
    @SignalMethod
    void ledgerChanged();

    /** The applicant says their phone sent the message: it is looked for now, not at the next look. */
    @SignalMethod
    void messageSent();

    @QueryMethod
    State state();

    /** What was applied for: the officer's list and the document the customer signs are made from it. */
    @QueryMethod
    KycApplication application();

    /** The applicant's bank sign-in (Keycloak user id), or "" when the application has none: who may read it. */
    @QueryMethod
    String applicant();
}
