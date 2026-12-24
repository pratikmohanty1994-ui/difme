package dev.difme.offermate.api;

import dev.difme.offermate.agent.Referrals;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.Map;

/**
 * Where affiliate networks report orders (server to server). Networks call a URL with the values filled in, so this is a
 * GET. Which parameters it has and how it is authenticated is the network's profile ({@link dev.difme.offermate.agent.Networks}).
 */
@Path("/v1/referrals")
@Produces(MediaType.APPLICATION_JSON)
public class ReferralResource {
    @Inject Referrals referrals;

    @GET
    @Path("/{network}/postback")
    public Response postback(@PathParam("network") String network, @HeaderParam("Authorization") String auth, @Context UriInfo uri) {
        String bearer = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : null;
        return Api.read(() -> Map.of("state", referrals.postback(network, uri.getRequestUri().getRawQuery(), bearer)));
    }
}
