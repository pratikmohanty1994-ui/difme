package dev.difme.exchange.rails.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AgentSignaturesTest {
    static final long NOW = 1_800_000_000L;

    record Agent(KeyPair kp, byte[] raw) {}

    static Agent agent() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        return new Agent(kp, Arrays.copyOfRange(spki, spki.length - 32, spki.length));
    }

    static Map<String, String> sign(Agent a, String authority, String path, long created, long expires, String nonce, String tag) throws Exception {
        String list = "\"@authority\" \"@path\"";
        String params = ";created=" + created + ";expires=" + expires + ";keyid=\"kid-1\";alg=\"ed25519\";nonce=\"" + nonce + "\";tag=\"" + tag + "\"";
        String base = "\"@authority\": " + authority + "\n\"@path\": " + path + "\n\"@signature-params\": (" + list + ")" + params;
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(a.kp().getPrivate());
        s.update(base.getBytes(StandardCharsets.UTF_8));
        Map<String, String> h = new HashMap<>();
        h.put("signature-input", "sig1=(" + list + ")" + params);
        h.put("signature", "sig1=:" + Base64.getEncoder().encodeToString(s.sign()) + ":");
        return h;
    }

    @Test
    void verifiesAnAgentAndRefusesTheRest() throws Exception {
        Agent a = agent();
        AgentSignatures v = new AgentSignatures(kid -> kid.equals("kid-1") ? Optional.of(new AgentSignatures.AgentKey("shopbot", a.raw())) : Optional.empty());
        var ok = v.verify("POST", "shop.difme.local", "/v1/exchange/retail/intents", sign(a, "shop.difme.local", "/v1/exchange/retail/intents", NOW - 10, NOW + 300, "n1", "agent-browser-auth"), NOW);
        assertTrue(ok.ok() && ok.signed(), ok.reason());
        assertEquals("shopbot", ok.agentId());
        // replay, another host, expired, too long, unknown tag, unsigned
        assertEquals("nonce replayed", v.verify("POST", "shop.difme.local", "/v1/exchange/retail/intents", sign(a, "shop.difme.local", "/v1/exchange/retail/intents", NOW - 10, NOW + 300, "n1", "agent-browser-auth"), NOW).reason());
        assertFalse(v.verify("POST", "evil.example", "/v1/exchange/retail/intents", sign(a, "shop.difme.local", "/v1/exchange/retail/intents", NOW, NOW + 300, "n2", "web-bot-auth"), NOW).ok());
        assertEquals("signature expired", v.verify("GET", "shop.difme.local", "/p", sign(a, "shop.difme.local", "/p", NOW - 400, NOW - 1, "n3", "web-bot-auth"), NOW).reason());
        assertFalse(v.verify("GET", "shop.difme.local", "/p", sign(a, "shop.difme.local", "/p", NOW, NOW + 3600, "n4", "web-bot-auth"), NOW).ok());
        assertFalse(v.verify("GET", "shop.difme.local", "/p", sign(a, "shop.difme.local", "/p", NOW, NOW + 60, "n5", "crawler"), NOW).ok());
        var none = v.verify("GET", "shop.difme.local", "/p", Map.of(), NOW);
        assertTrue(none.ok() && !none.signed());
        // a key not in the registry
        Agent other = agent();
        AgentSignatures v2 = new AgentSignatures(kid -> Optional.of(new AgentSignatures.AgentKey("shopbot", a.raw())));
        assertEquals("signature does not verify", v2.verify("GET", "shop.difme.local", "/p", sign(other, "shop.difme.local", "/p", NOW, NOW + 60, "n6", "web-bot-auth"), NOW).reason());
    }
}
