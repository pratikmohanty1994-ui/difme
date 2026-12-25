package dev.difme.hsm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jpos.security.EncryptedPIN;
import org.jpos.security.SMAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Two separate modules, as on the cluster: the issuer's / acquirer's and the card-and-terminal one (pos-sim). The
 * bureau KEK and the terminal's DUKPT Initial Key cross only RSA-OAEP wrapped; the card's keys arrive only in the
 * personalisation file; then the card's cryptograms, ARPC and script checks, PIN change, DDA, SDA and the terminal's
 * PIN block and P2PE data must agree with the issuer / acquirer functions (which match pyemv, card-present CI).
 */
class CardSideTest {
    static HttpServer issuerHttp, cardHttp;
    static String issuer, card;
    static SecurityModule issuerHsm, cardHsm;
    static HsmServer cardServer;
    static HsmServer.KeyStore issuerKeys;
    static RSAPublicKey issuerPub;
    static RSAPrivateKey caPriv;
    static RSAPublicKey caPub;

    @BeforeAll
    static void setUp() throws Exception {
        Path dir = Files.createTempDirectory("cardside");
        issuerHsm = SecurityModule.software(dir.resolve("lmk-issuer"), true);
        issuerKeys = HsmServer.KeyStore.ceremony(issuerHsm, "imk-ac=MK-AC;imk-smi=MK-SMI;imk-smc=MK-SMC;cvk=CVK;perso-kek=ZMK;zpk=ZPK;"
                + "issuer-rsa=RSA-EMV/1408;bdk-aes=AES/B0;emv-ca=RSA-EMV/1984");
        issuerPub = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(issuerKeys.certs.get("issuer-rsa"))));
        java.security.KeyPair ca = EmvPersoTest.rsa(1408);
        caPriv = (RSAPrivateKey) ca.getPrivate();
        caPub = (RSAPublicKey) ca.getPublic();
        issuerHttp = HsmServer.serve(new HsmServer(issuerHsm, issuerKeys).exportable("perso-kek"), "127.0.0.1:0");
        issuer = "http://127.0.0.1:" + issuerHttp.getAddress().getPort();
        cardHsm = SecurityModule.software(dir.resolve("lmk-card"), true);
        cardServer = new HsmServer(cardHsm, HsmServer.KeyStore.ceremony(cardHsm, "kex-rsa=RSA-ENC"));
        cardHttp = HsmServer.serve(cardServer, "127.0.0.1:0");
        card = "http://127.0.0.1:" + cardHttp.getAddress().getPort();
    }

    @AfterAll
    static void stop() { issuerHttp.stop(0); cardHttp.stop(0); }

    static Map<String, String> post(String base, String path, String... kv) throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base + path))
                .POST(HttpRequest.BodyPublishers.ofString(HsmServer.toJson(m))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), path + ": " + r.body());
        return HsmServer.parse(r.body());
    }

    static String cardPublicKey() throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(card + "/v1/certs/kex-rsa")).build(),
                HttpResponse.BodyHandlers.ofString());
        return HsmServer.parse(r.body()).get("x5c");
    }

    static final HexFormat HEX = HexFormat.of().withUpperCase();

    @Test
    void cardTerminalAndIssuerAgree() throws Exception {
        // 1. the bureau KEK, RSA-OAEP to the card module's key exchange key; same check value on both sides
        Map<String, String> kek = post(issuer, "/v1/keys/export", "key", "perso-kek", "publicKey", cardPublicKey());
        assertEquals(kek.get("kcv"), post(card, "/v1/keys/import", "label", "perso-kek", "type", "ZMK", "wrapped", kek.get("wrapped")).get("kcv"));
        HttpResponse<String> refused = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(issuer + "/v1/keys/export"))
                .POST(HttpRequest.BodyPublishers.ofString(HsmServer.toJson(Map.of("key", "zpk", "publicKey", cardPublicKey())))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(refused.statusCode() >= 400, "only listed keys leave the module");

        refused = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(issuer + "/v1/keys/export"))
                .POST(HttpRequest.BodyPublishers.ofString(HsmServer.toJson(Map.of("key", "perso-kek", "type", SMAdapter.TYPE_CVK, "publicKey", cardPublicKey())))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(refused.statusCode() >= 400 && refused.body().contains("type: ZMK"), "transport keys only: " + refused.body());
        refused = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(card + "/v1/card/check"))
                .POST(HttpRequest.BodyPublishers.ofString(HsmServer.toJson(Map.of("mkAc", "B0000", "mkSmi", "x", "mkSmc", "x", "iccKey", "x")))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, refused.statusCode(), "a record that is no key block: " + refused.body());

        // 2. personalisation file from the issuer module; the card loads its record
        EmvPerso.Certificate ic = EmvPerso.issuerCertificate(caPriv, issuerPub, "437551", HEX.parseHex("1231"), HEX.parseHex("000001"));
        String file = new String(Base64.getDecoder().decode(post(issuer, "/v1/perso/batch", "issuer", "437551", "cards", "4375510000000001:00:3012;5413330089020011:00:3012",
                "caIndex", "92", "issuerCert", HEX.formatHex(ic.certificate()), "issuerRemainder", HEX.formatHex(ic.remainder()),
                "issuerExponent", HEX.formatHex(ic.exponent())).get("file")), StandardCharsets.UTF_8);
        List<PersoFile.Record> recs = PersoFile.parse(file);
        PersoFile.Record hdr = recs.get(0);
        for (String[] t : new String[][] {{"4375510000000001", "VISA_10"}, {"4375510000000001", "VISA_18"}, {"5413330089020011", "MASTERCARD_16"}}) {
            PersoFile.Record r = recs.get(t[0].startsWith("4") ? 1 : 2);
            String pan = r.get("PAN"), cvn = t[1];
            assertEquals(hdr.get("KEK_KCV"), post(card, "/v1/card/check", "mkAc", r.get("MK_AC"), "mkSmi", r.get("MK_SMI"), "mkSmc", r.get("MK_SMC"), "iccKey", r.get("ICC_KEY")).get("kekKcv"));
            post(card, "/v1/card/load", "pan", pan, "psn", "00", "mkAc", r.get("MK_AC"), "mkSmi", r.get("MK_SMI"), "mkSmc", r.get("MK_SMC"), "iccKey", r.get("ICC_KEY"));

            // 3. GENERATE AC on the card; the issuer verifies it and answers with an ARPC the card accepts
            String atc = "0042", upn = "1A2B3C4D", txn = "000000012500000000000000035600000080000356261205001A2B3C4D1800" + atc + "03A00000";
            String arqc = post(card, "/v1/card/ac", "cvn", cvn, "pan", pan, "psn", "00", "atc", atc, "upn", upn, "txnData", txn).get("ac");
            boolean m2 = cvn.equals("VISA_18");
            String arc = m2 ? "00800000" : "3030";
            Map<String, String> v = post(issuer, "/v1/arqc/verify", "cvn", cvn, "pan", pan, "psn", "00", "arqc", arqc, "atc", atc, "upn", upn, "txnData", txn, "arc", arc);
            assertEquals("true", v.get("valid"), cvn);
            assertEquals("true", post(card, "/v1/card/arpc/verify", "cvn", cvn, "pan", pan, "atc", atc, "upn", upn, "arqc", arqc, "arc", arc, "arpc", v.get("arpc")).get("valid"));
            assertEquals("false", post(card, "/v1/card/arpc/verify", "cvn", cvn, "pan", pan, "atc", atc, "upn", upn, "arqc", arqc,
                    "arc", m2 ? "00000000" : "3035", "arpc", v.get("arpc")).get("valid"), "an approval ARPC is not a decline's");

            // 4. issuer scripts: the card accepts the issuer's MAC and refuses an altered command
            String mac = post(issuer, "/v1/script/mac", "cvn", cvn, "pan", pan, "psn", "00", "atc", atc, "arqc", arqc, "command", "841E000008").get("mac");
            assertEquals("true", post(card, "/v1/card/script/verify", "cvn", cvn, "pan", pan, "atc", atc, "arqc", arqc, "command", "841E000008" + mac).get("valid"));
            assertEquals("false", post(card, "/v1/card/script/verify", "cvn", cvn, "pan", pan, "atc", atc, "arqc", arqc, "command", "8418000008" + mac).get("valid"));

            // 5. PIN CHANGE: the new PIN (ISO 0 under the issuer ZPK) reaches the card, which keeps it under its own LMK
            SecureDESKeyHolder zpk = new SecureDESKeyHolder(issuerKeys.des("zpk", SMAdapter.TYPE_ZPK));
            EncryptedPIN p = issuerHsm.difme().exportPIN(issuerHsm.difme().encryptPIN("4821", pan, true), zpk.k, SMAdapter.FORMAT01);
            Map<String, String> pc = post(issuer, "/v1/script/pin-change", "cvn", cvn, "pan", pan, "psn", "00", "atc", atc, "arqc", arqc,
                    "pinBlock", HEX.formatHex(p.getPINBlock()));
            assertEquals("true", post(card, "/v1/card/script/verify", "cvn", cvn, "pan", pan, "atc", atc, "arqc", arqc,
                    "command", pc.get("header") + pc.get("data") + pc.get("mac")).get("valid"));
            post(card, "/v1/card/pin-change", "cvn", cvn, "pan", pan, "atc", atc, "arqc", arqc, "pinData", pc.get("data"));
            assertEquals("4821", cardHsm.difme().decryptPIN(cardServer.offlinePin(pan, "00")), cvn);

            // 6. offline data authentication at the terminal: issuer key from the CA certificate, ICC key from its certificate
            RSAPublicKey ipk = EmvPerso.recoverPublicKey(caPub, HEX.parseHex(hdr.get("ISSUER_CERT")), HEX.parseHex(hdr.get("ISSUER_REM")),
                    HEX.parseHex(hdr.get("ISSUER_EXP")), 2, null);
            assertEquals(issuerPub.getModulus(), ipk.getModulus());
            byte[] sad = HEX.parseHex(r.get("SAD"));
            assertNotNull(EmvPerso.verifyStatic(ipk, HEX.parseHex(r.get("SSAD")), sad), "SDA");
            assertNull(EmvPerso.verifyStatic(ipk, HEX.parseHex(r.get("SSAD")), new byte[] {1}), "SDA over other data");
            RSAPublicKey icc = EmvPerso.recoverPublicKey(ipk, HEX.parseHex(r.get("ICC_CERT")), HEX.parseHex(r.get("ICC_REM")), HEX.parseHex(r.get("ICC_EXP")), 4, sad);
            assertNotNull(icc, "ICC certificate");
            String idn = "08" + "0102030405060708", tdd = upn; // DDA: ICC dynamic number; DDOL = the unpredictable number
            String sdad = post(card, "/v1/card/sign", "pan", pan, "iccDynamicData", idn, "terminalDynamicData", tdd).get("sdad");
            assertArrayEquals(HEX.parseHex(idn), EmvPerso.verifyDynamic(icc, HEX.parseHex(sdad), HEX.parseHex(tdd)), "DDA");
            assertNull(EmvPerso.verifyDynamic(icc, HEX.parseHex(sdad), HEX.parseHex("00000000")), "DDA, other unpredictable number");
        }

        // 7. terminal: the acquirer's DUKPT Initial Key loaded RSA-wrapped; PIN block and P2PE data the acquirer reads
        String ksn0 = "112233445566778800000000", ksn = "112233445566778800000001", pan = "4375510000000001";
        String wrapped = post(issuer, "/v1/dukpt/initial-key/export", "ksn", ksn0, "publicKey", cardPublicKey()).get("wrapped");
        post(card, "/v1/terminal/load", "wrapped", wrapped);
        String pb = post(card, "/v1/terminal/pin", "ksn", ksn, "pin", "4821", "pan", pan).get("pinBlock");
        String iso0 = post(issuer, "/v1/pin/dukpt-aes-to-zpk", "ksn", ksn, "pinBlock", pb, "pan", pan).get("pinBlock");
        EncryptedPIN underZpk = new EncryptedPIN(HEX.parseHex(iso0), SMAdapter.FORMAT01, pan, true);
        assertEquals("4821", issuerHsm.difme().decryptPIN(issuerHsm.difme().importPIN(underZpk, issuerKeys.des("zpk", SMAdapter.TYPE_ZPK))));
        String track2 = HEX.formatHex("4375510000000001=30122010000017200000".getBytes(StandardCharsets.US_ASCII));
        String enc = post(card, "/v1/terminal/encrypt", "ksn", ksn, "data", track2).get("data");
        assertEquals(track2, post(issuer, "/v1/p2pe/decrypt", "ksn", ksn, "data", enc).get("data"));
    }

    @Test
    void emvCaCertifiesTheIssuerKey() throws Exception {
        Map<String, String> c = post(issuer, "/v1/emv-ca/issuer-cert", "bin", "437551", "expiry", "1231");
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(issuer + "/v1/certs/emv-ca")).build(), HttpResponse.BodyHandlers.ofString());
        RSAPublicKey ca = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(HsmServer.parse(r.body()).get("x5c"))));
        RSAPublicKey ipk = EmvPerso.recoverPublicKey(ca, HEX.parseHex(c.get("cert")), HEX.parseHex(c.get("remainder")), HEX.parseHex(c.get("exponent")), 2, null);
        assertEquals(issuerPub.getModulus(), ipk.getModulus(), "the terminal recovers the issuer key with the CA key");
        assertEquals("92:" + c.get("cert") + ":" + c.get("remainder") + ":" + c.get("exponent"), c.get("issuerCert"));
    }

    record SecureDESKeyHolder(org.jpos.security.SecureDESKey k) {}
}
