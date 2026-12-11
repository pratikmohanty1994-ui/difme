package dev.difme.core.common.process;

/**
 * One account opening under a KYC route (ADR-035). {@code customerRef} is the platform's salted digest of the person,
 * never an Aadhaar number. {@code vcipOffered} records that video-based KYC was offered first (the remote-with-extra-
 * checks route needs it). {@code offerId} is the deferred OpenID4VCI offer the holder accepted for the BankAccountVC;
 * the workflow marks it ready once the account is usable. {@code verifiedName} is the name from the holder's verified
 * Aadhaar VC claims (OVSE), matched against {@code holderName} before anything opens.
 */
public record KycApplication(String applicationId, String customerRef, String path, boolean vcipOffered, String accountName,
                             String offerId, String holderName, String verifiedName) {}
