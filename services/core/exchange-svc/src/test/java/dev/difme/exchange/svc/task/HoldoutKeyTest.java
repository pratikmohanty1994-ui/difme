package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HoldoutKeyTest {
    private static RSAPublicKey rsa(int bits) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(bits);
        return (RSAPublicKey) g.generateKeyPair().getPublic();
    }

    @Test
    void publishesTheKeyAsSpkiAndJwkAndKeepsItForTheTtl() throws Exception {
        RSAPublicKey k = rsa(2048);
        String spki = Base64.getMimeEncoder().encodeToString(k.getEncoded()); // the module may wrap it
        AtomicInteger reads = new AtomicInteger();
        AtomicLong now = new AtomicLong(1_000);
        HoldoutKey h = new HoldoutKey(label -> {
            reads.incrementAndGet();
            assertEquals("verifier-holdout", label);
            return spki;
        }, "verifier-holdout", now::get);
        HoldoutKey.Published p = h.get();
        assertEquals(Base64.getEncoder().encodeToString(k.getEncoded()), p.spki());
        assertEquals("RSA-OAEP-256", p.alg());
        assertEquals("enc", p.jwk().get("use"));
        assertEquals(k.getModulus(), new BigInteger(1, Base64.getUrlDecoder().decode(p.jwk().get("n"))));
        assertEquals(k.getPublicExponent(), new BigInteger(1, Base64.getUrlDecoder().decode(p.jwk().get("e"))));
        assertTrue(!p.jwk().get("n").startsWith("AA"), "no sign byte in n");
        assertSame(p, h.get());
        now.addAndGet(HoldoutKey.TTL_MS);
        h.get();
        assertEquals(2, reads.get(), "read again after the TTL");
    }

    @Test
    void refusesAWeakKeyAnUnreadableModuleAndAnythingButRsa() throws Exception {
        String weak = Base64.getEncoder().encodeToString(rsa(1024).getEncoded());
        assertEquals(503, assertThrows(TaskMarket.Refused.class, () -> new HoldoutKey(l -> weak, "k", () -> 0).get()).status);
        assertEquals(503, assertThrows(TaskMarket.Refused.class, () -> new HoldoutKey(l -> { throw new IllegalStateException("down"); }, "k", () -> 0).get()).status);
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        String notRsa = Base64.getEncoder().encodeToString(ec.generateKeyPair().getPublic().getEncoded());
        assertEquals(503, assertThrows(TaskMarket.Refused.class, () -> new HoldoutKey(l -> notRsa, "k", () -> 0).get()).status);
    }
}
