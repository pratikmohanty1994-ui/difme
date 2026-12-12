package dev.difme.offermate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The idempotency record names the operation in at most 80 ASCII characters, whatever id the path carried. */
class OpKeyTest {
    @Test
    void shortAsciiOperationsAreKeptAndOthersGoInByDigest() {
        assertEquals("card-remove:card_1", Api.opKey("card-remove:card_1"));
        String odd = Api.opKey("card-remove:😀x");
        String longId = Api.opKey("card-remove:" + "a".repeat(200));
        for (String k : new String[] {odd, longId}) {
            assertTrue(k.startsWith("card-remove:#") && k.length() <= 80 && k.chars().allMatch(c -> c >= 0x20 && c < 0x7f), k);
        }
        assertEquals(longId, Api.opKey("card-remove:" + "a".repeat(200)), "the same operation keeps its key");
        assertNotEquals(longId, Api.opKey("address-remove:" + "a".repeat(200)));
    }
}
