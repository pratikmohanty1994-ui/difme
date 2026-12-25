package dev.difme.exchange.svc;

import dev.difme.exchange.rails.PaymentHub;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** A payment whose end isn't known yet is not an error of ours or the caller's: 503, ask again; the same call finds it. */
public class UnfinishedPayment {
    @ServerExceptionMapper
    public Response later(PaymentHub.Unfinished e) {
        return Response.status(503).header("Retry-After", 5).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "the payment has not finished yet; ask again")).build();
    }
}
