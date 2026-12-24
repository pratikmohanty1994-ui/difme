package dev.difme.process.bulk;

import dev.difme.core.common.Caller;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Bulk payment files (ADR-011): one person uploads, another releases. */
@Path("/v1/bulk/files")
@RunOnVirtualThread
public class BulkResource {
    public record Decision(String decision) {}

    @Inject BulkFiles files;

    @GET
    public List<BulkFiles.View> list(@HeaderParam("Authorization") String auth) throws Exception {
        staff(auth);
        return files.recent();
    }

    @GET @Path("/{id}")
    public BulkFiles.View one(@HeaderParam("Authorization") String auth, @PathParam("id") UUID id) throws Exception {
        staff(auth);
        return files.one(id).orElseThrow(NotFoundException::new);
    }

    @POST @Consumes("application/octet-stream")
    public Response upload(@HeaderParam("Authorization") String auth, @QueryParam("name") String name, @QueryParam("format") String format, InputStream body) throws Exception {
        String user = staff(auth);
        if (name == null || name.isBlank() || name.length() > 200) return problem(422, "name is required, at most 200 characters");
        if (format == null || !Set.of("csv", "json", "xlsx").contains(format)) return problem(422, "format must be csv, json or xlsx");
        java.nio.file.Path tmp = Files.createTempFile("bulk", ".in");   // the store wants the length and a digest first
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long size;
            try (var in = new DigestInputStream(body, sha); var out = Files.newOutputStream(tmp)) { size = in.transferTo(out); }
            if (size == 0) return problem(422, "the file is empty");
            Optional<BulkFiles.View> added = files.add(tmp, size, HexFormat.of().formatHex(sha.digest()), name.strip(), format, user);
            return added.map(v -> Response.status(201).entity(v).build()).orElseGet(() -> problem(409, "this file was uploaded before"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @POST @Path("/{id}/decision")
    public Response decide(@HeaderParam("Authorization") String auth, @PathParam("id") UUID id, Decision d) throws Exception {
        String user = staff(auth);
        BulkFiles.View f = files.one(id).orElseThrow(NotFoundException::new);
        String what = d == null ? null : d.decision();
        boolean done;
        if ("RELEASE".equals(what)) {
            if (user.equals(f.uploadedBy())) return problem(403, "a second person must release this file");
            done = files.release(id, user);
        } else if ("DISCARD".equals(what)) {
            done = files.discard(id, user);
        } else {
            return problem(422, "decision must be RELEASE or DISCARD");
        }
        return done ? Response.ok(files.one(id).orElseThrow(NotFoundException::new)).build() : problem(409, "the file is " + f.status().toLowerCase() + (f.valid() != null && f.valid() == 0 ? " and has no valid record" : ""));
    }

    @GET @Path("/{id}/errors")
    public Response errors(@HeaderParam("Authorization") String auth, @PathParam("id") UUID id) throws Exception {
        staff(auth);
        BulkFiles.View f = files.one(id).orElseThrow(NotFoundException::new);
        if (f.rejected() == null) return problem(409, "the file is not validated yet");
        return Response.ok(files.errors(id)).type("text/csv; charset=utf-8").header("Content-Disposition", "attachment; filename=\"errors-" + id + ".csv\"").build();
    }

    /** A person of the settlements or operations team: money moves on their word, so not an agent acting for one. */
    private static String staff(String auth) {
        Caller c = Caller.from(auth);
        c.require("settlements", "ops");
        if (c.delegated()) throw new ForbiddenException("a person must do this");
        return c.user();
    }

    private static Response problem(int status, String detail) {
        return Response.status(status).type("application/problem+json").entity(Map.of("type", "about:blank", "status", status, "detail", detail)).build();
    }
}
