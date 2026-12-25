package dev.difme.possim;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.difme.hsm.EmvPerso;
import dev.difme.hsm.HsmServer;
import dev.difme.hsm.SecurityModule;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Three security modules (issuer, acquirer, device) and a stand-in acquirer host doing what iso-adapter + network +
 * card-issuer do with the security module: P2PE decrypt, DUKPT PIN translation, ARQC verification, ARPC, PIN CHANGE
 * script. The full Go path runs in the card-present workflow (ci/pos-e2e.sh).
 */
class PosSimTest {
    static String issuer, acquirerHsm, device, acquirer;
    static RSAPublicKey caPub;
    static PosSim sim;
    static final AtomicReference<Map<String, String>> lastAuth = new AtomicReference<>();

    static String start(String dir, String spec, String exportable) throws Exception {
        SecurityModule m = SecurityModule.software(Path.of(dir), true);
        HsmServer s = new HsmServer(m, HsmServer.KeyStore.ceremony(m, spec));
        if (exportable != null) s.exportable(exportable);
        return "http://127.0.0.1:" + HsmServer.serve(s, "127.0.0.1:0").getAddress().getPort();
    }

    static Map<String, String> call(String base, String path, String... kv) throws Exception {
        return sim.hsm(base, path, kv);
    }

    @BeforeAll
    static void setUp() throws Exception {
        Path d = Files.createTempDirectory("possim");
        issuer = start(d.resolve("i").toString(), "imk-ac=MK-AC;imk-smi=MK-SMI;imk-smc=MK-SMC;cvk=CVK;perso-kek=ZMK;zpk=ZPK;issuer-rsa=RSA-EMV/1408;kex-rsa=RSA-ENC", "perso-kek");
        acquirerHsm = start(d.resolve("a").toString(), "bdk-aes=AES/B0;zpk-acq=ZPK;zmk-iss=ZMK", "zmk-iss,zpk-acq");
        device = start(d.resolve("d").toString(), "kex-rsa=RSA-ENC", null);
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(new RSAKeyGenParameterSpec(1408, RSAKeyGenParameterSpec.F4));
        var ca = g.generateKeyPair();
        caPub = (RSAPublicKey) ca.getPublic();
        HttpServer host = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        host.createContext("/v1/authorize", x -> {
            try {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> in = HsmServer.parse(body);
                lastAuth.set(in);
                String pan = in.get("pan");
                if (in.containsKey("encryptedTrack2")) {
                    String track = new String(Tlv.HEX.parseHex(call(acquirerHsm, "/v1/p2pe/decrypt", "ksn", in.get("ksn"), "data", in.get("encryptedTrack2")).get("data")),
                            StandardCharsets.US_ASCII);
                    pan = track.substring(0, track.indexOf('='));
                }
                String pinNote = "";
                if (in.containsKey("pinBlock"))
                    pinNote = call(acquirerHsm, "/v1/pin/dukpt-aes-to-zpk", "ksn", in.get("ksn"), "pinBlock", in.get("pinBlock"), "pan", pan, "zpk", "zpk-acq").get("pinBlock");
                Map<String, String> t = new java.util.HashMap<>();
                for (Tlv.Item i : Tlv.parse(Tlv.HEX.parseHex(in.get("icc")))) t.put(i.tag(), i.hex());
                String iad = t.get("9F10"), cvn = pan.startsWith("5") ? "MASTERCARD_16" : iad.substring(4, 6).equals("12") ? "VISA_18" : "VISA_10";
                String cvr = cvn.equals("VISA_10") ? iad.substring(6, 14) : cvn.equals("VISA_18") ? iad : iad.substring(4, 16);
                String txn = t.get("9F02") + t.get("9F03") + t.get("9F1A") + t.get("95") + t.get("5F2A") + t.get("9A") + t.get("9C") + t.get("9F37") + t.get("82") + t.get("9F36") + cvr;
                String arc = cvn.equals("VISA_18") ? "00800000" : "3030";
                Map<String, String> v = call(issuer, "/v1/arqc/verify", "cvn", cvn, "pan", pan, "psn", "00", "arqc", t.get("9F26"), "atc", t.get("9F36"),
                        "upn", t.get("9F37"), "txnData", txn, "arc", arc);
                String rc = "true".equals(v.get("valid")) ? "00" : "05", icc = "";
                if (rc.equals("00")) {
                    icc = Tlv.of("91", v.get("arpc") + arc);
                    if (!pinNote.isEmpty()) { // a PIN CHANGE to the PIN the cardholder entered, under the shared zone PIN key
                        Map<String, String> pc = call(issuer, "/v1/script/pin-change", "cvn", cvn, "pan", pan, "psn", "00", "atc", t.get("9F36"),
                                "arqc", t.get("9F26"), "pinBlock", pinNote, "zpk", "zpk-acq");
                        icc += Tlv.of("72", Tlv.of("9F18", "00000001") + Tlv.of("86", pc.get("header") + pc.get("data") + pc.get("mac")));
                    }
                }
                String out = HsmServer.toJson(Map.of("responseCode", rc, "rrn", "000000000001", "icc", icc));
                byte[] b = out.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            } catch (Exception e) {
                byte[] b = String.valueOf(e).getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(500, b.length);
                x.getResponseBody().write(b);
            }
            x.close();
        });
        host.start();
        acquirer = "http://127.0.0.1:" + host.getAddress().getPort();
        sim = new PosSim(device, acquirer, acquirerHsm, caPub, "FFFF000100000001");
        // the acquirer-issuer zone PIN key: a transport key RSA-wrapped from one module to the other, and the PIN key under
        // it, as entities do (ADR-031); a module exports no working key any other way
        HttpResponse<String> kex = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(issuer + "/v1/certs/kex-rsa")).build(), HttpResponse.BodyHandlers.ofString());
        Map<String, String> zmk = call(acquirerHsm, "/v1/keys/export", "key", "zmk-iss", "type", "ZMK", "publicKey", HsmServer.parse(kex.body()).get("x5c"));
        assertEquals(zmk.get("kcv"), call(issuer, "/v1/keys/import", "label", "zmk-iss", "type", "ZMK", "wrapped", zmk.get("wrapped")).get("kcv"));
        Map<String, String> z = call(acquirerHsm, "/v1/keys/export-under-zmk", "key", "zpk-acq", "type", "ZPK", "zmk", "zmk-iss");
        assertEquals(z.get("kcv"), call(issuer, "/v1/keys/import-under-zmk", "label", "zpk-acq", "type", "ZPK", "zmk", "zmk-iss", "wrapped", z.get("wrapped"), "kcv", z.get("kcv")).get("kcv"));
        // the issuer's public key certified by the CA, then a bureau file for two cards
        HttpResponse<String> cert = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(issuer + "/v1/certs/issuer-rsa")).build(), HttpResponse.BodyHandlers.ofString());
        RSAPublicKey ipk = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(HsmServer.parse(cert.body()).get("x5c"))));
        var ic = EmvPerso.issuerCertificate((RSAPrivateKey) ca.getPrivate(), ipk, "437551", Tlv.HEX.parseHex("1231"), Tlv.HEX.parseHex("000001"));
        sim.importBureauKek(issuer);
        String file = new String(Base64.getDecoder().decode(call(issuer, "/v1/perso/batch", "issuer", "437551", "cards", "4375510000000001:00:3012;5413330089020011:00:3012",
                "caIndex", "92", "issuerCert", Tlv.HEX.formatHex(ic.certificate()), "issuerRemainder", Tlv.HEX.formatHex(ic.remainder()),
                "issuerExponent", Tlv.HEX.formatHex(ic.exponent())).get("file")), StandardCharsets.UTF_8);
        assertEquals(List.of("437551******0001", "541333******0011"), sim.loadCards(file));
        sim.loadTerminalKey();
    }

    @Test
    void chipWithPinApprovedCdaArpcAndPinChange() throws Exception {
        for (String[] c : new String[][] {{"4375510000000001", "VISA_10"}, {"4375510000000001", "VISA_18"}, {"5413330089020011", "MASTERCARD_16"}}) {
            Map<String, Object> r = sim.transact(new PosSim.Txn(c[0], "00", 12_500, "356", "4821", c[1], false, true, null, null));
            assertEquals("00", r.get("responseCode"), c[1] + " " + r);
            assertEquals("CDA", r.get("oda"), c[1]);
            assertEquals("valid", r.get("arpc"), c[1]);
            @SuppressWarnings("unchecked") var scripts = (List<Map<String, String>>) r.get("scripts");
            assertEquals(1, scripts.size(), c[1]);
            assertTrue(scripts.get(0).get("command").startsWith("8424"), "PIN CHANGE");
            assertEquals("PIN changed", scripts.get(0).get("result"), c[1]);
            Map<String, String> sent = lastAuth.get();
            assertEquals("051", sent.get("entryMode"));
            assertFalse(sent.toString().contains(c[0]), "no clear PAN or track leaves the terminal");
        }
    }

    @Test
    void contactlessNoPinAndAtcAdvances() throws Exception {
        Map<String, Object> a = sim.transact(new PosSim.Txn("5413330089020011", "00", 500, null, null, null, true, false, null, null));
        Map<String, Object> b = sim.transact(new PosSim.Txn("5413330089020011", "00", 500, null, null, null, true, false, null, null));
        assertEquals("00", a.get("responseCode"));
        assertEquals("072", lastAuth.get().get("entryMode"));
        assertFalse(lastAuth.get().containsKey("pinBlock"));
        assertEquals(Integer.parseInt((String) a.get("atc"), 16) + 1, Integer.parseInt((String) b.get("atc"), 16));
        assertEquals(List.of(), b.get("scripts"));
        assertNotEquals(lastAuth.get().get("ksn"), null);
    }

    @Test
    void dsrpRemotePaymentCarriesTheChipCryptogram() throws Exception {
        Map<String, Object> r = sim.transact(new PosSim.Txn("4375510000000001", "00", 7_700, null, null, "VISA_18", false, true, null, null, true));
        assertEquals("00", r.get("responseCode"), r.toString());
        assertEquals("valid", r.get("arpc"));
        assertEquals("not applicable (remote)", r.get("oda"));
        Map<String, String> sent = lastAuth.get();
        assertEquals("812", sent.get("entryMode"));
        assertFalse(sent.containsKey("ksn") || sent.containsKey("encryptedTrack2"), "no terminal data");
        assertThrows(IllegalArgumentException.class, () -> sim.transact(new PosSim.Txn("4375510000000001", "00", 1, null, "1234", null, false, false, null, null, true)));
    }

    @Test
    void unknownCardRefused() {
        assertThrows(IllegalArgumentException.class, () -> sim.transact(new PosSim.Txn("4000000000000002", "00", 1, null, null, null, false, false, null, null)));
    }
}
