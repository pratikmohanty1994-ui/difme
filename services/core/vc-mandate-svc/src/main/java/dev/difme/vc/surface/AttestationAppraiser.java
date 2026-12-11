package dev.difme.vc.surface;

import com.google.protobuf.ByteString;
import dev.difme.grpc.attestation.v1.AttestationVerifierServiceGrpc;
import dev.difme.grpc.attestation.v1.ChallengeRequest;
import dev.difme.grpc.attestation.v1.VerifyRequest;
import dev.difme.grpc.attestation.v1.VerifyResponse;
import io.quarkus.grpc.GrpcClient;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** The platform verifier (services/attestation, gRPC): device key, nonce freshness, approved binary hash, revocation. */
@ApplicationScoped
public class AttestationAppraiser implements EatAppraiser {
    @GrpcClient("attestation") AttestationVerifierServiceGrpc.AttestationVerifierServiceBlockingStub stub;

    @Override
    public Appraisal appraise(String deviceId, byte[] eat, byte[] nonce, String binarySha256) {
        try {
            VerifyResponse r = stub.withDeadlineAfter(3, TimeUnit.SECONDS).verify(VerifyRequest.newBuilder().setDeviceId(deviceId)
                    .setEatToken(ByteString.copyFrom(eat)).setNonce(ByteString.copyFrom(nonce)).setWasmModuleSha256(binarySha256).build());
            return new Appraisal(r.getTrusted(), List.copyOf(r.getFailedChecksList()));
        } catch (io.grpc.StatusRuntimeException e) {
            return new Appraisal(false, List.of("verifier_unavailable"));
        }
    }

    @Override
    public java.util.Optional<Challenge> challenge(String deviceId) {
        try {
            var r = stub.withDeadlineAfter(3, TimeUnit.SECONDS).challenge(ChallengeRequest.newBuilder().setDeviceId(deviceId).build());
            return java.util.Optional.of(new Challenge(r.getNonce().toByteArray(), r.getExpiresAtMs()));
        } catch (io.grpc.StatusRuntimeException e) {
            return java.util.Optional.empty();
        }
    }
}
