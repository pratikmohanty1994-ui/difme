package dev.difme.core.saga.kyc;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.core.common.Uuid7;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StepUpPublisherTest {
    @Test
    void aRetriedStepKeepsItsEventId() {
        Map<String, Object> event = Map.of("application_id", "a-1", "step", "vcip", "at", "2026-12-24T10:00:00Z");
        Map<String, String> h = StepUpPublisher.headers(event, "{\"step\":\"vcip\"}");
        assertTrue(h.keySet().containsAll(List.of("ce_specversion", "ce_id", "ce_source", "ce_type", "ce_time", "ce_traceparent", "ce_eventtimestamp")));
        assertTrue(Uuid7.isValid(h.get("ce_id")));
        assertTrue(h.get("ce_traceparent").matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
        assertEquals(h, StepUpPublisher.headers(event, "{\"step\":\"vcip\"}"));
        assertNotEquals(h.get("ce_id"), StepUpPublisher.headers(event, "{\"step\":\"otp\"}").get("ce_id"));
    }
}
