package dev.difme.exchange.svc.fix;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.svc.StateStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FixCredentialsTest {
    /** The kept JSON (hash and salt only) is enough for a restarted instance to accept the issued password. */
    @Test
    void survivesRestartThroughTheStore() throws Exception {
        Map<String, String> kept = new LinkedHashMap<>();
        var json = StateStore.JSON;
        FixCredentials a = new FixCredentials();
        a.attach(List.of(), (k, v) -> {
            try { kept.put(k, json.writeValueAsString(v)); } catch (Exception e) { throw new AssertionError(e); }
        });
        String p1 = a.issue("partner-1");
        a.issue("partner-2");
        String p2 = a.issue("partner-2");   // reissue replaces the old one
        assertEquals(2, kept.size());
        assertFalse(kept.values().stream().anyMatch(s -> s.contains(p1) || s.contains(p2)), "passwords are never kept");

        FixCredentials b = new FixCredentials();
        List<FixCredentials.Stored> loaded = new ArrayList<>();
        for (String s : kept.values()) loaded.add(json.readValue(s, FixCredentials.Stored.class));
        b.attach(loaded, (k, v) -> {});
        assertTrue(b.check("partner-1", p1));
        assertTrue(b.check("partner-2", p2));
        assertFalse(b.check("partner-1", p2));
        assertFalse(b.check("partner-3", p1));
        assertFalse(b.check("partner-1", null));
    }
}
