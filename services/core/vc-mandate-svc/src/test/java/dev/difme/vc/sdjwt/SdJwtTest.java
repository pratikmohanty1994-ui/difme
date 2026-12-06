package dev.difme.vc.sdjwt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SdJwtTest {
    static final ObjectMapper M = new ObjectMapper();
    static final long NOW = 1_800_000_000L;
    final TestKeys.Key issuer = TestKeys.ps256(), holder = TestKeys.es256();

    String issue() {
        ObjectNode c = M.createObjectNode().put("iss", "did:web:vc.difme.local").put("vct", "difme.identity").put("iat", NOW).put("exp", NOW + 3600)
                .put("given_name", "Asha").put("age_above_18", true).put("masked_uid", "XXXXXXXX1234");
        return SdJwt.issue(c, List.of("given_name", "age_above_18", "masked_uid"), holder.jwk(), "dc+sd-jwt", issuer.signer());
    }

    SdJwt.Expect expect() { return new SdJwt.Expect("dc+sd-jwt", "ovse-1", "n-0123456789abcdef", NOW, 30, 300); }

    String present(String t, Set<String> reveal) { return SdJwt.present(t, reveal, holder.signer(), "ovse-1", "n-0123456789abcdef", NOW); }

    @Test
    void discloseOnlyWhatIsPresented() {
        SdJwt.Verified v = SdJwt.verify(present(issue(), Set.of("age_above_18")), issuer.pair().getPublic(), expect());
        assertTrue(v.claims().path("age_above_18").asBoolean());
        assertFalse(v.claims().has("given_name"));
        assertFalse(v.claims().has("masked_uid"));
        assertEquals(List.of("age_above_18"), v.disclosed());
    }

    @Test
    void disclosureDigestIsSha256OfItsAsciiForm() {
        String d = "WyI2cU1RdlJMNWhhaiIsICJmYW1pbHlfbmFtZSIsICJNw7ZiaXVzIl0"; // RFC 9901 §4.2.1 example disclosure
        SdJwt.Disclosure p = SdJwt.Disclosure.parse(d);
        assertEquals("family_name", p.name());
        assertEquals("Möbius", p.value().asText());
        assertEquals(B64.enc(B64.sha256(d.getBytes(java.nio.charset.StandardCharsets.US_ASCII))), p.digest());
    }

    @Test
    void refusals() {
        String t = issue();
        String ok = present(t, Set.of("given_name", "age_above_18"));
        var pub = issuer.pair().getPublic();
        // key binding missing, wrong audience, wrong nonce, stale
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(SdJwt.present(t, Set.of("given_name"), null, null, null, NOW), pub, expect()));
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(ok, pub, new SdJwt.Expect("dc+sd-jwt", "other", "n-0123456789abcdef", NOW, 30, 300)));
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(ok, pub, new SdJwt.Expect("dc+sd-jwt", "ovse-1", "replayed-nonce-xx", NOW, 30, 300)));
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(ok, pub, new SdJwt.Expect("dc+sd-jwt", "ovse-1", "n-0123456789abcdef", NOW + 3000, 30, 300)));
        // dropping a disclosure after the KB-JWT breaks sd_hash
        SdJwt.Parts p = SdJwt.Parts.of(ok);
        String dropped = new SdJwt.Parts(p.jwt(), p.disclosures().subList(0, 1), null).withoutKb() + p.kbJwt();
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(dropped, pub, expect()));
        // a disclosure the issuer never made (forged value)
        String forged = B64.enc("[\"salt\",\"age_above_18\",false]");
        String withForged = new SdJwt.Parts(p.jwt(), List.of(forged), null).withoutKb();
        String kbForged = SdJwt.present(withForged, Set.of("age_above_18"), holder.signer(), "ovse-1", "n-0123456789abcdef", NOW);
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(kbForged, pub, expect()));
        // a disclosure repeated
        String rep = new SdJwt.Parts(p.jwt(), List.of(p.disclosures().get(0), p.disclosures().get(0)), null).withoutKb();
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(rep, pub, new SdJwt.Expect(null, "ovse-1", "x", NOW, 30, 300)));
        // key binding by another key
        String stolen = SdJwt.present(t, Set.of("given_name"), TestKeys.es256().signer(), "ovse-1", "n-0123456789abcdef", NOW);
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(stolen, pub, expect()));
        // another issuer
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(ok, TestKeys.ps256().pair().getPublic(), expect()));
        // expired credential
        assertThrows(IllegalArgumentException.class, () -> SdJwt.verify(ok, pub, new SdJwt.Expect("dc+sd-jwt", "ovse-1", "n-0123456789abcdef", NOW + 7200, 30, 1_000_000)));
    }

    @Test
    void issuanceRules() {
        ObjectNode c = M.createObjectNode().put("iss", "x").put("a", 1);
        assertThrows(IllegalArgumentException.class, () -> SdJwt.issue(c, List.of("iss"), null, "dc+sd-jwt", issuer.signer()));
        assertThrows(IllegalArgumentException.class, () -> SdJwt.issue(c, List.of("missing"), null, "dc+sd-jwt", issuer.signer()));
        String arrayDisclosure = B64.enc("[\"salt\",\"value\"]");
        assertThrows(IllegalArgumentException.class, () -> SdJwt.Disclosure.parse(arrayDisclosure));
    }
}
