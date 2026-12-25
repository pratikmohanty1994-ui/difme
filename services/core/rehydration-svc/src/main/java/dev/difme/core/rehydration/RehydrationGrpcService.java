package dev.difme.core.rehydration;

import dev.difme.grpc.payments.v1.CheckCatchUpRequest;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.PaymentDeviceService;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.RehydrateResponse;
import dev.difme.grpc.payments.v1.RehydrationService;
import io.agroal.api.AgroalDataSource;
import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.grpc.GrpcClient;
import io.quarkus.grpc.GrpcService;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Catch-up of a phone that was offline (PDF §7.3, ADR-016). Core checks that the request is a registered phone's own and
 * merges its wallet with the bank's; this service adds what became of the account's payments. It keeps nothing: the
 * phone sends the position of the last answer it has applied and stored, so an answer that got lost is given again.
 */
@GrpcService
public class RehydrationGrpcService implements RehydrationService {
    private static final Logger LOG = Logger.getLogger(RehydrationGrpcService.class);
    private static final int MAX_OUTCOMES = 200, MAX_CHANGES = 48 * 1024;

    @Inject MeterRegistry metrics;
    @Inject AgroalDataSource db;
    @GrpcClient("core") PaymentDeviceService devices;

    @Override
    public Multi<RehydrateResponse> rehydrate(Multi<RehydrateRequest> requests) {
        return requests.emitOn(Infrastructure.getDefaultWorkerPool()).onItem().transform(this::handle);
    }

    RehydrateResponse handle(RehydrateRequest req) {
        Timer.Sample t = Timer.start(metrics);
        if (req.getAutomergeChanges().size() > MAX_CHANGES || req.getWalletHeads().size() > 4096)
            throw Status.INVALID_ARGUMENT.withDescription("too much in one request").asRuntimeException();
        CheckCatchUpResponse core = devices.checkCatchUp(CheckCatchUpRequest.newBuilder().setRequest(req).build())
                .await().atMost(Duration.ofSeconds(8));   // refusals pass through to the caller
        // what was paid before the phone was registered is not its business
        long from = Math.max(req.getPosition(), core.getRegisteredAtMs() * 1000);
        try (Connection c = db.getConnection()) {
            Outcomes.Page page = Outcomes.read(c, UUID.fromString(req.getClientId()), from, MAX_OUTCOMES);
            t.stop(Timer.builder("difme_rehydration_seconds").publishPercentileHistogram().register(metrics));
            return RehydrateResponse.newBuilder().addAllOutcomes(page.outcomes()).setPosition(page.next()).setSnapshotComplete(page.complete())
                    .setWallet(core.getWallet()).build();
        } catch (SQLException e) {
            LOG.warnf("catch-up failed: %s", e.toString());
            throw Status.UNAVAILABLE.withDescription("try again").asRuntimeException();
        }
    }
}
