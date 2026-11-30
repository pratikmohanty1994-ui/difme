package dev.difme.hsm;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class SealServerTest {
    private static byte[] key() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    @Test
    void wrapsAndUnwrapsTheRootKeyWithFreshNonces() throws Exception {
        SealServer s = new SealServer(key(), "openbao-seal");
        byte[] root = "openbao root key, 32 bytes long!".getBytes();
        String a = s.encrypt(root), b = s.encrypt(root);
        assertTrue(a.startsWith("vault:v1:"));
        assertNotEquals(a, b, "a fresh nonce per wrap");
        assertArrayEquals(root, s.decrypt(a));
        assertArrayEquals(root, s.decrypt(b));
    }

    @Test
    void refusesTamperedCiphertextAndAnotherKey() throws Exception {
        byte[] k = key();
        SealServer s = new SealServer(k, "openbao-seal");
        String c = s.encrypt("secret".getBytes());
        byte[] raw = Base64.getDecoder().decode(c.substring(9));
        raw[raw.length - 1] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> s.decrypt("vault:v1:" + Base64.getEncoder().encodeToString(raw)));
        assertThrows(GeneralSecurityException.class, () -> new SealServer(key(), "openbao-seal").decrypt(c), "another seal key");
        assertThrows(GeneralSecurityException.class, () -> new SealServer(k, "other-name").decrypt(c), "the key name is bound in");
        assertThrows(IllegalArgumentException.class, () -> new SealServer(new byte[16], "x"));
    }

    @Test
    void speaksTheTransitApiOpenBaosSealUses() throws Exception {
        SealServer s = new SealServer(key(), "openbao-seal");
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", s::handle);
        http.start();
        try {
            String base = "http://127.0.0.1:" + http.getAddress().getPort();
            HttpClient c = HttpClient.newHttpClient();
            String pt = Base64.getEncoder().encodeToString("root-key".getBytes());
            HttpResponse<String> enc = c.send(HttpRequest.newBuilder(URI.create(base + "/v1/transit/encrypt/openbao-seal"))
                    .header("X-Vault-Token", "ignored").POST(HttpRequest.BodyPublishers.ofString("{\"plaintext\":\"" + pt + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, enc.statusCode(), enc.body());
            Matcher m = Pattern.compile("\"ciphertext\":\"([^\"]+)\"").matcher(enc.body());
            assertTrue(m.find());
            HttpResponse<String> dec = c.send(HttpRequest.newBuilder(URI.create(base + "/v1/transit/decrypt/openbao-seal"))
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"ciphertext\":\"" + m.group(1) + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, dec.statusCode(), dec.body());
            assertTrue(dec.body().contains("\"plaintext\":\"" + pt + "\""));
            assertEquals(400, c.send(HttpRequest.newBuilder(URI.create(base + "/v1/transit/encrypt/other-key"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"plaintext\":\"" + pt + "\"}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404, c.send(HttpRequest.newBuilder(URI.create(base + "/v1/transit/export/encryption-key/openbao-seal")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode(), "the key is never exported");
            assertEquals(200, c.send(HttpRequest.newBuilder(URI.create(base + "/v1/auth/token/lookup-self")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally {
            http.stop(0);
        }
    }
}
