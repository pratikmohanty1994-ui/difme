package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** tasks.events.v1 outbox: kept per task before sending, emptied after the ack, in order through an outage, resent at start. */
class TaskEventsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String TASK = "0190a5e4-0000-7000-8000-000000000001";

    static void await(BooleanSupplier c) throws InterruptedException {
        long until = System.currentTimeMillis() + 10_000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("timed out");
            Thread.sleep(20);
        }
    }

    static TaskMarket.Transition transition(TaskMarket.State from, TaskMarket.State to, long paid) {
        return new TaskMarket.Transition(TASK, from, to, "spiffe://b", "spiffe://p", paid, 0, null, null, 1_800_000_000_000L);
    }

    @Test
    void eventsSurviveABrokerOutageInOrderAndKeepTheirIds() throws Exception {
        Map<String, TaskEvents.Pending> kept = new ConcurrentHashMap<>();
        List<TaskEvents.Pending> writes = new CopyOnWriteArrayList<>();
        List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
        List<String> payloads = new CopyOnWriteArrayList<>();
        AtomicInteger failuresLeft = new AtomicInteger(2);
        TaskEvents.Sink sink = (topic, e, h) -> {
            assertEquals("tasks.events.v1", topic);
            if (failuresLeft.getAndDecrement() > 0) throw new IllegalStateException("broker down");
            headers.add(h);
            payloads.add(e.payload());
        };
        try (TaskEvents ev = new TaskEvents(sink, "tasks.events.v1", "/difme/exchange-svc/tasks", p -> {
            kept.put(p.taskId(), p);
            writes.add(p);
        })) {
            ev.transitioned(transition(null, TaskMarket.State.OPEN, 0));
            ev.transitioned(transition(TaskMarket.State.SUBMITTED, TaskMarket.State.COMPLETED, 60_000));
            assertEquals(1, writes.get(0).events().size());   // kept before anything was sent
            assertEquals(2, writes.get(1).events().size());
            await(() -> headers.size() == 2 && kept.get(TASK).events().isEmpty());
            assertEquals(2, ev.failures());
            assertEquals(2, ev.sent());
        }
        // in order, the open first (no "from"), each with the AsyncAPI cloudEvent trait's required headers
        var open = JSON.readTree(payloads.get(0));
        assertTrue(open.path("from").isMissingNode());
        assertEquals("OPEN", open.get("to").asText());
        var done = JSON.readTree(payloads.get(1));
        assertEquals("SUBMITTED", done.get("from").asText());
        assertEquals("COMPLETED", done.get("to").asText());
        assertEquals(60_000, done.get("paid_minor").asLong());
        assertEquals(TASK, done.get("task_id").asText());
        Map<String, String> h = headers.get(1);
        for (String k : List.of("ce_specversion", "ce_id", "ce_source", "ce_type", "ce_time", "ce_traceparent", "ce_eventtimestamp"))
            assertTrue(h.containsKey(k), k);
        assertEquals(writes.get(1).events().get(1).id(), h.get("ce_id"));
        assertTrue(h.get("ce_id").matches(TaskMarket.UUID7));
        assertEquals("1.0", h.get("ce_specversion"));
        assertEquals(TaskEvents.TYPE, h.get("ce_type"));
        assertEquals("2027-01-15T08:00:00Z", h.get("ce_time"));
        assertTrue(h.get("ce_traceparent").matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
    }

    @Test
    void aRestartSendsOnlyThePendingEventsUnderTheirKeptIds() throws Exception {
        TaskEvents.Event e = new TaskEvents.Event(TaskEvents.uuid7(1), TASK, "{}", 1L, "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01");
        List<String> sent = new CopyOnWriteArrayList<>();
        Map<String, TaskEvents.Pending> kept = new ConcurrentHashMap<>();
        try (TaskEvents ev = new TaskEvents((topic, x, h) -> sent.add(h.get("ce_id")), "tasks.events.v1", "s", p -> kept.put(p.taskId(), p))) {
            ev.resend(List.of(new TaskEvents.Pending("done-task", List.of()), new TaskEvents.Pending(TASK, List.of(e))));
            await(() -> sent.size() == 1 && kept.containsKey(TASK));
            assertEquals(List.of(e.id()), sent);
            assertTrue(kept.get(TASK).events().isEmpty());
        }
    }
}
