package dev.difme.vc.issuer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * Sunbird RC (MIT) as the system of record for issued credentials, behind {@code difme.issuer.sunbird-rc.enabled}.
 * It uses only the registry entity API as Sunbird RC documents it (rc.sunbird.org, "Using the APIs"):
 * {@code POST /api/v1/{Entity}/invite} creates an entity and answers {@code result.{Entity}.osid}, with a Keycloak
 * bearer token. The record holds the credential id, type, vct, status index and the credential's digest, never the
 * claims. Signing stays with the wrapped issuer: Sunbird RC's credentials service issues W3C VCs and its published
 * pages say nothing of SD-JWT VC, so DIFME does not route issuance through it.
 */
public final class SunbirdRcAdapter implements IssuerPort {
    private final IssuerPort signer;
    private final String base, entity;
    private final Supplier<String> bearer;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public SunbirdRcAdapter(IssuerPort signer, String registryBase, String entity, Supplier<String> bearer) {
        this.signer = signer;
        this.base = registryBase.endsWith("/") ? registryBase.substring(0, registryBase.length() - 1) : registryBase;
        if (!entity.matches("[A-Za-z][A-Za-z0-9]*")) throw new IllegalArgumentException("entity name");
        this.entity = entity;
        this.bearer = bearer;
    }

    @Override public String name() { return "sunbird-rc"; }

    @Override
    public String issue(String credentialId, CredentialTypes.Type type, ObjectNode claims, JsonNode holderJwk, Status status, long iat, long exp) {
        String cred = signer.issue(credentialId, type, claims, holderJwk, status, iat, exp);
        ObjectNode rec = Jwk.JSON.createObjectNode().put("credentialId", credentialId).put("credentialType", type.id())
                .put("statusListUri", status.uri()).put("statusIndex", status.idx()).put("credentialDigest", B64.sha256b64(cred))
                .put("issuedAt", iat).put("expiresAt", exp);
        osid(post("/api/v1/" + entity + "/invite", rec));
        return cred;
    }

    /** {@code result.<Entity>.osid} of a registry answer. */
    String osid(JsonNode answer) {
        String id = answer.path("result").path(entity).path("osid").asText("");
        if (id.isEmpty()) throw new IllegalStateException("Sunbird RC: no osid in the answer");
        return id;
    }

    private JsonNode post(String path, ObjectNode body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            String t = bearer.get();
            if (t != null && !t.isBlank()) b.header("Authorization", "Bearer " + t);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) throw new IllegalStateException("Sunbird RC " + r.statusCode());
            return Jwk.JSON.readTree(r.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Sunbird RC unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
