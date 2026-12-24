package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.exchange.sbe.MessageHeaderEncoder;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.agrona.ExpandableArrayBuffer;
import org.junit.jupiter.api.Test;

/** ADR-033 tier 4: a batch the database refuses is written later, whole, and nothing after it hides that it is missing. */
class ProjectionRefusedTest {
    private static final Ranking ONE = new Ranking() {
        public int ranked() { return 1; }
        public int node(int i) { return 7; }
        public long ask(int i) { return 900; }
        public double score(int i) { return 1.0; }
    };

    private static String url(String name) {
        return "jdbc:h2:mem:" + name + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    }

    private static List<Long> longs(Connection c, String sql) throws Exception {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            List<Long> out = new ArrayList<>();
            while (r.next()) out.add(r.getLong(1));
            return out;
        }
    }

    /** Ends every other session on the database, as a tablet server restart does. */
    private static void dropOthers(Connection c) throws Exception {
        for (long id : longs(c, "SELECT session_id FROM information_schema.sessions WHERE session_id <> SESSION_ID()")) {
            c.createStatement().execute("CALL ABORT_SESSION(" + id + ")");
        }
    }

    @Test
    void refusedClosesAreAskedForAgainAfterTheBackoff() throws Exception {
        String url = url("refused");
        AtomicLong now = new AtomicLong(1_000);
        List<String> said = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var rows = new JdbcProjection(url, "sa", "", 64)) {
            CloseProjector p = new CloseProjector(rows, now::get, said::add);
            p.closed(0, 101, ONE, 1, 5, 1);
            p.flush();
            c.createStatement().execute("ALTER TABLE exchange_close_rank RENAME TO away");   // the ranking is refused
            p.closed(0, 102, ONE, 2, 5, 1);
            p.closed(0, 103, ONE, 3, 5, 1);
            p.flush();
            assertEquals(1, said.size());
            assertTrue(said.get(0).startsWith("closes from 2 refused"), said.get(0));
            c.createStatement().execute("ALTER TABLE away RENAME TO exchange_close_rank");
            p.closed(0, 104, ONE, 4, 5, 1);   // before the backoff: left for the resend, not stored ahead of 2 and 3
            p.flush();
            assertEquals(List.of(1L), longs(c, "SELECT seq FROM exchange_close ORDER BY seq"), "a close is never stored without its ranking");
            assertEquals(-1, p.egress().pendingCatchUp());
            p.doWork();
            assertEquals(-1, p.egress().pendingCatchUp(), "not before the backoff");
            now.addAndGet(CloseProjector.MIN_BACKOFF_MS);
            p.doWork();
            assertEquals(1, p.egress().pendingCatchUp(), "everything after the last one stored");
            for (long seq = 2; seq <= 4; seq++) p.closed(0, 100 + seq, ONE, seq, 5, 1);
            p.flush();
            assertEquals(List.of(1L, 2L, 3L, 4L), longs(c, "SELECT seq FROM exchange_close ORDER BY seq"));
            assertEquals(List.of(1L, 2L, 3L, 4L), longs(c, "SELECT seq FROM exchange_close_rank ORDER BY seq"));
        }
    }

    /** Another member's projector ahead in the same table does not make this one's lost rows look stored. */
    @Test
    void aLostConnectionIsReplacedAndTheFeedsGoBackToWhatTheyStored() throws Exception {
        String url = url("lostconnection");
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var rows = new JdbcProjection(url, "sa", "", 64)) {
            rows.closeTimer(100, 1, 1);
            rows.flush();
            dropOthers(c);
            assertThrows(IllegalStateException.class, () -> { rows.closeTimer(200, 1, 2); rows.flush(); });
            try (var other = new JdbcProjection(url, "sa", "", 64)) {
                other.closeTimer(300, 1, 3);
                other.flush();
            }
            assertEquals(100, rows.lastPosition());
            rows.closeTimer(200, 1, 2);
            rows.flush();
            assertEquals(List.of(100L, 200L, 300L), longs(c, "SELECT position FROM exchange_log ORDER BY position"));
        }
    }

    @Test
    void theTradeJournalsProjectionReconnectsToo() throws Exception {
        String url = url("losttrades");
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var rows = new JdbcTradeProjection(url, "sa", "", 64)) {
            rows.record(1, 100, "award", 7, 5, "{}");
            rows.flush();
            dropOthers(c);
            assertThrows(IllegalStateException.class, () -> { rows.record(1, 200, "award", 8, 5, "{}"); rows.flush(); });
            assertEquals(100, rows.last()[1]);
            rows.record(1, 200, "award", 8, 5, "{}");
            rows.flush();
            assertEquals(200, rows.committed()[1]);
            assertEquals(List.of(100L, 200L), longs(c, "SELECT position FROM exchange_trade ORDER BY position"));
        }
    }

    /** A new leader, or a session lost before the answer to a gap has come whole, is asked from the gap, not from the newest. */
    @Test
    void anUnansweredCatchUpIsAskedAgainFromTheGap() {
        List<Long> got = new ArrayList<>();
        ClusterEgress e = new ClusterEgress((pack, id, r) -> got.add(id), () -> 1_000L);
        for (long seq : new long[] {1, 2, 5, 6, 3}) close(e, seq);
        assertEquals(1, e.gaps(), "one gap, however much comes after it");
        assertEquals(3, e.complete());
        assertEquals(6, e.lastSeq());
        e.onNewLeader(1, 2, 0, "");
        assertEquals(2, e.pendingCatchUp(), "the earlier request, still unsent, covers this one");
        for (long seq : new long[] {4, 5, 6}) close(e, seq);
        assertEquals(6, e.complete());
        close(e, 9);
        close(e, 8);                          // 7 is no longer retained: the answer starts later and ends at the newest
        assertEquals(6, e.complete());
        close(e, 9);
        assertEquals(9, e.complete());
    }

    private static void close(ClusterEgress e, long seq) {
        ExpandableArrayBuffer b = new ExpandableArrayBuffer(128);
        var enc = new dev.difme.exchange.sbe.AuctionClosedEncoder().wrapAndApplyHeader(b, 0, new MessageHeaderEncoder())
                .auctionId(100 + seq).closedAt(1).bids(0).pack(0).seq(seq);
        enc.rankingCount(0);
        e.onMessage(1, 0, b, 0, MessageHeaderEncoder.ENCODED_LENGTH + enc.encodedLength(), null);
    }
}
