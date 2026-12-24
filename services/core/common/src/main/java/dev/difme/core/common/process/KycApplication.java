package dev.difme.core.common.process;

/**
 * One account opening under a KYC route (ADR-035). {@code customerRef} is the platform's salted digest of the person,
 * never an Aadhaar number. {@code vcipOffered} records that video-based KYC was offered first (the remote-with-extra-
 * checks route needs it). {@code offerId} is the deferred OpenID4VCI offer the holder accepted for the BankAccountVC;
 * the workflow marks it ready once the account is usable. {@code verifiedName} is the name from the holder's verified
 * Aadhaar VC claims (OVSE), matched against {@code holderName} before anything opens. {@code loginSubject} is the
 * applicant's bank sign-in (the Keycloak user id), linked to the account once it is usable; null for none.
 * {@code openMandateId} and {@code closedMandate} are set when the customer's agent prepared the opening under an
 * AccountOpenMandate (ADR-035 §1): the agent's signed closed mandate (a JWS naming the product), checked by
 * vc-mandate-svc before anything opens; the account is then opened with that product. Null for a customer's own opening.
 * {@code productCode} is the catalogue product the customer chose in their own application (verticals/account-open);
 * null for the default product. {@code otpDeclaration}: for OTP e-KYC, the customer agreed to it and declared that no
 * other account was or will be opened that way at any bank (RBI KYC Directions 2025, para 25(1) and (8)).
 */
public record KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                             String offerId, String holderName, String verifiedName, String loginSubject, String openMandateId,
                             String closedMandate, String productCode, Boolean otpDeclaration) {
    /** Before the declaration (2026-12-24). */
    public KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                          String offerId, String holderName, String verifiedName, String loginSubject, String openMandateId,
                          String closedMandate, String productCode) {
        this(applicationId, customerRef, path, vcipOffered, accountName, offerId, holderName, verifiedName, loginSubject, openMandateId, closedMandate, productCode, null);
    }

    /** Before the customer's own application (2026-12-11). */
    public KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                          String offerId, String holderName, String verifiedName, String loginSubject, String openMandateId,
                          String closedMandate) {
        this(applicationId, customerRef, path, vcipOffered, accountName, offerId, holderName, verifiedName, loginSubject, openMandateId, closedMandate, null);
    }

    /** Before the AccountOpenMandate (2026-12-11). */
    public KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                          String offerId, String holderName, String verifiedName, String loginSubject) {
        this(applicationId, customerRef, path, vcipOffered, accountName, offerId, holderName, verifiedName, loginSubject, null, null, null);
    }

    /** Before sign-in linking (2026-12-11). */
    public KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                          String offerId, String holderName, String verifiedName) {
        this(applicationId, customerRef, path, vcipOffered, accountName, offerId, holderName, verifiedName, null, null, null, null);
    }
}
