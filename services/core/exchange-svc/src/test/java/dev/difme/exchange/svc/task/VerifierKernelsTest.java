package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class VerifierKernelsTest {
    @Test
    void theNodeIsAskedOncePerTtlAndItsSilenceIsA503() {
        AtomicInteger asked = new AtomicInteger();
        AtomicLong now = new AtomicLong(1);
        List<VerifierKernels.Kernel> served = List.of(new VerifierKernels.Kernel("smt-model", 1, TaskMarketTest.KERNEL));
        VerifierKernels k = new VerifierKernels(() -> {
            if (asked.incrementAndGet() > 1) throw new IllegalStateException("UNAVAILABLE");
            return served;
        }, now::get);
        assertEquals(served, k.get());
        now.addAndGet(VerifierKernels.TTL_MS - 1);
        assertEquals(served, k.get());
        assertEquals(1, asked.get());
        now.incrementAndGet();   // an old answer is not passed off as current: a draft would pin a kernel nobody serves
        assertEquals(503, assertThrows(TaskMarket.Refused.class, k::get).status);
    }
}
