package dev.difme.offermate.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.offermate.agent.Problem;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * What every OfferMate endpoint shares: who is calling, strict JSON bodies, idempotent writes and one error shape
 * ({@code {"error": sentence, "problems": [...]}}, read by the app's api.ts).
 *
 * <p>Identity: the edge (ADR-035 pattern) strips any {@code X-Difme-Customer} a client sends and sets it from the
 * verified token's subject; the optional {@code X-Difme-Customer-Phone} likewise from the token's phone claim. This
 * service is reachable only through the edge and the mesh, so the header is the customer.
 */
final class Api {
    static final String CUSTOMER = "X-Difme-Customer";
    static final String PHONE = "X-Difme-Customer-Phone";
    static final String IDEMPOTENCY = "Idempotency-Key";
    private static final Pattern SUB = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}$");
    private static final Pattern MOBILE = Pattern.compile("^\\+91[6-9]\\d{9}$");
    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9-]{8,64}$");
    private static final Logger LOG = Logger.getLogger(Api.class);

    /** Bodies are exactly the contract: an unknown or mistyped member is refused, never ignored. */
    static final ObjectMapper STRICT = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);

    private Api() {}

    /** The caller, from the headers the edge sets. */
    public static final class Who {
        @HeaderParam(CUSTOMER) String customer;
        @HeaderParam(PHONE) String phone;
        @HeaderParam(IDEMPOTENCY) String key;

        String sub() {
            if (customer == null || !SUB.matcher(customer).matches()) throw new Problem(401, "Please sign in again.");
            return customer;
        }

        /** "+91 ••••••1234", or null when the edge sent no phone. */
        String phoneMasked() {
            if (phone == null || !MOBILE.matcher(phone).matches()) return null;
            return "+91 ••••••" + phone.substring(phone.length() - 4);
        }
    }

    static <T> T body(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) throw new Problem(400, "A JSON body is required.");
        try {
            T t = STRICT.readValue(raw, type);
            if (t == null) throw new Problem(400, "A JSON object is required.");
            return t;
        } catch (JsonProcessingException e) {
            throw new Problem(400, "The request body doesn't match the API.", List.of(e.getOriginalMessage()));
        }
    }

    /** A read: its answer, or the error shape. */
    static Response read(Supplier<Object> f) {
        try {
            return ok(200, f.get());
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    /**
     * A write: needs an Idempotency-Key. The first request with a key is carried out and its answer kept (except a
     * 5xx, after which the same key may be tried again); a repeat with the same body gets that answer, with another
     * body a 422.
     */
    /** The operation as stored (at most 80 ASCII characters): a path id that is long or not ASCII goes in by its digest. */
    static String opKey(String op) {
        if (op.length() <= 80 && op.chars().allMatch(ch -> ch >= 0x20 && ch < 0x7f)) return op;
        int colon = op.indexOf(':');
        String name = colon > 0 && colon <= 30 ? op.substring(0, colon) : "op";
        return name + ":#" + Jose.b64(Jose.sha256(op.getBytes(StandardCharsets.UTF_8)));
    }

    static Response write(Store store, LongSupplier clock, Who who, String op, String raw, int status, Supplier<Object> f) {
        String sub;
        try {
            sub = who.sub();
            if (who.key == null || !KEY.matcher(who.key).matches()) throw new Problem(400, "An Idempotency-Key header (8 to 64 letters, digits or '-') is required.");
        } catch (RuntimeException e) {
            return error(e);
        }
        String hash = Jose.b64(Jose.sha256((raw == null ? "" : raw).getBytes(StandardCharsets.UTF_8)));
        op = opKey(op);
        Optional<Store.Idem> seen = store.claim(sub, who.key, op, hash, clock.getAsLong());
        if (seen.isPresent()) {
            Store.Idem i = seen.get();
            if (!i.op().equals(op) || !i.bodyHash().equals(hash)) return error(new Problem(422, "That Idempotency-Key was used for another request."));
            if (i.status() == 0) return error(new Problem(409, "That request is still being carried out. Please wait a moment."));
            return Response.status(i.status()).type(MediaType.APPLICATION_JSON).entity(i.response()).build();
        }
        Response r;
        try {
            r = ok(status, f.get());
        } catch (RuntimeException e) {
            r = error(e);
        }
        if (r.getStatus() >= 500) store.release(sub, who.key);
        else store.answer(sub, who.key, r.getStatus(), r.hasEntity() ? (String) r.getEntity() : "");
        return r;
    }

    private static Response ok(int status, Object entity) {
        if (entity == null) return Response.status(status == 200 ? 204 : status).build();
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(json(entity)).build();
    }

    static Response error(RuntimeException e) {
        if (e instanceof Problem p) return problem(p.status, p.getMessage(), p.problems);
        if (e instanceof Ports.Unavailable u) {
            LOG.warnf("downstream unavailable: %s", u.getMessage());
            return problem(503, "Part of DIFME isn't answering right now. Please try again in a moment.", List.of());
        }
        if (e instanceof Ports.Refused r) {
            LOG.warnf("downstream refused: HTTP %d %s", r.status, r.reason());
            return problem(503, "Part of DIFME didn't accept the agent's request. Please try again in a moment.", List.of());
        }
        if (e instanceof dev.difme.offermate.store.Db.BadText) return problem(400, "That text holds a character we can't keep.", List.of());
        LOG.error("request failed", e);
        return problem(500, "Something went wrong on our side. Please try again.", List.of());
    }

    static Response problem(int status, String message, List<String> problems) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("error", message);
        if (!problems.isEmpty()) b.put("problems", problems);
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(json(b)).build();
    }

    static String json(Object o) {
        try {
            return Jose.JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
