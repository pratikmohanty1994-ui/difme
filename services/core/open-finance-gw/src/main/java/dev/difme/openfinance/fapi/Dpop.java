package dev.difme.openfinance.fapi;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import java.net.URI;
import java.security.PublicKey;

/**
 * DPoP proofs (RFC 9449): a JWS made for one request with the client's own key, which the access token is bound to. A
 * proof is accepted once, for this method and URI, within a minute of its making; with a token it must carry its hash.
 */
public final class Dpop {
    static final long SKEW = 60;

    private Dpop() {}

    /** The proof's key: its RFC 7638 thumbprint. {@code token} is null at the token and PAR endpoints. */
    public static String verify(String proof, String method, String url, String token, long now, Replay replay) {
        int status = token == null ? 400 : 401;
        if (proof == null || proof.isBlank()) throw OAuthError.dpop(status, "a DPoP proof is required");
        Jws.Parsed j;
        String jkt;
        try {
            JsonNode jwk = Jws.parse(proof).header().path("jwk");
            PublicKey key = Jwk.toKey(jwk);
            j = Jws.verify(proof, key);
            jkt = Jwk.thumbprint(jwk);
        } catch (IllegalArgumentException e) {
            throw OAuthError.dpop(status, "DPoP proof: " + e.getMessage());
        }
        JsonNode p = j.payload();
        if (!"dpop+jwt".equals(j.header().path("typ").asText())) throw OAuthError.dpop(status, "DPoP proof: typ must be dpop+jwt");
        if (!method.equals(p.path("htm").asText())) throw OAuthError.dpop(status, "DPoP proof: made for another method");
        if (!plain(url).equals(plain(p.path("htu").asText()))) throw OAuthError.dpop(status, "DPoP proof: made for another URI");
        long iat = p.path("iat").asLong(-1);
        if (iat < now - SKEW || iat > now + SKEW) throw OAuthError.dpop(status, "DPoP proof: not made just now");
        String jti = p.path("jti").asText("");
        if (jti.length() < 16 || jti.length() > 256) throw OAuthError.dpop(status, "DPoP proof: jti of 16 to 256 characters");
        if (token != null && !B64.sha256b64(token).equals(p.path("ath").asText())) throw OAuthError.dpop(status, "DPoP proof: made for another token");
        if (!replay.first("dpop", jkt + "." + B64.sha256b64(B64.enc(jti)), now + 2 * SKEW + 1)) throw OAuthError.dpop(status, "DPoP proof: already used");
        return jkt;
    }

    /** RFC 9449 §4.3: compared without query and fragment. */
    static String plain(String url) {
        try {
            URI u = new URI(url);
            if (u.getScheme() == null || u.getHost() == null) return "";
            int port = u.getPort() == 443 && "https".equalsIgnoreCase(u.getScheme()) ? -1 : u.getPort();
            return u.getScheme().toLowerCase(java.util.Locale.ROOT) + "://" + u.getHost().toLowerCase(java.util.Locale.ROOT)
                    + (port < 0 ? "" : ":" + port) + (u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath());
        } catch (java.net.URISyntaxException e) {
            return "";
        }
    }
}
