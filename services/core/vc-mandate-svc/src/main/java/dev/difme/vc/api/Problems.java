package dev.difme.vc.api;

import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.Map;

/** RFC 9457 problem responses. */
public final class Problems {
    private Problems() {}

    public static final String TYPE = "application/problem+json";

    public static Response of(int status, String title) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "about:blank");
        p.put("title", title);
        p.put("status", status);
        return Response.status(status).type(TYPE).entity(dev.difme.vc.mandate.Mandates.json(p)).build();
    }
}
