package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The activities that ask the outside parties, with the applicant's file from the core. */
class OutsideChecksTest {
    static final IdentityFile.Identity WHO = new IdentityFile.Identity("ABCPS1201K", "1990-01-31", "9876543210");
    static final KycApplication APP = new KycApplication("app1", "sd_ABCDEFGHIJKLMNOPQRSTUVWXYZ", "FULL_KYC_VCIP", false, "a", null, "Priya Sharma", "Priya Sharma");
    final FakeCore core = new FakeCore();
    final Map<String, String> answers = new ConcurrentHashMap<>();
    final List<String> asked = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
    HttpServer server;
    KycActivitiesImpl acts;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            asked.add(x.getRequestURI() + " " + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = answers.getOrDefault(x.getRequestURI().toString(), "").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(b.length == 0 ? 503 : 200, b.length == 0 ? -1 : b.length);
            if (b.length > 0) x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        acts = new KycActivitiesImpl(core, "http://vc.invalid", "p", events::add)
                .asking(new OutsideChecks.Simulated("http://127.0.0.1:" + server.getAddress().getPort()));
        assertTrue(new IdentityFile(core).keep("app1", "Priya Sharma", WHO));
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    @Test
    void anAnswerCountsOnlyWhenItIsOneAndSaysItIsSimulated() {
        assertThrows(IllegalStateException.class, () -> acts.panCheck(APP), "down");
        answers.put("/pan/v1/checks", "{\"status\":\"ACTIVE\",\"nameMatches\":true,\"dateOfBirthMatches\":true}");
        assertThrows(IllegalStateException.class, () -> acts.panCheck(APP), "it does not say it is simulated");
        answers.put("/pan/v1/checks", "{\"simulated\":true,\"status\":\"MAYBE\",\"nameMatches\":true,\"dateOfBirthMatches\":true}");
        assertThrows(IllegalStateException.class, () -> acts.panCheck(APP), "an unknown state");
        answers.put("/pan/v1/checks", "{\"simulated\":true,\"status\":\"ACTIVE\",\"nameMatches\":false,\"dateOfBirthMatches\":true}");
        assertEquals(new KycActivities.PanCheck("ACTIVE", false, true), acts.panCheck(APP));
        assertTrue(asked.getLast().contains("ABCPS1201K"));
        assertThrows(IllegalStateException.class, () -> new KycActivitiesImpl(core, "", "p", e -> {}).panCheck(APP), "nobody to ask");
        var e = assertThrows(io.temporal.failure.ApplicationFailure.class, () -> acts.numberSim("other"));
        assertTrue(e.isNonRetryable());
    }

    @Test
    void theRegistrysEntryIsComparedAndItsUpdatesReported() {
        answers.put("/registry/v1/searches", "{\"simulated\":true,\"found\":false}");
        assertFalse(acts.registryLookup(APP).found());
        answers.put("/registry/v1/searches", "{\"simulated\":true,\"found\":true,\"reference\":\"REF1\"}");
        answers.put("/registry/v1/downloads", "{\"simulated\":true,\"name\":\"Someone Else\",\"dateOfBirth\":\"1990-01-30\",\"basis\":\"FULL\",\"version\":2}");
        assertEquals(new KycActivities.Registry(true, false, List.of("name", "date of birth")), acts.registryLookup(APP));
        assertTrue(asked.getLast().contains("\"consent\":\"kyc-app1\""));
        answers.put("/registry/v1/updates", "{\"simulated\":true,\"updates\":[{\"customer\":\"kyc-app1\",\"reference\":\"REF1\",\"version\":2}]}");
        assertThrows(IllegalStateException.class, () -> acts.registryUpdates(), "not marked as seen: told again the next day");
        answers.put("/registry/v1/updates/seen", "{\"simulated\":true}");
        events.clear();
        assertEquals(1, acts.registryUpdates());
        assertEquals(List.of("ckycr_update", "requested"), List.of(events.getFirst().get("step"), events.getFirst().get("outcome")));
        assertFalse(events.toString().contains("Someone") || events.toString().contains("1990"), "the event says what differs, not what it is");
    }

    @Test
    void aFileIsKeptOnceAndErasedOnlyWithoutAnAccount() throws Exception {
        IdentityFile file = new IdentityFile(core);
        assertTrue(file.keep("app1", "Priya Sharma", WHO), "again with the same details");
        assertFalse(file.keep("app1", "Priya Sharma", new IdentityFile.Identity("ABCPS1201K", "1990-01-31", "9876543211")));
        assertFalse(WHO.toString().contains("1201") || WHO.toString().contains("98765"), WHO.toString());
        core.clients.get(7L).put("active", true);
        acts.forgetIdentity("app1");
        assertEquals(WHO, file.read("app1"), "a customer's file stays");
        core.clients.get(7L).put("active", false);
        acts.forgetIdentity("app1");
        assertTrue(core.clients.isEmpty() && core.rows.isEmpty());
    }
}
