package dev.difme.core.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.ForbiddenException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Caller identity from the bearer token. Envoy Gateway's SecurityPolicy has already verified the JWT signature,
 * issuer and expiry against Keycloak's JWKS (ADR-015), and this service is only reachable through it, so the payload
 * is read without re-verifying. {@code delegated}: the token was issued to someone or something acting for the user (RFC 8693 act).
 */
public record Caller(String user, List<String> groups, boolean delegated) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public Caller(String user, List<String> groups) { this(user, groups, false); }

    @SuppressWarnings("unchecked")
    public static Caller from(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return new Caller("anonymous", List.of());
        try {
            String[] parts = authorization.substring(7).split("\\.");
            Map<String, Object> claims = JSON.readValue(Base64.getUrlDecoder().decode(parts[1]), Map.class);
            List<String> groups = ((List<String>) claims.getOrDefault("groups", List.of())).stream()
                    .map(g -> g.replaceFirst("^/", "")).toList();
            return new Caller(String.valueOf(claims.getOrDefault("preferred_username", "unknown")), groups, claims.containsKey("act"));
        } catch (Exception e) {
            return new Caller("anonymous", List.of());
        }
    }

    /**
     * The person who decides, for a step only a person may take: signed in under their own name, in one of these groups,
     * and not through someone or something acting for them.
     */
    public String person(String... anyOf) {
        require(anyOf);
        if (delegated) throw new ForbiddenException("this decision is a person's own; a delegated sign-in cannot take it");
        if (user.isBlank() || user.equals("unknown") || user.equals("anonymous")) throw new ForbiddenException("the sign-in carries no user name");
        return user;
    }

    public void require(String... anyOf) {
        for (String g : anyOf) if (groups.contains(g)) return;
        throw new ForbiddenException("requires one of " + String.join(", ", anyOf));
    }
}
