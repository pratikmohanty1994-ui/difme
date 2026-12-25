package dev.difme.vc.api;

import dev.difme.vc.store.Db;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** Text the database can't hold is the caller's mistake: 400, where the default is a 500. */
public class BadTextMapper {
    @ServerExceptionMapper
    public Response badRequest(Db.BadText e) { return Problems.of(400, e.getMessage()); }
}
