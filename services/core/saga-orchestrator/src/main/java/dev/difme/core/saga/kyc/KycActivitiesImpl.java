package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import dev.difme.core.saga.lending.FineractBook;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The KYC route's side effects (ADR-035):
 * <ul>
 *   <li>PAN, mobile number and central KYC registry: {@link OutsideChecks} (<b>simulated</b>), asked with what
 *       {@link IdentityFile} keeps in the core.</li>
 *   <li>The account in Fineract: client and savings account with external id {@code kyc-<application>}, approved and
 *       active; a freeze is Fineract's savings-account {@code block} command, a release {@code unblock}.</li>
 *   <li>The BankAccountVC: the deferred offer in vc-mandate-svc marked ready with the account's claims.</li>
 *   <li>kyc.stepup.v1: handed to the publisher (Kafka in the cluster, the log otherwise).</li>
 *   <li>The bank sign-in: linked to the account in Keycloak ({@link SignInLink}).</li>
 *   <li>The fraud screen: Tazama, through the same evaluation as a loan application (DIFME's mapping: Tazama has no
 *       account-opening message, so the opening goes in as a zero-value pain.001 from the applicant).</li>
 * </ul>
 */
public final class KycActivitiesImpl implements KycActivities {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH);
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(KycActivitiesImpl.class);

    private final FineractBook.Api fineract;
    private final IdentityFile identities;
    private final String vcUrl;
    private final String productName;
    private final Consumer<Map<String, Object>> publish;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private java.util.function.Function<KycApplication, String> screener = a -> "UNKNOWN";

    /** The fraud screen to use (UNKNOWN when none is configured). */
    public KycActivitiesImpl screenedBy(java.util.function.Function<KycApplication, String> s) {
        this.screener = s;
        return this;
    }

    @Override
    public String screen(KycApplication app) {
        String v = screener.apply(app);
        return v == null ? "UNKNOWN" : v;
    }

    public KycActivitiesImpl(FineractBook.Api fineract, String vcUrl, String productName, Consumer<Map<String, Object>> publish) {
        this.fineract = fineract;
        this.identities = new IdentityFile(fineract);
        this.vcUrl = vcUrl;
        this.productName = productName;
        this.publish = publish;
    }

    private OutsideChecks outside;

    /** The outside parties to ask; without them every check fails, and none is taken as passed. */
    public KycActivitiesImpl asking(OutsideChecks o) {
        this.outside = o;
        return this;
    }

    private interface Asked<T> { T of(OutsideChecks o) throws IOException, InterruptedException; }

    private <T> T ask(String what, Asked<T> q) {
        if (outside == null) throw new IllegalStateException(what + ": no outside party is configured");
        try {
            return q.of(outside);
        } catch (IOException e) {
            throw new IllegalStateException(what + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public NumberProof numberProof(String applicationId, String text) {
        OutsideChecks.Proof p = ask("number", o -> o.proof(identities.read(applicationId).mobile(), text));
        return new NumberProof(p.state(), p.sim(), p.simChangedAt());
    }

    @Override
    public String numberSim(String applicationId) {
        return ask("number", o -> o.sim(identities.read(applicationId).mobile()));
    }

    @Override
    public PanCheck panCheck(KycApplication app) {
        OutsideChecks.Pan p = ask("PAN", o -> o.pan(identities.read(app.applicationId()), app.verifiedName()));
        if (!java.util.Set.of("ACTIVE", "INACTIVE", "NOT_FOUND").contains(p.status())) throw new IllegalStateException("PAN: an unknown answer");
        return new PanCheck(p.status(), p.nameMatches(), p.dateOfBirthMatches());
    }

    /** What an entry says differently from what the customer showed. */
    static java.util.List<String> differs(OutsideChecks.Entry e, String name, String dateOfBirth) {
        java.util.List<String> d = new java.util.ArrayList<>();
        if (!KycPolicy.namesMatch(name, e.name())) d.add("name");
        if (!dateOfBirth.equals(e.dateOfBirth())) d.add("date of birth");
        return d;
    }

    @Override
    public Registry registryLookup(KycApplication app) {
        return ask("KYC registry", o -> {
            IdentityFile.Identity who = identities.read(app.applicationId());
            OutsideChecks.Entry e = o.find(who, app.verifiedName(), "kyc-" + app.applicationId());
            return e == null ? new Registry(false, false, java.util.List.of()) : new Registry(true, "OTP".equals(e.basis()), differs(e, app.verifiedName(), who.dateOfBirth()));
        });
    }

    @Override
    public void registryFile(KycApplication app, boolean fullKyc) {
        ask("KYC registry", o -> o.file(identities.read(app.applicationId()), app.verifiedName(), "kyc-" + app.applicationId(), fullKyc));
    }

    @Override
    public int registryUpdates() {
        return ask("KYC registry", o -> {
            int n = 0;
            for (OutsideChecks.Update u : o.updates()) {
                if (!u.customer().startsWith("kyc-")) continue;
                String id = u.customer().substring(4);
                JsonNode client = find("clients/external-id/" + u.customer());
                java.util.List<String> d;
                if (client == null) d = java.util.List.of();   // no customer of this core any more
                else {
                    // the core holds the name the customer applied under, which matched the verified one
                    d = differs(o.download(u.reference(), u.customer()), client.path("lastname").asText(), identities.read(id).dateOfBirth());
                    Map<String, Object> e = new java.util.LinkedHashMap<>();
                    e.put("application_id", id);
                    e.put("step", "ckycr_update");
                    e.put("outcome", d.isEmpty() ? "completed" : "requested");   // requested: a person compares the two
                    if (!d.isEmpty()) e.put("reason", "another institution changed the registry's " + String.join(" and ", d));
                    e.put("ckycr", "found");
                    e.put("at", java.time.Instant.now().toString());
                    publish.accept(e);
                }
                o.seen(u);   // last: told again the next day if the event was not published
                n++;
            }
            return n;
        });
    }

    @Override
    public void forgetIdentity(String applicationId) {
        ask("identity file", o -> {
            identities.erase(applicationId);
            return null;
        });
    }

    @Override
    public String ckycrLookup(String customerRef) {
        byte[] h = sha256(customerRef);
        return (h[0] & 0xff) % 3 == 0 ? "" : "CKYC-SIM-" + HexFormat.of().formatHex(h, 0, 5).toUpperCase(Locale.ROOT);
    }

    /** A UUIDv7-shaped key derived from the application, so a retried check is answered from vc-mandate-svc's record. */
    static String idempotencyKey(String applicationId) {
        byte[] h = sha256("kyc-mandate:" + applicationId);
        h[6] = (byte) ((h[6] & 0x0f) | 0x70);
        h[8] = (byte) ((h[8] & 0x3f) | 0x80);
        String x = HexFormat.of().formatHex(h, 0, 16);
        return x.substring(0, 8) + "-" + x.substring(8, 12) + "-" + x.substring(12, 16) + "-" + x.substring(16, 20) + "-" + x.substring(20, 32);
    }

    /** The payload of a compact JWS (not verified here: vc-mandate-svc verifies it), or null when it is not one. */
    static JsonNode payload(String jws) {
        String[] parts = jws == null ? new String[0] : jws.split("\\.");
        if (parts.length != 3) return null;
        try {
            return JSON.readTree(java.util.Base64.getUrlDecoder().decode(parts[1]));
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public KycActivities.MandateDecision checkMandate(KycApplication app) {
        JsonNode closed = payload(app.closedMandate());
        if (closed == null) return new KycActivities.MandateDecision(false, java.util.List.of("malformed"));
        // a closed mandate prepared for another application is not spent on this one
        if (!app.applicationId().equals(closed.path("action").path("application_id").asText()))
            return new KycActivities.MandateDecision(false, java.util.List.of("other_application"));
        if (!app.openMandateId().matches("[0-9a-f-]{36}")) return new KycActivities.MandateDecision(false, java.util.List.of("other_mandate"));
        try {
            String body = JSON.writeValueAsString(Map.of("jws", app.closedMandate()));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/mandates/" + app.openMandateId() + "/closed"))
                    .timeout(Duration.ofSeconds(10)).header("content-type", "application/json")
                    .header("Idempotency-Key", idempotencyKey(app.applicationId()))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 404) return new KycActivities.MandateDecision(false, java.util.List.of("no_mandate"));
            if (r.statusCode() != 200 && r.statusCode() != 422) throw new IllegalStateException("mandate check: HTTP " + r.statusCode() + " " + r.body());
            JsonNode c = JSON.readTree(r.body());
            java.util.List<String> reasons = new java.util.ArrayList<>();
            c.path("reasons").forEach(x -> reasons.add(x.asText()));
            boolean allowed = r.statusCode() == 200 && c.path("allowed").asBoolean();
            if (!allowed && reasons.isEmpty()) reasons.add("refused");
            return new KycActivities.MandateDecision(allowed, reasons);
        } catch (IOException e) {
            throw new IllegalStateException("mandate check: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String openAccount(KycApplication app, boolean capped) {
        String ext = "kyc-" + app.applicationId();
        try {
            JsonNode a = find("savingsaccounts/external-id/" + ext);
            if (a != null) return a.path("id").asText();
            JsonNode client = find("clients/external-id/" + ext);
            long clientId;
            if (client != null) {
                clientId = client.path("id").asLong();   // made with the applicant's identity file, pending until now
                if (!client.path("active").asBoolean()) fineract.call("POST", "clients/" + clientId + "?command=activate", dated().put("activationDate", today()));
            } else {
                ObjectNode c = dated().put("officeId", 1).put("legalFormId", 1).put("externalId", ext).put("active", true)
                        .put("activationDate", today()).put("submittedOnDate", today()).put("firstname", "DIFME")
                        .put("lastname", app.holderName() == null || app.holderName().isBlank() ? "Customer" : app.holderName());
                clientId = fineract.call("POST", "clients", c).path("clientId").asLong();
            }
            // the product: the one an agent's allowed closed mandate names (checked before this runs), else the one the
            // customer chose; both from the pack's catalogue. Without either, the default product.
            JsonNode closed = app.openMandateId() == null ? null : payload(app.closedMandate());
            String code = closed != null ? closed.path("action").path("product_code").asText() : app.productCode();
            Catalogue.Product chosen = code == null ? null : Catalogue.get().product(code);
            if (code != null && chosen == null) throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure("unknown product " + code, "open-account");
            long productId = chosen == null ? product(productName, "KYC", 0) : product(chosen.fineractProduct(), shortName(chosen.code()), chosen.interestBps());
            ObjectNode s = dated().put("clientId", clientId).put("productId", productId).put("externalId", ext).put("submittedOnDate", today());
            long id = fineract.call("POST", "savingsaccounts", s).path("savingsId").asLong();
            fineract.call("POST", "savingsaccounts/" + id + "?command=approve", dated().put("approvedOnDate", today()));
            fineract.call("POST", "savingsaccounts/" + id + "?command=activate", dated().put("activatedOnDate", today()));
            return Long.toString(id);
        } catch (IOException e) {
            throw new IllegalStateException("open account: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void freeze(String accountId, String reason) {
        command(accountId, "block", reason);
    }

    @Override
    public void release(String accountId) {
        command(accountId, "unblock", null);
    }

    @Override
    public Ledger ledger(String accountId) {
        String fy = KycPolicy.financialYear(System.currentTimeMillis());
        LocalDate from = LocalDate.of(Integer.parseInt(fy.substring(0, 4)), 4, 1);
        try {
            JsonNode a = fineract.call("GET", "savingsaccounts/" + accountId + "?associations=transactions", null);
            if (!a.path("summary").path("accountBalance").isNumber()) throw new IllegalStateException("ledger: no balance in the core's answer");
            java.math.BigDecimal in = java.math.BigDecimal.ZERO;
            for (JsonNode t : a.path("transactions")) {   // every credit counts, interest as well
                JsonNode type = t.path("transactionType"), d = t.path("date");
                if (t.path("reversed").asBoolean() || !type.path("deposit").asBoolean() && !type.path("interestPosting").asBoolean()) continue;
                if (!LocalDate.of(d.path(0).asInt(), d.path(1).asInt(), d.path(2).asInt()).isBefore(from)) in = in.add(t.path("amount").decimalValue());
            }
            return new Ledger(minor(a.path("summary").path("accountBalance").decimalValue()), minor(in), fy);
        } catch (IOException e) {
            throw new IllegalStateException("ledger: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static long minor(java.math.BigDecimal rupees) {
        return rupees.movePointRight(2).setScale(0, java.math.RoundingMode.CEILING).longValueExact();
    }

    @Override
    public boolean close(String accountId, String reason) {
        try {
            JsonNode a = fineract.call("GET", "savingsaccounts/" + accountId, null);
            if (a.path("status").path("closed").asBoolean()) return true;
            if (!a.path("summary").path("accountBalance").isNumber()) throw new IllegalStateException("close: no balance in the core's answer");
            if (a.path("summary").path("accountBalance").decimalValue().signum() != 0) {
                command(accountId, "block", reason);
                return false;
            }
            command(accountId, "unblock", null);                        // a blocked account takes no command but this one
            try {
                fineract.call("POST", "savingsaccounts/" + accountId + "?command=close", dated().put("closedOnDate", today()).put("note", reason));
                return true;
            } catch (IOException e) {
                command(accountId, "block", reason);                    // not usable while the closing is retried
                throw e;
            }
        } catch (IOException e) {
            throw new IllegalStateException("close: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean blocked(String accountId) {
        try {
            JsonNode b = fineract.call("GET", "savingsaccounts/" + accountId, null).path("subStatus").path("block");
            if (!b.isBoolean()) throw new IllegalStateException("the core doesn't say whether account " + accountId + " is blocked");
            return b.asBoolean();
        } catch (IOException e) {
            throw new IllegalStateException("account state: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void command(String accountId, String cmd, String reason) {
        try {
            ObjectNode b = JSON.createObjectNode();
            if (reason != null) b.put("reasonForBlock", reason);
            fineract.call("POST", "savingsaccounts/" + accountId + "?command=" + cmd, b);
        } catch (IOException e) {
            // Blocking a blocked account (or unblocking an open one) is refused with 403, and so is a command this user may not
            // give: only the account itself says whether it is in that state already.
            if (!e.getMessage().contains("HTTP 403") || blocked(accountId) != "block".equals(cmd))
                throw new IllegalStateException(cmd + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void credentialReady(String offerId, Map<String, Object> claims) {
        try {
            String body = JSON.writeValueAsString(Map.of("claims", claims));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(vcUrl + "/v1/issuer/offers/" + offerId + "/ready"))
                    .timeout(Duration.ofSeconds(10)).header("content-type", "application/json").header("Idempotency-Key", "kyc-ready-" + offerId)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 204) throw new IllegalStateException("offer ready: HTTP " + r.statusCode() + " " + r.body());
        } catch (IOException e) {
            throw new IllegalStateException("offer ready: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private SignInLink signIn;

    /** Links applicants' bank sign-ins through Keycloak (null: not configured, and a requested link fails). */
    public KycActivitiesImpl linkingSignInWith(SignInLink s) {
        this.signIn = s;
        return this;
    }

    @Override
    public void linkSignIn(String loginSubject, String accountName) {
        if (signIn == null) throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure("sign-in linking is not configured", "sign-in-link");
        try {
            signIn.link(loginSubject, accountName);
        } catch (SignInLink.Refused e) {
            throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(e.getMessage(), "sign-in-link");
        }
    }

    @Override
    public void stepUp(Map<String, Object> event) {
        publish.accept(event);
    }

    /** Fineract's 4-character product short name for a catalogue code (stable, unlikely to collide). */
    static String shortName(String code) {
        return "P" + HexFormat.of().formatHex(sha256(code), 0, 2).substring(0, 3).toUpperCase(Locale.ROOT);
    }

    /** The savings product by name, created on first use with the given annual rate (basis points; a rate, not money). */
    private long product(String name, String shortName, long interestBps) throws IOException, InterruptedException {
        JsonNode all = fineract.call("GET", "savingsproducts", null);
        for (JsonNode p : all) if (name.equals(p.path("name").asText())) return p.path("id").asLong();
        ObjectNode p = JSON.createObjectNode().put("name", name).put("shortName", shortName).put("currencyCode", "INR")
                .put("digitsAfterDecimal", 2).put("inMultiplesOf", 0).put("nominalAnnualInterestRate", java.math.BigDecimal.valueOf(interestBps, 2))
                .put("interestCompoundingPeriodType", 1).put("interestPostingPeriodType", 4).put("interestCalculationType", 1)
                .put("interestCalculationDaysInYearType", 365).put("accountingRule", 1).put("locale", "en");
        return fineract.call("POST", "savingsproducts", p).path("resourceId").asLong();
    }

    /** A GET that answers null on 404. */
    private JsonNode find(String path) throws IOException, InterruptedException {
        try {
            return fineract.call("GET", path, null);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("HTTP 404")) return null;
            throw e;
        }
    }

    private static ObjectNode dated() {
        return JSON.createObjectNode().put("dateFormat", "dd MMMM yyyy").put("locale", "en");
    }

    private static String today() {
        return LocalDate.now(KycPolicy.ZONE).format(D);
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The default publisher: one JSON line in the log (the cluster wires Kafka). */
    public static void log(Map<String, Object> event) {
        try {
            LOG.info("kyc.stepup.v1 " + JSON.writeValueAsString(event));
        } catch (IOException e) {
            LOG.warn("kyc.stepup.v1 not serialisable: " + e.getMessage());
        }
    }
}
