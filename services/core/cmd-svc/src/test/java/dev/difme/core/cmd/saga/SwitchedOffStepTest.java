package dev.difme.core.cmd.saga;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.cmd.flags.Flags;
import dev.difme.core.common.saga.PaymentActivities;
import dev.difme.core.common.saga.TransferInput;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestActivityEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Flag kill-saga-step: the step isn't done, and the workflow is told not to try again (it then refunds). */
class SwitchedOffStepTest {
    private static final TransferInput IN = new TransferInput("0193f0a0-0000-7000-8000-000000000001", "k", "a", "b", 100, "INR", "bank-b", "t");

    private static PaymentActivities steps(TestActivityEnvironment env, String off) {
        PaymentActivitiesImpl impl = new PaymentActivitiesImpl();   // no ledger, no database: a step that ran would fail differently
        impl.flags = new Flags() { @Override public String killedSagaStep() { return off; } };
        env.registerActivitiesImplementations(impl);
        return env.newActivityStub(PaymentActivities.class);
    }

    @Test
    void aSwitchedOffStepIsNotDoneAndNotRetried() throws Exception {
        Map<String, Consumer<PaymentActivities>> steps = Map.of(
                "debit-account", s -> s.debitSource(IN), "reserve-settlement", s -> s.reserveSettlement(IN),
                "notify-target-bank", s -> s.notifyTargetBank(IN), "credit-beneficiary", s -> s.creditBeneficiary(IN));
        String flags = Files.readString(Path.of("../../../config/flags/flags.json"));
        for (var step : steps.entrySet()) {
            assertTrue(flags.contains('"' + step.getKey() + '"'), step.getKey() + " can't be chosen in flags.json");
            for (String off : List.of(step.getKey(), "")) {
                TestActivityEnvironment env = TestActivityEnvironment.newInstance();
                try {
                    PaymentActivities s = steps(env, off);
                    var e = assertThrows(ActivityFailure.class, () -> step.getValue().accept(s));
                    ApplicationFailure why = (ApplicationFailure) e.getCause();
                    assertEquals(!off.isEmpty(), PaymentActivitiesImpl.SWITCHED_OFF.equals(why.getType()), step.getKey() + ": " + why);
                    if (!off.isEmpty()) assertTrue(why.isNonRetryable());
                } finally {
                    env.close();
                }
            }
        }
    }
}
