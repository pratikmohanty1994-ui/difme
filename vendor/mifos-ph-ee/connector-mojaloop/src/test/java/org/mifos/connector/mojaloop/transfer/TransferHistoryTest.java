package org.mifos.connector.mojaloop.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.ilp.conditions.models.pdp.Transaction;
import java.time.Instant;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mifos.connector.common.mojaloop.dto.TransferSwitchResponseDTO;
import org.mifos.connector.common.mojaloop.type.TransferState;

class TransferHistoryTest {
    @BeforeEach
    void reset() { TransferHistory.clear(); }

    private static TransferSwitchResponseDTO committed() {
        return new TransferSwitchResponseDTO("ful", LocalDateTime.now(), TransferState.COMMITTED, null);
    }

    @Test
    void aCommittedTransferIsAnsweredAgain() {
        TransferHistory.committed("tr-1", committed(), new Transaction(), "http://switch");
        TransferHistory.Committed c = TransferHistory.find("tr-1");
        assertNotNull(c);
        assertEquals("ful", c.response().getFulfilment());
        assertEquals("http://switch", c.callbackHost());
        assertNotNull(TransferHistory.find("tr-1"), "asking twice is fine");
    }

    @Test
    void anUnknownTransferIsNotFound() {
        assertNull(TransferHistory.find("nope"));
        assertNull(TransferHistory.find(null));
        TransferHistory.committed(null, committed(), new Transaction(), null);
        TransferHistory.committed("tr-2", null, new Transaction(), null);
        assertNull(TransferHistory.find("tr-2"));
    }

    @Test
    void pruningKeepsTheMapBounded() {
        for (int i = 0; i < TransferHistory.MAX; i++) TransferHistory.committed("t" + i, committed(), new Transaction(), null);
        TransferHistory.prune(Instant.now());
        assertNull(TransferHistory.find("t0"), "the oldest go first when the map is full of recent transfers");
        assertNotNull(TransferHistory.find("t" + (TransferHistory.MAX - 1)));
    }
}
