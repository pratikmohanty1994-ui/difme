package dev.difme.aa.api;

import static dev.difme.aa.core.Parties.Role.AA;
import static dev.difme.aa.core.Parties.Role.CERTIFIER;
import static dev.difme.aa.core.Parties.Role.INSTITUTION;
import static dev.difme.aa.core.Parties.Role.OPERATOR;
import static dev.difme.aa.core.Parties.Role.PROVIDER;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.core.Classes;
import dev.difme.aa.core.Consents;
import dev.difme.aa.core.Parties;
import dev.difme.aa.core.Runs;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.Jwk;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.function.Function;

/** The enclave's front (api/openapi/aa-confidential.openapi.yaml). Every POST is a signed request; the signature is the sign-in. */
@Path("/aa/v1")
public class EnclaveResource {
    private static final String SIGNED = "application/jose";
    @Inject Parties parties;
    @Inject Classes classes;
    @Inject Consents consents;
    @Inject Runs runs;
    @Inject Ports.Keys keys;
    @Context UriInfo uri;

    private Response signed(String jws, Function<Parties.Call, ObjectNode> then, Parties.Role... roles) {
        return Web.run(() -> then.apply(parties.open(jws, uri.getRequestUri().getRawPath(), roles)));
    }

    /** What providers encrypt to and what verifies receipts. */
    @GET
    @Path("/keys")
    public Response keys() {
        return Web.run(() -> {
            ObjectNode o = Jwk.JSON.createObjectNode().put("simulated_tee", true);
            ArrayNode l = o.putArray("keys");
            l.add(Jwk.fromKey(keys.signingKey()).put("kid", keys.signer().kid()).put("use", "sig").put("alg", "ES256"));
            l.add(Jwk.fromKey(keys.dataKey()).put("kid", keys.dataKid()).put("use", "enc").put("alg", "RSA-OAEP-256"));
            return o;
        });
    }

    @POST @Path("/agent-classes") @Consumes(SIGNED)
    public Response register(String jws) { return signed(jws, classes::register, OPERATOR, INSTITUTION); }

    @GET @Path("/agent-classes/{hash}")
    public Response show(@PathParam("hash") String hash) { return Web.run(() -> classes.show(hash)); }

    @POST @Path("/agent-classes/{hash}/countersignature") @Consumes(SIGNED)
    public Response countersign(@PathParam("hash") String hash, String jws) { return signed(jws, c -> classes.countersign(hash, c), INSTITUTION); }

    @POST @Path("/agent-classes/{hash}/certificate") @Consumes(SIGNED)
    public Response certify(@PathParam("hash") String hash, String jws) { return signed(jws, c -> classes.certify(hash, c), CERTIFIER); }

    @POST @Path("/consents") @Consumes(SIGNED)
    public Response grant(String jws) { return signed(jws, consents::grant, AA); }

    @POST @Path("/consents/{handle}/revoke") @Consumes(SIGNED)
    public Response revoke(@PathParam("handle") String handle, String jws) { return signed(jws, c -> consents.revoke(handle, c), AA); }

    @POST @Path("/consents/{handle}/receipts") @Consumes(SIGNED)
    public Response receipts(@PathParam("handle") String handle, String jws) { return signed(jws, c -> consents.receipts(handle, c), AA, CERTIFIER); }

    @POST @Path("/consents/{handle}/data") @Consumes(SIGNED)
    public Response deliver(@PathParam("handle") String handle, String jws) { return signed(jws, c -> consents.deliver(handle, c), PROVIDER); }

    @POST @Path("/consents/{handle}/retained") @Consumes(SIGNED)
    public Response retained(@PathParam("handle") String handle, String jws) { return signed(jws, c -> consents.retained(handle, c), INSTITUTION); }

    @POST @Path("/consents/{handle}/runs") @Consumes(SIGNED)
    public Response start(@PathParam("handle") String handle, String jws) { return signed(jws, c -> runs.start(handle, c), OPERATOR, INSTITUTION); }

    @POST @Path("/runs/{id}/actions") @Consumes(SIGNED)
    public Response act(@PathParam("id") String id, String jws) { return signed(jws, c -> runs.act(id, c), OPERATOR, INSTITUTION); }

    @POST @Path("/runs/{id}/end") @Consumes(SIGNED)
    public Response end(@PathParam("id") String id, String jws) { return signed(jws, c -> runs.end(id, c), OPERATOR, INSTITUTION); }
}
