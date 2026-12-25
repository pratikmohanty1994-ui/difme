package dev.difme.core.cmd.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.difme.core.cmd.device.PhoneLinks.Answer;
import dev.difme.core.cmd.device.PhoneLinks.Asked;
import io.agroal.api.AgroalDataSource;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Who gets to pay from an account, against somebody who has the customer's bank sign-in but none of their phones. */
@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class PhoneLinksTest {
    static final UUID ACCOUNT = UUID.randomUUID();
    final PhoneLinks links = new PhoneLinks();

    /** A phone with a key of its own. */
    record Phone(String id, KeyPair keys, String topic) {
        static Phone make(String id) {
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                return new Phone(id, g.generateKeyPair(), "difme-" + UUID.randomUUID().toString().replace("-", ""));
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        byte[] key() {
            byte[] out = new byte[65];
            out[0] = 4;
            var w = ((ECPublicKey) keys.getPublic()).getW();
            int at = 1;
            for (var n : List.of(w.getAffineX(), w.getAffineY())) {
                byte[] b = n.toByteArray();
                int len = Math.min(32, b.length);
                System.arraycopy(b, b.length - len, out, at + 32 - len, len);
                at += 32;
            }
            return out;
        }

        byte[] says(UUID request, Phone other, boolean yes) {
            return SignedIntent.signed(keys.getPrivate(), ACCOUNT, id, request, other.id, other.key(), yes);
        }
    }

    final Phone first = Phone.make("phone-first-1"), second = Phone.make("phone-second-2"), thief = Phone.make("phone-thief-3");

    static AgroalDataSource db() {
        return (AgroalDataSource) Proxy.newProxyInstance(PhoneLinksTest.class.getClassLoader(), new Class<?>[] {AgroalDataSource.class}, (p, m, a) -> {
            if (m.getName().equals("getConnection")) return DriverManager.getConnection(System.getenv("BULK_TEST_DB"));
            throw new UnsupportedOperationException(m.getName());
        });
    }

    @BeforeEach
    void setUp() throws Exception {
        links.db = db();
        links.askFor = Duration.ofHours(25);
        links.afterRemoval = Duration.ofHours(24);
        try (Connection c = links.db.getConnection(); var s = c.createStatement()) {
            s.execute(PaymentDevicesTest.SCHEMA);
        }
    }

    private Asked ask(Phone p) { return links.ask(ACCOUNT, p.id(), p.key(), p.topic(), p.id().contains("second") ? "TEE" : null); }

    private static List<String> rows(String sql) {
        try (Connection c = DriverManager.getConnection(System.getenv("BULK_TEST_DB"))) {
            return PhoneLinks.query(c, sql, r -> r.getString(1));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The phones that may pay, and who was told what since the last look. */
    private static List<String> linked() { return rows("SELECT device_id FROM core.payment_device WHERE revoked_at IS NULL ORDER BY device_id"); }

    private static List<String> told() {
        List<String> l = rows("SELECT topic || ' ' || title FROM core.push_notice ORDER BY created_at, topic");
        PaymentDevicesTest.write("DELETE FROM core.push_notice");
        return l;
    }

    @Test
    void aFurtherPhoneNeedsTheWordOfALinkedOne() {
        assertTrue(ask(first).linked(), "the first one");
        assertTrue(told().isEmpty());
        Asked a = ask(second);
        assertFalse(a.linked());
        assertNull(a.freeAt(), "no time makes up for the missing yes");
        assertEquals(List.of(first.id()), linked());
        assertEquals(List.of(first.topic() + " Another phone wants to pay from your account"), told());
        assertEquals(a, ask(second), "asking again is the same request");
        assertTrue(told().isEmpty(), "and tells nobody twice");
        var w = links.waiting(ACCOUNT).getFirst();
        assertEquals(second.id() + " " + a.code(), w.device_id() + " " + w.code());

        UUID r = a.request();
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, second.id(), true, second.says(r, second, true)), "it can't let itself in");
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, first.id(), true, second.says(r, second, true)), "nor in the other's name");
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, first.id(), true, first.says(r, second, false)), "a no is not a yes");
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, first.id(), true, first.says(r, thief, true)), "nor is a yes to another phone");
        assertEquals(Answer.NOT_YOURS, links.answer(UUID.randomUUID(), r, first.id(), true, first.says(r, second, true)));
        assertEquals(List.of(first.id()), linked());
        assertEquals(Answer.DONE, links.answer(ACCOUNT, r, first.id(), true, first.says(r, second, true)));
        assertEquals(List.of(first.id(), second.id()), linked());
        assertEquals(List.of(first.topic() + " A phone was linked to your account"), told());
        assertTrue(ask(second).linked(), "how it hears of the yes");
        assertEquals(List.of(first.id() + " unproven", second.id() + " TEE"),
                rows("SELECT device_id || ' ' || coalesce(key_held, 'unproven') FROM core.payment_device ORDER BY device_id"), "what each showed about its key");
        assertEquals(Answer.GONE, links.answer(ACCOUNT, r, first.id(), false, first.says(r, second, false)));
        assertTrue(links.waiting(ACCOUNT).isEmpty());

        // the same name with another key is another phone
        Phone copy = Phone.make(second.id());
        assertFalse(ask(copy).linked());
    }

    @Test
    void aNoEndsTheRequestAndSoDoesTime() {
        ask(first);
        UUID r = ask(thief).request();
        assertEquals(Answer.DONE, links.answer(ACCOUNT, r, first.id(), false, first.says(r, thief, false)));
        assertEquals(List.of(first.id()), linked());
        UUID again = ask(thief).request();
        assertFalse(again.equals(r));
        PaymentDevicesTest.write("UPDATE core.phone_link SET asked_at = asked_at - interval '26 hours'");
        assertEquals(Answer.GONE, links.answer(ACCOUNT, again, first.id(), true, first.says(again, thief, true)));
        for (int i = 0; i < PhoneLinks.A_DAY; i++) ask(Phone.make("phone-many-" + i));
        assertThrows(PhoneLinks.Refused.class, () -> ask(Phone.make("phone-many-x")), "nobody is asked until they give in");
    }

    @Test
    void takingAllPhonesAwayIsNoWayIn() {
        ask(first);
        assertTrue(links.remove(ACCOUNT, first.id()));
        assertFalse(links.remove(ACCOUNT, first.id()));
        assertEquals(List.of(first.topic() + " A phone was removed from your account"), told());
        Asked a = ask(thief);
        assertFalse(a.linked());
        assertNotNull(a.freeAt());
        assertEquals(List.of(first.topic() + " Another phone wants to pay from your account"), told(), "the removed phone hears of it");
        UUID r = a.request();
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, first.id(), true, first.says(r, thief, true)), "whoever holds a removed phone can't say yes");
        assertEquals(Answer.DONE, links.answer(ACCOUNT, r, first.id(), false, first.says(r, thief, false)), "but its owner can say no");
        assertTrue(linked().isEmpty());

        r = ask(second).request();
        PaymentDevicesTest.write("UPDATE core.payment_device SET revoked_at = revoked_at - interval '24 hours'");
        assertEquals(Answer.NOT_YOURS, links.answer(ACCOUNT, r, first.id(), false, first.says(r, second, false)), "and not for ever: it may be the stolen one");
        assertTrue(ask(second).linked(), "the time has passed");
        assertEquals(List.of(second.id()), linked());
        assertTrue(links.waiting(ACCOUNT).isEmpty());
    }

    @Test
    void ofManyThatAskToBeTheFirstOneIs() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var all = new ArrayList<java.util.concurrent.Future<Asked>>();
            for (int i = 0; i < 4; i++) {
                Phone p = Phone.make("phone-race-" + i);
                all.add(pool.submit(() -> ask(p)));
            }
            int in = 0;
            for (var f : all) if (f.get().linked()) in++;
            assertEquals(1, in);
        }
        assertEquals(1, linked().size());
    }

    @Test
    void noticesAreSentOnceTheServerAnswers() throws Exception {
        var got = new ArrayList<String>();
        int[] status = {503};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            got.add(x.getRequestURI().getPath() + " " + x.getRequestHeaders().getFirst("Title"));
            x.getRequestBody().readAllBytes();
            x.sendResponseHeaders(status[0], -1);
            x.close();
        });
        s.start();
        try {
            PushNotices push = new PushNotices();
            push.db = db();
            push.url = Optional.of("http://127.0.0.1:" + s.getAddress().getPort());
            ask(first);
            links.remove(ACCOUNT, first.id());
            push.send();
            assertEquals(1, rows("SELECT id::text FROM core.push_notice").size(), "it waits");
            status[0] = 200;
            push.send();
            push.send();
            assertEquals(List.of("/" + first.topic() + " A phone was removed from your account"), got.subList(1, got.size()));
        } finally {
            s.stop(0);
        }
    }
}
