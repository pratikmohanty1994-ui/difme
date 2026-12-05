package dev.difme.exchange.matching;

import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.RecordingLog;
import java.io.File;
import java.util.TreeSet;

/**
 * Retention for a cluster member's log recording (ADR-033): the log is kept back to the {@code keep}-th newest snapshot
 * of the consensus module, and the whole segment files before it are purged from the archive. Recovery starts from the
 * newest snapshot and replays the log after it; keeping one more snapshot's worth of log leaves room to fall back to
 * the previous snapshot if the newest is ever found bad, and lets a lagging follower catch up from the leader's log.
 * Snapshot recordings themselves are small and are kept.
 */
public final class LogRetention {
    private LogRetention() {}

    /** Snapshot entries of the consensus module itself carry this service id. */
    static final int CONSENSUS_MODULE_SERVICE_ID = -1;

    /**
     * Purges what the log no longer needs.
     *
     * @return the log recording's new start position, or -1 when nothing was purged (too few snapshots, or the oldest
     * kept one is still in the first segment)
     */
    public static long purge(File clusterDir, AeronArchive archive, int keep) {
        if (keep < 1) throw new IllegalArgumentException("keep at least one snapshot");
        long recordingId;
        TreeSet<Long> positions = new TreeSet<>();
        try (RecordingLog log = new RecordingLog(clusterDir, false)) {
            recordingId = log.findLastTermRecordingId();
            for (RecordingLog.Entry e : log.entries()) {
                if (e.isValid && e.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && e.serviceId == CONSENSUS_MODULE_SERVICE_ID) {
                    positions.add(e.logPosition);
                }
            }
        }
        if (recordingId < 0 || positions.size() < keep) return -1;
        long keepFrom = positions.descendingSet().stream().skip(keep - 1).findFirst().orElseThrow();
        long[] d = new long[3];   // start position, term length, segment file length
        int found = archive.listRecording(recordingId, (controlSessionId, correlationId, id, startTimestamp, stopTimestamp,
                startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, streamId,
                strippedChannel, originalChannel, sourceIdentity) -> {
            d[0] = startPosition;
            d[1] = termBufferLength;
            d[2] = segmentFileLength;
        });
        if (found == 0) return -1;
        long newStart = AeronArchive.segmentFileBasePosition(d[0], keepFrom, (int) d[1], (int) d[2]);
        if (newStart <= d[0]) return -1;
        archive.purgeSegments(recordingId, newStart);
        return newStart;
    }
}
