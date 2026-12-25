package dev.difme.core.rehydration;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;
import dev.difme.grpc.payments.v1.CheckCatchUpResponse;
import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.RehydrateResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.redis.datasource.hash.HashCommands;
import io.smallrye.mutiny.Uni;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;

class RehydrationGrpcServiceTest {
    static final String KEY = "rehydrate:confirmed:a:phone-1";
    final Map<String, Map<String, String>> valkey = new HashMap<>();
    final MockProducer<byte[], byte[]> brokers = new MockProducer<>(true, null, new ByteArraySerializer(), new ByteArraySerializer());
    Uni<CheckCatchUpResponse> core = Uni.createFrom().item(CheckCatchUpResponse.newBuilder().setRegisteredAtMs(0).build());
    int read;

    @SuppressWarnings("unchecked")
    private RehydrationGrpcService service() {
        var s = new RehydrationGrpcService();
        var hash = (HashCommands<String, String, String>) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {HashCommands.class}, (p, m, a) -> {
            if (m.getName().equals("hgetall")) return valkey.getOrDefault(a[0], Map.of());
            valkey.computeIfAbsent((String) a[0], k -> new HashMap<>()).putAll((Map<String, String>) a[1]);
            return 0L;
        });
        s.redis = (RedisDataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {RedisDataSource.class}, (p, m, a) -> hash);
        s.metrics = new SimpleMeterRegistry();
        s.changes = new WalletChanges();
        s.changes.producer = brokers;
        s.changes.topic = "crdt.deltas.v1";
        s.devices = r -> core;
        s.topic = MissedEventsTest.T;
        s.consumers = () -> { read++; return MissedEventsTest.topic(MissedEventsTest.LOG); };
        return s;
    }

    private static RehydrateRequest.Builder request() {
        return RehydrateRequest.newBuilder().setClientId("a").setDeviceId("phone-1");
    }

    @Test
    void whatAnAnswerCarriedCountsOnlyOnceThePhoneSaysSo() {
        var s = service();
        List<RehydrateResponse> first = s.handle(request().build());
        RehydrateResponse end = first.getLast();
        assertEquals(4, first.size());
        assertTrue(end.getSnapshotComplete());
        assertTrue(valkey.isEmpty(), "the answer may never have arrived");
        assertEquals(4, s.handle(request().build()).size(), "so it is given again");

        assertEquals(1, s.handle(request().putAllPositions(end.getPositionsMap()).build()).size());
        assertEquals(Map.of("0", "3", "1", "3"), valkey.get(KEY));
        assertEquals(1, s.handle(request().build()).size(), "a phone that lost its positions goes on from what it confirmed");
        assertEquals(4, s.handle(request().setDeviceId("phone-2").build()).size(), "the account's other phone has its own");
        assertEquals(4, s.handle(request().putPositions(0, 0).putPositions(1, 0).build()).size(), "the phone knows best what it has");
    }

    @Test
    void nobodyButTheAccountsPhoneGetsOrStoresAnything() {
        core = Uni.createFrom().failure(Status.PERMISSION_DENIED.asRuntimeException());
        var s = service();
        var e = assertThrows(StatusRuntimeException.class, () -> s.handle(request().putPositions(0, 3).setAutomergeChanges(ByteString.copyFromUtf8("x")).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
        assertTrue(read == 0 && valkey.isEmpty() && brokers.history().isEmpty());
    }

    @Test
    void walletChangesAreStoredBeforeAnythingIsAnswered() {
        var r = request().setAutomergeChanges(ByteString.copyFromUtf8("changes")).build();
        service().handle(r);
        assertEquals("a", new String(brokers.history().getFirst().key()));
        assertArrayEquals(r.toByteArray(), brokers.history().getFirst().value());

        brokers.sendException = new org.apache.kafka.common.errors.TimeoutException("no broker");
        var s = service();
        for (int i = 0; i < 6; i++) {   // more than there are readers: a failure gives its place back
            var e = assertThrows(StatusRuntimeException.class, () -> s.handle(r));
            assertEquals("try again", e.getStatus().getDescription());
        }
        assertThrows(StatusRuntimeException.class, () -> s.handle(request().setAutomergeChanges(ByteString.copyFrom(new byte[49 * 1024])).build()));
    }
}
