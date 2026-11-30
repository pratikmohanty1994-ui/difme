package dev.difme.exchange.rails.agent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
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
 * profiled by Web Bot Auth and the card networks' agent protocols. The request carries Signature-Input and Signature
 * (label sig1 or any one label); the covered components must include {@code @authority}; parameters created, expires,
 * keyid (the key's RFC 7638 thumbprint in the agent registry's key directory), alg ed25519, nonce and tag.
 *
 * <p>Accepted: a signature that verifies with a directory key, a tag in {@link #TAGS}, created no later than now (with
 * {@link #SKEW_S} of clock skew), not expired, a validity window of at most {@link #MAX_WINDOW_S}, and a nonce not seen
 * before within its window. A request without Signature-Input is not an agent request ({@link Result#none}).
 */
public final class AgentSignatures {
    public static final Set<String> TAGS = Set.of("web-bot-auth", "agent-browser-auth", "agent-payer-auth");
    public static final long SKEW_S = 60, MAX_WINDOW_S = 8 * 60;

    /** The agent registry's key directory: an Ed25519 key and its agent by keyid (thumbprint). */
    public interface KeyDirectory {
        Optional<AgentKey> key(String keyId);
    }

    public record AgentKey(String agentId, byte[] ed25519) {}

    /** none: not an agent request; ok: verified (agentId, tag); otherwise refused with a reason. */
    public record Result(boolean signed, boolean ok, String agentId, String tag, String reason) {
        static Result none() { return new Result(false, true, null, null, null); }
        static Result refused(String why) { return new Result(true, false, null, null, why); }
    }

    private static final Pattern INPUT = Pattern.compile("^\\s*([A-Za-z0-9_-]+)=\\(([^)]*)\\)(.*)$");
    private static final Pattern PARAM = Pattern.compile(";\\s*([a-z]+)=(\"[^\"]*\"|[0-9]+)");
    private static final Pattern SIG = Pattern.compile("([A-Za-z0-9_-]+)=:([A-Za-z0-9+/=]+):");

    private final KeyDirectory directory;
    private final Map<String, Long> nonces = new ConcurrentHashMap<>(); // nonce -> expires (s)

    public AgentSignatures(KeyDirectory directory) { this.directory = directory; }

    /**
     * @param headers request headers by lower-case name (only the covered ones are needed)
     */
    public Result verify(String method, String authority, String path, Map<String, String> headers, long nowS) {
        String input = headers.get("signature-input"), sigHeader = headers.get("signature");
        if (input == null) return Result.none();
        if (sigHeader == null) return Result.refused("Signature-Input without Signature");
        Matcher m = INPUT.matcher(input.split(",(?=\\s*[A-Za-z0-9_-]+=\\()")[0]);
        if (!m.matches()) return Result.refused("Signature-Input is not a single inner list");
        String label = m.group(1), list = m.group(2), paramsText = m.group(3);
        Map<String, String> p = new LinkedHashMap<>();
        Matcher pm = PARAM.matcher(paramsText);
        while (pm.find()) p.put(pm.group(1), pm.group(2).replace("\"", ""));
        List<String> components = new ArrayList<>();
        for (String c : list.trim().split("\\s+")) if (!c.isEmpty()) components.add(c.replace("\"", ""));
        if (!components.contains("@authority")) return Result.refused("@authority is not covered");
        String tag = p.get("tag"), keyId = p.get("keyid"), nonce = p.get("nonce");
        if (tag == null || !TAGS.contains(tag)) return Result.refused("tag " + tag + " not accepted");
        if (!"ed25519".equals(p.getOrDefault("alg", "ed25519"))) return Result.refused("alg must be ed25519");
        if (keyId == null || nonce == null || !p.containsKey("created") || !p.containsKey("expires"))
            return Result.refused("created, expires, keyid and nonce are required");
        long created = Long.parseLong(p.get("created")), expires = Long.parseLong(p.get("expires"));
        if (created > nowS + SKEW_S) return Result.refused("created in the future");
        if (expires <= nowS) return Result.refused("signature expired");
        if (expires - created > MAX_WINDOW_S) return Result.refused("validity window above " + MAX_WINDOW_S + " s");
        Optional<AgentKey> key = directory.key(keyId);
        if (key.isEmpty()) return Result.refused("keyid not in the agent registry");
        byte[] sig = null;
        Matcher sm = SIG.matcher(sigHeader);
        while (sm.find()) if (sm.group(1).equals(label)) sig = Base64.getDecoder().decode(sm.group(2));
        if (sig == null) return Result.refused("no Signature for " + label);
        StringBuilder base = new StringBuilder();
        for (String c : components) {
            String v = switch (c) {
                case "@authority" -> authority.toLowerCase(Locale.ROOT);
                case "@method" -> method.toUpperCase(Locale.ROOT);
                case "@path" -> path;
                default -> c.startsWith("@") ? null : headers.get(c);
            };
            if (v == null) return Result.refused("covered component " + c + " missing");
            base.append('"').append(c).append("\": ").append(v.trim()).append('\n');
        }
        base.append("\"@signature-params\": (").append(list.trim()).append(')').append(paramsText.trim());
        try {
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(ed25519(key.get().ed25519()));
            v.update(base.toString().getBytes(StandardCharsets.UTF_8));
            if (!v.verify(sig)) return Result.refused("signature does not verify");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return Result.refused("signature: " + e.getMessage());
        }
        nonces.values().removeIf(exp -> exp <= nowS);
        if (nonces.putIfAbsent(keyId + "|" + nonce, expires) != null) return Result.refused("nonce replayed");
        return new Result(true, true, key.get().agentId(), tag, null);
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
