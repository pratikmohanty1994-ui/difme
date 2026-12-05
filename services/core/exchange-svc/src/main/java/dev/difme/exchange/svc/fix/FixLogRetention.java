package dev.difme.exchange.svc.fix;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.difme.exchange.svc.StateStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.agrona.collections.Long2LongHashMap;

/**
 * Time-based retention for the FIX message log (ADR-032/033). Artio's {@code FixEngine.pruneArchive} removes every
 * segment its resend index no longer needs, which would also remove the audit trail; it takes a per-recording cap
 * ("prune no further than this position"). This class samples each recording's position over time and answers, per
 * recording, the position it had {@code retention} ago: the messages after it are kept. A recording without a sample
 * that old is capped at 0 (nothing pruned), so a recording is never pruned uncapped. The samples are kept in a small
 * file next to the archive (same volume), so retention carries over restarts.
 */
public final class FixLogRetention {
    public record Mark(long atMillis, long position) {}

    private final Path file;
    private final long retentionMillis;
    private final TreeMap<Long, List<Mark>> marks = new TreeMap<>();   // recording id -> oldest first

    public FixLogRetention(Path file, long retentionMillis) {
        this.file = file;
        this.retentionMillis = retentionMillis;
        if (file != null && Files.exists(file)) {
            try {
                marks.putAll(StateStore.JSON.readValue(file.toFile(), new TypeReference<Map<Long, List<Mark>>>() {}));
            } catch (IOException e) {
                throw new IllegalStateException("cannot read FIX log retention marks " + file + ": " + e.getMessage(), e);
            }
        }
    }

    /** Records each recording's current position; drops marks no longer needed (all but the newest one past the cutoff). */
    public void sample(long nowMillis, Map<Long, Long> positions) {
        positions.forEach((id, pos) -> marks.computeIfAbsent(id, k -> new ArrayList<>()).add(new Mark(nowMillis, pos)));
        marks.keySet().retainAll(positions.keySet());   // recordings that no longer exist
        long cutoff = nowMillis - retentionMillis;
        for (List<Mark> l : marks.values()) {
            int newestPast = -1;
            for (int i = 0; i < l.size(); i++) if (l.get(i).atMillis() <= cutoff) newestPast = i;
            if (newestPast > 0) l.subList(0, newestPast).clear();
        }
        save();
    }

    /** Per recording: prune no further than this (its position {@code retention} ago, or 0). */
    public Long2LongHashMap caps(long nowMillis, Iterable<Long> recordingIds) {
        Long2LongHashMap caps = new Long2LongHashMap(-1);
        long cutoff = nowMillis - retentionMillis;
        for (long id : recordingIds) {
            long cap = 0;
            for (Mark m : marks.getOrDefault(id, List.of())) if (m.atMillis() <= cutoff) cap = m.position();
            caps.put(id, cap);
        }
        return caps;
    }

    private void save() {
        if (file == null) return;
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            StateStore.JSON.writeValue(tmp.toFile(), marks);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot save FIX log retention marks: " + e.getMessage(), e);
        }
    }
}
