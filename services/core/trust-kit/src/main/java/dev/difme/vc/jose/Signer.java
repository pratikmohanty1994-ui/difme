package dev.difme.vc.jose;

/** Makes a JWS signature over a signing input. The platform's signer is the security module; nothing here holds a key. */
public interface Signer {
    /** "PS256" or "ES256". */
    String alg();

    /** Key id published with the public key (the security module's key label). */
    String kid();

    /** The raw JWS signature (for ES256 the 64-byte R||S form) over the ASCII signing input. */
    byte[] sign(byte[] signingInput);
}
