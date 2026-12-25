package dev.difme.core.saga;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.core.common.process.LoanActivities;
import dev.difme.core.common.process.LoanApplication;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * Loan origination side effects: Tazama screening (the application as a pain.001, typology difme-3ds-risk: the fraud
 * model, without touching payment velocity) and booking in Fineract (loan with externalId = business key so a retry
 * finds the existing loan, approval, disbursement). Fineract login: Keycloak client credentials (client
 * loan-origination, Fineract user of the same name).
 */
public class LoanActivitiesImpl implements LoanActivities {
    static final ObjectMapper JSON = new ObjectMapper();
    static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH);
    /** Fineract's tenant timezone: transactions are dated on its business date (UTC dates fail around midnight IST). */
    static final java.time.ZoneId TENANT_ZONE = java.time.ZoneId.of(System.getenv().getOrDefault("FINERACT_TIMEZONE", "Asia/Kolkata"));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    /**
     * Settings by name (FINERACT_URL, FINERACT_TOKEN_URL, FINERACT_CLIENT_ID, FINERACT_CLIENT_SECRET, FINERACT_BASIC_AUTH,
     * TAZAMA_TMS_URL, TAZAMA_ADMIN_URL), read on every call: the rails profile ships them after this pod may have started,
     * so they come from a mounted ConfigMap/Secret that the kubelet fills in later, not only from the start-up environment.
     */
    private final java.util.function.UnaryOperator<String> cfg;
    private long loanProductId;
    private String productName;

    /** Resolve the loan product by name in Fineract when no id is configured. */
    public LoanActivitiesImpl productNamed(String name) {
        this.productName = name;
        return this;
    }

    private long productId() throws IOException, InterruptedException {
        if (loanProductId > 0) return loanProductId;
        for (JsonNode p : call("GET", "loanproducts", null))
            if (p.path("name").asText().equals(productName)) return loanProductId = p.path("id").asLong();
        throw new IOException("loan product '" + productName + "' not found in Fineract");
    }

    private long[] penalCharges;

    /** The product's active penalty charges (read once; the product's charges change by redeploying the setup job). */
    long[] penalCharges() throws IOException, InterruptedException {
        if (penalCharges != null) return penalCharges;
        java.util.List<Long> out = new java.util.ArrayList<>();
        for (JsonNode c : call("GET", "loanproducts/" + productId(), null).path("charges"))
            if (c.path("penalty").asBoolean(false) && c.path("active").asBoolean(true)) out.add(c.path("id").asLong());
        return penalCharges = out.stream().mapToLong(Long::longValue).toArray();
    }

    public LoanActivitiesImpl(String fineract, String tokenUrl, String clientId, String clientSecret, String basicAuth, long loanProductId,
            String tazamaTms, String tazamaAdmin) {
        this(fixed(fineract, tokenUrl, clientId, clientSecret, basicAuth, tazamaTms, tazamaAdmin), loanProductId);
    }

    public LoanActivitiesImpl(java.util.function.UnaryOperator<String> settings, long loanProductId) {
        this.cfg = settings;
        this.loanProductId = loanProductId;
    }

    private static java.util.function.UnaryOperator<String> fixed(String fineract, String tokenUrl, String clientId, String clientSecret,
            String basicAuth, String tms, String admin) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        m.put("FINERACT_URL", fineract);
        m.put("FINERACT_TOKEN_URL", tokenUrl);
        m.put("FINERACT_CLIENT_ID", clientId);
        m.put("FINERACT_CLIENT_SECRET", clientSecret);
        m.put("FINERACT_BASIC_AUTH", basicAuth);
        m.put("TAZAMA_TMS_URL", tms);
        m.put("TAZAMA_ADMIN_URL", admin);
        return m::get;
    }

    private String setting(String name) {
        String v = cfg.apply(name);
        return v == null || v.isBlank() ? null : v.trim();
    }

    @Override
    public String screen(LoanApplication a) {
        String tms = setting("TAZAMA_TMS_URL"), admin = setting("TAZAMA_ADMIN_URL");
        if (tms == null) return "UNKNOWN"; // no FRM configured: the decision table refers it to a person
        try {
            ObjectNode p = (ObjectNode) JSON.readTree(LoanActivitiesImpl.class.getResourceAsStream("/tazama/pain001.json"));
            p.remove("TenantId");
            ObjectNode ci = (ObjectNode) p.path("CstmrCdtTrfInitn");
            String msgId = UUID.randomUUID().toString().replace("-", "");
            ((ObjectNode) ci.path("GrpHdr")).put("MsgId", msgId).put("CreDtTm", Instant.now().toString());
            ObjectNode tx = (ObjectNode) ci.path("PmtInf").path("CdtTrfTxInf");
            ((ObjectNode) tx.path("PmtId")).put("EndToEndId", "loan-" + a.businessKey());
            for (String f : new String[] {"InstdAmt", "EqvtAmt"})
                ((ObjectNode) tx.path("Amt").path(f).path("Amt")).put("Amt", a.amountMinor() / 100.0).put("Ccy", "INR");
            ((ObjectNode) ci.path("PmtInf").path("DbtrAcct").path("Id").path("Othr").get(0)).put("Id", "client-" + a.fineractClientId());
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(tms + "/v1/evaluate/iso20022/pain.001.001.11")).timeout(Duration.ofSeconds(15))
                    .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(p.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return "UNKNOWN";
            for (int i = 0; i < 30; i++) {
                HttpResponse<String> e = http.send(HttpRequest.newBuilder(URI.create(admin + "/v1/admin/reports/getreportbymsgid?msgid=" + msgId)).timeout(Duration.ofSeconds(10)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (e.statusCode() == 200) return verdict(JSON.readTree(e.body()).path("data"));
                Thread.sleep(200);
            }
            return "UNKNOWN";
        } catch (IOException e) {
            return "UNKNOWN";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "UNKNOWN";
        }
    }

    static String verdict(JsonNode ev) {
        JsonNode report = ev.has("report") ? ev.path("report") : ev.path("evaluation").path("report");
        for (JsonNode t : report.path("tadpResult").path("typologyResult")) {
            JsonNode th = t.path("workflow").path("interdictionThreshold");
            if (th.isNumber() && t.path("result").asDouble() >= th.asDouble()) return "INTERDICT";
        }
        return switch (report.path("status").asText()) {
            case "ALRT" -> "ALERT";
            case "NALT" -> "NO_ALERT";
            default -> "UNKNOWN";
        };
    }

    /** How to ask for the KYC route of the customer whose core record has this external id; null: none is on record. */
    private volatile java.util.function.Function<String, String> kycRoute = id -> null;

    public LoanActivitiesImpl kycRoutes(java.util.function.Function<String, String> route) {
        this.kycRoute = route;
        return this;
    }

    @Override
    public String kycLimit(LoanApplication a) {
        try {
            return overKycLimit(a, 0) ? "OVER" : "WITHIN";
        } catch (IOException e) {
            throw new IllegalStateException("Fineract: " + e.getMessage(), e); // Temporal retries
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Whether the loan and the customer's others of the last 365 days pass the ceiling of OTP e-KYC. One that waits for its
     * decision counts too, so two asked for at once can't both slip under it.
     */
    private boolean overKycLimit(LoanApplication a, long itself) throws IOException, InterruptedException {
        String ext = call("GET", "clients/" + a.fineractClientId(), null).path("externalId").asText("");
        if (!ext.startsWith("kyc-") || !dev.difme.core.saga.kyc.KycPolicy.Path.CAPPED_OTP_EKYC.name().equals(kycRoute.apply(ext))) return false;
        LocalDate since = LocalDate.now(TENANT_ZONE).minusDays(365);
        long sum = a.amountMinor();
        for (JsonNode l : call("GET", "clients/" + a.fineractClientId() + "/accounts", null).path("loanAccounts")) {
            long id = l.path("id").asLong();
            int status = l.path("status").path("id").asInt();
            if (id == itself || status == 400 || status == 500) continue; // withdrawn, rejected
            JsonNode loan = call("GET", "loans/" + id, null), on = loan.path("timeline").path("approvedOnDate");
            if (on.size() == 3 && LocalDate.of(on.path(0).asInt(), on.path(1).asInt(), on.path(2).asInt()).isBefore(since)) continue;
            JsonNode principal = on.size() == 3 && loan.path("approvedPrincipal").isNumber() ? loan.path("approvedPrincipal") : loan.path("principal");
            if (!principal.isNumber()) throw new IOException("loan " + id + " without a principal");
            sum += principal.decimalValue().movePointRight(2).longValueExact();
        }
        return sum > dev.difme.core.saga.kyc.KycPolicy.CAPPED_ANNUAL_LOANS_MINOR;
    }

    @Override
    public long book(LoanApplication a) {
        try {
            String ext = "loan-" + a.businessKey();
            JsonNode existing = call("GET", "loans?externalId=" + URLEncoder.encode(ext, StandardCharsets.UTF_8), null);
            long loanId;
            JsonNode items = existing.path("pageItems");
            if (items.isArray() && !items.isEmpty()) {
                loanId = items.get(0).path("id").asLong();
            } else {
                String today = LocalDate.now(TENANT_ZONE).format(D);
                ObjectNode b = JSON.createObjectNode().put("clientId", a.fineractClientId()).put("productId", productId())
                        .put("principal", a.amountMinor() / 100.0).put("loanTermFrequency", a.termMonths()).put("loanTermFrequencyType", 2)
                        .put("numberOfRepayments", a.termMonths()).put("repaymentEvery", 1).put("repaymentFrequencyType", 2)
                        .put("interestRatePerPeriod", 1.5).put("amortizationType", 1).put("interestType", 0).put("interestCalculationPeriodType", 1)
                        .put("transactionProcessingStrategyCode", "mifos-standard-strategy").put("loanType", "individual")
                        .put("expectedDisbursementDate", today).put("submittedOnDate", today).put("externalId", ext)
                        .put("locale", "en").put("dateFormat", "dd MMMM yyyy");
                // the product's penal charges (ADR-025, RBI penal charges: charged on the overdue amount, never added to
                // principal or interest); Fineract only applies the charges a loan application lists
                var charges = b.putArray("charges");
                for (long c : penalCharges()) charges.addObject().put("chargeId", c);
                loanId = call("POST", "loans", b).path("loanId").asLong();
            }
            JsonNode loan = call("GET", "loans/" + loanId, null);
            String today = LocalDate.now(TENANT_ZONE).format(D);
            if (loan.path("status").path("id").asInt() == 500) return 0; // refused below, and its answer was lost
            if (loan.path("status").path("pendingApproval").asBoolean() && overKycLimit(a, loanId)) {
                call("POST", "loans/" + loanId + "?command=reject", JSON.createObjectNode().put("rejectedOnDate", today).put("locale", "en").put("dateFormat", "dd MMMM yyyy"));
                return 0;
            }
            if (loan.path("status").path("pendingApproval").asBoolean())
                call("POST", "loans/" + loanId + "?command=approve", JSON.createObjectNode().put("approvedOnDate", today).put("locale", "en").put("dateFormat", "dd MMMM yyyy"));
            loan = call("GET", "loans/" + loanId, null);
            if (loan.path("status").path("waitingForDisbursal").asBoolean())
                call("POST", "loans/" + loanId + "?command=disburse", JSON.createObjectNode().put("actualDisbursementDate", today)
                        .put("transactionAmount", a.amountMinor() / 100.0).put("locale", "en").put("dateFormat", "dd MMMM yyyy"));
            return loanId;
        } catch (IOException e) {
            throw new IllegalStateException("Fineract: " + e.getMessage(), e); // Temporal retries
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private String auth() throws IOException, InterruptedException {
        String tokenUrl = setting("FINERACT_TOKEN_URL");
        if (tokenUrl == null) {
            String basic = setting("FINERACT_BASIC_AUTH");
            if (basic == null) throw new IOException("Fineract credentials not configured (the rails profile's loan-origination ConfigMap and Secret)");
            return "Basic " + basic;
        }
        String clientId = setting("FINERACT_CLIENT_ID"), clientSecret = setting("FINERACT_CLIENT_SECRET");
        if (clientId == null || clientSecret == null) throw new IOException("Fineract client credentials not configured (Secrets loan-origination-oauth, account-opening-oauth)");
        String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8) + "&client_secret="
                + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(tokenUrl)).timeout(Duration.ofSeconds(10)).header("content-type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        String t = JSON.readTree(r.body()).path("access_token").asText();
        if (t.isEmpty()) throw new IOException("Keycloak token: HTTP " + r.statusCode());
        return "Bearer " + t;
    }

    JsonNode call(String method, String path, JsonNode body) throws IOException, InterruptedException {
        String fineract = setting("FINERACT_URL");
        if (fineract == null) fineract = "http://fineract.rails.svc:8080/fineract-provider";
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(fineract + "/api/v1/" + path)).timeout(Duration.ofSeconds(30)).header("Fineract-Platform-TenantId", "default")
                .header("content-type", "application/json").header("Authorization", auth());
        b = body == null ? b.GET() : b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            // a refused token says why in WWW-Authenticate (the body is empty)
            String why = r.headers().firstValue("WWW-Authenticate").map(h -> " (" + h + ")").orElse("");
            throw new IOException(method + " " + path + ": HTTP " + r.statusCode() + why + " " + r.body());
        }
        return JSON.readTree(r.body());
    }
}
