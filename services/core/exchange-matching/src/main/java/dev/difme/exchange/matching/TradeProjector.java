package dev.difme.exchange.matching;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.logbuffer.Header;
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;

/**
 * ADR-033 tier 4 for exchange-svc's {@link TradeJournal}: replays the journal's recordings in order (following the live
 * one) into a {@link Sink}, each record keyed by (recording, end position). A restart resumes after the last key the
 * sink stored; a finished recording is replayed to its end and then the next one, so nothing is written twice and
 * nothing is skipped. Not on any request path: a slow database only lags this agent.
 */
public final class TradeProjector implements Agent {
    public interface Sink {
        void record(long recordingId, long position, String kind, long auctionId, long atMillis, String body);

        void flush();

        /** The newest (recording, position) stored, or {-1, 0} when none. */
        long[] last();
    }

    private final AeronArchive archive;
    private final Aeron aeron;
    private final Sink sink;
    private final String replayChannel;
    private final int replayStreamId;
    private final FragmentAssembler assembler = new FragmentAssembler(this::guarded);
    private Subscription replay;
    private long recording = -1, replaySession, applied, failures;
    private boolean imageSeen;
    private static final long RETRY_NANOS = 1_000_000_000L; // after the database refused a batch: not at once, it may be down
    private RuntimeException refused;
    private long refusedAt = System.nanoTime() - RETRY_NANOS;
    private volatile boolean wantCatchUp, caughtUp;

    public TradeProjector(AeronArchive archive, Sink sink, String replayChannel, int replayStreamId) {
        this.archive = archive;
        this.aeron = archive.context().aeron();
        this.sink = sink;
        this.replayChannel = replayChannel;
        this.replayStreamId = replayStreamId;
    }

    private record Rec(long id, long start, long stop) {}

    private List<Rec> recordings() {
        List<Rec> out = new ArrayList<>();
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, "aeron:ipc", TradeJournal.STREAM_ID,
                (cs, corr, id, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu, session, stream,
                 stripped, original, source) -> out.add(new Rec(id, start, stop)));
        out.sort((a, b) -> Long.compare(a.id, b.id));
        return out;
    }

    private void connect() {
        long[] last = sink.last();
        for (Rec r : recordings()) {
            if (r.id < last[0]) continue;
            long from = r.id == last[0] ? Math.max(last[1], r.start) : r.start;
            boolean live = archive.getRecordingPosition(r.id) != AeronArchive.NULL_POSITION;
            if (!live && r.stop != AeronArchive.NULL_POSITION && from >= r.stop) continue;   // already stored to its end
            long length = live || r.stop == AeronArchive.NULL_POSITION ? AeronArchive.REPLAY_ALL_AND_FOLLOW : r.stop - from;
            recording = r.id;
            replaySession = archive.startReplay(r.id, from, length, replayChannel, replayStreamId);
            replay = aeron.addSubscription(ChannelUri.addSessionId(replayChannel, (int) replaySession), replayStreamId);
            imageSeen = false;
            return;
        }
    }

    @Override
    public int doWork() {
        if (replay == null) {
            if (System.nanoTime() - refusedAt < RETRY_NANOS) return 0;
            connect();
            return 0;
        }
        int n;
        try {
            long before = applied;
            n = replay.poll(assembler, 256);
            if (refused != null) throw refused;
            if (applied != before) sink.flush();
        } catch (RuntimeException e) {
            failures++;   // the sink went back to what it stored; replay from there
            refused = null;
            refusedAt = System.nanoTime();
            restart();
            return 0;
        }
        if (replay.imageCount() > 0) imageSeen = true;
        else if (imageSeen) restart();   // a finished recording was replayed to its end (or the archive restarted)
        if (wantCatchUp && n == 0 && replay != null) checkCaughtUp();
        return n;
    }

    /** Only while someone waits (an archive round trip): the live recording replayed to where it is now. */
    private void checkCaughtUp() {
        List<Rec> recs = recordings();
        if (recs.isEmpty() || recs.get(recs.size() - 1).id != recording) return;   // older recordings still to go
        long now = archive.getRecordingPosition(recording);
        if (now == AeronArchive.NULL_POSITION) return;                            // not the live one
        long[] last = sink.last();
        long start = recs.get(recs.size() - 1).start;
        if ((last[0] == recording && last[1] >= now) || now == start) caughtUp = true;
    }

    /**
     * Waits until every journal record appended so far is in the sink (startup: the state is restored from the database
     * only once it holds the whole journal). False on timeout.
     */
    public boolean awaitCaughtUp(long timeoutMs) throws InterruptedException {
        caughtUp = false;
        wantCatchUp = true;
        long until = System.currentTimeMillis() + timeoutMs;
        try {
            while (!caughtUp) {
                if (System.currentTimeMillis() > until) return false;
                Thread.sleep(5);
            }
            return true;
        } finally {
            wantCatchUp = false;
        }
    }

    private void restart() {
        replay.close();
        replay = null;
        try { archive.stopReplay(replaySession); } catch (RuntimeException ignored) { }   // already over
    }

    /** Aeron's poll hands a handler's exception to its error handler and goes on: the refusal is kept for doWork instead. */
    private void guarded(DirectBuffer b, int offset, int length, Header h) {
        if (refused != null) return;   // replayed from what is stored
        try {
            onFragment(b, offset, length, h);
        } catch (RuntimeException e) {
            refused = e;
        }
    }

    private void onFragment(DirectBuffer b, int offset, int length, Header h) {
        long position = h.position();
        long[] last = sink.last();
        if (recording == last[0] && position <= last[1]) return;
        TradeJournal.read(b, offset, length, (kind, auction, at, body) -> sink.record(recording, position, kind, auction, at, body));
        applied++;
    }

    @Override
    public void onClose() {
        if (replay != null) replay.close();
    }

    @Override
    public String roleName() { return "exchange-trade-projector"; }

    public long applied() { return applied; }

    public long failures() { return failures; }
}
