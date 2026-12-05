package dev.difme.exchange.svc.fulfil;

import dev.difme.exchange.svc.Exchange;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The service verticals' request-for-quotes API (FR-02..FR-09, ADR-020). A request is opened with a budget and the
 * vertical's spec (verticals/&lt;pack&gt;/intent.schema.json); providers quote; the award closes the window; execute holds
 * the budget and orders from the winner (failover to backups); attestations signed by the parties prove fulfilment.
 */
@Path("/v1/exchange/services")
public class ServiceExchangeResource {
    @Inject Exchange exchange;
    @ConfigProperty(name = "difme.exchange.sim-parties", defaultValue = "true") boolean simParties;

    /** Simulated parties' keys (dev only): made on first use and registered like a real party's. */
    private static final Map<String, KeyPair> SIM_KEYS = new ConcurrentHashMap<>();

    public record Unsigned(String type, String issuer, Map<String, Object> claims) {}

    @GET
    public Response packs() {
        return Response.ok(Map.of("packs", exchange.services().packs())).build();
    }

    @POST
    @Path("/{pack}/requests")
    public Response open(@PathParam("pack") String pack, ServiceExchange.Request r) {
        if (r == null) return bad("request body required");
        return run(() -> {
            ServiceExchange.View v = exchange.services().open(pack, r);
            return Response.status(v.state() == ServiceExchange.State.FAILED ? 422 : 201).entity(v).build();
        });
    }

    @GET
    @Path("/requests/{id}")
    public Response view(@PathParam("id") long id) {
        return run(() -> Response.ok(exchange.services().view(id)).build());
    }

    @POST
    @Path("/requests/{id}/quotes")
    public Response quote(@PathParam("id") long id, ServiceExchange.Quote q) {
        if (q == null) return bad("quote body required");
        return exchange.services().quote(id, q) ? Response.accepted().build()
                : Response.status(409).entity(Map.of("error", "request not open, window closed, or price over budget")).build();
    }

    @POST
    @Path("/requests/{id}/award")
    public Response award(@PathParam("id") long id) {
        return run(() -> Response.ok(exchange.services().award(id)).build());
    }

    @POST
    @Path("/requests/{id}/execute")
    public Response execute(@PathParam("id") long id) {
        return run(() -> Response.ok(exchange.services().execute(id)).build());
    }

    @POST
    @Path("/requests/{id}/attestations")
    public Response fulfil(@PathParam("id") long id, List<Attestation> proof) {
        return run(() -> {
            ServiceExchange.View v = exchange.services().fulfil(id, proof == null ? List.of() : proof);
            return Response.status(v.state() == ServiceExchange.State.FULFILLED ? 200 : 422).entity(v).build();
        });
    }

    /** Dev only: the simulated parties sign these statements and submit them as the proof; checked like a real one. */
    @POST
    @Path("/requests/{id}/sim/attestations")
    public Response simFulfil(@PathParam("id") long id, List<Unsigned> statements) {
        if (!simParties) return Response.status(404).build();
        if (statements == null || statements.isEmpty()) return bad("statements required");
        return run(() -> {
            exchange.services().view(id);   // 404 before anything is signed
            return fulfil(id, signAsSimParties(id, statements));
        });
    }

    private List<Attestation> signAsSimParties(long id, List<Unsigned> statements) {
        List<Attestation> proof = new ArrayList<>();
        for (Unsigned u : statements) {
            if (u == null || u.type() == null || u.type().isBlank() || u.issuer() == null || !u.issuer().matches("[a-z]+:[A-Za-z0-9._-]{1,64}"))
                throw new IllegalArgumentException("each statement needs a type and an issuer <role>:<id>");
            KeyPair k = SIM_KEYS.computeIfAbsent(u.issuer(), n -> {
                try {
                    KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                    exchange.registerPartyKey(n, kp.getPublic());
                    return kp;
                } catch (java.security.GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            });
            proof.add(Attestation.sign(k.getPrivate(), u.type(), u.issuer(), id, System.currentTimeMillis(), u.claims() == null ? Map.of() : u.claims()));
        }
        return proof;
    }

    @GET
    @Path("/{pack}/providers/{providerId}")
    public Response provider(@PathParam("pack") String pack, @PathParam("providerId") long providerId) {
        if (!exchange.services().packs().contains(pack)) return Response.status(404).build();
        return Response.ok(Map.of("pack", pack, "providerId", providerId, "reputation", exchange.services().reputation(pack, providerId))).build();
    }

    private static Response run(Supplier<Response> s) {
        try {
            return s.get();
        } catch (NoSuchElementException e) {
            return Response.status(404).entity(Map.of("error", e.getMessage())).build();
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        } catch (IllegalStateException e) {
            return Response.status(409).entity(Map.of("error", e.getMessage())).build();
        }
    }

    private static Response bad(String m) {
        return Response.status(400).entity(Map.of("error", m)).build();
    }
}
