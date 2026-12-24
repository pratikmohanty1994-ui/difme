package dev.difme.aa.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.core.Refused;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.store.Ids;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** The ports over HTTP inside the mesh (identity and encryption come from it). */
public final class Http {
    private static final int MAX = 64 * 1024;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();

    private record Reply(int status, JsonNode body) {}

    private Reply post(String url, JsonNode body, String... headers) {
        URI to = URI.create(url);
        HttpRequest rq = HttpRequest.newBuilder(to).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").header("Accept", "application/json")
                .headers(headers).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        try {
            HttpResponse<InputStream> r = client.send(rq, HttpResponse.BodyHandlers.ofInputStream());
            byte[] b;
            try (InputStream in = r.body()) { b = in.readNBytes(MAX + 1); }
            if (b.length > MAX) throw new Ports.Unavailable(to.getHost() + " answered with more than " + MAX + " bytes", null);
            if (r.statusCode() >= 500) throw new Ports.Unavailable(to.getHost() + " answered " + r.statusCode(), null);
            return new Reply(r.statusCode(), b.length == 0 ? Jwk.JSON.createObjectNode() : Jwk.JSON.readTree(b));
        } catch (java.io.IOException e) {
            throw new Ports.Unavailable(to.getHost() + " unreachable or unreadable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Ports.Unavailable("interrupted", e);
        }
    }

    public Ports.Surface surface(String base) {
        return (action, subject, digest, jwk, event, eat) -> {
            ObjectNode b = Jwk.JSON.createObjectNode().put("action", action).put("subject_id", subject).put("digest", digest);
            b.set("holder_jwk", jwk);
            b.putObject("surface_event").put("event_jws", event).put("device_eat", eat);
            Reply r = post(base + "/v1/surface/confirmations", b, "Idempotency-Key", Ids.uuid7());
            if (r.status() != 200) throw new Refused(403, "not confirmed: " + r.body().path("detail").asText(r.body().path("title").asText("HTTP " + r.status())));
            return r.body().path("holder_jkt").asText();
        };
    }

    /** MCP over streamable HTTP, JSON answers only: each call stands alone, so no session is kept. */
    public Ports.Tools tools() {
        return (url, id, tool, arguments) -> {
            ObjectNode b = Jwk.JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call");
            b.putObject("params").put("name", tool).set("arguments", arguments);
            Reply r = post(url, b, "MCP-Protocol-Version", "2025-06-18", "Idempotency-Key", id);
            JsonNode result = r.body().path("result");
            if (r.status() != 200 || !result.isObject()) {
                JsonNode e = r.body().path("error");
                return new Ports.Answer(true, e.isObject() ? e : Jwk.JSON.createObjectNode().put("status", r.status()));
            }
            return new Ports.Answer(result.path("isError").asBoolean(false), result);
        };
    }
}
