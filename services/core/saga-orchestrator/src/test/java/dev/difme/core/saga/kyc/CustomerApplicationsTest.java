package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.difme.core.common.process.KycApplication;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The customer's own application (ADR-035 §1): presentation request, then the form with the verified claims. */
class CustomerApplicationsTest {
    static final String SUB = "3f0c2d1e-5b6a-4c7d-8e9f-0a1b2c3d4e5f", REQ = "01900000-0000-7000-8000-0000000000aa", CODE = "resp-code-0123456789abcdef";
    HttpServer server;
    final List<String> seen = new CopyOnWriteArrayList<>();
    final List<KycApplication> started = new CopyOnWriteArrayList<>();
    volatile int status = 200, answerStatus;
    volatile String answer;
    volatile String result = """
            {"request_id":"%s","purpose":"account_opening","status":"verified","result":{"verified":true,
             "claims":{"ResidentName":"Priya Sharma","MaskedUID":"XXXXXXXX1234"},"subject_digest":"sd_ABCDEFGHIJKLMNOPQRSTUVWXYZ012345678","simulated":true}}"""
            .formatted(REQ);
    CustomerApplications apps;
    final FakeCore core = new FakeCore();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            seen.add(x.getRequestMethod() + " " + x.getRequestURI() + " key=" + x.getRequestHeaders().getFirst("Idempotency-Key")
                    + " body=" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String b = x.getRequestMethod().equals("POST")
                    ? "{\"request_id\":\"" + REQ + "\",\"client_id\":\"decentralized_identifier:did:web:x\",\"authorization_request\":\"openid4vp://?x=1\",\"expires_at\":99}"
                    : result;
            if (answer != null) b = answer;
            byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(answer != null ? answerStatus : x.getRequestMethod().equals("POST") ? 201 : status, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        server.start();
        apps = new CustomerApplications("http://127.0.0.1:" + server.getAddress().getPort(), "https://bank.difme.local/kyc/presented", new IdentityFile(core));
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    static ObjectNode form() {
        return CustomerApplications.JSON.createObjectNode().put("holderName", "Priya Sharma").put("productCode", "difme-sb-plus")
                .put("path", "CAPPED_OTP_EKYC").put("taxResidentIndiaOnly", true).put("acceptTerms", true).put("acceptCharges", true)
                .put("consentKyc", true).put("otpDeclaration", true).put("submit", true)
                .put("pan", "ABCPS1201K").put("dateOfBirth", "1990-01-31").put("mobile", "9876543210");
    }

    String submit(ObjectNode f) {
        return apps.submit(SUB, REQ, CODE, f, a -> started.add(a));
    }

    @Test
    void thePresentationRequestIsForAccountOpeningWithTheRedirect() {
        JsonNode p = apps.presentation(SUB, "client-key-1");
        assertEquals("openid4vp://?x=1", p.path("authorizationRequest").asText());
        assertTrue(seen.get(0).contains("\"purpose\":\"account_opening\""), seen.get(0));
        assertTrue(seen.get(0).contains("https://bank.difme.local/kyc/presented"), seen.get(0));
        apps.presentation(SUB, "client-key-1");
        assertEquals(seen.get(0).split(" key=")[1].split(" ")[0], seen.get(1).split(" key=")[1].split(" ")[0], "a retry reuses the key");
        assertEquals(401, assertThrows(CustomerApplications.Refused.class, () -> apps.presentation(null, "client-key-1")).status);
    }

    @Test
    void theWorkflowStartsWithTheVerifiedNameAndSubjectNotTheForms() {
        assertEquals("c-" + REQ, submit(form()));
        KycApplication a = started.get(0);
        assertEquals("Priya Sharma", a.verifiedName());
        assertEquals("sd_ABCDEFGHIJKLMNOPQRSTUVWXYZ012345678", a.customerRef());
        assertEquals(SUB, a.loginSubject());
        assertEquals("difme-sb-plus", a.productCode());
        assertEquals("CAPPED_OTP_EKYC", a.path());
        assertTrue(seen.get(0).startsWith("GET /v1/oid4vp/requests/" + REQ + "?response_code=" + CODE), seen.get(0));
        assertEquals("[{\"locale\":\"en\",\"pan\":\"ABCPS1201K\",\"date_of_birth\":\"1990-01-31\",\"mobile\":\"9876543210\"}]", core.rows.values().toString(),
                "the core keeps the applicant's file");
        assertTrue(!a.toString().contains("ABCPS1201K") && !a.toString().contains("9876543210"), "the workflow does not");
    }

    @Test
    void theDocumentsAreSignedByTheCustomersOwnConfirmation() throws Exception {
        var app = new KycApplication("c-" + REQ, "sd_ABCDEFGHIJKLMNOPQRSTUVWXYZ012345678", "FULL_KYC_VCIP", false, "a", null, "Priya Sharma", "Priya Sharma", SUB,
                null, null, "difme-sb-plus", null);
        String text = AccountDocuments.text(app);
        assertTrue(text.contains("Applicant: Priya Sharma") && text.contains("(difme-sb-plus)") && text.contains("tax resident of India only"), text);
        assertEquals(text, AccountDocuments.text(app), "the same text each time: its digest is what is signed");
        assertTrue(AccountDocuments.digest(text).matches("[A-Za-z0-9_-]{43}"));
        ObjectNode jwk = CustomerApplications.JSON.createObjectNode().put("kty", "EC");
        ObjectNode ev = CustomerApplications.JSON.createObjectNode().put("event_jws", "a.b.c").put("device_eat", "ZWF0");
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> apps.sign("c-" + REQ, text, jwk, null)).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> apps.sign("c-" + REQ, text, null, ev)).status);
        assertTrue(seen.isEmpty(), "nothing is sent without a confirmation");
        answer = "{\"txn_id\":\"t-1\",\"state\":\"signed\"}";
        answerStatus = 202;
        assertEquals(new CustomerApplications.Signature("signed", "t-1", ""), apps.sign("c-" + REQ, text, jwk, ev));
        assertTrue(seen.get(0).startsWith("POST /v1/esign/documents "), seen.get(0));
        JsonNode sent = CustomerApplications.JSON.readTree(seen.get(0).split(" body=", 2)[1]);
        assertEquals(CustomerApplications.signReference("c-" + REQ), sent.path("reference").asText());
        assertEquals(text, sent.path("document").asText());
        answerStatus = 403;
        assertEquals(403, assertThrows(CustomerApplications.Refused.class, () -> apps.sign("c-" + REQ, text, jwk, ev)).status);
        answerStatus = 500;
        assertEquals(503, assertThrows(CustomerApplications.Refused.class, () -> apps.sign("c-" + REQ, text, jwk, ev)).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> apps.signature("c-" + REQ, "../x")).status);
    }

    @Test
    void thePresentationIsNotUsedUpWhileTheCoreIsDown() {
        core.down = true;
        assertEquals(503, assertThrows(CustomerApplications.Refused.class, () -> submit(form())).status);
        assertTrue(seen.isEmpty() && started.isEmpty());
    }

    @Test
    void theFormIsCheckedFieldByField() {
        for (String[] bad : new String[][] {{"pan", "ABCCS1201K"}, {"pan", "ABCPS1201"}, {"dateOfBirth", "31-01-1990"}, {"dateOfBirth", "2015-01-31"}, {"mobile", "919876543210"},
                {"mobile", "1234567890"}, {"mobile", ""}}) {
            var e = assertThrows(CustomerApplications.Refused.class, () -> submit(form().put(bad[0], bad[1])));
            assertEquals(400, e.status, bad[0]);
            assertTrue(bad[1].isEmpty() || !e.getMessage().contains(bad[1]), "a refusal repeats no value");
        }
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("aadhaar", "x"))).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("holderName", "1234 5678 9012"))).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("productCode", "other-bank"))).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("path", "NON_F2F_EDD"))).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("consentKyc", false))).status);
        assertEquals(400, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("otpDeclaration", false))).status);
        assertEquals(422, assertThrows(CustomerApplications.Refused.class, () -> submit(form().put("taxResidentIndiaOnly", false))).status);
        assertTrue(started.isEmpty());
        assertTrue(seen.isEmpty(), "nothing is collected before the form passes");
    }

    @Test
    void theServerTakesExactlyTheFormsInputKeys() throws Exception {
        JsonNode def = CustomerApplications.JSON.readTree(getClass().getResourceAsStream("/packs/account-open/forms/application.form.json"));
        java.util.Set<String> keys = new java.util.TreeSet<>();
        def.path("components").forEach(c -> { if (c.path("input").asBoolean()) keys.add(c.path("key").asText()); });
        assertEquals(new java.util.TreeSet<>(CustomerApplications.FIELDS), keys);
    }

    @Test
    void theVerifiersRefusalsBecomeTheCustomers() {
        status = 403;
        assertEquals(403, assertThrows(CustomerApplications.Refused.class, () -> submit(form())).status);
        status = 410;
        assertEquals(409, assertThrows(CustomerApplications.Refused.class, () -> submit(form())).status);
        status = 200;
        result = result.replace("\"account_opening\"", "\"age_check\"");
        assertEquals(422, assertThrows(CustomerApplications.Refused.class, () -> submit(form())).status);
        result = result.replace("\"age_check\"", "\"account_opening\"").replace("\"status\":\"verified\"", "\"status\":\"failed\"");
        assertEquals(422, assertThrows(CustomerApplications.Refused.class, () -> submit(form())).status);
        assertTrue(started.isEmpty());
    }
}
