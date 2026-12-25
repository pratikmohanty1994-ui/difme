package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.core.common.process.KycApplication;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A customer's own account application from the bank app (ADR-035 §1, the Form.io application). Two steps:
 * <ol>
 *   <li>{@link #presentation}: an OpenID4VP request (purpose {@code account_opening}) at vc-mandate-svc. The wallet
 *       answers it with the customer's Aadhaar VC claims; the verifier sends the wallet on to an https redirect carrying a
 *       response code, which only the customer's own app sees.</li>
 *   <li>{@link #submit}: the form plus that request id and response code. The verified claims are collected once: the
 *       verified name is the {@code ResidentName} claim and the customer reference is the verifier's salted subject
 *       digest, never anything the form says. The sign-in is the edge's {@code X-Difme-Investor} (the token subject).
 *       Then the KYC workflow starts with the product the customer chose from the catalogue.</li>
 * </ol>
 * The PAN, the date of birth and the mobile number the form asks for go into the bank's core ({@link IdentityFile}) and
 * nowhere else; the workflow has them checked by their application id.
 * The form is checked field by field: unknown fields are refused (nothing extra is collected) and no value may look like
 * an Aadhaar number.
 */
public final class CustomerApplications {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    /** The routes a customer may choose themselves; the extra-checks route (NON_F2F_EDD) is started by bank staff. */
    static final Set<String> PATHS = Set.of("CAPPED_OTP_EKYC", "FULL_KYC_VCIP");
    static final Set<String> FIELDS = Set.of("holderName", "productCode", "path", "taxResidentIndiaOnly", "acceptTerms", "acceptCharges", "consentKyc", "otpDeclaration", "submit",
            "pan", "dateOfBirth", "mobile");

    /** A refusal with its HTTP status. */
    public static final class Refused extends RuntimeException {
        public final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** Starts the KYC workflow: true when started, false when it already ran for this application. */
    public interface Starter {
        boolean start(KycApplication app);
    }

    private final String vcUrl;
    private final String redirectUri;
    private final IdentityFile identities;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public CustomerApplications(String vcUrl, String redirectUri, IdentityFile identities) {
        this.vcUrl = vcUrl;
        this.redirectUri = redirectUri;
        this.identities = identities;
    }

    static void subject(String subject) {
        if (subject == null || !subject.matches(UUID)) throw new Refused(401, "sign in first");
    }

    /** A UUIDv7-shaped key from a seed: the same customer retrying gets the same answer from vc-mandate-svc. */
    static String key(String seed) {
        byte[] h;
        try {
            h = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        h[6] = (byte) ((h[6] & 0x0f) | 0x70);
        h[8] = (byte) ((h[8] & 0x3f) | 0x80);
        String x = HexFormat.of().formatHex(h, 0, 16);
        return x.substring(0, 8) + "-" + x.substring(8, 12) + "-" + x.substring(12, 16) + "-" + x.substring(16, 20) + "-" + x.substring(20, 32);
    }

    /** Step 1: the OpenID4VP request the wallet answers (request id, openid4vp:// link, expiry). */
    public JsonNode presentation(String subject, String clientKey) {
        subject(subject);
        if (clientKey == null || !clientKey.matches("[A-Za-z0-9_:-]{8,128}")) throw new Refused(400, "Idempotency-Key required");
        try {
            String body = JSON.writeValueAsString(Map.of("purpose", "account_opening", "redirect_uri", redirectUri));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/oid4vp/requests")).timeout(Duration.ofSeconds(10))
                    .header("content-type", "application/json").header("Idempotency-Key", key("kyc-customer:" + subject + ":" + clientKey))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 201 && r.statusCode() != 200) throw new Refused(503, "the verifier did not take the request (HTTP " + r.statusCode() + ")");
            JsonNode c = JSON.readTree(r.body());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("requestId", c.path("request_id").asText());
            out.put("authorizationRequest", c.path("authorization_request").asText());
            out.put("expiresAt", c.path("expires_at").asLong());
            return JSON.valueToTree(out);
        } catch (IOException e) {
            throw new Refused(503, "the verifier is not reachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "interrupted");
        }
    }

    /** The form, checked: returns the customer's choices. */
    record Form(String holderName, String productCode, String path, boolean otpDeclaration, IdentityFile.Identity identity) {}

    static Form form(JsonNode f) {
        if (f == null || !f.isObject()) throw new Refused(400, "form: an object");
        for (var it = f.fieldNames(); it.hasNext(); ) {
            String n = it.next();
            if (!FIELDS.contains(n)) throw new Refused(400, "form: unexpected field " + n);
        }
        f.forEach(v -> {
            if (v.isTextual() && v.asText().replaceAll("[\\s-]", "").matches(".*\\d{12}.*")) throw new Refused(400, "form: a value looks like an Aadhaar number; refused");
        });
        String name = f.path("holderName").asText("").trim();
        if (name.isEmpty() || name.length() > 80 || name.matches(".*\\d.*")) throw new Refused(400, "holderName: required, up to 80 characters, no digits");
        String code = f.path("productCode").asText("");
        if (Catalogue.get().product(code) == null) throw new Refused(400, "productCode: not a product of this bank");
        String path = f.path("path").asText("");
        if (!PATHS.contains(path)) throw new Refused(400, "path: one of " + PATHS);
        for (String c : new String[] {"acceptTerms", "acceptCharges", "consentKyc"})
            if (!f.path(c).asBoolean(false)) throw new Refused(400, c + ": required");
        boolean otp = f.path("otpDeclaration").asBoolean(false);
        if ("CAPPED_OTP_EKYC".equals(path) && !otp) throw new Refused(400, "otpDeclaration: required for OTP e-KYC");
        // FATCA/CRS self-declaration: tax residency outside India is handled at a branch (simulated: not modelled here)
        if (!f.path("taxResidentIndiaOnly").asBoolean(false)) throw new Refused(422, "tax residency outside India: please apply at a branch");
        try {
            return new Form(name, code, path, otp, IdentityFile.checked(f.path("pan").asText(""), f.path("dateOfBirth").asText(""), f.path("mobile").asText("")));
        } catch (IllegalArgumentException e) {
            throw new Refused(400, e.getMessage());
        }
    }

    /** What the eSign service answered: signed, sent (its provider has not finished) or failed, with the provider's code. */
    public record Signature(String state, String txnId, String error) {}

    /** The eSign service's reference for an application's documents: always the same for one application. */
    static String signReference(String applicationId) { return key("kyc-esign:" + applicationId); }

    /**
     * Has the documents signed (ADR-034 §4): {@code surfaceEvent} is the customer's own confirmation on their phone over
     * exactly {@code document}; vc-mandate-svc checks it and asks the eSign provider.
     */
    public Signature sign(String applicationId, String document, JsonNode holderJwk, JsonNode surfaceEvent) {
        if (holderJwk == null || !holderJwk.isObject() || surfaceEvent == null || !surfaceEvent.path("event_jws").isTextual() || !surfaceEvent.path("device_eat").isTextual())
            throw new Refused(400, "holderJwk and surfaceEvent (event_jws, device_eat): the confirmation from the customer's phone");
        ObjectNode b = JSON.createObjectNode().put("reference", signReference(applicationId)).put("document", document);
        b.set("holder_jwk", holderJwk);
        b.set("surface_event", surfaceEvent);
        String seed = "kyc-esign:" + applicationId + ":" + surfaceEvent.path("event_jws").asText();
        return signature(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/esign/documents")).header("content-type", "application/json")
                .header("Idempotency-Key", key(seed)).POST(HttpRequest.BodyPublishers.ofString(b.toString())));
    }

    /** The state of a signature its provider had not finished. */
    public Signature signature(String applicationId, String txnId) {
        if (txnId == null || !txnId.matches(UUID)) throw new Refused(400, "txnId: from the first answer");
        return signature(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/esign/documents/" + signReference(applicationId) + "/" + txnId)).GET());
    }

    private Signature signature(HttpRequest.Builder request) {
        try {
            HttpResponse<String> r = http.send(request.timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
            switch (r.statusCode()) {
                case 200, 202 -> { }
                case 400, 403 -> throw new Refused(403, "the signature was not accepted: the confirmation must come from your own phone, for these documents, now");
                case 404 -> throw new Refused(404, "no such signature");
                default -> throw new Refused(503, "the eSign service answered HTTP " + r.statusCode());
            }
            JsonNode v = JSON.readTree(r.body());
            return new Signature(v.path("state").asText(), v.path("txn_id").asText(), v.path("error_code").asText(""));
        } catch (IOException e) {
            throw new Refused(503, "the eSign service is not reachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "interrupted");
        }
    }

    /** Step 2: collect the verified claims once and start the KYC workflow. Returns the application id. */
    public String submit(String subject, String requestId, String responseCode, JsonNode formData, Starter starter) {
        subject(subject);
        if (requestId == null || !requestId.matches(UUID)) throw new Refused(400, "requestId: the presentation request id");
        if (responseCode == null || !responseCode.matches("[A-Za-z0-9_-]{16,128}")) throw new Refused(400, "responseCode: from the wallet's redirect");
        Form form = form(formData);
        try {
            identities.has("c-" + requestId);   // the presentation is used up below: not while the core can't keep the file
        } catch (IllegalStateException e) {
            throw new Refused(503, "the bank's core is not reachable; try again");
        }
        JsonNode r;
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/oid4vp/requests/" + requestId + "?response_code="
                    + URLEncoder.encode(responseCode, StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            switch (res.statusCode()) {
                case 200 -> r = JSON.readTree(res.body());
                case 403 -> throw new Refused(403, "the response code does not match the presentation");
                case 404 -> throw new Refused(404, "no such presentation");
                case 410 -> throw new Refused(409, "this presentation was already used for an application");
                default -> throw new Refused(503, "the verifier answered HTTP " + res.statusCode());
            }
        } catch (IOException e) {
            throw new Refused(503, "the verifier is not reachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused(503, "interrupted");
        }
        if (!"verified".equals(r.path("status").asText())) throw new Refused(422, "the presentation is " + r.path("status").asText("not verified"));
        if (!"account_opening".equals(r.path("purpose").asText())) throw new Refused(422, "the presentation was for another purpose");
        JsonNode result = r.path("result");
        if (!result.path("verified").asBoolean(false)) throw new Refused(422, "the presentation was not verified");
        String verifiedName = result.path("claims").path("ResidentName").asText("");
        String ref = result.path("subject_digest").asText("");
        if (verifiedName.isBlank()) throw new Refused(422, "the presentation did not disclose the resident's name");
        String applicationId = "c-" + requestId;
        KycApplication app = new KycApplication(applicationId, ref, form.path(), false, "kyc-" + applicationId, null, form.holderName(),
                verifiedName, subject, null, null, form.productCode(), form.otpDeclaration());
        try {
            KycPolicy.checkRef(ref);
        } catch (IllegalArgumentException e) {
            throw new Refused(503, "the verifier's subject digest is not usable");
        }
        try {
            if (!identities.keep(applicationId, form.holderName(), form.identity())) throw new Refused(409, "this application was made with other details");
        } catch (IllegalStateException e) {
            throw new Refused(503, "the bank's core did not keep the application; share your identity again");
        }
        starter.start(app);
        return applicationId;
    }
}
