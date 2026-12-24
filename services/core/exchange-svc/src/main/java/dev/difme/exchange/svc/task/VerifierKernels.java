package dev.difme.exchange.svc.task;

import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The kernels the verifier node serves (its {@code Describe}), published for buyers: a TaskSpec pins one of them by its
 * digest, so a buyer knows before funding exactly what will judge the work (ADR-037). Kept for {@link #TTL_MS}.
 */
public final class VerifierKernels {
    static final long TTL_MS = 60_000;

    public record Kernel(String name, int tier, String digest) {}

    private record Read(List<Kernel> kernels, long atMs) {}

    private final Supplier<List<Kernel>> source;
    private final LongSupplier clockMs;
    private volatile Read last;

    public VerifierKernels(Supplier<List<Kernel>> source, LongSupplier clockMs) {
        this.source = source;
        this.clockMs = clockMs;
    }

    /** What the node serves, asked at most every {@link #TTL_MS}; a 503 when it does not answer. */
    public List<Kernel> get() {
        Read r = last;
        long now = clockMs.getAsLong();
        if (r != null && now - r.atMs() < TTL_MS) return r.kernels();
        try {
            r = new Read(List.copyOf(source.get()), now);
        } catch (RuntimeException e) {
            throw new TaskMarket.Refused(503, "the verifier node does not answer: " + e.getMessage());
        }
        last = r;
        return r.kernels();
    }
}
