package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.jboss.logging.Logger;

/**
 * {@code tasks.events.v1} (api/asyncapi/difme.asyncapi.yaml, TaskTransitioned): one CloudEvent per task transition,
 * keyed by task id, for the agent-integrity rule and the Iceberg archive.
 *
 * <p>Outbox: a task's unsent events are kept as one {@link Pending} record per task (StateStore kind
 * {@code taskevents}) before they are queued, and removed from it once the broker acknowledged them. A crash or a
 * broker outage delays events but loses none: at start every pending event is queued again. The record of a task whose
 * events have all gone out is empty, so the outbox grows with the number of tasks, not of events.
 *
 * <p>The market never waits for the broker: one sender thread does, in order, retrying the event at the head with
 * backoff, so a task's events reach the topic in the order they happened. A redelivered event keeps its {@code ce_id};
 * consumers drop duplicates on it (their inbox key).
 */
public final class TaskEvents implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TaskEvents.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String TYPE = "dev.difme.task.transitioned.v1";
    static final long MAX_BACKOFF_MS = 30_000;

    /** One event, as it is (or will be) sent. */
    public record Event(String id, String key, String payload, long atMs, String traceparent) {}

    /** A task's unsent events, oldest first; empty once all are acknowledged. */
    public record Pending(String taskId, List<Event> events) {}

    /** The broker. {@code send} returns once the event is acknowledged, or throws. */
    public interface Sink {
        void send(String topic, Event e, Map<String, String> headers) throws Exception;
    }

    private final Sink sink;
    private final String topic, source;
    private final Consumer<Pending> keep;
    private final Object lock = new Object();
    private final Map<String, List<Event>> pending = new LinkedHashMap<>();   // task id -> unsent, oldest first; under lock
    private final LinkedBlockingQueue<Event> queue = new LinkedBlockingQueue<>();
    private final AtomicLong sent = new AtomicLong(), failures = new AtomicLong();
    private final Thread sender;
    private volatile boolean closed;

    /** @param keep stores a task's outbox record; called when an event is added and when one is acknowledged */
    public TaskEvents(Sink sink, String topic, String source, Consumer<Pending> keep) {
        this.sink = sink;
        this.topic = topic;
        this.source = source;
        this.keep = keep;
        this.sender = Thread.ofVirtual().name("task-events").start(this::run);
    }

    /** Keeps and queues the event for a transition (the market's listener). */
    public void transitioned(TaskMarket.Transition t) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("task_id", t.taskId());
        if (t.from() != null) p.put("from", t.from().name());   // absent on the open
        p.put("to", t.to().name());
        if (t.buyer() != null) p.put("buyer", t.buyer());
        if (t.provider() != null) p.put("provider", t.provider());
        p.put("paid_minor", t.paidMinor());
        p.put("slashed_minor", t.slashedMinor());
        if (t.receiptId() != null) p.put("receipt_id", t.receiptId());
        if (t.hookVeto() != null) p.put("hook_veto", t.hookVeto());
        String body;
        try {
            body = JSON.writeValueAsString(p);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("TaskTransitioned is not serialisable", e);
        }
        Event e = new Event(uuid7(t.atMs()), t.taskId(), body, t.atMs(), traceparent());
        synchronized (lock) {
            List<Event> l = pending.computeIfAbsent(e.key(), k -> new ArrayList<>());
            l.add(e);
            keep.accept(new Pending(e.key(), List.copyOf(l)));
            queue.add(e);   // under the lock: the queue's order is the order the records were kept in
        }
    }

    /** At start: every event kept but never acknowledged is sent again, with the id it was kept under. */
    public void resend(Iterable<Pending> kept) {
        synchronized (lock) {
            for (Pending p : kept) {
                if (p.events() == null || p.events().isEmpty()) continue;
                pending.put(p.taskId(), new ArrayList<>(p.events()));
                queue.addAll(p.events());
            }
        }
    }

    public int queued() { return queue.size(); }

    public long sent() { return sent.get(); }

    public long failures() { return failures.get(); }

    Map<String, String> headers(Event e) {
        String at = Instant.ofEpochMilli(e.atMs()).toString();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("ce_specversion", "1.0");
        h.put("ce_id", e.id());
        h.put("ce_source", source);
        h.put("ce_type", TYPE);
        h.put("ce_time", at);
        h.put("ce_traceparent", e.traceparent());
        h.put("ce_eventtimestamp", at);
        h.put("content-type", "application/json");
        return h;
    }

    private void acknowledged(Event e) {
        synchronized (lock) {
            List<Event> l = pending.get(e.key());
            if (l == null || !l.removeIf(x -> x.id().equals(e.id()))) return;
            keep.accept(new Pending(e.key(), List.copyOf(l)));
            if (l.isEmpty()) pending.remove(e.key());
        }
        sent.incrementAndGet();
    }

    private void run() {
        try {
            while (!closed) {
                Event e = queue.take();
                long backoff = 0;
                while (!closed) {
                    try {
                        sink.send(topic, e, headers(e));
                        acknowledged(e);
                        break;
                    } catch (InterruptedException ie) {
                        throw ie;
                    } catch (Exception x) {
                        failures.incrementAndGet();
                        backoff = backoff == 0 ? 500 : Math.min(MAX_BACKOFF_MS, backoff * 2);
                        LOG.warnf("tasks.events.v1: %s not sent (%s), retrying in %d ms", e.id(), x.getMessage(), backoff);
                        Thread.sleep(backoff);
                    }
                }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();   // close(): the unsent stay in the outbox for the next start
        }
    }

    @Override
    public void close() {
        closed = true;
        sender.interrupt();
    }

    /** RFC 9562 UUIDv7 at the given time. */
    static String uuid7(long ms) {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        for (int i = 0; i < 6; i++) b[i] = (byte) (ms >>> (40 - 8 * i));
        b[6] = (byte) ((b[6] & 0x0f) | 0x70);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        String h = HexFormat.of().formatHex(b);
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20);
    }

    /** W3C Trace Context: a fresh trace for each event (the AsyncAPI trait requires ce_traceparent). */
    private static String traceparent() {
        byte[] t = new byte[16], s = new byte[8];
        RANDOM.nextBytes(t);
        RANDOM.nextBytes(s);
        return "00-" + HexFormat.of().formatHex(t) + "-" + HexFormat.of().formatHex(s) + "-01";
    }

    /**
     * The Kafka producer: idempotent, acks=all, waits for the acknowledgement. Made on the first send, and again after
     * a failure to make it, so a profile without Kafka (the broker's name does not resolve yet) still starts and its
     * events wait in the outbox. Only the sender thread calls it.
     */
    public static Sink kafka(String bootstrap) {
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap);
        p.put("enable.idempotence", "true");
        p.put("acks", "all");
        p.put("delivery.timeout.ms", "30000");
        p.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        p.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        AtomicReference<KafkaProducer<String, String>> producer = new AtomicReference<>();
        return (topic, e, headers) -> {
            KafkaProducer<String, String> k = producer.get();
            if (k == null) {
                k = new KafkaProducer<>(p);
                producer.set(k);
            }
            ProducerRecord<String, String> rec = new ProducerRecord<>(topic, e.key(), e.payload());
            headers.forEach((name, v) -> rec.headers().add(name, v.getBytes(StandardCharsets.UTF_8)));
            k.send(rec).get();
        };
    }
}
