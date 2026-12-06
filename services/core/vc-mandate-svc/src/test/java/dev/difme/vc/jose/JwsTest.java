package dev.difme.vc.jose;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import org.junit.jupiter.api.Test;

class JwsTest {
    static final ObjectMapper M = new ObjectMapper();

    @Test
    void signsAndVerifiesBothAlgorithms() {
        for (TestKeys.Key k : new TestKeys.Key[] {TestKeys.es256(), TestKeys.ps256()}) {
            String t = Jws.sign(M.createObjectNode().put("typ", "x"), M.createObjectNode().put("a", 1), k.signer());
            assertEquals(1, Jws.verify(t, k.pair().getPublic()).payload().path("a").asInt());
            assertEquals(k.signer().alg(), Jws.verify(t, Jwk.toKey(k.jwk())).header().path("alg").asText());
        }
    }

    @Test
    void refusesOtherKeyTamperingAndAlgNone() {
        TestKeys.Key a = TestKeys.es256(), b = TestKeys.es256();
        String t = Jws.sign(M.createObjectNode(), M.createObjectNode().put("a", 1), a.signer());
        assertThrows(IllegalArgumentException.class, () -> Jws.verify(t, b.pair().getPublic()));
        String[] p = t.split("\\.");
        String tampered = p[0] + "." + B64.enc("{\"a\":2}") + "." + p[2];
        assertThrows(IllegalArgumentException.class, () -> Jws.verify(tampered, a.pair().getPublic()));
        String none = B64.enc("{\"alg\":\"none\"}") + "." + p[1] + ".";
        assertThrows(IllegalArgumentException.class, () -> Jws.verify(none, a.pair().getPublic()));
        // an ES256 header against an RSA key (algorithm confusion) is refused
        assertThrows(IllegalArgumentException.class, () -> Jws.verify(t, TestKeys.ps256().pair().getPublic()));
    }

    @Test
    void jwkRefusesPrivateMembersAndComputesRfc7638Thumbprint() throws Exception {
        ObjectNode priv = TestKeys.es256().jwk().put("d", "AAAA");
        assertThrows(IllegalArgumentException.class, () -> Jwk.toKey(priv));
        // RFC 7638 §3.1 example
        ObjectNode rsa = (ObjectNode) M.readTree("{\"kty\":\"RSA\",\"n\":\"0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3oknjhMstn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHzu6qMQvRL5hajrn1n91CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8awapJzKnqDKgw\",\"e\":\"AQAB\",\"alg\":\"RS256\",\"kid\":\"2011-04-29\"}");
        assertEquals("NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs", Jwk.thumbprint(rsa));
    }
}
