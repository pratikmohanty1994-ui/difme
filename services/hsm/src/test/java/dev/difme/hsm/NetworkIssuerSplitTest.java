package dev.difme.hsm;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * ADR-031 gap (b): the card network and the issuer each have their own module. The network's ZMK reaches the issuer's
 * module RSA-OAEP; the issuer then sends its CVK and zone PIN key under that ZMK, so the network verifies the
 * issuer's CAVVs and translates PINs to the issuer's zone key in its own module. The network's EMV CA certifies the
 * issuer's public key without the issuer's private key ever being in the network's module.
 */
class NetworkIssuerSplitTest {
    static HttpServer networkHttp, issuerHttp;
    static String network, issuer;

    @BeforeAll
    static void setUp() throws Exception {
        Path dir = Files.createTempDirectory("split");
        SecurityModule net = SecurityModule.software(dir.resolve("lmk-network"), true);
        networkHttp = HsmServer.serve(new HsmServer(net, HsmServer.KeyStore.ceremony(net, "zmk-iss=ZMK;emv-ca=RSA-EMV/1984"))
                .exportable("zmk-iss"), "127.0.0.1:0");
        network = "http://127.0.0.1:" + networkHttp.getAddress().getPort();
        SecurityModule iss = SecurityModule.software(dir.resolve("lmk-issuer"), true);
        issuerHttp = HsmServer.serve(new HsmServer(iss, HsmServer.KeyStore.ceremony(iss, "kex-rsa=RSA-ENC;cvk=CVK;zpk=ZPK;issuer-rsa=RSA-EMV/1408"))
                .exportable("cvk,zpk"), "127.0.0.1:0");
        issuer = "http://127.0.0.1:" + issuerHttp.getAddress().getPort();
    }

    @AfterAll
    static void stop() { networkHttp.stop(0); issuerHttp.stop(0); }

    static HttpResponse<String> send(String base, String path, String... kv) throws Exception {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base + path))
                .POST(HttpRequest.BodyPublishers.ofString(HsmServer.toJson(m))).build(), HttpResponse.BodyHandlers.ofString());
    }

    static Map<String, String> post(String base, String path, String... kv) throws Exception {
        HttpResponse<String> r = send(base, path, kv);
        assertEquals(200, r.statusCode(), path + ": " + r.body());
        return HsmServer.parse(r.body());
    }

    static String cert(String base, String label) throws Exception {
        return HsmServer.parse(HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base + "/v1/certs/" + label)).build(),
                HttpResponse.BodyHandlers.ofString()).body()).get("x5c");
    }

    @Test
    void networkVerifiesTheIssuersCavvsWithItsOwnCopy() throws Exception {
        Map<String, String> zmk = post(network, "/v1/keys/export", "key", "zmk-iss", "type", "ZMK", "publicKey", cert(issuer, "kex-rsa"));
        assertEquals(zmk.get("kcv"), post(issuer, "/v1/keys/import", "label", "zmk-iss", "type", "ZMK", "wrapped", zmk.get("wrapped")).get("kcv"));

        Map<String, String> cvk = post(issuer, "/v1/keys/export-under-zmk", "key", "cvk", "type", "CVK", "zmk", "zmk-iss");
        post(network, "/v1/keys/import-under-zmk", "zmk", "zmk-iss", "type", "CVK", "label", "cvk", "wrapped", cvk.get("wrapped"), "kcv", cvk.get("kcv"));
        Map<String, String> zpk = post(issuer, "/v1/keys/export-under-zmk", "key", "zpk", "type", "ZPK", "zmk", "zmk-iss");
        post(network, "/v1/keys/import-under-zmk", "zmk", "zmk-iss", "type", "ZPK", "label", "zpk-iss", "wrapped", zpk.get("wrapped"), "kcv", zpk.get("kcv"));

        String cavv = post(issuer, "/v1/cavv", "pan", "4375510000000001", "upn", "1234", "authrc", "0", "sfarc", "00").get("cavv");
        assertEquals("true", post(network, "/v1/cavv/verify", "pan", "4375510000000001", "cavv", cavv, "upn", "1234", "authrc", "0", "sfarc", "00").get("valid"));

        assertTrue(send(network, "/v1/keys/import-under-zmk", "zmk", "zmk-iss", "type", "CVK", "label", "cvk", "wrapped", cvk.get("wrapped"))
                .statusCode() >= 400, "a stored copy is create-only");
        assertTrue(send(issuer, "/v1/keys/export-under-zmk", "key", "issuer-rsa", "zmk", "zmk-iss").statusCode() >= 400, "only listed keys");
        assertTrue(send(issuer, "/v1/keys/export-under-zmk", "key", "cvk", "type", "CVK", "zmk", "cvk").statusCode() >= 400, "only under a ZMK");

        Map<String, String> c = post(network, "/v1/emv-ca/issuer-cert", "bin", "437551", "expiry", "1231", "issuerPublicKey", cert(issuer, "issuer-rsa"));
        assertTrue(c.get("cert").length() > 100, "issuer public key certificate from the network's CA");
    }
}
