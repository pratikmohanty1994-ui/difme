package dev.difme.exchange.matching;

import dev.difme.exchange.sbe.BidDecoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import dev.difme.exchange.sbe.OpenAuctionDecoder;
import dev.difme.exchange.sbe.RetuneDecoder;
import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder;
import io.aeron.cluster.codecs.TimerEventDecoder;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;

/**
 * ADR-033 tier 4, the input side of the queryable archive: replays the matching cluster's log recording from Aeron
 * Archive (following it live) and hands every input the engine applied (OpenAuction, Bid, Retune) and every auction
 * close timer to a {@link Sink}, each with its log position. The position is the row's identity, so a restart resumes
 * from the last position the sink stored and nothing is written twice. Nothing here is on the matching path: the
 * projector reads the archive the cluster already writes; if the database is slow, only this lags.
 *
 * <p>The log is the consensus module's: each message starts with its own SBE header (schema 111); a client message is a
 * SessionMessageHeader followed by our message (schema 18), a close is a TimerEvent (correlation id = auction id).
 * Other log records (session open / close, new leadership term, cluster actions) are skipped.
 */
public final class LogProjector implements Agent {
    /** Where the projected rows go. Called on the projector's thread; positions only increase. */
    public interface Sink {
        void open(long position, long clusterTime, long auctionId, int pack, long maxAcceptableMinor, long windowNanos);

        void bid(long position, long clusterTime, long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros);

        void retune(long position, long clusterTime, int pack, double price, double reputation, double latency, long latencyMaxMicros);

        void closeTimer(long position, long clusterTime, long auctionId);

        /** A CLOB order (side 0 offer, 1 intent). */
        default void place(long position, long clusterTime, int pack, long orderId, int side, int owner, int priceBps,
                           long quantityMinor, long maxTicketMinor, boolean immediateOrCancel) {}

        /** A CLOB cancel. */
        default void cancelOrder(long position, long clusterTime, int pack, long orderId) {}

        /** End of a poll that delivered something: a natural point to flush a batch. */
        void flush();

        /** The highest log position already stored (0 if none). */
        long lastPosition();
    }

    /** Between tries, whatever was refused: the database may be down, or the member's log stopped during an election. */
    private static final long RETRY_NANOS = 1_000_000_000L;
    public static final int LOG_STREAM_ID = 100; // the consensus module's default log stream

    private final AeronArchive archive;
    private final Aeron aeron;
    private final Sink sink;
    private final String replayChannel;
    private final int replayStreamId;
    private final FragmentAssembler assembler = new FragmentAssembler(this::guarded);
    private final io.aeron.cluster.codecs.MessageHeaderDecoder clusterHeader = new io.aeron.cluster.codecs.MessageHeaderDecoder();
    private final SessionMessageHeaderDecoder session = new SessionMessageHeaderDecoder();
    private final TimerEventDecoder timer = new TimerEventDecoder();
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final OpenAuctionDecoder open = new OpenAuctionDecoder();
    private final BidDecoder bid = new BidDecoder();
    private final RetuneDecoder retune = new RetuneDecoder();
    private final dev.difme.exchange.sbe.PlaceOrderDecoder place = new dev.difme.exchange.sbe.PlaceOrderDecoder();
    private final dev.difme.exchange.sbe.CancelOrderDecoder cancel = new dev.difme.exchange.sbe.CancelOrderDecoder();
    private Subscription replay;
    private long recordingId = -1, replaySession, applied, skipped, gaps, failures;
    private boolean imageSeen;
    private RuntimeException refused;
    private long triedAt = System.nanoTime() - RETRY_NANOS;

    public LogProjector(AeronArchive archive, Aeron aeron, Sink sink, String replayChannel, int replayStreamId) {
        this.archive = archive;
        this.aeron = aeron;
        this.sink = sink;
        this.replayChannel = replayChannel;
        this.replayStreamId = replayStreamId;
    }

    /** The cluster log's recording: the newest recording of the log stream (-1 if the cluster has not started). */
    public static long logRecording(AeronArchive archive) {
        long[] found = {-1};
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, "aeron:", LOG_STREAM_ID,
                (cs, corr, id, startTs, stopTs, startPos, stopPos, initialTermId, segLen, termLen, mtu, sessionId, streamId,
                 stripped, original, source) -> found[0] = Math.max(found[0], id));
        return found[0];
    }

    /** Opens the replay; doWork calls it (an agent that fails in onStart never runs), at most once per RETRY_NANOS. */
    private void connect() {
        recordingId = logRecording(archive);
        if (recordingId < 0) return;
        long[] range = {0, AeronArchive.NULL_POSITION};
        archive.listRecording(recordingId, (cs, corr, id, startTs, stopTs, startPos, stopPos, initialTermId, segLen, termLen,
                mtu, sessionId, streamId, stripped, original, source) -> { range[0] = startPos; range[1] = stopPos; });
        long start = range[0], stop = range[1];
        long from = Math.max(sink.lastPosition(), start);
        // the log is not being written (the member is electing or restarting) and all of it is projected: the archive
        // refuses a replay from the end of a stopped recording, so wait for the member to go on with it
        if (stop != AeronArchive.NULL_POSITION && from >= stop) return;
        if (sink.lastPosition() > 0 && sink.lastPosition() < start) gaps++; // the log before `start` was purged unprojected
        // positions are message ends; a stored position is where the next message starts
        replaySession = archive.startReplay(recordingId, from, AeronArchive.REPLAY_ALL_AND_FOLLOW, replayChannel, replayStreamId);
        replay = aeron.addSubscription(io.aeron.ChannelUri.addSessionId(replayChannel, (int) replaySession), replayStreamId);
        imageSeen = false;
    }

    @Override
    public int doWork() {
        if (replay == null) {
            if (System.nanoTime() - triedAt < RETRY_NANOS) return 0;
            triedAt = System.nanoTime();
            connect();
            return 0;
        }
        int n;
        try {
            long before = applied + skipped;
            n = replay.poll(assembler, 256);
            if (refused != null) throw refused;
            if (applied + skipped != before) sink.flush();
        } catch (RuntimeException e) {
            // the database refused a batch: the sink has gone back to what it stored; replay again from there
            failures++;
            refused = null;
            triedAt = System.nanoTime();
            restart();
            return 0;
        }
        if (replay.imageCount() > 0) imageSeen = true;
        else if (imageSeen) restart(); // the replay ended (archive restart, recording stopped)
        return n;
    }

    private void restart() {
        replay.close();
        replay = null;
        try { archive.stopReplay(replaySession); } catch (RuntimeException ignored) { } // already over
    }

    @Override
    public void onClose() {
        if (replay != null) replay.close();
    }

    @Override
    public String roleName() {
        return "exchange-log-projector";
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
        if (position <= sink.lastPosition()) { skipped++; return; }
        clusterHeader.wrap(b, offset);
        int template = clusterHeader.templateId();
        if (clusterHeader.schemaId() != SessionMessageHeaderDecoder.SCHEMA_ID) { skipped++; return; }
        if (template == TimerEventDecoder.TEMPLATE_ID) {
            timer.wrapAndApplyHeader(b, offset, clusterHeader);
            sink.closeTimer(position, timer.timestamp(), timer.correlationId());
            applied++;
            return;
        }
        if (template != SessionMessageHeaderDecoder.TEMPLATE_ID) { skipped++; return; }
        session.wrapAndApplyHeader(b, offset, clusterHeader);
        long time = session.timestamp();
        int at = offset + AeronCluster.SESSION_HEADER_LENGTH, len = length - AeronCluster.SESSION_HEADER_LENGTH;
        switch (Wire.ingressTemplateOf(b, at, len)) {
            case Wire.MSG_OPEN -> {
                open.wrapAndApplyHeader(b, at, header);
                sink.open(position, time, open.auctionId(), open.pack(), open.maxAcceptableMinor(), open.windowNanos());
            }
            case Wire.MSG_BID -> {
                bid.wrapAndApplyHeader(b, at, header);
                sink.bid(position, time, bid.auctionId(), bid.nodeRef(), bid.askMinor(), bid.reputation(), bid.latencyMicros());
            }
            case Wire.MSG_RETUNE -> {
                retune.wrapAndApplyHeader(b, at, header);
                sink.retune(position, time, retune.pack(), retune.price(), retune.reputation(), retune.latency(), retune.latencyMaxMicros());
            }
            case Wire.MSG_PLACE -> {
                place.wrapAndApplyHeader(b, at, header);
                sink.place(position, time, place.pack(), place.orderId(), place.side(), place.owner(), place.priceBps(),
                        place.quantityMinor(), place.maxTicketMinor(), place.immediateOrCancel() == 1);
            }
            case Wire.MSG_CANCEL -> {
                cancel.wrapAndApplyHeader(b, at, header);
                sink.cancelOrder(position, time, cancel.pack(), cancel.orderId());
            }
            default -> { skipped++; return; } // CatchUp, malformed: no state change, nothing to project
        }
        applied++;
    }

    /** Inputs and timers projected. */
    public long applied() { return applied; }

    /** Log records that were not engine inputs (or were already stored). */
    public long skipped() { return skipped; }

    /** Database batches refused (each followed by a replay from the stored position). */
    public long failures() { return failures; }

    /** Times the stored position was behind the start of the (purged) recording. */
    public long gaps() { return gaps; }
}
