package dev.difme.railsworker;

import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Clock;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The bank app's accounts API (CustomerBank), reached only through the edge gateway (route bank-app; the mesh lets
 * only the gateway's namespace call this port). {@code X-Difme-Account} is set by the gateway from the verified token.
 */
@Path("/bank/v1")
@Produces(MediaType.APPLICATION_JSON)
@Singleton
public class BankResource {
    public record NewPayee(String label, String account, Long limit_minor) {}
    public record NewTransfer(Long from_account_id, Long payee_id, Long amount_minor, String note) {}

    @ConfigProperty(name = "difme.railsworker.fineract.url") java.util.Optional<String> fineractUrl;
    @ConfigProperty(name = "difme.railsworker.fineract.token-url") java.util.Optional<String> tokenUrl;
    @ConfigProperty(name = "difme.railsworker.bank.client-id") java.util.Optional<String> clientId;
    @ConfigProperty(name = "difme.railsworker.bank.client-secret") java.util.Optional<String> clientSecret;
    @ConfigProperty(name = "difme.railsworker.bank.max-payee-limit-minor", defaultValue = "10000000") long maxPayeeLimit;

    private volatile CustomerBank bank;

    /** For tests: a facade over a given CBS. */
    void use(CustomerBank b) { this.bank = b; }

    private CustomerBank bank() {
        CustomerBank b = bank;
        if (b != null) return b;
        synchronized (this) {
            if (bank == null) {
                // its own Fineract identity (user customer-bank), not the account-opening worker's
                String url = fineractUrl.filter(u -> !u.isBlank()).orElse(null);
                if (url == null || clientId.filter(c -> !c.isBlank()).isEmpty()) return null;
                bank = new CustomerBank(new Fineract(url, Fineract.clientCredentials(tokenUrl.orElseThrow(), clientId.orElseThrow(),
                        clientSecret.orElseThrow()), "default"), maxPayeeLimit, Clock.systemUTC());
            }
            return bank;
        }
    }

    @GET @Path("/me")
    public Response me(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> b.me(account));
    }

    @GET @Path("/accounts")
    public Response accounts(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> b.accounts(account));
    }

    @GET @Path("/accounts/{id}/transactions")
    public Response transactions(@HeaderParam("X-Difme-Account") String account, @PathParam("id") String id) {
        return run(account, b -> b.transactions(account, id(id)));
    }

    @GET @Path("/payees")
    public Response payees(@HeaderParam("X-Difme-Account") String account) {
        return run(account, b -> Map.of("payees", b.payees(account)));
    }

    @POST @Path("/payees") @Consumes(MediaType.APPLICATION_JSON)
    public Response addPayee(@HeaderParam("X-Difme-Account") String account, NewPayee p) {
        if (p == null || p.limit_minor() == null) return error(400, "invalid_request", "label, account and limit_minor are required");
        Response r = run(account, b -> b.addPayee(account, p.label(), p.account(), p.limit_minor()));
        return r.getStatus() == 200 ? Response.status(201).entity(r.getEntity()).build() : r;
    }

    @POST @Path("/transfers") @Consumes(MediaType.APPLICATION_JSON)
    public Response transfer(@HeaderParam("X-Difme-Account") String account, @HeaderParam("Idempotency-Key") String key, NewTransfer t) {
        if (t == null || t.from_account_id() == null || t.payee_id() == null || t.amount_minor() == null)
            return error(400, "invalid_request", "from_account_id, payee_id and amount_minor are required");
        return run(account, b -> b.transfer(account, key, t.from_account_id(), t.payee_id(), t.amount_minor(), t.note()));
    }

    private static long id(String s) {
        if (s == null || !s.matches("[0-9]{1,18}")) throw new CustomerBank.NotFound("no such account");
        return Long.parseLong(s);
    }

    private Response run(String account, java.util.function.Function<CustomerBank, Object> f) {
        if (account == null || account.isBlank()) return error(401, "unauthenticated", "sign in through the bank app");
        CustomerBank b = bank();
        if (b == null) return error(503, "unavailable", "core banking is not configured");
        try {
            return Response.ok(f.apply(b)).build();
        } catch (CustomerBank.NotFound e) {
            return error(404, "not_found", e.getMessage());
        } catch (CustomerBank.Invalid | Fineract.Rejected e) {
            return error(400, "invalid_request", e.getMessage());
        } catch (CustomerBank.Refused | Fineract.Insufficient e) {
            return error(422, "refused", e.getMessage());
        } catch (IllegalStateException e) {
            return error(503, "unavailable", "core banking is unavailable; try again");
        }
    }

    static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(Map.of("error", code, "message", message)).build();
    }

}
