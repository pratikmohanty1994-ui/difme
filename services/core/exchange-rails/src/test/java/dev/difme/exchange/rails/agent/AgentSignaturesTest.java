package dev.difme.exchange.rails.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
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

    /** Signs as the Go internal/webbotauth does: @method @scheme @authority @path @query [content-digest]. */
    static Map<String, String> sign(Agent a, String method, String authority, String path, String query, byte[] body, long created, long expires,
                                    String nonce, String tag) throws Exception {
        Map<String, String> h = new HashMap<>();
        List<String> comps = new ArrayList<>(List.of("@method", "@scheme", "@authority", "@path", "@query"));
        Map<String, String> vals = new HashMap<>(Map.of("@method", method, "@scheme", "http", "@authority", authority, "@path", path,
                "@query", "?" + (query == null ? "" : query)));
        if (body.length > 0) {
            h.put("content-digest", AgentSignatures.contentDigest(body));
            comps.add("content-digest");
            vals.put("content-digest", h.get("content-digest"));
        }
        String list = "\"" + String.join("\" \"", comps) + "\"";
        String params = ";created=" + created + ";expires=" + expires + ";keyid=\"kid-1\";alg=\"ed25519\";nonce=\"" + nonce + "\";tag=\"" + tag + "\"";
        StringBuilder base = new StringBuilder();
        for (String c : comps) base.append('"').append(c).append("\": ").append(vals.get(c)).append('\n');
        base.append("\"@signature-params\": (").append(list).append(')').append(params);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(a.kp().getPrivate());
        s.update(base.toString().getBytes(StandardCharsets.UTF_8));
        h.put("signature-input", "sig1=(" + list + ")" + params);
        h.put("signature", "sig1=:" + Base64.getEncoder().encodeToString(s.sign()) + ":");
        return h;
    }

    static final byte[] NONE = new byte[0];

    @Test
    void verifiesAnAgentAndRefusesTheRest() throws Exception {
        Agent a = agent();
        String[] status = {"ACTIVE"};
        AgentSignatures v = new AgentSignatures(kid -> kid.equals("kid-1") ? Optional.of(new AgentSignatures.AgentKey("shopbot", a.raw(), status[0])) : Optional.empty());
        byte[] body = "{\"amount\":100}".getBytes(StandardCharsets.UTF_8);
        String host = "shop.difme.local", path = "/v1/exchange/retail/intents";
        var ok = v.verify("POST", "http", host, path, null, sign(a, "POST", host, path, null, body, NOW - 10, NOW + 50, "n1", "agent-browser-auth"), body, NOW);
        assertTrue(ok.ok() && ok.signed(), ok.reason());
        assertEquals("shopbot", ok.agentId());
        assertEquals(AgentSignatures.REPLAY, v.verify("POST", "http", host, path, null, sign(a, "POST", host, path, null, body, NOW - 10, NOW + 50, "n1", "agent-browser-auth"), body, NOW).code());
        assertTrue(v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW, NOW + 60, "n1b", "Agent-pay-auth"), NONE, NOW).signed(), "the other network's tag");
        // another host, method, query, body
        assertEquals(AgentSignatures.INVALID, v.verify("POST", "http", "evil.example", path, null, sign(a, "POST", host, path, null, NONE, NOW, NOW + 60, "n2", "web-bot-auth"), NONE, NOW).code());
        assertEquals(AgentSignatures.INVALID, v.verify("DELETE", "http", host, path, null, sign(a, "POST", host, path, null, NONE, NOW, NOW + 60, "n3", "web-bot-auth"), NONE, NOW).code());
        assertEquals(AgentSignatures.INVALID, v.verify("GET", "http", host, "/p", "item=b", sign(a, "GET", host, "/p", "item=a", NONE, NOW, NOW + 60, "n4", "web-bot-auth"), NONE, NOW).code());
        assertEquals(AgentSignatures.DIGEST, v.verify("POST", "http", host, path, null, sign(a, "POST", host, path, null, body, NOW, NOW + 60, "n5", "web-bot-auth"),
                "{\"amount\":99900}".getBytes(StandardCharsets.UTF_8), NOW).code());
        // a body without content-digest covered
        assertEquals(AgentSignatures.COMPONENT, v.verify("POST", "http", host, path, null, sign(a, "POST", host, path, null, NONE, NOW, NOW + 60, "n6", "web-bot-auth"), body, NOW).code());
        // expired, window above 60 s, unknown tag
        assertEquals(AgentSignatures.EXPIRED, v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW - 70, NOW - 10, "n7", "web-bot-auth"), NONE, NOW).code());
        assertEquals(AgentSignatures.WINDOW, v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW, NOW + 300, "n8", "web-bot-auth"), NONE, NOW).code());
        assertEquals(AgentSignatures.TAG, v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW, NOW + 60, "n9", "crawler"), NONE, NOW).code());
        // paused and revoked agents: 403
        status[0] = "PAUSED";
        var paused = v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW, NOW + 60, "n10", "web-bot-auth"), NONE, NOW);
        assertEquals(AgentSignatures.PAUSED, paused.code());
        assertEquals(403, paused.httpStatus());
        status[0] = "REVOKED";
        assertEquals(AgentSignatures.REVOKED, v.verify("GET", "http", host, "/p", null, sign(a, "GET", host, "/p", null, NONE, NOW, NOW + 60, "n11", "web-bot-auth"), NONE, NOW).code());
        var none = v.verify("GET", "http", host, "/p", null, Map.of(), NONE, NOW);
        assertTrue(none.ok() && !none.signed());
        // a key not in the registry
        Agent other = agent();
        AgentSignatures v2 = new AgentSignatures(kid -> Optional.of(new AgentSignatures.AgentKey("shopbot", a.raw())));
        assertEquals(AgentSignatures.INVALID, v2.verify("GET", "http", host, "/p", null, sign(other, "GET", host, "/p", null, NONE, NOW, NOW + 60, "n12", "web-bot-auth"), NONE, NOW).code());
    }
}
