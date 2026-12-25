package dev.difme.aa.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.core.Refused;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.Jwk;
import jakarta.ws.rs.core.Response;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/** The one place that turns what the core throws into HTTP. */
final class Web {
    private Web() {}

    private static Response answer(int status, String type, JsonNode body) {
        return Response.status(status).type(type).header("Cache-Control", "no-store").entity(body.toString()).build();
    }

    private static Response problem(int status, String title, String receipt) {
        ObjectNode b = Jwk.JSON.createObjectNode().put("type", "about:blank").put("title", title).put("status", status);
        if (receipt != null) b.put("receipt", receipt);
        return answer(status, "application/problem+json", b);
    }

    static Response run(Supplier<JsonNode> s) {
        try {
            return answer(200, "application/json", s.get());
        } catch (Refused e) {
            return problem(e.status, e.getMessage(), e.receipt);
        } catch (dev.difme.vc.store.Db.BadText e) {
            return problem(400, e.getMessage(), null);
        } catch (Ports.Unavailable | IllegalStateException e) {
            Logger.getLogger(Web.class).warnf(e, "unavailable");
            return problem(503, "temporarily unavailable; sign a new request and send it again", null);
        }
    }

    static JsonNode body(String b) {
        try {
            JsonNode n = b == null || b.isEmpty() ? null : Jwk.JSON.readTree(b);
            if (n == null || !n.isObject()) throw new Refused(400, "a JSON object is required");
            return n;
        } catch (java.io.IOException e) {
            throw new Refused(400, "unreadable JSON");
        }
    }
}
