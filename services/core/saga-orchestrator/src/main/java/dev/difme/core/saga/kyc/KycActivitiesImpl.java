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
 *   <li>CKYCR — <b>simulated</b>: the registry's API is not public, so a lookup answers deterministically from the
 *       customer digest (about two in three are "found").</li>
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
        this.vcUrl = vcUrl;
        this.productName = productName;
        this.publish = publish;
    }

    @Override
    public String ckycrLookup(String customerRef) {
        byte[] h = sha256(customerRef);
        return (h[0] & 0xff) % 3 == 0 ? "" : "CKYC-SIM-" + HexFormat.of().formatHex(h, 0, 5).toUpperCase(Locale.ROOT);
    }

    @Override
    public String openAccount(KycApplication app, boolean capped) {
        String ext = "kyc-" + app.applicationId();
        try {
            JsonNode a = find("savingsaccounts/external-id/" + ext);
            if (a != null) return a.path("id").asText();
            JsonNode client = find("clients/external-id/" + ext);
            long clientId;
            if (client != null) clientId = client.path("id").asLong();
            else {
                ObjectNode c = dated().put("officeId", 1).put("legalFormId", 1).put("externalId", ext).put("active", true)
                        .put("activationDate", today()).put("submittedOnDate", today()).put("firstname", "DIFME")
                        .put("lastname", app.holderName() == null || app.holderName().isBlank() ? "Customer" : app.holderName());
                clientId = fineract.call("POST", "clients", c).path("clientId").asLong();
            }
            ObjectNode s = dated().put("clientId", clientId).put("productId", product()).put("externalId", ext).put("submittedOnDate", today());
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

    private void command(String accountId, String cmd, String reason) {
        try {
            ObjectNode b = JSON.createObjectNode();
            if (reason != null) b.put("reasonForBlock", reason);
            fineract.call("POST", "savingsaccounts/" + accountId + "?command=" + cmd, b);
        } catch (IOException e) {
            // blocking a blocked account (or unblocking an open one) is refused with 403: already in that state
            if (!e.getMessage().contains("HTTP 403")) throw new IllegalStateException(cmd + ": " + e.getMessage(), e);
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

    private long product() throws IOException, InterruptedException {
        JsonNode all = fineract.call("GET", "savingsproducts", null);
        for (JsonNode p : all) if (productName.equals(p.path("name").asText())) return p.path("id").asLong();
        ObjectNode p = JSON.createObjectNode().put("name", productName).put("shortName", "KYC").put("currencyCode", "INR")
                .put("digitsAfterDecimal", 2).put("inMultiplesOf", 0).put("nominalAnnualInterestRate", 0)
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
