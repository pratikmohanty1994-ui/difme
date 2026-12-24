package dev.difme.openfinance.fapi;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP message signatures (RFC 9421) with Content-Digest (RFC 9530): each request that moves money or starts a service
 * is signed by the client, and every answer to an agent by the gateway, so both hold evidence of what was asked and
 * answered. The covered components are fixed here, not negotiated: a signature that leaves one out is refused.
 */
public final class HttpSignatures {
    private static final Pattern INPUT = Pattern.compile("([a-z][a-z0-9_-]{0,31})=(\\(((?:\"[a-z@-]+\"(?: (?=\"))?)+)\\)((?:;[a-z]+=(?:\"[\\x20\\x21\\x23-\\x5b\\x5d-\\x7e]*\"|[0-9]{1,12}))*))");
    private static final Pattern PARAM = Pattern.compile(";([a-z]+)=(?:\"([^\"]*)\"|([0-9]+))");
    private static final Pattern SIGNATURE = Pattern.compile("([a-z][a-z0-9_-]{0,31})=:([A-Za-z0-9+/]+={0,2}):");
    static final List<String> REQUEST = List.of("@method", "@target-uri", "authorization", "content-digest");
    static final long MAX_AGE = 60;

    private HttpSignatures() {}

    public static String digest(byte[] body) { return "sha-256=:" + Base64.getEncoder().encodeToString(dev.difme.vc.jose.B64.sha256(body)) + ":"; }

    /** Checks a request's signature with the client's registered key; {@code header} answers a header's only value or null. */
    public static void verifyRequest(String method, String targetUri, Function<String, String> header, byte[] body, JsonNode clientJwk, long now) {
        String cd = header.apply("content-digest"), in = header.apply("signature-input"), sig = header.apply("signature");
        if (cd == null || in == null || sig == null) throw bad("Content-Digest, Signature-Input and Signature are required here");
        if (!digest(body).equals(cd.trim())) throw bad("Content-Digest is not this body's sha-256");
        Matcher m = INPUT.matcher(in.trim()), s = SIGNATURE.matcher(sig.trim());
        if (!m.matches() || !s.matches() || !m.group(1).equals(s.group(1))) throw bad("one signature, with its input under the same label");
        List<String> covered = new ArrayList<>();
        for (String c : m.group(3).split(" ")) covered.add(c.substring(1, c.length() - 1));
        if (!covered.containsAll(REQUEST)) throw bad("the signature must cover " + String.join(", ", REQUEST));
        long created = -1;
        String keyid = null, alg = null;
        for (Matcher p = PARAM.matcher(m.group(4)); p.find(); ) {
            switch (p.group(1)) {
                case "created" -> created = p.group(3) == null ? -1 : Long.parseLong(p.group(3));
                case "keyid" -> keyid = p.group(2);
                case "alg" -> alg = p.group(2);
                default -> { }
            }
        }
        if (created < now - MAX_AGE || created > now + MAX_AGE) throw bad("the signature was not made just now");
        if (!Jwk.thumbprint(clientJwk).equals(keyid)) throw bad("keyid must be the thumbprint of the client's registered key");
        String jws = "EC".equals(clientJwk.path("kty").asText()) ? "ES256" : "PS256";
        if (alg != null && !alg.equals(jws.equals("ES256") ? "ecdsa-p256-sha256" : "rsa-pss-sha256")) throw bad("alg does not fit the client's key");
        StringBuilder base = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String c : covered) {
            if (!seen.add(c)) throw bad("a component is covered twice");
            String v = switch (c) {
                case "@method" -> method;
                case "@target-uri" -> targetUri;
                default -> c.startsWith("@") ? null : header.apply(c);
            };
            if (v == null) throw bad("covered component " + c + " is not in the request");
            base.append('"').append(c).append("\": ").append(v.trim()).append('\n');
        }
        base.append("\"@signature-params\": ").append(m.group(2));
        boolean ok;
        try {
            ok = Jws.verify(jws, Jwk.toKey(clientJwk), base.toString().getBytes(StandardCharsets.UTF_8), Base64.getDecoder().decode(s.group(2)));
        } catch (IllegalArgumentException e) {
            throw bad(e.getMessage());
        }
        if (!ok) throw bad("the signature does not verify");
    }

    /** The gateway's signature over an answer, bound to the request it answers. */
    public record Signed(String contentDigest, String input, String signature) {}

    public static Signed signResponse(int status, String method, String targetUri, byte[] body, Signer gateway, long now) {
        String cd = digest(body);
        String params = "(\"@status\" \"content-digest\" \"@method\";req \"@target-uri\";req);created=" + now + ";keyid=\"" + gateway.kid() + "\";alg=\"ecdsa-p256-sha256\"";
        String base = "\"@status\": " + status + "\n\"content-digest\": " + cd + "\n\"@method\";req: " + method + "\n\"@target-uri\";req: " + targetUri
                + "\n\"@signature-params\": " + params;
        return new Signed(cd, "gw=" + params, "gw=:" + Base64.getEncoder().encodeToString(gateway.sign(base.getBytes(StandardCharsets.UTF_8))) + ":");
    }

    private static OAuthError bad(String d) { return OAuthError.request("message signature: " + d); }
}
