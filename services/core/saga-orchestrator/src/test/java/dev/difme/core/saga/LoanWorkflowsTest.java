package dev.difme.core.saga;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.core.common.process.LoanActivities;
import dev.difme.core.common.process.LoanApplication;
import dev.difme.core.common.process.LoanBookingWorkflow;
import dev.difme.core.common.process.LoanScreeningWorkflow;
import dev.difme.core.common.process.ProcessCallbacks;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

class LoanWorkflowsTest {
    static final LoanApplication APP = new LoanApplication("pi-7", "bk-7", "cust-1", 7, 20_000_000L, 12, "EQUIPMENT");

    @Test
    void screeningAndBookingCorrelateTheBpmnProcess() {
        List<String> log = new ArrayList<>();
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
        env.newWorker(LoanScreeningWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(LoanWorkflowsImpl.Screening.class, LoanWorkflowsImpl.Booking.class);
        env.newWorker(LoanActivities.TASK_QUEUE).registerActivitiesImplementations(new LoanActivities() {
            public String screen(LoanApplication a) { log.add("screen:" + a.amountMinor()); return "NO_ALERT"; }
            public String kycLimit(LoanApplication a) { return "WITHIN"; }
            public long book(LoanApplication a) { log.add("book:" + a.fineractClientId()); return 42L; }
        });
        env.newWorker(ProcessCallbacks.TASK_QUEUE).registerActivitiesImplementations((ProcessCallbacks)
                (msg, pid, vars) -> {
                    if (msg.equals("loan-screened")) assertEquals(java.util.Map.of("fraudVerdict", "NO_ALERT", "kycLimit", "WITHIN"), vars);
                    log.add("correlate:" + msg + ":" + pid + (msg.equals("loan-screened") ? "" : ":" + vars));
                });
        env.start();
        var opts = WorkflowOptions.newBuilder().setTaskQueue(LoanScreeningWorkflow.TASK_QUEUE).build();
        assertEquals("NO_ALERT", env.getWorkflowClient().newWorkflowStub(LoanScreeningWorkflow.class, opts).screen(APP));
        assertEquals(42L, env.getWorkflowClient().newWorkflowStub(LoanBookingWorkflow.class, opts).book(APP));
        assertEquals(List.of("screen:20000000", "correlate:loan-screened:pi-7", "book:7",
                "correlate:loan-booked:pi-7:{loanId=42}"), log);
        env.close();
    }

    @Test
    void tazamaVerdicts() throws Exception {
        ObjectMapper m = new ObjectMapper();
        assertEquals("INTERDICT", LoanActivitiesImpl.verdict(m.readTree(
                "{\"report\":{\"status\":\"ALRT\",\"tadpResult\":{\"typologyResult\":[{\"result\":400,\"workflow\":{\"interdictionThreshold\":400}}]}}}")));
        assertEquals("ALERT", LoanActivitiesImpl.verdict(m.readTree("{\"report\":{\"status\":\"ALRT\",\"tadpResult\":{\"typologyResult\":[]}}}")));
        assertEquals("NO_ALERT", LoanActivitiesImpl.verdict(m.readTree("{\"report\":{\"status\":\"NALT\"}}")));
        assertEquals("UNKNOWN", new LoanActivitiesImpl("x", null, null, null, "", 1, null, null).screen(APP));
    }

    /** ADR-035: ₹60,000 of loans in a year for a customer known by OTP e-KYC, counting those that wait; the rest have no ceiling. */
    @Test
    void whatACustomerKnownByOtpMayBorrow() throws Exception {
        java.time.LocalDate now = java.time.LocalDate.now(LoanActivitiesImpl.TENANT_ZONE);
        java.util.function.Function<java.time.LocalDate, String> on = d -> "{\"approvedOnDate\":[" + d.getYear() + "," + d.getMonthValue() + "," + d.getDayOfMonth() + "]}";
        java.util.Map<String, String> core = new java.util.concurrent.ConcurrentHashMap<>(java.util.Map.of(
                "clients/7", "{\"externalId\":\"kyc-a1\"}", "clients/8", "{\"externalId\":\"kyc-a2\"}", "clients/9", "{}",
                "clients/7/accounts", "{\"loanAccounts\":[{\"id\":1,\"status\":{\"id\":300}},{\"id\":2,\"status\":{\"id\":100}},{\"id\":3,\"status\":{\"id\":500}},{\"id\":4,\"status\":{\"id\":600}}]}",
                "loans/1", "{\"principal\":30000,\"approvedPrincipal\":25000.50,\"timeline\":" + on.apply(now.minusDays(365)) + "}",
                "loans/2", "{\"principal\":10000,\"approvedPrincipal\":0,\"timeline\":{}}",
                "loans/4", "{\"principal\":50000,\"approvedPrincipal\":50000,\"timeline\":" + on.apply(now.minusDays(366)) + "}"));
        List<String> posts = new ArrayList<>();
        core.put("loans", "{\"pageItems\":[{\"id\":2,\"externalId\":\"bk\"}]}");
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", x -> {
            String path = x.getRequestURI().getPath().substring("/api/v1/".length());
            if (x.getRequestMethod().equals("POST")) posts.add(path + "?" + x.getRequestURI().getQuery());
            byte[] b = (x.getRequestMethod().equals("POST") ? "{}" : core.getOrDefault(path, "{}")).getBytes();
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        try {
            LoanActivitiesImpl acts = new LoanActivitiesImpl("http://127.0.0.1:" + server.getAddress().getPort(), null, null, null, "dGVzdA==", 1, null, null)
                    .kycRoutes(id -> id.equals("kyc-a1") ? "CAPPED_OTP_EKYC" : "FULL_KYC_VCIP");
            java.util.function.BiFunction<Long, Long, LoanApplication> asks = (client, amount) -> new LoanApplication("pi", "bk", "c", client, amount, 12, "HOME");
            assertEquals("WITHIN", acts.kycLimit(asks.apply(7L, 24_999_50L)), "25,000.50 lent and 10,000 waiting");
            assertEquals("OVER", acts.kycLimit(asks.apply(7L, 24_999_51L)));
            assertEquals("WITHIN", acts.kycLimit(asks.apply(8L, 99_999_999L)), "fully known");
            assertEquals("WITHIN", acts.kycLimit(asks.apply(9L, 99_999_999L)), "not opened by one of the KYC routes");
            core.put("loans/2", "{\"id\":2,\"principal\":40000,\"status\":{\"id\":100,\"pendingApproval\":true},\"timeline\":{}}");
            assertEquals(0, acts.book(asks.apply(7L, 40_000_00L)), "another took up the rest meanwhile");
            assertEquals(List.of("loans/2?command=reject"), posts);
        } finally {
            server.stop(0);
        }
    }

    /** Live against a Fineract (FINERACT_LIVE=http://…/fineract-provider, basic auth mifos/password): books once, a retry finds the same loan. */
    @Test
    @EnabledIfEnvironmentVariable(named = "FINERACT_LIVE", matches = "http.*")
    void booksInFineractIdempotently() throws Exception {
        String f = System.getenv("FINERACT_LIVE");
        String basic = Base64.getEncoder().encodeToString("mifos:password".getBytes());
        HttpClient h = HttpClient.newHttpClient();
        ObjectMapper m = new ObjectMapper();
        String d = java.time.LocalDate.now(LoanActivitiesImpl.TENANT_ZONE).format(LoanActivitiesImpl.D);
        java.util.function.BiFunction<String, String, JsonNode> post = (path, body) -> {
            try {
                return m.readTree(h.send(HttpRequest.newBuilder(URI.create(f + "/api/v1/" + path)).header("Authorization", "Basic " + basic)
                        .header("Fineract-Platform-TenantId", "default").header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        int r = (int) (Math.random() * 900) + 100;
        long client = post.apply("clients", "{\"officeId\":1,\"legalFormId\":1,\"firstname\":\"Loan\",\"lastname\":\"Applicant" + r
                + "\",\"active\":true,\"activationDate\":\"" + d + "\",\"locale\":\"en\",\"dateFormat\":\"dd MMMM yyyy\"}").path("clientId").asLong();
        long product = post.apply("loanproducts", "{\"name\":\"Term loan " + r + "\",\"shortName\":\"T" + r + "\",\"currencyCode\":\"INR\","
                + "\"digitsAfterDecimal\":2,\"inMultiplesOf\":0,\"principal\":100000,\"numberOfRepayments\":12,\"repaymentEvery\":1,"
                + "\"repaymentFrequencyType\":2,\"interestRatePerPeriod\":1.5,\"interestRateFrequencyType\":2,\"amortizationType\":1,\"interestType\":0,"
                + "\"interestCalculationPeriodType\":1,\"transactionProcessingStrategyCode\":\"mifos-standard-strategy\",\"accountingRule\":1,"
                + "\"daysInYearType\":1,\"daysInMonthType\":1,\"isInterestRecalculationEnabled\":false,\"locale\":\"en\"}").path("resourceId").asLong();
        LoanActivitiesImpl acts = new LoanActivitiesImpl(f, null, null, null, basic, product, null, null);
        LoanApplication app = new LoanApplication("pi-live", "live-" + r, "cust-live", client, 15_000_000L, 12, "EQUIPMENT");
        long loan = acts.book(app);
        assertEquals(loan, acts.book(app), "a retried booking finds the same loan");
        JsonNode l = m.readTree(h.send(HttpRequest.newBuilder(URI.create(f + "/api/v1/loans/" + loan)).header("Authorization", "Basic " + basic)
                .header("Fineract-Platform-TenantId", "default").GET().build(), HttpResponse.BodyHandlers.ofString()).body());
        assertTrue(l.path("status").path("active").asBoolean(), l.path("status").toString());
        assertEquals(150000.0, l.path("summary").path("principalDisbursed").asDouble());
    }
}
