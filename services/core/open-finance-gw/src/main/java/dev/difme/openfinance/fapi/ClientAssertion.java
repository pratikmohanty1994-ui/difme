package dev.difme.openfinance.fapi;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import java.util.function.Function;

/** Client authentication with private_key_jwt (RFC 7523), as FAPI 2.0 profiles it: the issuer is the only audience. */
public final class ClientAssertion {
    public static final String TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    private ClientAssertion() {}

    /** The authenticated client's id; {@code keys} answers a client's public JWK, or null. */
    public static String verify(String type, String assertion, String issuer, long now, Function<String, JsonNode> keys, Replay replay) {
        if (!TYPE.equals(type) || assertion == null) throw OAuthError.client("client_assertion of type jwt-bearer required");
        try {
            String id = Jws.parse(assertion).payload().path("sub").asText("");
            JsonNode jwk = keys.apply(id);
            if (jwk == null) throw OAuthError.client("unknown client");
            JsonNode p = Jws.verify(assertion, Jwk.toKey(jwk)).payload();
            if (!id.equals(p.path("iss").asText())) throw OAuthError.client("client assertion: iss and sub must both be the client_id");
            if (!p.path("aud").isTextual() || !issuer.equals(p.path("aud").asText())) throw OAuthError.client("client assertion: aud must be the issuer");
            long exp = p.path("exp").asLong(-1), nbf = p.path("nbf").asLong(0);
            if (exp <= now || exp > now + 300 || nbf > now + 30) throw OAuthError.client("client assertion: valid now and for at most 5 minutes");
            String jti = p.path("jti").asText("");
            if (jti.length() < 16 || jti.length() > 256) throw OAuthError.client("client assertion: jti of 16 to 256 characters");
            if (!replay.first("assertion", id + "." + B64.sha256b64(B64.enc(jti)), exp + 1)) throw OAuthError.client("client assertion: already used");
            return id;
        } catch (IllegalArgumentException e) {
            throw OAuthError.client("client assertion: " + e.getMessage());
        }
    }
}
