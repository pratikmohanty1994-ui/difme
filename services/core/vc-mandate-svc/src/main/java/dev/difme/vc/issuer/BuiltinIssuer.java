package dev.difme.vc.issuer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.sdjwt.SdJwt;

/**
 * The built-in issuer: an SD-JWT VC (header {@code typ dc+sd-jwt}) with {@code iss}, {@code vct}, {@code iat},
 * {@code exp}, the holder key in {@code cnf} and a Token Status List entry in {@code status}, signed PS256 by the
 * platform key in the security module. Every subject claim is a disclosure.
 */
public final class BuiltinIssuer implements IssuerPort {
    private final Signer signer;
    private final String issuer;

    public BuiltinIssuer(Signer signer, String issuer) {
        this.signer = signer;
        this.issuer = issuer;
    }

    @Override public String name() { return "builtin"; }

    @Override
    public String issue(String credentialId, CredentialTypes.Type type, ObjectNode claims, JsonNode holderJwk, Status status, long iat, long exp) {
        ObjectNode c = Jwk.JSON.createObjectNode().put("iss", issuer).put("vct", type.vct(issuer)).put("iat", iat).put("exp", exp);
        c.put("jti", credentialId);
        c.putObject("status").putObject("status_list").put("idx", status.idx()).put("uri", status.uri());
        claims.properties().forEach(e -> c.set(e.getKey(), e.getValue()));
        ObjectNode h = Jwk.JSON.createObjectNode().put("typ", "dc+sd-jwt").put("kid", signer.kid());
        return SdJwt.issue(c, claims.propertyStream().map(java.util.Map.Entry::getKey).toList(), holderJwk, h, "sha-256", signer);
    }
}
