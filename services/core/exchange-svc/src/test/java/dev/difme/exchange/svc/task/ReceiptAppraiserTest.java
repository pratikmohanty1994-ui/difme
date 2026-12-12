package dev.difme.exchange.svc.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.difme.exchange.kernel.Canonical;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The appraisal against a receipt and EAT the verifier node itself issued (services/verifier tests/golden.rs, pinned
 * bytes), so the Rust issuer and this relying party are held to one wire format; then each way a receipt is refused.
 */
class ReceiptAppraiserTest {
    static final JsonNode G = golden();
    static final PublicKey KEY = sec1(Base64.getDecoder().decode(G.get("public_key_sec1").asText()));
    static final ReceiptAppraiser.Certificate CERT = new ReceiptAppraiser.Certificate(G.get("certificate").asText(), KEY);
    static final String JWS = G.get("receipt_jws").asText(), EAT = G.get("eat").asText();
    static final String KERNEL = G.get("receipt").get("kernel_digest").asText(), IMAGE = G.get("image_digest").asText();

    final AtomicLong now = new AtomicLong(G.get("now_s").asLong() * 1000);

    static JsonNode golden() {
        try {
            return new ObjectMapper().readTree(Files.readString(Path.of("../../verifier/tests/fixtures/receipt.golden.json")));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An uncompressed P-256 point as a public key (the fixed SubjectPublicKeyInfo prefix for P-256, RFC 5480). */
    static PublicKey sec1(byte[] point) {
        try {
            byte[] spki = HexFormat.of().parseHex("3059301306072a8648ce3d020106082a8648ce3d030107034200");
            byte[] der = new byte[spki.length + point.length];
            System.arraycopy(spki, 0, der, 0, spki.length);
            System.arraycopy(point, 0, der, spki.length, point.length);
            return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    ReceiptAppraiser appraiser(ReceiptAppraiser.Certificates certs, Set<String> kernels, String image) {
        return new ReceiptAppraiser(certs, "verifier-receipt", "verifier-eat", kernels, image, now::get);
    }

    ReceiptAppraiser appraiser() { return appraiser(label -> CERT, Set.of(), IMAGE); }

    static String reason(TaskMarket.Appraisal a) {
        assertFalse(a.affirming(), "refused");
        return a.reason();
    }

    @Test
    void theNodesOwnReceiptAppraisesAsAffirming() {
        TaskMarket.Appraisal a = appraiser(label -> CERT, Set.of(KERNEL), IMAGE).appraise(JWS, EAT);
        assertTrue(a.affirming(), a.reason());
        assertEquals(G.get("nonce").asText(), a.nonce(), "the EAT nonce goes back to the market");
        assertEquals("019b1a2c-3d4e-7f00-8a00-0123456789ab", a.receipt().get("task_id"));
        assertEquals(70000, ((Number) a.receipt().get("metered_minor")).longValue());
        assertTrue(appraiser(label -> CERT, Set.of(), null).appraise(JWS, EAT).affirming(), "no reference image pinned");
    }

    @Test
    void referenceValuesAndClaims() {
        assertTrue(reason(appraiser(label -> CERT, Set.of("sha256:" + "00".repeat(32)), IMAGE).appraise(JWS, EAT)).contains("reference value"));
        assertTrue(reason(appraiser(label -> CERT, Set.of(), "sha256:" + "00".repeat(32)).appraise(JWS, EAT)).contains("image"));
        now.set((G.get("receipt").get("iat").asLong() - 301) * 1000);
        assertTrue(reason(appraiser().appraise(JWS, EAT)).contains("iat"));
    }

    @Test
    void theEatMustBeTheOneTheReceiptCarriesAndSignedWithTheEatKey() throws Exception {
        assertTrue(reason(appraiser().appraise(JWS, EAT.substring(1))).contains("presented"));
        assertTrue(reason(appraiser().appraise(JWS, null)).contains("presented"));
        var other = KeyPairGenerator.getInstance("EC");
        other.initialize(new ECGenParameterSpec("secp256r1"));
        var wrongEatKey = new ReceiptAppraiser.Certificate(CERT.x5c(), other.generateKeyPair().getPublic());
        assertTrue(reason(appraiser(label -> label.equals("verifier-eat") ? wrongEatKey : CERT, Set.of(), IMAGE).appraise(JWS, EAT))
                .contains("EAT's signature"));
    }

    @Test
    void aTamperedOrMalformedReceiptIsRefused() throws Exception {
        String[] p = JWS.split("\\.");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = new ObjectMapper().readValue(Base64.getUrlDecoder().decode(p[1]), LinkedHashMap.class);
        body.put("metered_minor", 99999);
        String forged = p[0] + "." + b64u(Canonical.json(body)) + "." + p[2];
        assertTrue(reason(appraiser().appraise(forged, EAT)).contains("signature"));
        String spaced = p[0] + "." + b64u(" " + new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8)) + "." + p[2];
        assertTrue(reason(appraiser().appraise(spaced, EAT)).contains("JCS"));
        assertTrue(reason(appraiser().appraise(p[0] + "." + p[1], EAT)).contains("three"));
        assertTrue(reason(appraiser().appraise(null, EAT)).contains("compact JWS"));
        String kid = b64u("{\"alg\":\"ES256\",\"kid\":\"other\",\"typ\":\"" + ReceiptAppraiser.TYP + "\",\"x5c\":[\"" + CERT.x5c() + "\"]}");
        assertTrue(reason(appraiser().appraise(kid + "." + p[1] + "." + p[2], EAT)).contains("kid verifier-receipt"));
    }

    @Test
    void theSigningCertificateIsTheModulesAndIsFetchedAgainOnlyAfterAPause() throws Exception {
        var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        var stale = new ReceiptAppraiser.Certificate(Base64.getEncoder().encodeToString("old certificate".getBytes(StandardCharsets.UTF_8)),
                gen.generateKeyPair().getPublic());
        AtomicReference<ReceiptAppraiser.Certificate> published = new AtomicReference<>(stale);
        AtomicInteger fetches = new AtomicInteger();
        ReceiptAppraiser a = appraiser(label -> { fetches.incrementAndGet(); return published.get(); }, Set.of(), IMAGE);
        assertTrue(reason(a.appraise(JWS, EAT)).contains("not signed with the verifier node's receipt key"));
        published.set(CERT);
        assertTrue(reason(a.appraise(JWS, EAT)).contains("receipt key"), "not fetched again within 30 s");
        assertEquals(2, fetches.get());
        now.addAndGet(30_000);
        assertTrue(a.appraise(JWS, EAT).affirming(), "fetched again after the pause: the module's key now matches");
        assertEquals(4, fetches.get());
        ReceiptAppraiser down = appraiser(label -> { throw new java.net.ConnectException("refused"); }, Set.of(), IMAGE);
        assertEquals(503, assertThrows(TaskMarket.Refused.class, () -> down.appraise(JWS, EAT)).status, "the node delivers again later");
    }

    @Test
    void theSecurityModulePublishesARealCertificate(@TempDir Path dir) throws Exception {
        Path ks = dir.resolve("k.p12");
        Process kt = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "k",
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=verifier-receipt", "-validity", "2", "-storetype", "PKCS12",
                "-keystore", ks.toString(), "-storepass", "changeit").redirectErrorStream(true).start();
        assertEquals(0, kt.waitFor(), new String(kt.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = new FileInputStream(ks.toFile())) {
            store.load(in, "changeit".toCharArray());
        }
        var cert = store.getCertificate("k");
        String wrapped = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded());
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/v1/certs/", x -> {
            boolean known = x.getRequestURI().getPath().equals("/v1/certs/verifier-receipt");
            byte[] b = (known ? new ObjectMapper().writeValueAsString(Map.of("x5c", wrapped)) : "{}").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(known ? 200 : 404, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        http.start();
        try {
            var module = ReceiptAppraiser.securityModule("http://127.0.0.1:" + http.getAddress().getPort());
            ReceiptAppraiser.Certificate c = module.get("verifier-receipt");
            assertEquals(cert.getPublicKey(), c.key());
            assertEquals(Base64.getEncoder().encodeToString(cert.getEncoded()), c.x5c(), "the x5c entry, unwrapped");
            assertTrue(assertThrows(IllegalStateException.class, () -> module.get("verifier-eat")).getMessage().contains("404"));
        } finally {
            http.stop(0);
        }
        assertThrows(IllegalArgumentException.class, () -> ReceiptAppraiser.Certificate.of(Base64.getEncoder().encodeToString(new byte[] {0x30, 0})));
    }

    @Test
    void cborIsReadStrictly() {
        assertEquals(Map.of(1L, -7L), ReceiptAppraiser.Cbor.decode(new byte[] {(byte) 0xa1, 0x01, 0x26}));
        assertEquals(List.of("a"), ReceiptAppraiser.Cbor.decode(new byte[] {(byte) 0x81, 0x61, 0x61}));
        for (byte[] bad : List.of(new byte[] {(byte) 0x9f, (byte) 0xff}, new byte[] {0x01, 0x02}, new byte[] {(byte) 0xa2, 1, 1, 1, 2},
                new byte[] {0x62, (byte) 0xc3, 0x28}, new byte[] {0x5a, 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff},
                new byte[] {0x1b, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0}, new byte[] {(byte) 0xf9, 0x3c, 0x00}))
            assertThrows(RuntimeException.class, () -> ReceiptAppraiser.Cbor.decode(bad), HexFormat.of().formatHex(bad));
        byte[] nested = new byte[40];
        java.util.Arrays.fill(nested, (byte) 0x81);
        assertThrows(RuntimeException.class, () -> ReceiptAppraiser.Cbor.decode(nested), "nested too deep");
    }

    static String b64u(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }
}
