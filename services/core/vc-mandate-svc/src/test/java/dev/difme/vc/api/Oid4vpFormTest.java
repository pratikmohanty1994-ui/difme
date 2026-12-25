package dev.difme.vc.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The direct_post body parser: malformed input is the wallet's 400, never a server error (found by Schemathesis). */
class Oid4vpFormTest {
    @Test
    void readsTheParametersItUsesAndIgnoresTheRest() {
        Map<String, String> f = Oid4vpResource.form("vp_token=%7B%22aadhaar%22%3A%5B%22a~b%22%5D%7D&state=s1&presentation_submission=x&=");
        assertEquals("{\"aadhaar\":[\"a~b\"]}", f.get("vp_token"));
        assertEquals("s1", f.get("state"));
        assertEquals(2, f.size());
        assertTrue(Oid4vpResource.form(null).isEmpty());
        assertEquals("", Oid4vpResource.form("state").get("state"));
    }

    @Test
    void refusesMalformedAndRepeatedInput() {
        assertThrows(IllegalArgumentException.class, () -> Oid4vpResource.form("state=%ZZ"));
        assertThrows(IllegalArgumentException.class, () -> Oid4vpResource.form("state=a&state=b"));
        assertThrows(IllegalArgumentException.class, () -> Oid4vpResource.form("state=a%00"), "the database can't hold it");
        assertDoesNotThrow(() -> Oid4vpResource.form("=&=%F1%BE%91%80%C2%8DyS%C3%A0A"), "the body Schemathesis sent");
    }
}
