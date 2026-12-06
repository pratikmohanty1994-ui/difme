package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.sbe.BidDecoder;
import dev.difme.exchange.sbe.MessageHeaderDecoder;
import dev.difme.exchange.sbe.OpenAuctionDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/** The matching path's SBE messages (ADR-018): generated codecs round-trip and the bridge's well-formedness rule. */
class WireTest {
    final UnsafeBuffer buf = new UnsafeBuffer(new byte[128]);
    final Wire.Encoders enc = new Wire.Encoders();

    @Test
    void sbeHeaderAndBlocksRoundTrip() {
        enc.bid(buf, 8, 77, 42, 95_000, 98.5, 5_000);
        MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(buf, 8);
        assertEquals(18, h.schemaId());
        assertEquals(4, h.version());                        // 2 the pack index (ADR-032 step 3), 3 the close sequence and CatchUp (ADR-033), 4 the CLOB
        assertEquals(BidDecoder.TEMPLATE_ID, h.templateId());
        assertEquals(36, h.blockLength());
        BidDecoder d = new BidDecoder().wrapAndApplyHeader(buf, 8, new MessageHeaderDecoder());
        assertEquals(77, d.auctionId());
        assertEquals(42, d.nodeRef());
        assertEquals(95_000, d.askMinor());
        assertEquals(98.5, d.reputation());
        assertEquals(5_000, d.latencyMicros());
        assertEquals(Wire.MSG_BID, Wire.templateOf(buf, 8, Wire.BID_LENGTH));

        enc.open(buf, 0, 9, 100_000, 50_000_000L);
        OpenAuctionDecoder o = new OpenAuctionDecoder().wrapAndApplyHeader(buf, 0, new MessageHeaderDecoder());
        assertEquals(9, o.auctionId());
        assertEquals(100_000, o.maxAcceptableMinor());
        assertEquals(50_000_000L, o.windowNanos());
        assertEquals(0, o.pack());
        enc.open(buf, 0, 9, 100_000, 50_000_000L, 3);
        assertEquals(3, new OpenAuctionDecoder().wrapAndApplyHeader(buf, 0, new MessageHeaderDecoder()).pack());
        assertEquals(Wire.MSG_OPEN, Wire.templateOf(buf, 0, Wire.OPEN_LENGTH));
    }

    @Test
    void layoutIsLittleEndianAtTheSchemasOffsets() {
        enc.bid(buf, 0, 0x0102030405060708L, 7, 1, 0, 0);
        assertEquals(0x08, buf.getByte(8));                  // auctionId's low byte first, right after the header
        assertEquals(7, buf.getInt(8 + 32, java.nio.ByteOrder.LITTLE_ENDIAN));   // nodeRef at block offset 32
    }

    @Test
    void malformedMessagesAreRefused() {
        enc.bid(buf, 0, 1, 1, 1, 1, 1);
        assertEquals(0, Wire.templateOf(buf, 0, 4), "shorter than a header");
        assertEquals(0, Wire.templateOf(buf, 0, Wire.BID_LENGTH - 1), "block cut short");
        assertEquals(0, Wire.templateOf(buf, 0, Wire.BID_LENGTH + 1), "trailing bytes");

        buf.putShort(0, (short) 30);                         // block shorter than this version's
        assertEquals(0, Wire.templateOf(buf, 0, 8 + 30));
        buf.putShort(0, (short) 44);                         // a newer writer's longer block is accepted
        assertEquals(Wire.MSG_BID, Wire.templateOf(buf, 0, 8 + 44));

        enc.bid(buf, 0, 1, 1, 1, 1, 1);
        buf.putShort(2, (short) 99);                         // unknown template
        assertEquals(0, Wire.templateOf(buf, 0, Wire.BID_LENGTH));
        enc.bid(buf, 0, 1, 1, 1, 1, 1);
        buf.putShort(4, (short) 17);                         // another schema
        assertEquals(0, Wire.templateOf(buf, 0, Wire.BID_LENGTH));
    }
}
