package dev.difme.vc.ovse;

import java.security.PublicKey;
import java.util.List;

/** Which Aadhaar credential issuers the OVSE trusts, their keys, and the live status of a credential. */
public interface IssuerTrust {
    /** True when this trust answers for {@code iss}. */
    boolean knows(String iss);

    /** The issuer's signing key for {@code kid}, or null when the issuer is not trusted. */
    PublicKey key(String iss, String kid);

    /** The keys an mdoc's issuerAuth may verify under (mdoc carries no iss). */
    List<PublicKey> mdocKeys();

    /** {@code active}, {@code suspended} or {@code revoked}, read live from the issuer's signed status answer. */
    String status(String iss, String statusUrl);

    /** True when the issuer is the UIDAI sandbox (results are then marked simulated). */
    boolean simulated(String iss);
}
