package dev.difme.exchange.matching;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ChannelUriStringBuilder;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * ADR-033: exchange-svc's journal of what it decides after a close (the award, the execution and its fill, the
 * fulfilment, a return), written journal-first to its own Aeron Archive recording before any table. The matching
 * engine's log holds the auction; these outcomes depend on the rails (escrow, card checkout), so they are not engine
 * inputs and get a recording of their own. One recording, extended across restarts, so a position names one record for
 * good; {@link TradeProjector} replays it into the database.
 *
 * <p>Record: kind length (1 byte), kind (ASCII), auction id (8), time ms (8), body (UTF-8 JSON, the rest).
 */
public final class TradeJournal implements AutoCloseable {
    public static final int STREAM_ID = 4001;
    public static final String CHANNEL = "aeron:ipc?term-length=1m";
    public static final String CONTROL = "aeron:ipc?term-length=64k";
    public static final int CONTROL_STREAM_ID = 4010;   // apart from any other archive on the same media driver
    private static final int MAX_RECORD = 64 * 1024;
    /** 16 MiB segment files: the unit {@link #purge} frees (the archive default, 128 MiB, would hold weeks of awards). */
    public static final int SEGMENT_LENGTH = 16 * 1024 * 1024;

    private final Archive archive;
    private final AeronArchive client;
    private final ExclusivePublication publication;
    private final long recordingId;
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[MAX_RECORD]);
    private long appended, refused;

    private TradeJournal(Archive archive, AeronArchive client, ExclusivePublication publication, long recordingId) {
        this.archive = archive;
        this.client = client;
        this.publication = publication;
        this.recordingId = recordingId;
    }

    /** Starts the journal's archive in {@code dir} on the media driver at {@code aeronDir}, resuming its recording. */
    public static TradeJournal launch(String aeronDir, File dir) {
        Archive archive = Archive.launch(new Archive.Context().aeronDirectoryName(aeronDir).archiveDir(dir)
                .controlChannelEnabled(false).localControlChannel(CONTROL).localControlStreamId(CONTROL_STREAM_ID)
                .replicationChannel("aeron:udp?endpoint=localhost:0").recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED).segmentFileLength(SEGMENT_LENGTH)
                .archiveClientContext(new AeronArchive.Context().controlResponseChannel(CONTROL))
                .idleStrategySupplier(() -> new BackoffIdleStrategy(100, 10, 1_000, 1_000_000)));
        AeronArchive client = null;
        try {
            client = connect(aeronDir);
            Aeron aeron = client.context().aeron();
            long[] last = {-1, AeronArchive.NULL_POSITION, 0, 0};   // id, stop, initial term id, term length
            client.listRecordingsForUri(0, Integer.MAX_VALUE, "aeron:ipc", STREAM_ID,
                    (cs, corr, id, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu, session, stream,
                     stripped, original, source) -> {
                        if (id > last[0]) { last[0] = id; last[1] = stop; last[2] = initialTermId; last[3] = termLen; }
                    });
            ExclusivePublication pub;
            long recording;
            if (last[0] >= 0 && last[1] != AeronArchive.NULL_POSITION) {
                String channel = new ChannelUriStringBuilder(CHANNEL).initialPosition(last[1], (int) last[2], (int) last[3]).build();
                pub = aeron.addExclusivePublication(channel, STREAM_ID);
                client.extendRecording(last[0], ChannelUri.addSessionId(channel, pub.sessionId()), STREAM_ID, SourceLocation.LOCAL);
                recording = last[0];
            } else {
                // first start, or the last recording was not closed cleanly: a new recording (the projector keys rows
                // by recording and position, so nothing collides)
                pub = aeron.addExclusivePublication(CHANNEL, STREAM_ID);
                client.startRecording(ChannelUri.addSessionId(CHANNEL, pub.sessionId()), STREAM_ID, SourceLocation.LOCAL);
                recording = -1;
            }
            return new TradeJournal(archive, client, pub, recording);
        } catch (RuntimeException e) {
            if (client != null) client.close();
            archive.close();
            throw e;
        }
    }

    /** An archive client on the journal's archive (the projector's; the caller closes it). */
    public static AeronArchive connect(String aeronDir) {
        return AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(aeronDir).controlRequestChannel(CONTROL)
                .controlRequestStreamId(CONTROL_STREAM_ID).controlResponseChannel(CONTROL));
    }

    /**
     * Appends one record and returns its end position (the projector's key), or a negative value when the journal
     * could not take it within about a second (counted; the caller's StateStore copy still holds the record).
     */
    public synchronized long append(String kind, long auctionId, long atMillis, String body) {
        byte[] k = kind.getBytes(StandardCharsets.US_ASCII);
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        int length = 1 + k.length + 16 + b.length;
        if (k.length > 127 || length > MAX_RECORD) throw new IllegalArgumentException("journal record too large: " + kind);
        buffer.putByte(0, (byte) k.length);
        buffer.putBytes(1, k);
        buffer.putLong(1 + k.length, auctionId);
        buffer.putLong(9 + k.length, atMillis);
        buffer.putBytes(17 + k.length, b);
        long deadline = System.nanoTime() + 1_000_000_000L;
        long result;
        while ((result = publication.offer(buffer, 0, length)) < 0) {
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED || System.nanoTime() > deadline) {
                refused++;
                return result;
            }
            Thread.onSpinWait();
        }
        appended++;
        return result;
    }

    /**
     * Retention: frees what the database already holds. Older recordings projected to their end are deleted; in the
     * newest projected recording, whole segment files below {@code projectedPosition - keepBytes} are purged (the
     * journal keeps a tail beyond the database, and nothing not yet projected is ever purged). Returns segments and
     * recordings freed.
     */
    public static int purge(AeronArchive archive, long projectedRecording, long projectedPosition, long keepBytes) {
        record Rec(long id, long start, long stop, int termLength, int segmentLength) {}
        java.util.List<Rec> recs = new java.util.ArrayList<>();
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, "aeron:ipc", STREAM_ID,
                (cs, corr, id, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu, session, stream,
                 stripped, original, source) -> recs.add(new Rec(id, start, stop, termLen, segLen)));
        int freed = 0;
        for (Rec r : recs) {
            if (r.id < projectedRecording && r.stop != AeronArchive.NULL_POSITION
                    && archive.getRecordingPosition(r.id) == AeronArchive.NULL_POSITION) {
                archive.purgeRecording(r.id);   // a finished recording before the one being projected: all in the database
                freed++;
            } else if (r.id == projectedRecording) {
                long keepFrom = projectedPosition - keepBytes;
                if (keepFrom <= r.start) continue;
                long newStart = AeronArchive.segmentFileBasePosition(r.start, keepFrom, r.termLength, r.segmentLength);
                if (newStart > r.start) freed += (int) archive.purgeSegments(r.id, newStart);
            }
        }
        return freed;
    }

    /** The newest journal recording (-1 if none). */
    public static long recordingOf(AeronArchive archive) {
        long[] found = {-1};
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, "aeron:ipc", STREAM_ID,
                (cs, corr, id, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu, session, stream,
                 stripped, original, source) -> found[0] = Math.max(found[0], id));
        return found[0];
    }

    /** Decodes a record; {@code body} gets the JSON. */
    public interface Reader {
        void record(String kind, long auctionId, long atMillis, String body);
    }

    public static void read(org.agrona.DirectBuffer b, int offset, int length, Reader reader) {
        int k = b.getByte(offset);
        String kind = b.getStringWithoutLengthAscii(offset + 1, k);
        long auction = b.getLong(offset + 1 + k);
        long at = b.getLong(offset + 9 + k);
        String body = b.getStringWithoutLengthUtf8(offset + 17 + k, length - 17 - k);
        reader.record(kind, auction, at, body);
    }

    /** The recording extended on this start (-1 when a new one was started). */
    public long recordingId() { return recordingId; }

    public long position() { return publication.position(); }

    public long appended() { return appended; }

    public long refused() { return refused; }

    public String aeronDirectory() { return client.context().aeron().context().aeronDirectoryName(); }

    @Override
    public void close() {
        publication.close();
        client.close();
        archive.close();
    }
}
