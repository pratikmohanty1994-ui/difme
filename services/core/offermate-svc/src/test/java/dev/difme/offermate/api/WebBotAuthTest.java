package dev.difme.offermate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.offermate.ports.WebBotAuth;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The agent's request signatures, pinned to a vector the stores' verifier takes (services/scheme-sim internal/webbotauth
 * TestJavaSignerVector checks the same headers): RFC 8032 test key 1, so Ed25519's deterministic signature is fixed.
 */
class WebBotAuthTest {
    static final HexFormat HEX = HexFormat.of();
    static final byte[] PUB = HEX.parseHex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");

    static byte[] sign(byte[] input) {
        try {
            PrivateKey k = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(
                    HEX.parseHex("302e020100300506032b657004220420" + "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")));
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(k);
            s.update(input);
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theKeyIdIsTheRfc8037Thumbprint() {
        assertEquals("kPrK_qmxVWaYVA9wwBF6Iuo3vVzz7TxHCTwXBygrS4k", WebBotAuth.thumbprint(PUB));
    }

    @Test
    void aSignedRequestIsTheVectorTheVerifierTakes() {
        Map<String, String> h = WebBotAuth.headers("POST", URI.create("http://shop.merchant.svc:8080/ucp/checkout-sessions"),
                "{\"line_items\":[]}".getBytes(StandardCharsets.UTF_8), PUB, WebBotAuthTest::sign, 1_796_000_000L, "AAAAAAAAAAAAAAAAAAAAAA");
        assertEquals("sha-256=:5L60iMXeAmNTWqDGxOVLliGF1KqjFN8nn2KZom04+jw=:", h.get("Content-Digest"));
        assertEquals("sig1=(\"@method\" \"@authority\" \"@path\" \"@query\" \"content-digest\");created=1796000000;expires=1796000060;"
                + "keyid=\"kPrK_qmxVWaYVA9wwBF6Iuo3vVzz7TxHCTwXBygrS4k\";alg=\"ed25519\";nonce=\"AAAAAAAAAAAAAAAAAAAAAA\";tag=\"agent-payer-auth\"",
                h.get("Signature-Input"));
        assertEquals("sig1=:7If/nerQo/GtD3CW1npLsKc5hMJnsDkJOTh5UHjtpDRJtBl+Tdqsdo/m6q5xxNjRucxbxe/pKc1Mxu74J+BrDQ==:", h.get("Signature"));
    }

    @Test
    void aRequestWithoutABodyCoversNoDigestAndBadInputsAreRefused() {
        Map<String, String> h = WebBotAuth.headers("GET", URI.create("http://shop.merchant.svc:8080/ucp/checkout-sessions/cs_1?x=1"), null, PUB,
                WebBotAuthTest::sign, 1_796_000_000L, "AAAAAAAAAAAAAAAAAAAAAA");
        assertNull(h.get("Content-Digest"));
        assertTrue(h.get("Signature-Input").startsWith("sig1=(\"@method\" \"@authority\" \"@path\" \"@query\");"));
        assertThrows(IllegalArgumentException.class, () -> WebBotAuth.thumbprint(new byte[31]));
        assertThrows(IllegalArgumentException.class, () -> WebBotAuth.headers("GET", URI.create("http://a.b/"), null, PUB, WebBotAuthTest::sign, 1, "x\"y"));
    }
}
