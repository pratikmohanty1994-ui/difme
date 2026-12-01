package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CardsOnFileTest {
    @Test
    void cardsByReferenceAndAgentNetworkCredentials() {
        CardsOnFile c = new CardsOnFile("p1:4375510000000015:1230");
        Hyperswitch.Card card = c.card("p1");
        assertFalse(card.networkToken());
        assertEquals("12", card.expiryMonth());
        // an agent's credential from the agent PSP: token, MMYY, one-time cryptogram, ECI
        Hyperswitch.Card nt = c.card("nt:4895370000000012:1129:07:TAVV:AAECAwQ=");
        assertTrue(nt.networkToken());
        assertEquals("4895370000000012", nt.number());
        assertEquals("2029", nt.expiryYear());
        assertEquals("07", nt.eci());
        assertEquals("TAVV:AAECAwQ=", nt.cryptogram());
        assertNull(c.card("nt:123:1129:x"));        // not a token number
        assertNull(c.card("nt:4895370000000012:11"));
    }
}
