package dev.difme.exchange.svc;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.CharConversionException;
import java.util.Map;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** A JSON body in no encoding JSON allows (RFC 8259: UTF-8) is the caller's mistake: 400, where the default is a 500. */
public class UndecodableBody {
    @ServerExceptionMapper
    public Response badRequest(CharConversionException e) {
        return Response.status(400).type(MediaType.APPLICATION_JSON).entity(Map.of("error", "the body is not UTF-8 JSON")).build();
    }
}
