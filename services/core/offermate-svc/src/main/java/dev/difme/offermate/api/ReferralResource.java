package dev.difme.offermate.api;

import dev.difme.offermate.agent.Referrals;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * Where affiliate networks report orders (server to server). Networks call a URL with the values filled in, so this is a
 * GET; the key comes as a bearer token, or as {@code key} for networks that cannot send a header.
 */
@Path("/v1/referrals")
@Produces(MediaType.APPLICATION_JSON)
public class ReferralResource {
    @Inject Referrals referrals;

    @GET
    @Path("/{network}/postback")
    public Response postback(@PathParam("network") String network, @HeaderParam("Authorization") String auth, @QueryParam("key") String key,
                             @QueryParam("click") String click, @QueryParam("order") String order, @QueryParam("status") String status,
                             @QueryParam("sale") String sale, @QueryParam("commission") String commission) {
        String k = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : key;
        return Api.read(() -> Map.of("state", referrals.report(network, k, click, order, status, sale, commission)));
    }
}
