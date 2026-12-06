package dev.difme.vc.mdoc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MdocTest {
    static final String DT = "in.gov.uidai.aadhaar.1";
    final TestKeys.Key issuer = TestKeys.es256(), holder = TestKeys.es256();
    final Instant now = Instant.parse("2027-01-10T10:00:00Z");

    byte[] issued() {
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("ResidentName", "Asha Verma");
        el.put("AgeAbove18", true);
        el.put("PinCode", "500081");
        el.put("ResidentImage", new byte[] {1, 2, 3});
        return Mdoc.issue(DT, DT, el, holder.pair().getPublic(), now.minusSeconds(60), now.plusSeconds(86400), issuer.signer(), null);
    }

    @Test
    void cborEncodingUsesShortestHeads() {
        assertEquals("17", java.util.HexFormat.of().formatHex(Cbor.encode(23)));
        assertEquals("1818", java.util.HexFormat.of().formatHex(Cbor.encode(24)));
        assertEquals("3863", java.util.HexFormat.of().formatHex(Cbor.encode(-100)));
        assertEquals("d818420102", java.util.HexFormat.of().formatHex(Cbor.encode(new Cbor.Tag(24, new byte[] {1, 2}))));
        assertEquals("a1012", java.util.HexFormat.of().formatHex(Cbor.encode(Map.of(1, -7))).substring(0, 5));
    }

    @Test
    void presentsOnlyWhatIsRevealedAndVerifies() {
        String dr = Mdoc.present(issued(), DT, Set.of("AgeAbove18", "ResidentImage"), holder.signer(), "https://vc.difme.local/ovse", "n-0123456789abcdef");
        Mdoc.Verified v = Mdoc.verify(dr, DT, List.of(issuer.pair().getPublic()), "https://vc.difme.local/ovse", "n-0123456789abcdef", now);
        assertTrue(v.claims().path("AgeAbove18").asBoolean());
        assertEquals(B64.enc(new byte[] {1, 2, 3}), v.claims().path("ResidentImage").asText());
        assertFalse(v.claims().has("ResidentName"), "not revealed");
        assertEquals(holder.jwk().path("x").asText(), v.deviceJwk().path("x").asText());
    }

    @Test
    void refusesWrongSessionWrongIssuerAndExpiry() {
        String dr = Mdoc.present(issued(), DT, Set.of("AgeAbove18"), holder.signer(), "https://vc.difme.local/ovse", "n-0123456789abcdef");
        List<java.security.PublicKey> trusted = List.of(issuer.pair().getPublic());
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(dr, DT, trusted, "https://vc.difme.local/ovse", "n-other-000000000", now), "nonce");
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(dr, DT, trusted, "https://elsewhere", "n-0123456789abcdef", now), "verifier");
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(dr, DT, List.of(TestKeys.es256().pair().getPublic()), "https://vc.difme.local/ovse",
                "n-0123456789abcdef", now), "untrusted issuer");
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(dr, DT, trusted, "https://vc.difme.local/ovse", "n-0123456789abcdef",
                now.plusSeconds(2 * 86400)), "expired");
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(dr, "org.iso.18013.5.1.mDL", trusted, "https://vc.difme.local/ovse",
                "n-0123456789abcdef", now), "docType");
        // signed by someone else's device key: the MSO binds the holder's
        String stolen = Mdoc.present(issued(), DT, Set.of("AgeAbove18"), TestKeys.es256().signer(), "https://vc.difme.local/ovse", "n-0123456789abcdef");
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(stolen, DT, trusted, "https://vc.difme.local/ovse", "n-0123456789abcdef", now));
    }

    @Test
    void refusesAChangedItem() {
        byte[] is = issued();
        String dr = Mdoc.present(is, DT, Set.of("ResidentName"), holder.signer(), "c", "n-0123456789abcdef");
        byte[] raw = B64.dec(dr);
        String hex = java.util.HexFormat.of().formatHex(raw);
        String name = java.util.HexFormat.of().formatHex("Asha Verma".getBytes());
        String forged = hex.replace(name, java.util.HexFormat.of().formatHex("Usha Verma".getBytes()));
        assertFalse(forged.equals(hex));
        String fdr = B64.enc(java.util.HexFormat.of().parseHex(forged));
        assertThrows(IllegalArgumentException.class, () -> Mdoc.verify(fdr, DT, List.of(issuer.pair().getPublic()), "c", "n-0123456789abcdef", now));
    }
}
