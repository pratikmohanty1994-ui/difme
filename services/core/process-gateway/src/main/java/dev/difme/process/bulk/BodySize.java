package dev.difme.process.bulk;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;

/** Only a bulk file may be large (quarkus.http.limits.max-body-size); everything else here is read into memory whole. */
public class BodySize {
    static final long OTHERS = 10L << 20;

    @ServerRequestFilter(preMatching = true)
    public Response check(ContainerRequestContext r) {
        String path = "/" + r.getUriInfo().getPath().replaceFirst("^/+", "");
        if ("/v1/bulk/files".equals(path)) return null;
        String length = r.getHeaderString("Content-Length");
        boolean unknown = length == null && r.getHeaderString("Transfer-Encoding") != null;
        return unknown || (length != null && Long.parseLong(length) > OTHERS) ? Response.status(413).build() : null;
    }
}
