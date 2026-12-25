package dev.difme.exchange.rails.partner;

import dev.difme.exchange.rails.agent.AgentSignatures;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Purchase orders and their answers, signed both ways (RFC 9421 HTTP Message Signatures, Ed25519; digests RFC 9530).
 *
 * <p>The exchange signs the order over its method, target, body and Idempotency-Key, so that the agent buys for nobody
 * else. The agent signs its answer with the key its partner registered, over the answer's status and body and over the
 * order's own body and Idempotency-Key: the answer counts for that order only, and the partner cannot deny it later.
 */
final class SignedOrders {
    static final String ORDER_TAG = "difme-purchase-order", ANSWER_TAG = "difme-purchase-answer";
    static final String ORDER = "(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\")";
    static final String ANSWER = "(\"@status\" \"content-digest\" \"content-digest\";req \"idempotency-key\";req)";
    static final long ORDER_LIVES_S = 60;

    private static final Pattern INPUT = Pattern.compile("([a-z][a-z0-9_-]*)=(\\([^)]*\\))((?:;[a-z]+=(?:\"[^\"]*\"|[0-9]+))*)");
    private static final Pattern PARAM = Pattern.compile(";([a-z]+)=(?:\"([^\"]*)\"|([0-9]+))");

    private SignedOrders() {}

    /** The RFC 7638 thumbprint of an Ed25519 key. */
    static String keyId(PublicKey key) {
        byte[] spki = key.getEncoded(), raw = Arrays.copyOfRange(spki, spki.length - 32, spki.length);
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        try {
            return b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(
                    ("{\"crv\":\"Ed25519\",\"kty\":\"OKP\",\"x\":\"" + b64.encodeToString(raw) + "\"}").getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The headers that go with an order. */
    static Map<String, String> order(URI target, byte[] body, String idempotencyKey, long nowS, HttpPartnerAgents.OrderSigner signer) throws IOException {
        String digest = AgentSignatures.contentDigest(body);
        String params = ORDER + ";created=" + nowS + ";expires=" + (nowS + ORDER_LIVES_S) + ";keyid=\"" + keyId(signer.publicKey()) + "\";alg=\"ed25519\";tag=\"" + ORDER_TAG + "\"";
        String base = "\"@method\": POST\n\"@target-uri\": " + target + "\n\"content-digest\": " + digest + "\n\"idempotency-key\": " + idempotencyKey
                + "\n\"@signature-params\": " + params;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Idempotency-Key", idempotencyKey);
        h.put("Content-Digest", digest);
        h.put("Signature-Input", "order=" + params);
        h.put("Signature", "order=:" + Base64.getEncoder().encodeToString(signer.sign(base.getBytes(StandardCharsets.UTF_8))) + ":");
        return h;
    }

    /** Null when the answer is the agent's own to exactly this order; else what is wrong with it. */
    static String wrong(int status, Function<String, String> header, byte[] body, byte[] orderBody, String idempotencyKey, PublicKey agent) {
        String input = header.apply("Signature-Input"), signature = header.apply("Signature");
        if (input == null || signature == null) return "not signed";
        Matcher m = INPUT.matcher(input.strip());
        if (!m.matches() || !ANSWER.equals(m.group(2))) return "the signature must cover " + ANSWER;
        Map<String, String> p = new LinkedHashMap<>();
        Matcher q = PARAM.matcher(m.group(3));
        while (q.find()) p.put(q.group(1), q.group(2) != null ? q.group(2) : q.group(3));
        if (!ANSWER_TAG.equals(p.get("tag")) || !"ed25519".equals(p.getOrDefault("alg", "ed25519"))) return "tag must be " + ANSWER_TAG + ", alg ed25519";
        if (!keyId(agent).equals(p.get("keyid"))) return "signed with another key than the partner registered";
        String digest = AgentSignatures.contentDigest(body);
        if (!digest.equals(header.apply("Content-Digest"))) return "Content-Digest does not match the answer";
        Matcher s = Pattern.compile(Pattern.quote(m.group(1)) + "=:([A-Za-z0-9+/]{86}==):").matcher(signature.strip());
        if (!s.matches()) return "no Ed25519 signature for " + m.group(1);
        String base = "\"@status\": " + status + "\n\"content-digest\": " + digest + "\n\"content-digest\";req: " + AgentSignatures.contentDigest(orderBody)
                + "\n\"idempotency-key\";req: " + idempotencyKey + "\n\"@signature-params\": " + m.group(2) + m.group(3);
        try {
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(agent);
            v.update(base.getBytes(StandardCharsets.UTF_8));
            return v.verify(Base64.getDecoder().decode(s.group(1))) ? null : "the signature does not verify";
        } catch (GeneralSecurityException e) {
            return "the signature does not verify";
        }
    }
}
