package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Links a KYC'd customer's bank sign-in to their account (ADR-035/039), through Keycloak's admin REST API as client
 * {@code kyc-onboarding}. The sign-in's {@code difme_account} attribute (declared admin-only in the realm's user profile,
 * so a customer cannot change it) becomes the account's name, and the user joins group {@code customers}. The edge
 * copies that attribute, as the token's {@code difme_account} claim, into {@code X-Difme-Account}; the accounts facade
 * and mf-sim trust only that.
 *
 * <p>Keycloak's realm-management role {@code manage-users} can change any user, so this code limits itself: it refuses a
 * user who belongs to any group other than {@code customers} (staff are never linked) and a user already linked to a
 * different account (one sign-in, one customer). Linking again to the same account is a no-op.
 */
public final class SignInLink {
    /** A refusal that retrying cannot change. */
    public static final class Refused extends RuntimeException { Refused(String m) { super(m); } }

    static final String ATTRIBUTE = "difme_account", GROUP = "customers";
    static final Pattern SUBJECT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI admin;          // .../admin/realms/{realm}/
    private final URI token;
    private final String clientId, clientSecret;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** {@code base} is Keycloak's root (e.g. http://keycloak.security.svc:8080). */
    public SignInLink(String base, String realm, String clientId, String clientSecret) {
        String b = base.endsWith("/") ? base : base + "/";
        this.admin = URI.create(b + "admin/realms/" + realm + "/");
        this.token = URI.create(b + "realms/" + realm + "/protocol/openid-connect/token");
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    public void link(String subject, String accountName) {
        if (subject == null || !SUBJECT.matcher(subject).matches()) throw new Refused("not a sign-in id");
        if (accountName == null || !accountName.matches("[A-Za-z0-9._-]{1,64}")) throw new Refused("not an account name");
        String auth = "Bearer " + accessToken();
        JsonNode user = get(auth, "users/" + subject);
        if (user == null) throw new Refused("no such sign-in");
        JsonNode groups = get(auth, "users/" + subject + "/groups");
        boolean member = false;
        if (groups != null) for (JsonNode g : groups) {
            if (GROUP.equals(g.path("name").asText())) member = true;
            else throw new Refused("a staff sign-in is never linked to a customer account");
        }
        JsonNode have = user.path("attributes").path(ATTRIBUTE);
        String current = have.isArray() && have.size() > 0 ? have.get(0).asText() : null;
        if (current != null && !current.equals(accountName)) throw new Refused("this sign-in is already linked to another account");
        if (current == null) {
            ObjectNode rep = (ObjectNode) user.deepCopy();
            ObjectNode attrs = rep.has("attributes") && rep.get("attributes").isObject() ? (ObjectNode) rep.get("attributes") : rep.putObject("attributes");
            ArrayNode v = attrs.putArray(ATTRIBUTE);
            v.add(accountName);
            send(auth, "PUT", "users/" + subject, rep);
        }
        if (!member) {
            JsonNode found = get(auth, "groups?exact=true&search=" + URLEncoder.encode(GROUP, StandardCharsets.UTF_8));
            String gid = null;
            if (found != null) for (JsonNode g : found) if (GROUP.equals(g.path("name").asText())) gid = g.path("id").asText();
            if (gid == null) throw new IllegalStateException("group " + GROUP + " missing in the realm");
            send(auth, "PUT", "users/" + subject + "/groups/" + gid, null);
        }
    }

    private String accessToken() {
        String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        HttpResponse<String> r = exchange(HttpRequest.newBuilder(token).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build());
        if (r.statusCode() != 200) throw new IllegalStateException("identity provider refused the login: HTTP " + r.statusCode());
        try {
            return JSON.readTree(r.body()).path("access_token").asText();
        } catch (IOException e) {
            throw new IllegalStateException("identity provider answered without a token");
        }
    }

    private JsonNode get(String auth, String path) {
        HttpResponse<String> r = exchange(HttpRequest.newBuilder(admin.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", auth).header("Accept", "application/json").GET().build());
        if (r.statusCode() == 404) return null;
        if (r.statusCode() != 200) throw new IllegalStateException("identity provider: HTTP " + r.statusCode() + " on " + path.replaceAll("[0-9a-f-]{36}", "{id}"));
        try {
            return JSON.readTree(r.body());
        } catch (IOException e) {
            throw new IllegalStateException("identity provider answered with a body that is not JSON");
        }
    }

    private void send(String auth, String method, String path, JsonNode body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(admin.resolve(path)).timeout(Duration.ofSeconds(10)).header("Authorization", auth);
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                : b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        HttpResponse<String> r = exchange(b.build());
        if (r.statusCode() == 400) throw new Refused("identity provider refused the change: " + r.body().replaceAll("[\\r\\n]", " ").substring(0, Math.min(200, r.body().length())));
        if (r.statusCode() / 100 != 2) throw new IllegalStateException("identity provider: HTTP " + r.statusCode() + " on " + method + " " + path.replaceAll("[0-9a-f-]{36}", "{id}"));
    }

    private HttpResponse<String> exchange(HttpRequest r) {
        try {
            return http.send(r, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("identity provider unreachable: " + e.getMessage(), e);   // retried
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
