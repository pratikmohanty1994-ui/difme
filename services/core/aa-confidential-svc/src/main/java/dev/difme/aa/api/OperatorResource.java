package dev.difme.aa.api;

import dev.difme.aa.core.Classes;
import dev.difme.aa.core.Parties;
import dev.difme.vc.jose.Jwk;
import jakarta.inject.Inject;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;

/** For the enclave's operators, inside the cluster only: who may speak to it and which tool servers it may reach. No route leads here. */
@Path("/internal")
public class OperatorResource {
    @Inject Parties parties;
    @Inject Classes classes;

    @PUT
    @Path("/parties/{id}")
    public Response party(@PathParam("id") String id, String body) {
        return Web.run(() -> { parties.register(id, Web.body(body)); return Jwk.JSON.createObjectNode().put("id", id); });
    }

    @PUT
    @Path("/tool-servers/{id}")
    public Response server(@PathParam("id") String id, String body) {
        return Web.run(() -> { classes.server(id, Web.body(body)); return Jwk.JSON.createObjectNode().put("id", id); });
    }
}
