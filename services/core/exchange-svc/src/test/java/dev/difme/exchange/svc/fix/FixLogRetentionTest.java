package dev.difme.exchange.svc.fix;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FixLogRetentionTest {
    static final long H = 3_600_000;

    @Test
    void capsAtThePositionFromOneRetentionAgoAndSurvivesARestart() throws Exception {
        Path f = Files.createTempDirectory("fixlog").resolve("retention-marks.json");
        FixLogRetention r = new FixLogRetention(f, 24 * H);
        r.sample(0, Map.of(1L, 100L));
        r.sample(10 * H, Map.of(1L, 5_000L, 2L, 70L));
        assertEquals(0, r.caps(20 * H, List.of(1L, 2L)).get(1L), "nothing is a day old yet");
        assertEquals(100, r.caps(24 * H, List.of(1L)).get(1L));
        r.sample(30 * H, Map.of(1L, 9_000L, 2L, 800L));

        FixLogRetention again = new FixLogRetention(f, 24 * H);   // restart: marks come back from the file
        var caps = again.caps(35 * H, List.of(1L, 2L, 3L));
        assertEquals(5_000, caps.get(1L), "the newest sample at least a day old");
        assertEquals(70, caps.get(2L));
        assertEquals(0, caps.get(3L), "an unknown recording is capped at 0, never pruned uncapped");
    }
}
