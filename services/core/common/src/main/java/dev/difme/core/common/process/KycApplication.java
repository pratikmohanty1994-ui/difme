package dev.difme.core.common.process;

/**
 * One account opening under a KYC route (ADR-035). {@code customerRef} is the platform's salted digest of the person,
 * never an Aadhaar number. {@code vcipOffered} records that video-based KYC was offered first (the remote-with-extra-
 * checks route needs it). {@code offerId} is the deferred OpenID4VCI offer the holder accepted for the BankAccountVC;
 * the workflow marks it ready once the account is usable. {@code verifiedName} is the name from the holder's verified
 * Aadhaar VC claims (OVSE), matched against {@code holderName} before anything opens. {@code loginSubject} is the
 * applicant's bank sign-in (the Keycloak user id), linked to the account once it is usable; null for none.
 */
public record KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                             String offerId, String holderName, String verifiedName, String loginSubject) {
    /** Before sign-in linking (2026-12-11). */
    public KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                          String offerId, String holderName, String verifiedName) {
        this(applicationId, customerRef, path, vcipOffered, accountName, offerId, holderName, verifiedName, null);
    }
}
