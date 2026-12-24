package dev.difme.exchange.svc.task;

import com.google.protobuf.ByteString;
import dev.difme.grpc.verifier.v1.ChallengeRequest;
import dev.difme.grpc.verifier.v1.SubmitRequest;
import dev.difme.grpc.verifier.v1.VerifierServiceGrpc;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** {@link VerifierDispatch.Port} over gRPC (h2c inside the mesh; the node takes calls only from this workload). */
public final class GrpcVerifierPort implements VerifierDispatch.Port {
    /** Codes for a submission the node will never take as sent. */
    private static final Set<Status.Code> FINAL = Set.of(Status.Code.INVALID_ARGUMENT, Status.Code.FAILED_PRECONDITION,
            Status.Code.NOT_FOUND, Status.Code.PERMISSION_DENIED);

    private final VerifierServiceGrpc.VerifierServiceBlockingStub stub;

    public GrpcVerifierPort(VerifierServiceGrpc.VerifierServiceBlockingStub stub) { this.stub = stub; }

    @Override
    public byte[] challenge(String taskId) {
        try {
            return stub.withDeadlineAfter(5, TimeUnit.SECONDS).challenge(ChallengeRequest.newBuilder().setTaskId(taskId).build())
                    .getNonce().toByteArray();
        } catch (StatusRuntimeException e) {
            throw mapped(e);
        }
    }

    @Override
    public String submit(TaskMarket.Job job, byte[] nonce) {
        try {
            return stub.withDeadlineAfter(10, TimeUnit.SECONDS).submit(SubmitRequest.newBuilder().setTaskId(job.taskId())
                    .setTaskSpecJcs(ByteString.copyFrom(job.specJcs())).setArtifactDigest(job.artifactDigest())
                    .setArtifactUri(job.artifactUri()).setNonce(ByteString.copyFrom(nonce)).build()).getVerificationId();
        } catch (StatusRuntimeException e) {
            throw mapped(e);
        }
    }

    /** What the node serves ({@code Describe}). */
    public java.util.List<VerifierKernels.Kernel> kernels() {
        try {
            return stub.withDeadlineAfter(5, TimeUnit.SECONDS).describe(dev.difme.grpc.verifier.v1.DescribeRequest.getDefaultInstance()).getKernelsList()
                    .stream().map(k -> new VerifierKernels.Kernel(k.getName(), k.getTierValue(), k.getDigest())).toList();
        } catch (StatusRuntimeException e) {
            throw mapped(e);
        }
    }

    private static RuntimeException mapped(StatusRuntimeException e) {
        Status s = e.getStatus();
        String why = s.getCode() + (s.getDescription() == null ? "" : ": " + s.getDescription());
        return FINAL.contains(s.getCode()) ? new VerifierDispatch.Rejected(why) : new IllegalStateException("verifier node: " + why, e);
    }
}
