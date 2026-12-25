package dev.difme.core.saga;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.core.saga.lending.LoanEventsConsumer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The rails profile is installed after this service has started: its settings count from then on. */
class LateSettingsTest {
    @Test
    void aSettingThatComesLaterIsUsedOnce() {
        var setting = new AtomicReference<String>();
        List<String> before = new ArrayList<>(), after = new ArrayList<>(), made = new ArrayList<>();
        var c = WorkerSetup.<String>whenSet(setting::get, before::add, v -> { made.add(v); return after::add; });
        c.accept("one");
        setting.set("kafka:9092");
        c.accept("two");
        setting.set("other:9092");
        c.accept("three");
        assertEquals(List.of("one"), before);
        assertEquals(List.of("two", "three"), after);
        assertEquals(List.of("kafka:9092"), made);
    }

    @Test
    void theEventsAreWaitedForUntilThereIsAnAddress() throws Exception {
        var follower = new LoanEventsConsumer(() -> null, () -> null, () -> null, a -> { });
        Thread t = Thread.ofPlatform().daemon().start(follower);
        t.join(300);
        assertTrue(t.isAlive(), "it gave up without an address");
        follower.stop();
        t.interrupt();
        t.join(2_000);
        assertFalse(t.isAlive(), "it did not stop");
    }
}
