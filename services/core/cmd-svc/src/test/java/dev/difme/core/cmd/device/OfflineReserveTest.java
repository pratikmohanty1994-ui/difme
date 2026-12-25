package dev.difme.core.cmd.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.cmd.device.OfflineReserve.Refused;
import dev.difme.core.cmd.ledger.LedgerClient.LedgerRejected;
import dev.difme.core.common.Uuid7;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class OfflineReserveTest {
    static final UUID ACCOUNT = UUID.randomUUID();
    static final String A = "phone-aaaa", B = "phone-bbbb";
    static final String URL = System.getenv("BULK_TEST_DB");

    /** The ledger's rules: an id moves money once, one that was refused never does, no account pays more than it holds. */
    static final class FakeLedger implements OfflineReserve.Ledger {
        final Map<UUID, Long> held = new HashMap<>(Map.of(ACCOUNT, 10_000L));
        final Set<UUID> done = new HashSet<>(), refused = new HashSet<>();
        boolean down, answerLost;

        @Override public synchronized void openReserve(UUID a) { up(); held.putIfAbsent(a, 0L); }

        @Override public synchronized void move(UUID id, UUID from, UUID to, long amount) {
            up();
            if (!done.contains(id)) {
                if (refused.contains(id) || held.getOrDefault(from, 0L) < amount) {
                    refused.add(id);
                    throw new LedgerRejected("ExceedsCredits");
                }
                held.merge(from, -amount, Long::sum);
                held.merge(to, amount, Long::sum);
                done.add(id);
            }
            if (answerLost) throw new IllegalStateException("timeout");
        }

        @Override public synchronized long available(UUID a) { up(); return held.getOrDefault(a, 0L); }

        private void up() { if (down) throw new IllegalStateException("no ledger"); }
    }

    final FakeLedger ledger = new FakeLedger();
    final OfflineReserve reserve = new OfflineReserve();
    final PaymentDevices devices = new PaymentDevices();
    Map<String, Long> grants, givenBack = Map.of();

    @BeforeEach
    void setUp() throws Exception {
        reserve.db = devices.db = (AgroalDataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AgroalDataSource.class}, (p, m, a) -> DriverManager.getConnection(URL));
        reserve.metrics = devices.metrics = new SimpleMeterRegistry();
        reserve.ledger = ledger;
        reserve.maxPerPhone = 5_000;
        reserve.maxPerAccount = 8_000;
        reserve.releaseAfter = devices.releaseAfter = Duration.ofDays(7);
        reserve.engine = r -> {
            grants = r.grants();
            return new WalletReplicaClient.Answer(new byte[] {1}, new byte[0], true, List.of(), givenBack);
        };
        sql(PaymentDevicesTest.SCHEMA);
        for (String d : List.of(A, B)) devices.register(ACCOUNT, d, SignedIntentTest.KEY);
    }

    private static void sql(String s) {
        try (Connection c = DriverManager.getConnection(URL); var q = c.createStatement()) {
            q.execute(s);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static UUID key() { return Uuid7.of(Instant.now(), ThreadLocalRandom.current()); }

    private long held(String device) { return ledger.available(OfflineReserve.of(ACCOUNT, device)); }

    private Map<String, Long> granted() {
        reserve.merge(ACCOUNT, A, new byte[0], List.of());
        return grants;
    }

    /** As if a minute had passed since the last thing that happened. */
    private void later() {
        sql("UPDATE core.offline_move SET created_at = created_at - interval '1 minute'");
        reserve.sweep();
    }

    private static int refused(org.junit.jupiter.api.function.Executable e) { return assertThrows(Refused.class, e).status; }

    @Test
    void moneyIsSetAsideOnceAndOnlyThenGranted() {
        UUID k = key();
        assertTrue(reserve.setAside(k, ACCOUNT, A, 3_000));
        assertTrue(reserve.setAside(k, ACCOUNT, A, 3_000), "the same request again");
        assertEquals(3_000, held(A));
        assertEquals(7_000, ledger.available(ACCOUNT));
        assertEquals(Map.of(A, 3_000L), granted());
        assertEquals(422, refused(() -> reserve.setAside(k, ACCOUNT, A, 2_000)));
        assertEquals(422, refused(() -> reserve.setAside(k, ACCOUNT, B, 3_000)));
        assertEquals(400, refused(() -> reserve.setAside(key(), ACCOUNT, A, 0)));
        assertEquals(404, refused(() -> reserve.setAside(key(), ACCOUNT, "phone-none", 10)));
        assertEquals(3_000, reserve.held(ACCOUNT).get(A).amount());
    }

    @Test
    void anAnswerThatGotLostIsFinishedLater() {
        ledger.answerLost = true;
        UUID k = key();
        assertFalse(reserve.setAside(k, ACCOUNT, A, 3_000));
        assertEquals(Map.of(A, 0L), granted(), "not known to be there: no rights");
        assertEquals(409, refused(() -> reserve.setAside(key(), ACCOUNT, A, 2_500)), "counted against the cap meanwhile");
        ledger.answerLost = false;
        later();
        assertEquals(3_000, held(A));
        assertEquals(Map.of(A, 3_000L), granted());
        assertTrue(reserve.setAside(k, ACCOUNT, A, 3_000));
        assertEquals(3_000, held(A));
    }

    @Test
    void whatTheLedgerRefusesIsNeverGranted() {
        ledger.held.put(ACCOUNT, 100L);
        UUID k = key();
        assertEquals(409, refused(() -> reserve.setAside(k, ACCOUNT, A, 3_000)));
        ledger.held.put(ACCOUNT, 10_000L);
        assertEquals(409, refused(() -> reserve.setAside(k, ACCOUNT, A, 3_000)), "that request is over");
        later();
        assertEquals(Map.of(A, 0L), granted());
        assertEquals(0, held(A));
    }

    @Test
    void theCapsHoldForRequestsThatComeAtOnce() throws Exception {
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Callable<Boolean>> all = new java.util.ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String device = i % 2 == 0 ? A : B;
                all.add(() -> {
                    try {
                        return reserve.setAside(key(), ACCOUNT, device, 1_500);
                    } catch (RuntimeException e) {
                        return false;   // over the cap, or still in conflict after the last attempt
                    }
                });
            }
            for (Future<Boolean> f : pool.invokeAll(all)) f.get();
        }
        assertTrue(held(A) <= 5_000 && held(B) <= 5_000 && held(A) + held(B) <= 8_000, held(A) + " " + held(B));
        assertTrue(held(A) + held(B) > 0);
        assertEquals(10_000, held(A) + held(B) + ledger.available(ACCOUNT));
    }

    @Test
    void rightsGivenBackReturnTheMoneyOnce() {
        reserve.setAside(key(), ACCOUNT, A, 3_000);
        givenBack = Map.of(A, 1_000L);
        ledger.answerLost = true;
        granted();
        granted();
        ledger.answerLost = false;
        later();
        assertEquals(2_000, held(A));
        assertEquals(8_000, ledger.available(ACCOUNT));
        givenBack = Map.of(A, 1_200L);
        granted();
        assertEquals(1_800, held(A));
        assertEquals(Map.of(A, 3_000L), granted(), "the phone's own entry takes off what it gave back");
        // a phone that lies gets no more than there is, and nothing of the other's
        reserve.setAside(key(), ACCOUNT, B, 500);
        givenBack = Map.of(A, 9_000L);
        granted();
        granted();
        assertEquals(0, held(A));
        assertEquals(500, held(B));
    }

    @Test
    void aRemovedPhonesRestGoesBackWhenNothingCanArriveAnyMore() {
        reserve.setAside(key(), ACCOUNT, A, 3_000);
        devices.revoke(ACCOUNT, A);
        assertEquals(404, refused(() -> reserve.setAside(key(), ACCOUNT, A, 10)));
        sql("UPDATE core.payment_device SET revoked_at = now() - interval '7 days 30 minutes' WHERE device_id = '" + A + "'");
        later();
        assertEquals(3_000, held(A), "a payment taken in the last moment may still be on its way");
        assertTrue(reserve.held(ACCOUNT).get(A).released().isAfter(Instant.now()));

        sql("UPDATE core.payment_device SET revoked_at = now() - interval '8 days' WHERE device_id = '" + A + "'");
        sql("INSERT INTO core.payment (payment_id, status, source_account_id) VALUES (gen_random_uuid(), 'ACCEPTED', '" + OfflineReserve.of(ACCOUNT, A) + "')");
        later();
        assertEquals(3_000, held(A), "one is on its way");
        ledger.move(key(), OfflineReserve.of(ACCOUNT, A), UUID.randomUUID(), 1_000);
        sql("UPDATE core.payment SET status = 'COMPLETED'");
        ledger.answerLost = true;
        later();
        assertEquals(1_000L, reserve.merge(ACCOUNT, B, new byte[0], List.of()) == null ? 0 : grants.get(A), "its rights are gone before the money is known to be");
        ledger.answerLost = false;
        later();
        later();
        assertEquals(0, held(A));
        assertEquals(9_000, ledger.available(ACCOUNT));

        // linked again: starts from what is set aside from now on
        devices.register(ACCOUNT, A, SignedIntentTest.KEY);
        reserve.setAside(key(), ACCOUNT, A, 400);
        later();
        assertEquals(400, held(A));
        assertEquals(1_400L, granted().get(A), "1,000 of it are the payment the phone has in its wallet");
    }

    @Test
    void anOverstepOrAnOutageGrantsNothing() {
        reserve.engine = r -> { throw new jakarta.ws.rs.WebApplicationException(422); };
        assertThrows(jakarta.ws.rs.WebApplicationException.class, this::granted);
        ledger.down = true;
        assertThrows(IllegalStateException.class, this::granted);
        assertFalse(reserve.setAside(key(), ACCOUNT, A, 10), "taken, not made");
        ledger.down = false;
        assertEquals(0, held(A));
        later();
        assertEquals(10, held(A));
    }
}
