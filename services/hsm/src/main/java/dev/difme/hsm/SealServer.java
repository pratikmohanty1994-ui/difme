package dev.difme.hsm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Seal mode (ADR-026, "OpenBao's seal without a cycle"): the security module holds OpenBao's seal key and nothing else,
 * and answers the part of OpenBao's Transit API that OpenBao's {@code seal "transit"} uses to wrap and unwrap its root
 * key. The key comes from the root Trustee (trustee-root, which stores it on its own volume, not in OpenBao) by attested
 * release, lives only in this process's memory, and never leaves it: callers send plaintext to wrap and get ciphertext
 * back, or the reverse.
 *
 * <p>Endpoints (OpenBao Transit request/response shapes): {@code POST /v1/transit/encrypt/<key>} {@code {"plaintext":
 * b64}} gives {@code {"data": {"ciphertext": "vault:v1:<b64 nonce||ciphertext||tag>", "key_version": 1}}}; {@code
 * POST /v1/transit/decrypt/<key>} {@code {"ciphertext": "vault:v1:…"}} gives {@code {"data": {"plaintext": b64}}};
 * {@code GET /v1/auth/token/lookup-self} answers a non-renewable token (the seal client checks it). AES-256-GCM, a fresh
 * 96-bit nonce per wrap, the key name as additional data. Only OpenBao's service account may call this (mesh
 * authorisation policy); the transit token OpenBao sends is not a secret here.
 */
public final class SealServer {
    private static final Pattern PATH = Pattern.compile("^/v1/transit/(encrypt|decrypt)/([A-Za-z0-9_.-]{1,64})$");
    private static final Pattern FIELD = Pattern.compile("\"(plaintext|ciphertext)\"\\s*:\\s*\"([^\"]*)\"");
    private static final String PREFIX = "vault:v1:";

    private final byte[] key;
    private final String keyName;
    private final SecureRandom random = new SecureRandom();

    public SealServer(byte[] key, String keyName) {
        if (key.length != 32) throw new IllegalArgumentException("seal key must be 32 bytes (AES-256)");
        this.key = key.clone();
        this.keyName = keyName;
    }

    /** Starts seal mode: the seal key by attested release from the root Trustee, then the Transit endpoints. */
    public static HttpServer start(Map<String, String> env) throws Exception {
        KbsClient kbs = new KbsClient(env.get("HSM_KBS_URL"), env.getOrDefault("HSM_TEE_SVN", "3"));
        String resource = env.getOrDefault("SEAL_KBS_RESOURCE", "difme/seal/key");
        byte[] text = kbs.resource(resource);
        byte[] key = Base64.getDecoder().decode(new String(text, StandardCharsets.US_ASCII).trim());
        Arrays.fill(text, (byte) 0);
        SealServer s = new SealServer(key, env.getOrDefault("SEAL_KEY_NAME", "openbao-seal"));
        Arrays.fill(key, (byte) 0);
        System.out.println("hsm: seal mode: OpenBao's seal key released by attestation from " + env.get("HSM_KBS_URL") + " (" + resource + ")");
        System.out.flush();
        String[] hp = env.getOrDefault("HSM_ADDR", "127.0.0.1:8700").split(":");
        HttpServer http = HttpServer.create(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 0);
        http.createContext("/", s::handle);
        http.start();
        return http;
    }

    String encrypt(byte[] plaintext) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(keyName.getBytes(StandardCharsets.UTF_8));
        byte[] ct = c.doFinal(plaintext);
        byte[] out = new byte[12 + ct.length];
        System.arraycopy(nonce, 0, out, 0, 12);
        System.arraycopy(ct, 0, out, 12, ct.length);
        return PREFIX + Base64.getEncoder().encodeToString(out);
    }

    byte[] decrypt(String ciphertext) throws GeneralSecurityException {
        if (!ciphertext.startsWith(PREFIX)) throw new GeneralSecurityException("not a v1 ciphertext");
        byte[] in = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
        if (in.length < 12 + 16) throw new GeneralSecurityException("ciphertext too short");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, in, 0, 12));
        c.updateAAD(keyName.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(in, 12, in.length - 12);
    }

    void handle(HttpExchange x) throws IOException {
        try (x) {
            String path = x.getRequestURI().getPath();
            if ("GET".equals(x.getRequestMethod()) && path.equals("/v1/auth/token/lookup-self")) {
                reply(x, 200, "{\"data\":{\"renewable\":false,\"ttl\":0,\"policies\":[\"seal\"]}}");
                return;
            }
            Matcher m = PATH.matcher(path);
            if (!"POST".equals(x.getRequestMethod()) && !"PUT".equals(x.getRequestMethod()) || !m.matches()) {
                reply(x, 404, "{\"errors\":[\"unsupported path\"]}");
                return;
            }
            if (!m.group(2).equals(keyName)) {
                reply(x, 400, "{\"errors\":[\"encryption key not found\"]}");
                return;
            }
            String body;
            try (InputStream in = x.getRequestBody()) {
                body = new String(in.readNBytes(1 << 16), StandardCharsets.UTF_8);
            }
            Matcher f = FIELD.matcher(body);
            String want = m.group(1).equals("encrypt") ? "plaintext" : "ciphertext";
            String value = null;
            while (f.find()) if (f.group(1).equals(want)) value = f.group(2);
            if (value == null) {
                reply(x, 400, "{\"errors\":[\"missing " + want + "\"]}");
                return;
            }
            try {
                if (want.equals("plaintext")) {
                    reply(x, 200, "{\"data\":{\"ciphertext\":\"" + encrypt(Base64.getDecoder().decode(value)) + "\",\"key_version\":1}}");
                } else {
                    byte[] pt = decrypt(value);
                    reply(x, 200, "{\"data\":{\"plaintext\":\"" + Base64.getEncoder().encodeToString(pt) + "\"}}");
                    Arrays.fill(pt, (byte) 0);
                }
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                reply(x, 400, "{\"errors\":[\"" + (want.equals("plaintext") ? "invalid plaintext" : "invalid ciphertext") + "\"]}");
            }
        }
    }

    private static void reply(HttpExchange x, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }
}
