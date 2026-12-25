package dev.difme.core.cmd.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class PaymentDevicesTest {
    static final UUID ACCOUNT = UUID.fromString(SignedIntentTest.payment().getDebitAccountId()), OTHER = UUID.randomUUID();
    static final String SCHEMA = schema();
    final PaymentDevices devices = new PaymentDevices();
    String url = System.getenv("BULK_TEST_DB");

    static String schema() {
        try {
            return "CREATE SCHEMA IF NOT EXISTS core; DROP TABLE IF EXISTS core.payment_device, core.offline_move, core.wallet_replica, core.payment, core.phone_link, core.push_notice; "
                    + "CREATE TABLE core.payment (payment_id uuid PRIMARY KEY, status varchar(20) NOT NULL); "
                    + Files.readString(Path.of("src/main/resources/db/migration/V7__payment_device.sql")) + Files.readString(Path.of("src/main/resources/db/migration/V8__offline_reserve.sql"))
                    + Files.readString(Path.of("src/main/resources/db/migration/V10__phone_links.sql")) + Files.readString(Path.of("src/main/resources/db/migration/V11__key_proof.sql"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void register(UUID account, String device) {
        write("INSERT INTO core.payment_device (account_id, device_id, public_key) VALUES (?, ?, ?) ON CONFLICT (account_id, device_id) DO UPDATE SET registered_at = now(), revoked_at = NULL",
                account, device, SignedIntentTest.KEY);
    }

    static boolean revoke(UUID account, String device) {
        return write("UPDATE core.payment_device SET revoked_at = now() WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL", account, device) == 1;
    }

    static int write(String sql, Object... args) {
        try (Connection c = DriverManager.getConnection(System.getenv("BULK_TEST_DB"))) {
            return PhoneLinks.update(c, sql, args);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        devices.metrics = new SimpleMeterRegistry();
        devices.releaseAfter = Duration.ofDays(7);
        devices.db = (AgroalDataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AgroalDataSource.class}, (p, m, a) -> {
            if (m.getName().equals("getConnection")) return DriverManager.getConnection(url);
            throw new UnsupportedOperationException(m.getName());
        });
        try (Connection c = DriverManager.getConnection(url); var s = c.createStatement()) {
            s.execute(SCHEMA);
        }
    }

    @Test
    void onlyTheAccountsOwnPhoneMayPay() {
        SubmitPaymentRequest p = SignedIntentTest.payment();
        String stranger = "not signed by a device registered for the account";
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "nobody registered it");
        PaymentDevicesTest.register(OTHER, p.getDeviceId());
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "registered, but for another account");

        PaymentDevicesTest.register(ACCOUNT, p.getDeviceId());
        assertNull(devices.refusal(p, ACCOUNT));
        assertEquals(stranger, devices.refusal(p.toBuilder().clearIntentSignature().build(), ACCOUNT));
        assertEquals(stranger, devices.refusal(p.toBuilder().setDeviceId("").build(), ACCOUNT));
        assertEquals("a phone's payment names no bank", devices.refusal(p.toBuilder().setTargetBank("HDFC").build(), ACCOUNT));
        assertEquals(p.getDeviceId(), devices.of(ACCOUNT).getFirst().device_id());

        assertTrue(PaymentDevicesTest.revoke(ACCOUNT, p.getDeviceId()));
        assertFalse(PaymentDevicesTest.revoke(ACCOUNT, p.getDeviceId()));
        assertNull(devices.refusal(p, ACCOUNT), "removed, but signed before that");
        removedAt(Instant.ofEpochMilli(p.getClientTimestampMs() - 1));
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "signed after it was removed");
        removedAt(Instant.now().minus(Duration.ofDays(8)));
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "too late");
        removedAt(Instant.now());
        assertTrue(devices.of(ACCOUNT).isEmpty());
        assertEquals(p.getDeviceId(), devices.removed(ACCOUNT).getFirst().device_id());
        assertTrue(devices.removed(OTHER).isEmpty());
        PaymentDevicesTest.register(ACCOUNT, p.getDeviceId());
        assertNull(devices.refusal(p, ACCOUNT), "registered again");
        assertTrue(devices.removed(ACCOUNT).isEmpty());
    }

    private void removedAt(Instant at) {
        try (Connection c = DriverManager.getConnection(url); var s = c.prepareStatement("UPDATE core.payment_device SET revoked_at = ? WHERE account_id = ?")) {
            s.setTimestamp(1, java.sql.Timestamp.from(at));
            s.setObject(2, ACCOUNT);
            s.execute();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void onlyTheAccountsOwnPhoneMayCatchUp() {
        var r = SignedIntentTest.catchUp();
        assertNull(devices.registered(r, ACCOUNT));
        PaymentDevicesTest.register(OTHER, r.getDeviceId());
        assertNull(devices.registered(r, ACCOUNT), "registered, but for another account");
        PaymentDevicesTest.register(ACCOUNT, r.getDeviceId());
        assertTrue(Math.abs(devices.registered(r, ACCOUNT).toEpochMilli() - System.currentTimeMillis()) < 60_000);
        assertNull(devices.registered(r.toBuilder().setPosition(1).build(), ACCOUNT), "not what the phone signed");
        PaymentDevicesTest.revoke(ACCOUNT, r.getDeviceId());
        assertNull(devices.registered(r, ACCOUNT), "removed");
        assertEquals(4, devices.metrics.counter("difme_device_catch_ups_refused_total").count());
    }

    @Test
    void aDatabaseThatDoesNotAnswerIsNoYes() {
        url = "jdbc:postgresql://127.0.0.1:1/none";
        assertThrows(IllegalStateException.class, () -> devices.refusal(SignedIntentTest.payment(), ACCOUNT));
    }
}
