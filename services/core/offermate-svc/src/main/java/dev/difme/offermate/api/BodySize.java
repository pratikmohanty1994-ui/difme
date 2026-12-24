package dev.difme.offermate.api;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;

/** Only an operator's catalogue or statement may be large (quarkus.http.limits.max-body-size); every other body is a small JSON document. */
public class BodySize {
    static final long OTHERS = 64L << 10;

    @ServerRequestFilter(preMatching = true)
    public Response check(ContainerRequestContext r) {
        String path = "/" + r.getUriInfo().getPath().replaceFirst("^/+", "");
        if (path.startsWith("/v1/operator/offermate/")) return null;
        String length = r.getHeaderString("Content-Length");
        boolean unknown = length == null && r.getHeaderString("Transfer-Encoding") != null;
        return unknown || (length != null && Long.parseLong(length) > OTHERS) ? Response.status(413).build() : null;
    }
}
