package dev.difme.core.common.process;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import java.util.Map;

/** The side effects of a KYC route (ADR-035): every one idempotent on the application id. */
@ActivityInterface
public interface KycActivities {
    String TASK_QUEUE = "kyc-activities";

    /** Before the registry was asked (2026-12-25): a made-up answer from the digest. Histories started then still replay it. */
    @ActivityMethod
    String ckycrLookup(String customerRef);

    // ── the outside parties (ADR-035, 2026-12-25; simulated). They are asked by application id: the PAN, the date of birth
    // and the mobile number stay in the core and never enter a history. A party that doesn't answer makes the activity fail.

    /** Whether the message came from the applicant's own number: WAITING, RECEIVED or OTHER_NUMBER; its SIM now, and since when (0: long ago). */
    record NumberProof(String state, String sim, long simChangedAt) {}

    @ActivityMethod
    NumberProof numberProof(String applicationId, String text);

    /** The SIM the applicant's number has now. */
    @ActivityMethod
    String numberSim(String applicationId);

    /** The PAN at the authority that issued it: ACTIVE, INACTIVE or NOT_FOUND, and whether name and date of birth are its own. */
    record PanCheck(String status, boolean nameMatches, boolean dateOfBirthMatches) {}

    @ActivityMethod
    PanCheck panCheck(KycApplication app);

    /** The person's entry in the central registry, read with their consent: whether there is one, whether it is an OTP e-KYC customer's, and what in it differs. */
    record Registry(boolean found, boolean otp, java.util.List<String> differs) {}

    @ActivityMethod
    Registry registryLookup(KycApplication app);

    /** Files the customer in the registry, or updates their entry; an OTP e-KYC customer is flagged as one (para 25(8)). */
    @ActivityMethod
    void registryFile(KycApplication app, boolean fullKyc);

    /** Reads the entries of our customers that another institution changed, and reports each; answers how many. */
    @ActivityMethod
    int registryUpdates();

    /** Erases what a refused applicant gave. */
    @ActivityMethod
    void forgetIdentity(String applicationId);

    /**
     * The fraud screen of the opening on Tazama: NO_ALERT, ALERT (a person reviews it), INTERDICT (refused) or UNKNOWN
     * (no FRM reachable; the opening goes on and the events say so).
     */
    @ActivityMethod
    String screen(KycApplication app);

    /** What vc-mandate-svc decided on the agent's closed mandate: allowed, or the refusal reasons. */
    record MandateDecision(boolean allowed, java.util.List<String> reasons) {}

    /**
     * Checks the agent's closed mandate for this application at vc-mandate-svc (product match, caps, status, signature;
     * ADR-035 §1). The closed mandate must name this application. Idempotent per application.
     */
    @ActivityMethod
    MandateDecision checkMandate(KycApplication app);

    /** Opens (or finds) the savings account; {@code capped} accounts carry the OTP e-KYC limits. */
    @ActivityMethod
    String openAccount(KycApplication app, boolean capped);

    /** Blocks credits and debits on the account, with the reason. */
    @ActivityMethod
    void freeze(String accountId, String reason);

    /** Lifts a freeze or the caps once full KYC is done. */
    @ActivityMethod
    void release(String accountId);

    /** What the core's books say of an account: its balance, and what was credited in the running financial year (paise). */
    record Ledger(long balanceMinor, long creditsMinor, String financialYear) {}

    @ActivityMethod
    Ledger ledger(String accountId);

    /** Closes the account and returns true; while it still holds money, blocks it instead and returns false. */
    @ActivityMethod
    boolean close(String accountId, String reason);

    /** Marks the holder's deferred BankAccountVC offer ready with these claims. */
    @ActivityMethod
    void credentialReady(String offerId, Map<String, Object> claims);

    /**
     * Links the applicant's bank sign-in to the opened account: the sign-in's {@code difme_account} becomes the account's
     * name and it joins the customers group. Refused (not retried) for a staff sign-in or one already linked elsewhere.
     */
    @ActivityMethod
    void linkSignIn(String loginSubject, String accountName);

    /** Publishes a kyc.stepup.v1 event. */
    @ActivityMethod
    void stepUp(Map<String, Object> event);
}
