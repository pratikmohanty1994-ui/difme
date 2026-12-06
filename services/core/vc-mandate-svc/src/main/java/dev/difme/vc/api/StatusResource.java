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
    @Inject Signer issuer;
    @ConfigProperty(name = "difme.vc.status-ttl", defaultValue = "30") long ttl;
    private volatile String cached;
    private volatile long cachedUntil;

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
        String t = cached;
        try {
            if (t == null || now >= cachedUntil) {
                t = mandates.statusList(id).token(mandates.statusUri(), now, now + 24 * 3600, ttl, issuer);
                cached = t;
                cachedUntil = now + Math.max(1, ttl / 3);
            }
        } catch (Mandates.Problem p) {
            return Problems.of(p.status, p.getMessage());
        }
        return Response.ok(t, "application/statuslist+jwt").header("Cache-Control", "max-age=" + ttl).build();
    }
}
