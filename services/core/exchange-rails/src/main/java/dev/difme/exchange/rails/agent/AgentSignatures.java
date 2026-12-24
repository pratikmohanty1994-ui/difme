package dev.difme.exchange.rails.agent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Merchant-side check of an AI agent's HTTP request signature (ADR-030 step 5): RFC 9421 HTTP Message Signatures as
 * profiled by Web Bot Auth and the card networks' agent protocols, in DIFME's profile (the same as the Go
 * internal/webbotauth):
 *
 * <ul>
 *   <li>covered: {@code @method}, {@code @authority} and {@code @path} always; {@code @query} when the request has a
 *       query; {@code content-digest} (RFC 9530 sha-256, checked against the body) when it has a body;
 *       {@code signature-agent} when that header is sent; {@code @scheme} may be covered;
 *   <li>tag in {@link #TAGS}, alg ed25519, keyid = the key's RFC 7638 thumbprint in the registry's key directory;
 *   <li>a validity window of at most {@link #MAX_WINDOW_S}, created at most {@link #SKEW_S} ahead; a nonce once;
 *   <li>the agent ACTIVE in the registry: a paused or revoked agent is refused even with a valid signature (403).
 * </ul>
 *
 * A request without Signature-Input is not an agent request ({@link Result#none}). Refusals carry a stable code.
 */
public final class AgentSignatures {
    public static final Set<String> TAGS = Set.of("web-bot-auth", "agent-browser-auth", "agent-payer-auth", "Agent-pay-auth");
    public static final long SKEW_S = 30, MAX_WINDOW_S = 60;

    public static final String MALFORMED = "agent_signature_malformed", COMPONENT = "agent_signature_component_missing",
            TAG = "agent_signature_tag", EXPIRED = "agent_signature_expired", WINDOW = "agent_signature_window",
            UNKNOWN_KEY = "agent_key_unknown", INVALID = "agent_signature_invalid", REPLAY = "agent_signature_replayed",
            DIGEST = "agent_content_digest_mismatch", PAUSED = "agent_paused", REVOKED = "agent_revoked";

    /** The agent registry's key directory: an Ed25519 key and its agent by keyid (thumbprint). */
    public interface KeyDirectory {
        Optional<AgentKey> key(String keyId);
    }

    /** status: ACTIVE, PAUSED or REVOKED (null counts as ACTIVE). */
    public record AgentKey(String agentId, byte[] ed25519, String status) {
        public AgentKey(String agentId, byte[] ed25519) { this(agentId, ed25519, "ACTIVE"); }
    }

    /** none: not an agent request; ok: verified (agentId, tag, the Ed25519 key that signed); otherwise refused with a code and reason. */
    public record Result(boolean signed, boolean ok, String agentId, String tag, String code, String reason, byte[] key) {
        static Result none() { return new Result(false, true, null, null, null, null, null); }
        static Result refused(String code, String why) { return new Result(true, false, null, null, code, why, null); }
        /** 403 for an agent the registry paused or revoked, 401 for any other refusal. */
        public int httpStatus() { return PAUSED.equals(code) || REVOKED.equals(code) ? 403 : 401; }
    }

    private static final Pattern INPUT = Pattern.compile("^\\s*([A-Za-z0-9_-]+)=\\(([^)]*)\\)(.*)$");
    private static final Pattern PARAM = Pattern.compile(";\\s*([a-z]+)=(\"[^\"]*\"|[0-9]+)");
    private static final Pattern SIG = Pattern.compile("([A-Za-z0-9_-]+)=:([A-Za-z0-9+/=]+):");

    private final KeyDirectory directory;
    private final Map<String, Long> nonces = new ConcurrentHashMap<>(); // keyid|nonce -> expires (s)

    public AgentSignatures(KeyDirectory directory) { this.directory = directory; }

    /** The RFC 9530 Content-Digest (sha-256) of a body. */
    public static String contentDigest(byte[] body) {
        try {
            return "sha-256=:" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body)) + ":";
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param scheme  http or https as the agent addressed the merchant
     * @param query   the raw query without '?', or null/empty for none
     * @param headers request headers by lower-case name
     * @param body    the request body (empty for none)
     */
    public Result verify(String method, String scheme, String authority, String path, String query, Map<String, String> headers, byte[] body, long nowS) {
        String input = headers.get("signature-input"), sigHeader = headers.get("signature");
        if (input == null) return Result.none();
        if (sigHeader == null) return Result.refused(MALFORMED, "Signature-Input without Signature");
        Matcher m = INPUT.matcher(input.split(",(?=\\s*[A-Za-z0-9_-]+=\\()")[0]);
        if (!m.matches()) return Result.refused(MALFORMED, "Signature-Input is not a single inner list");
        String label = m.group(1), list = m.group(2), paramsText = m.group(3);
        Map<String, String> p = new LinkedHashMap<>();
        Matcher pm = PARAM.matcher(paramsText);
        while (pm.find()) p.put(pm.group(1), pm.group(2).replace("\"", ""));
        List<String> components = new ArrayList<>();
        for (String c : list.trim().split("\\s+")) if (!c.isEmpty()) components.add(c.replace("\"", ""));
        boolean hasQuery = query != null && !query.isEmpty(), hasBody = body != null && body.length > 0;
        List<String> need = new ArrayList<>(List.of("@method", "@authority", "@path"));
        if (hasQuery) need.add("@query");
        if (hasBody) need.add("content-digest");
        if (headers.containsKey("signature-agent")) need.add("signature-agent");
        for (String c : need) if (!components.contains(c)) return Result.refused(COMPONENT, c + " is not covered");
        String tag = p.get("tag"), keyId = p.get("keyid"), nonce = p.get("nonce");
        if (tag == null || !TAGS.contains(tag)) return Result.refused(TAG, "tag " + tag + " not accepted");
        if (!"ed25519".equals(p.getOrDefault("alg", "ed25519"))) return Result.refused(MALFORMED, "alg must be ed25519");
        if (keyId == null || nonce == null || !p.containsKey("created") || !p.containsKey("expires"))
            return Result.refused(MALFORMED, "created, expires, keyid and nonce are required");
        long created, expires;
        try {
            created = Long.parseLong(p.get("created"));
            expires = Long.parseLong(p.get("expires"));
        } catch (NumberFormatException e) {
            return Result.refused(MALFORMED, "created/expires");
        }
        if (created > nowS + SKEW_S) return Result.refused(WINDOW, "created in the future");
        if (expires <= nowS) return Result.refused(EXPIRED, "signature expired");
        if (expires <= created || expires - created > MAX_WINDOW_S) return Result.refused(WINDOW, "validity window above " + MAX_WINDOW_S + " s");
        if (components.contains("content-digest") && !contentDigest(hasBody ? body : new byte[0]).equals(headers.get("content-digest")))
            return Result.refused(DIGEST, "Content-Digest does not match the body");
        Optional<AgentKey> key = directory.key(keyId);
        if (key.isEmpty()) return Result.refused(UNKNOWN_KEY, "keyid not in the agent registry");
        byte[] sig = null;
        Matcher sm = SIG.matcher(sigHeader);
        while (sm.find()) if (sm.group(1).equals(label)) sig = Base64.getDecoder().decode(sm.group(2));
        if (sig == null) return Result.refused(MALFORMED, "no Signature for " + label);
        StringBuilder base = new StringBuilder();
        for (String c : components) {
            String v = switch (c) {
                case "@authority" -> authority.toLowerCase(Locale.ROOT);
                case "@method" -> method.toUpperCase(Locale.ROOT);
                case "@scheme" -> scheme.toLowerCase(Locale.ROOT);
                case "@path" -> path;
                case "@query" -> "?" + (hasQuery ? query : "");
                default -> c.startsWith("@") ? null : headers.get(c);
            };
            if (v == null) return Result.refused(COMPONENT, "covered component " + c + " missing");
            base.append('"').append(c).append("\": ").append(v.trim()).append('\n');
        }
        base.append("\"@signature-params\": (").append(list.trim()).append(')').append(paramsText.trim());
        try {
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(ed25519(key.get().ed25519()));
            v.update(base.toString().getBytes(StandardCharsets.UTF_8));
            if (!v.verify(sig)) return Result.refused(INVALID, "signature does not verify");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return Result.refused(INVALID, "signature: " + e.getMessage());
        }
        String status = key.get().status() == null ? "ACTIVE" : key.get().status().toUpperCase(Locale.ROOT);
        if (status.equals("PAUSED")) return Result.refused(PAUSED, "agent " + key.get().agentId() + " is paused in the registry");
        if (status.equals("REVOKED")) return Result.refused(REVOKED, "agent " + key.get().agentId() + " is revoked in the registry");
        nonces.values().removeIf(exp -> exp <= nowS);
        if (nonces.putIfAbsent(keyId + "|" + nonce, expires) != null) return Result.refused(REPLAY, "nonce replayed");
        return new Result(true, true, key.get().agentId(), tag, null, null, key.get().ed25519());
    }

    /** An Ed25519 public key from its 32 raw bytes (the JWK x). */
    public static PublicKey ed25519(byte[] raw) throws GeneralSecurityException {
        if (raw.length != 32) throw new GeneralSecurityException("Ed25519 key must be 32 bytes");
        byte[] spki = new byte[44];
        System.arraycopy(HexFormat.of().parseHex("302a300506032b6570032100"), 0, spki, 0, 12);
        System.arraycopy(raw, 0, spki, 12, 32);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
    }
}
