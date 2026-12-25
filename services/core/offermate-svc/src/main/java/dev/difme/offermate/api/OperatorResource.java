package dev.difme.offermate.api;

import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.agent.Cashbacks;
import dev.difme.offermate.agent.Catalogue;
import dev.difme.offermate.agent.Problem;
import dev.difme.offermate.agent.Referrals;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The operator's catalogue: stores, their bank offers and products. Reached only through the operator console's route
 * (ops group; ingress-system offermate-operator), where the edge sets {@code X-Difme-Operator} from the verified token
 * and removes what a client sent under that name.
 */
@Path("/v1/operator/offermate")
@Produces(MediaType.APPLICATION_JSON)
public class OperatorResource {
    static final String OPERATOR = "X-Difme-Operator";
    private static final Pattern WHO = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}$");
    private static final Logger LOG = Logger.getLogger(OperatorResource.class);

    @Inject Catalogue catalogue;
    @Inject Referrals referrals;
    @Inject Bills bills;
    @Inject Cashbacks cashbacks;
    @jakarta.ws.rs.core.Context HttpHeaders headers;

    @GET
    @Path("/catalog")
    public Response get(@HeaderParam(OPERATOR) String operator) {
        return Api.read(() -> {
            operator(operator);
            return catalogue.operators();
        });
    }

    /** Replaces the whole catalogue (checked for consistency first); it is no longer the sample from then on. */
    @PUT
    @Path("/catalog")
    public Response put(@HeaderParam(OPERATOR) String operator, String raw) {
        return Api.read(() -> {
            String who = person(operator);
            if (raw == null || raw.isBlank()) throw new Problem(400, "A JSON body is required.");
            var c = catalogue.replace(raw);
            LOG.infof("catalogue replaced by %s: %d stores, %d offers, %d products", who, c.stores().size(), c.offers().size(), c.products().size());
            return c;
        });
    }

    /** Purchases sent to stores that pay for them, and what the networks reported: checked against their statements. */
    @GET
    @Path("/referrals")
    public Response referrals(@HeaderParam(OPERATOR) String operator) {
        return Api.read(() -> {
            operator(operator);
            return referrals.totals();
        });
    }

    /** What shoppers are owed in cashback, what is on its way and what was paid (ADR-046). */
    @GET
    @Path("/cashback")
    public Response cashback(@HeaderParam(OPERATOR) String operator) {
        return Api.read(() -> {
            operator(operator);
            return cashbacks.totals();
        });
    }

    /** Loads a network's statement (its CSV file): what it adds, what isn't ours, and what doesn't agree. */
    @POST
    @Path("/referrals/{network}/statement")
    @Consumes("text/csv")
    public Response statement(@HeaderParam(OPERATOR) String operator, @PathParam("network") String network, String csv) {
        return Api.read(() -> {
            String who = person(operator);
            var r = referrals.statement(network, csv == null ? "" : csv);
            LOG.infof("statement of %s loaded by %s: %d recorded, %d not ours, %d to look at", network, who, r.recorded(), r.notOurs(), r.problems().size());
            return r;
        });
    }

    /** OfferMate as the open-finance gateway's operator registers it: its id, public key and return address (ADR-043). */
    @GET
    @Path("/bank-client")
    public Response bankClient(@HeaderParam(OPERATOR) String operator) {
        return Api.read(() -> {
            operator(operator);
            return bills.client();
        });
    }

    /** A change is a person's: something that acts for them may read, no more. */
    private String person(String h) {
        String acting = headers.getHeaderString("X-Difme-Acting");
        if (acting != null && !acting.isBlank()) throw new Problem(403, "Only a person can change this.");
        return operator(h);
    }

    private static String operator(String h) {
        if (h == null || !WHO.matcher(h).matches()) throw new Problem(401, "An operator sign-in is required.");
        return h;
    }
}
