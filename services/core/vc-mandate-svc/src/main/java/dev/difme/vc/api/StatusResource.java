package dev.difme.vc.api;

import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The Status List Token for relying parties. It is cached for at most {@code ttl}; rails inside DIFME never use it,
 * they ask {@code /v1/mandates/{id}/closed}, which reads the live state.
 */
@Path("/status")
public class StatusResource {
    @Inject Mandates mandates;
    @Inject dev.difme.vc.issuer.Oid4vci vci;
    @Inject Signer issuer;
    @ConfigProperty(name = "difme.vc.status-ttl", defaultValue = "30") long ttl;
    private final java.util.Map<Integer, String[]> cache = new java.util.concurrent.ConcurrentHashMap<>(); // id -> {token, until}

    @GET
    @Path("/{listId}")
    public Response get(@PathParam("listId") String listId) {
        int id;
        try {
            id = Integer.parseInt(listId);
        } catch (NumberFormatException e) {
            return Problems.of(404, "no status list " + listId);
        }
        long now = System.currentTimeMillis() / 1000;
        String[] c = cache.get(id);
        String t;
        try {
            if (c == null || now >= Long.parseLong(c[1])) {
                // list 1: mandates; the credential list (difme.issuer.status-list-id): issued credentials
                boolean creds = vci.statusUri().endsWith("/status/" + id);
                t = creds ? vci.statusList(id).token(vci.statusUri(), now, now + 24 * 3600, ttl, issuer)
                        : mandates.statusList(id).token(mandates.statusUri(), now, now + 24 * 3600, ttl, issuer);
                cache.put(id, new String[] {t, Long.toString(now + Math.max(1, ttl / 3))});
            } else t = c[0];
        } catch (Mandates.Problem p) {
            return Problems.of(p.status, p.getMessage());
        }
        return Response.ok(t, "application/statuslist+jwt").header("Cache-Control", "max-age=" + ttl).build();
    }
}
