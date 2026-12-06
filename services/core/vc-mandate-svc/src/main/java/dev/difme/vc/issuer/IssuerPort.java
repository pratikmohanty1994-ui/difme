package dev.difme.vc.issuer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Makes the credential once the OpenID4VCI flow has checked the holder's key proof. The built-in issuer signs an SD-JWT
 * VC in the security module; {@link SunbirdRcAdapter} also keeps a record in a Sunbird RC registry when it is turned on.
 */
public interface IssuerPort {
    /** Where the credential's status lives (Token Status List entry). */
    record Status(String uri, int idx) {}

    String name();

    /** Returns the issued credential ({@code <jwt>~<disclosures>~}). */
    String issue(String credentialId, CredentialTypes.Type type, ObjectNode claims, JsonNode holderJwk, Status status, long iat, long exp);
}
