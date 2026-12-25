package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * The outside parties an account opening asks (ADR-035): the authority that issues PANs, the phone network, and the
 * central KYC registry. DIFME has a simulator of them only ({@link Simulated}, services/scheme-sim cmd/kyc-sim); a bank
 * puts its own connections behind this port. No answer is an answer: a call that fails throws, and is asked again.
 */
public interface OutsideChecks {
    /** What the authority says of a PAN: ACTIVE, INACTIVE or NOT_FOUND, and whether the person's details are its own. */
    record Pan(String status, boolean nameMatches, boolean dateOfBirthMatches) {}

    /** Whether {@code text} came from the number's SIM (WAITING, RECEIVED, OTHER_NUMBER), which SIM the number has now and since when (0: long ago). */
    record Proof(String state, String sim, long simChangedAt) {}

    /** A registry entry: its reference, whose it is, whether it rests on a full check or on OTP e-KYC, and its version. */
    record Entry(String reference, String name, String dateOfBirth, String basis, int version) {}

    /** An entry of one of our customers that another institution changed. */
    record Update(String customer, String reference, int version) {}

    Pan pan(IdentityFile.Identity who, String name) throws IOException, InterruptedException;

    Proof proof(String mobile, String text) throws IOException, InterruptedException;

    /** The SIM the number has now. */
    String sim(String mobile) throws IOException, InterruptedException;

    /** The registry's entry for the person, read with their consent (its reference: the application); null for none. */
    Entry find(IdentityFile.Identity who, String name, String consent) throws IOException, InterruptedException;

    Entry download(String reference, String consent) throws IOException, InterruptedException;

    /** Files the customer's entry, or updates the one the person has. {@code full}: a full check; else the OTP e-KYC flag is set. */
    Entry file(IdentityFile.Identity who, String name, String customer, boolean full) throws IOException, InterruptedException;

    java.util.List<Update> updates() throws IOException, InterruptedException;

    void seen(Update u) throws IOException, InterruptedException;

    /** The simulated phone network only: the number's SIM sends {@code text}. */
    void send(String mobile, String text) throws IOException, InterruptedException;

    /** The simulator over HTTP. Its answers must say they are simulated: anything else at that address is refused. */
    final class Simulated implements OutsideChecks {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final String url;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        public Simulated(String url) { this.url = url; }

        private JsonNode call(String path, ObjectNode body) throws IOException, InterruptedException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(10)).header("content-type", "application/json");
            HttpResponse<String> r = http.send((body == null ? b.GET() : b.POST(HttpRequest.BodyPublishers.ofString(body.toString()))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) throw new IOException(path + ": HTTP " + r.statusCode());   // no bodies: they could name the person
            JsonNode v = JSON.readTree(r.body());
            if (!v.path("simulated").asBoolean()) throw new IOException(path + ": not an answer of the simulator");
            return v;
        }

        private static ObjectNode person(IdentityFile.Identity who, String name) {
            return JSON.createObjectNode().put("pan", who.pan()).put("dateOfBirth", who.dateOfBirth()).put("name", name);
        }

        /** A required text of an answer: one that lacks it is no answer. */
        private static String text(JsonNode v, String field) throws IOException {
            if (!v.path(field).isTextual()) throw new IOException("an answer without " + field);
            return v.path(field).asText();
        }

        @Override
        public Pan pan(IdentityFile.Identity who, String name) throws IOException, InterruptedException {
            JsonNode v = call("/pan/v1/checks", person(who, name));
            return new Pan(text(v, "status"), v.path("nameMatches").asBoolean(), v.path("dateOfBirthMatches").asBoolean());
        }

        @Override
        public Proof proof(String mobile, String text) throws IOException, InterruptedException {
            JsonNode v = call("/numbers/v1/proofs", JSON.createObjectNode().put("number", mobile).put("text", text));
            return new Proof(text(v, "state"), text(v, "sim"), v.path("simChangedAt").asLong());
        }

        @Override
        public String sim(String mobile) throws IOException, InterruptedException {
            return text(call("/numbers/v1/sims", JSON.createObjectNode().put("number", mobile)), "sim");
        }

        @Override
        public Entry find(IdentityFile.Identity who, String name, String consent) throws IOException, InterruptedException {
            JsonNode v = call("/registry/v1/searches", person(who, name));
            if (!v.path("found").isBoolean()) throw new IOException("a search without an answer");
            return v.path("found").asBoolean() ? download(text(v, "reference"), consent) : null;
        }

        @Override
        public Entry download(String reference, String consent) throws IOException, InterruptedException {
            JsonNode v = call("/registry/v1/downloads", JSON.createObjectNode().put("reference", reference).put("consent", consent));
            return new Entry(reference, text(v, "name"), text(v, "dateOfBirth"), text(v, "basis"), v.path("version").asInt());
        }

        @Override
        public Entry file(IdentityFile.Identity who, String name, String customer, boolean full) throws IOException, InterruptedException {
            String basis = full ? "FULL" : "OTP";
            JsonNode v = call("/registry/v1/records", person(who, name).put("customer", customer).put("basis", basis));
            return new Entry(text(v, "reference"), name, who.dateOfBirth(), basis, v.path("version").asInt());
        }

        @Override
        public java.util.List<Update> updates() throws IOException, InterruptedException {
            java.util.List<Update> out = new java.util.ArrayList<>();
            for (JsonNode u : call("/registry/v1/updates", null).path("updates")) out.add(new Update(text(u, "customer"), text(u, "reference"), u.path("version").asInt()));
            return out;
        }

        @Override
        public void seen(Update u) throws IOException, InterruptedException {
            call("/registry/v1/updates/seen", JSON.createObjectNode().put("customer", u.customer()).put("reference", u.reference()).put("version", u.version()));
        }

        @Override
        public void send(String mobile, String text) throws IOException, InterruptedException {
            call("/numbers/v1/messages", JSON.createObjectNode().put("number", mobile).put("text", text));
        }
    }
}
