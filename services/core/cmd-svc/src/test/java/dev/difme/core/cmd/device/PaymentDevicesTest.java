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
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
class PaymentDevicesTest {
    static final UUID ACCOUNT = UUID.fromString(SignedIntentTest.payment().getDebitAccountId()), OTHER = UUID.randomUUID();
    final PaymentDevices devices = new PaymentDevices();
    String url = System.getenv("BULK_TEST_DB");

    @BeforeEach
    void setUp() throws Exception {
        devices.metrics = new SimpleMeterRegistry();
        devices.db = (AgroalDataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AgroalDataSource.class}, (p, m, a) -> {
            if (m.getName().equals("getConnection")) return DriverManager.getConnection(url);
            throw new UnsupportedOperationException(m.getName());
        });
        try (Connection c = DriverManager.getConnection(url); var s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS core; DROP TABLE IF EXISTS core.payment_device; "
                    + Files.readString(Path.of("src/main/resources/db/migration/V7__payment_device.sql")));
        }
    }

    @Test
    void onlyTheAccountsOwnPhoneMayPay() {
        SubmitPaymentRequest p = SignedIntentTest.payment();
        String stranger = "not signed by a device registered for the account";
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "nobody registered it");
        devices.register(OTHER, p.getDeviceId(), SignedIntentTest.KEY);
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "registered, but for another account");

        devices.register(ACCOUNT, p.getDeviceId(), SignedIntentTest.KEY);
        assertNull(devices.refusal(p, ACCOUNT));
        assertEquals(stranger, devices.refusal(p.toBuilder().clearIntentSignature().build(), ACCOUNT));
        assertEquals(stranger, devices.refusal(p.toBuilder().setDeviceId("").build(), ACCOUNT));
        assertEquals("a phone's payment names no bank", devices.refusal(p.toBuilder().setTargetBank("HDFC").build(), ACCOUNT));
        assertEquals(p.getDeviceId(), devices.of(ACCOUNT).getFirst().device_id());

        assertTrue(devices.revoke(ACCOUNT, p.getDeviceId()));
        assertFalse(devices.revoke(ACCOUNT, p.getDeviceId()));
        assertEquals(stranger, devices.refusal(p, ACCOUNT), "removed");
        assertTrue(devices.of(ACCOUNT).isEmpty());
        assertEquals(p.getDeviceId(), devices.removed(ACCOUNT).getFirst().device_id());
        assertTrue(devices.removed(OTHER).isEmpty());
        devices.register(ACCOUNT, p.getDeviceId(), SignedIntentTest.KEY);
        assertNull(devices.refusal(p, ACCOUNT), "registered again");
        assertTrue(devices.removed(ACCOUNT).isEmpty());
    }

    @Test
    void onlyTheAccountsOwnPhoneMayCatchUp() {
        var r = SignedIntentTest.catchUp();
        assertNull(devices.registered(r, ACCOUNT));
        devices.register(OTHER, r.getDeviceId(), SignedIntentTest.KEY);
        assertNull(devices.registered(r, ACCOUNT), "registered, but for another account");
        devices.register(ACCOUNT, r.getDeviceId(), SignedIntentTest.KEY);
        assertTrue(Math.abs(devices.registered(r, ACCOUNT).toEpochMilli() - System.currentTimeMillis()) < 60_000);
        assertNull(devices.registered(r.toBuilder().putPositions(0, 1).build(), ACCOUNT), "not what the phone signed");
        devices.revoke(ACCOUNT, r.getDeviceId());
        assertNull(devices.registered(r, ACCOUNT), "removed");
        assertEquals(4, devices.metrics.counter("difme_device_catch_ups_refused_total").count());
    }

    @Test
    void aDatabaseThatDoesNotAnswerIsNoYes() {
        url = "jdbc:postgresql://127.0.0.1:1/none";
        assertThrows(IllegalStateException.class, () -> devices.refusal(SignedIntentTest.payment(), ACCOUNT));
    }
}
