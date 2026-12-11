package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The KYC workflow's call to vc-mandate-svc's closed-mandate check (POST /v1/mandates/{id}/closed, ADR-035 §1). */
class CheckMandateTest {
    static final String OPEN = "01900000-0000-7000-8000-000000000001";
    HttpServer server;
    final List<String> seen = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile String answer = "{\"allowed\":true,\"reasons\":[],\"remaining_minor\":0}";
    KycActivitiesImpl acts;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            seen.add(x.getRequestMethod() + " " + x.getRequestURI().getPath() + " key=" + x.getRequestHeaders().getFirst("Idempotency-Key")
                    + " body=" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        acts = new KycActivitiesImpl(null, "http://127.0.0.1:" + server.getAddress().getPort(), "DIFME Wallet", e -> { });
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    static String jws(String applicationId) {
        String payload = "{\"action\":{\"kind\":\"account_open\",\"product_code\":\"difme-sb-plus\",\"interest_bps\":350,\"application_id\":\"" + applicationId + "\"}}";
        Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
        return e.encodeToString("{\"alg\":\"ES256\"}".getBytes()) + "." + e.encodeToString(payload.getBytes()) + ".c2ln";
    }

    static KycApplication app(String id, String closed) {
        return new KycApplication(id, "cust_ref_" + id, "CAPPED_OTP_EKYC", false, "acct", null, "Priya S", "Priya S", null, OPEN, closed);
    }

    @Test
    void anAllowedCheckIsPostedWithAStableKey() {
        KycActivities.MandateDecision d = acts.checkMandate(app("app-0001", jws("app-0001")));
        assertTrue(d.allowed());
        assertEquals(1, seen.size());
        assertTrue(seen.get(0).startsWith("POST /v1/mandates/" + OPEN + "/closed key=" + KycActivitiesImpl.idempotencyKey("app-0001")), seen.get(0));
        assertTrue(seen.get(0).contains("\"jws\":\"" + jws("app-0001") + "\""), seen.get(0));
    }

    @Test
    void aRefusalCarriesTheReasons() {
        status = 422;
        answer = "{\"allowed\":false,\"reasons\":[\"product_upi_missing\",\"product_amb_above_mandate\"],\"remaining_minor\":0}";
        KycActivities.MandateDecision d = acts.checkMandate(app("app-0002", jws("app-0002")));
        assertFalse(d.allowed());
        assertEquals(List.of("product_upi_missing", "product_amb_above_mandate"), d.reasons());
    }

    @Test
    void aClosedMandateForAnotherApplicationIsNotSpent() {
        KycActivities.MandateDecision d = acts.checkMandate(app("app-0003", jws("app-9999")));
        assertEquals(List.of("other_application"), d.reasons());
        assertTrue(seen.isEmpty(), "nothing is sent to vc-mandate-svc");
        assertEquals(List.of("malformed"), acts.checkMandate(app("app-0004", "not-a-jws")).reasons());
    }

    @Test
    void anUnknownMandateIsRefusedAndAServerErrorIsRetried() {
        status = 404;
        assertEquals(List.of("no_mandate"), acts.checkMandate(app("app-0005", jws("app-0005"))).reasons());
        status = 503;
        try {
            acts.checkMandate(app("app-0006", jws("app-0006")));
            throw new AssertionError("a 503 must throw so Temporal retries");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("503"));
        }
    }
}
