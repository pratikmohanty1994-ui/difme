package dev.difme.core.rehydration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.PaymentOutcome;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.RehydrateResponse;
import dev.difme.grpc.payments.v1.WalletUpdate;
import io.agroal.api.AgroalDataSource;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.smallrye.mutiny.Uni;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

class RehydrationGrpcServiceTest {
    static final UUID ACCOUNT = UUID.randomUUID(), OTHER = UUID.randomUUID();
    static final String DB = System.getenv("BULK_TEST_DB");
    static final WalletUpdate WALLET = WalletUpdate.newBuilder().setChanges(ByteString.copyFromUtf8("c")).setComplete(true).build();
    Uni<CheckCatchUpResponse> core = Uni.createFrom().item(CheckCatchUpResponse.newBuilder().setRegisteredAtMs(1).setWallet(WALLET).build());
    String url = DB;

    private RehydrationGrpcService service() {
        var s = new RehydrationGrpcService();
        s.metrics = new SimpleMeterRegistry();
        s.devices = r -> core;
        s.db = (AgroalDataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {AgroalDataSource.class}, (p, m, a) -> DriverManager.getConnection(url));
        return s;
    }

    private static RehydrateRequest at(long position) {
        return RehydrateRequest.newBuilder().setClientId(ACCOUNT.toString()).setDeviceId("phone-1").setPosition(position).build();
    }

    @BeforeEach
    void schema() throws Exception {
        if (DB == null) return;
        String v1 = Files.readString(Path.of("../cmd-svc/src/main/resources/db/migration/V1__core_schema.sql"));
        String table = v1.substring(v1.indexOf("CREATE TABLE read.payment_view"));
        sql("CREATE SCHEMA IF NOT EXISTS read; DROP TABLE IF EXISTS read.payment_view; " + table.substring(0, table.indexOf(";") + 1)
                + Files.readString(Path.of("../cmd-svc/src/main/resources/db/migration/V9__catch_up_index.sql")));
    }

    private static void sql(String s) throws SQLException {
        try (Connection c = DriverManager.getConnection(DB); var q = c.createStatement()) { q.execute(s); }
    }

    private static String paid(UUID account, String status, String ago) throws SQLException {
        UUID key = UUID.randomUUID();
        sql("INSERT INTO read.payment_view (payment_id, status, amount_minor, currency, channel, debit_account_id, credit_account_id, version, updated_at, idempotency_key, projected_at) VALUES "
                + "(gen_random_uuid(), '" + status + "', 1, 'INR', 'MOBILE', '" + account + "', gen_random_uuid(), 1, '', '" + key + "', now() - interval '" + ago + "')");
        return key.toString();
    }

    private static List<String> keys(RehydrateResponse r) { return r.getOutcomesList().stream().map(PaymentOutcome::getIdempotencyKey).toList(); }

    @Test
    @EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
    void aPhoneHearsOfItsAccountsPaymentsFromWhereItGotTo() throws Exception {
        String old = paid(ACCOUNT, "REJECTED", "1 day"), fresh = paid(ACCOUNT, "COMPLETED", "1 second");
        paid(OTHER, "COMPLETED", "1 hour");
        RehydrateResponse r = service().handle(at(0));
        assertEquals(List.of(old, fresh), keys(r));
        assertEquals(List.of("REJECTED", "COMPLETED"), r.getOutcomesList().stream().map(PaymentOutcome::getStatus).toList());
        assertTrue(r.getSnapshotComplete());
        assertEquals(WALLET, r.getWallet());

        RehydrateResponse next = service().handle(at(r.getPosition()));
        assertEquals(List.of(fresh), keys(next), "the last two minutes come again: something may have been committing");
        assertTrue(next.getPosition() >= r.getPosition());
        core = Uni.createFrom().item(CheckCatchUpResponse.newBuilder().setRegisteredAtMs(System.currentTimeMillis() - 60_000).build());
        assertEquals(List.of(fresh), keys(service().handle(at(0))), "nothing from before the phone was registered");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BULK_TEST_DB", matches = ".+", disabledReason = "needs a PostgreSQL: BULK_TEST_DB=jdbc:postgresql://…?user=…")
    void aLongAbsenceIsReadInPages() throws Exception {
        for (int i = 0; i < 7; i++) paid(ACCOUNT, "COMPLETED", (100 - i) + " minutes");
        try (Connection c = DriverManager.getConnection(DB)) {
            long at = 0;
            int seen = 0, pages = 0;
            Outcomes.Page p;
            do {
                p = Outcomes.read(c, ACCOUNT, at, 3);
                assertTrue(p.next() > at);
                at = p.next();
                seen += p.outcomes().size();
                pages++;
            } while (!p.complete());
            assertEquals(7, seen);
            assertEquals(3, pages);
            assertTrue(Outcomes.read(c, ACCOUNT, at, 3).outcomes().isEmpty());
        }
    }

    @Test
    void nobodyButTheAccountsPhoneGetsAnything() {
        core = Uni.createFrom().failure(Status.PERMISSION_DENIED.asRuntimeException());
        url = "jdbc:postgresql://127.0.0.1:1/none";
        var e = assertThrows(StatusRuntimeException.class, () -> service().handle(at(0)));
        assertEquals(Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
    }

    @Test
    void anOutageIsTheHubsToReportAndTooMuchIsRefused() {
        url = "jdbc:postgresql://127.0.0.1:1/none";
        assertEquals(Status.Code.UNAVAILABLE, assertThrows(StatusRuntimeException.class, () -> service().handle(at(0))).getStatus().getCode());
        var big = at(0).toBuilder().setAutomergeChanges(ByteString.copyFrom(new byte[49 * 1024])).build();
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class, () -> service().handle(big)).getStatus().getCode());
        assertFalse(big.getAutomergeChanges().isEmpty());
    }
}
