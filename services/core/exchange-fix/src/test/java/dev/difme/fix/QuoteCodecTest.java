package dev.difme.fix;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.fix.builder.QuoteEncoder;
import dev.difme.fix.decoder.QuoteDecoder;
import org.junit.jupiter.api.Test;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/** DIFME's quote messages survive Artio's encode/decode (the DIFME tags included). */
class QuoteCodecTest {
    @Test
    void quoteRoundTrip() {
        QuoteEncoder q = new QuoteEncoder();
        q.header().senderCompID("bp-1").targetCompID("DIFME-OME").msgSeqNum(2).sendingTime("20261205-02:29:02.216".getBytes());
        q.quoteReqID("17").quoteID("q-1").offerPx(60_000, 2).currency("INR").mandateID(1_796_437_805_359_001L).merchantApproved(true);
        MutableAsciiBuffer buf = new MutableAsciiBuffer(new byte[1024]);
        long r = q.encode(buf, 0);
        int length = uk.co.real_logic.artio.builder.Encoder.length(r), offset = uk.co.real_logic.artio.builder.Encoder.offset(r);
        QuoteDecoder d = new QuoteDecoder();
        d.decode(buf, offset, length);
        assertEquals("17", d.quoteReqIDAsString());
        assertEquals("q-1", d.quoteIDAsString());
        assertEquals(1_796_437_805_359_001L, d.mandateID());
        assertEquals(60_000, d.offerPx().value() * (d.offerPx().scale() == 2 ? 1 : d.offerPx().scale() == 1 ? 10 : 100));
        assertTrue(d.merchantApproved());
    }
}
