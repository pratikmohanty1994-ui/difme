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
 * Dynamic key exchange between two entities' modules (ADR-031): the network's zone master key reaches the acquirer's
 * module once, RSA-OAEP to its key exchange key; from then on the network makes each new zone PIN key in its module
 * and sends it under the ZMK, and the acquirer's module takes it in under the same generation label. Check values agree.
 */
class DynamicKeyExchangeTest {
    static HttpServer networkHttp, acquirerHttp;
    static String network, acquirer;

    @BeforeAll
    static void setUp() throws Exception {
        Path dir = Files.createTempDirectory("dke");
        SecurityModule net = SecurityModule.software(dir.resolve("lmk-network"), true);
        networkHttp = HsmServer.serve(new HsmServer(net, HsmServer.KeyStore.ceremony(net, "zmk-acq=ZMK;zpk=ZPK")).exportable("zmk-acq"), "127.0.0.1:0");
        network = "http://127.0.0.1:" + networkHttp.getAddress().getPort();
        SecurityModule acq = SecurityModule.software(dir.resolve("lmk-acquirer"), true);
        acquirerHttp = HsmServer.serve(new HsmServer(acq, HsmServer.KeyStore.ceremony(acq, "kex-rsa=RSA-ENC")), "127.0.0.1:0");
        acquirer = "http://127.0.0.1:" + acquirerHttp.getAddress().getPort();
    }

    @AfterAll
    static void stop() { networkHttp.stop(0); acquirerHttp.stop(0); }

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

    @Test
    void zoneKeysRotateUnderTheZmk() throws Exception {
        String kexCert = HsmServer.parse(HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(acquirer + "/v1/certs/kex-rsa")).build(),
                HttpResponse.BodyHandlers.ofString()).body()).get("x5c");
        Map<String, String> zmk = post(network, "/v1/keys/export", "key", "zmk-acq", "type", "ZMK", "publicKey", kexCert);
        assertEquals(zmk.get("kcv"), post(acquirer, "/v1/keys/import", "label", "zmk-acq", "type", "ZMK", "wrapped", zmk.get("wrapped")).get("kcv"));

        Map<String, String> g1 = post(network, "/v1/keys/generate-under-zmk", "zmk", "zmk-acq", "type", "ZPK", "label", "zpk-acq-g1");
        assertEquals(g1.get("kcv"), post(acquirer, "/v1/keys/import-under-zmk", "zmk", "zmk-acq", "type", "ZPK", "label", "zpk-acq-g1",
                "wrapped", g1.get("wrapped"), "kcv", g1.get("kcv")).get("kcv"));

        Map<String, String> g2 = post(network, "/v1/keys/generate-under-zmk", "zmk", "zmk-acq", "label", "zpk-acq-g2");
        assertNotEquals(g1.get("kcv"), g2.get("kcv"), "a new key each generation");
        assertTrue(send(acquirer, "/v1/keys/import-under-zmk", "zmk", "zmk-acq", "label", "zpk-acq-g2", "wrapped", g2.get("wrapped"),
                "kcv", g1.get("kcv")).statusCode() >= 400, "a wrong check value is refused");
        post(acquirer, "/v1/keys/import-under-zmk", "zmk", "zmk-acq", "label", "zpk-acq-g2", "wrapped", g2.get("wrapped"), "kcv", g2.get("kcv"));

        assertTrue(send(network, "/v1/keys/generate-under-zmk", "zmk", "zmk-acq", "label", "zmk-acq").statusCode() >= 400,
                "bootstrap keys (no generation suffix) can't be replaced");
        assertTrue(send(network, "/v1/keys/generate-under-zmk", "zmk", "zpk", "label", "zpk-acq-g3").statusCode() >= 400,
                "only a ZMK wraps working keys");
        assertTrue(send(network, "/v1/keys/generate-under-zmk", "zmk", "zmk-acq", "type", "ZMK", "label", "x-g1").statusCode() >= 400,
                "working keys only (ZPK, TAK)");
    }
}
