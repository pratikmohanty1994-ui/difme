package dev.difme.possim;

import dev.difme.hsm.EmvPerso;
import dev.difme.hsm.HsmServer;
import dev.difme.hsm.PersoFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A POS terminal with chip cards in it (ADR-026). Everything secret is in the device's own security module ("device
 * HSM", a separate entity): the cards' keys come from the issuer's bureau file under a KEK received RSA-wrapped, the
 * PIN pad's AES DUKPT Initial Key from the acquirer, RSA-wrapped likewise. A transaction is what a real terminal does:
 * offline data authentication (SDA, DDA, CDA, the terminal recovering issuer and ICC keys from the CA key), GENERATE AC
 * for an ARQC, the PIN as an ISO 4 block under the DUKPT PIN key, track 2 equivalent P2PE-encrypted under the DUKPT
 * data key; the acquirer (iso-adapter) turns those into an ISO 8583 0100/0200. On the answer the card checks the ARPC
 * and the MAC of each issuer script, and runs a verified PIN CHANGE.
 */
public final class PosSim {
    /** A personalised card as the terminal reads it (public data; keys stay in the device HSM). */
    record Card(String pan, String psn, String expiry, String service, String icvv, String sad, String ssad, String iccCert, String iccRem,
                String iccExp) {}

    public record Txn(String pan, String psn, long amountMinor, String currency, String pin, String cvn, boolean contactless, boolean capture,
                      String merchantId, String terminalId, boolean remote) {
        public Txn(String pan, String psn, long amountMinor, String currency, String pin, String cvn, boolean contactless, boolean capture,
                   String merchantId, String terminalId) {
            this(pan, psn, amountMinor, currency, pin, cvn, contactless, capture, merchantId, terminalId, false);
        }
    }

    final String device, acquirer, acquirerHsm;
    final RSAPublicKey caKey; // the scheme CA key the terminal holds (null: no offline data authentication)
    final String ksnBase; // 16 hex: key set id + device id
    final Map<String, Card> cards = new ConcurrentHashMap<>();
    final Map<String, Integer> atc = new ConcurrentHashMap<>();
    PersoFile.Record header;
    RSAPublicKey issuerKey;
    int ksnCounter;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final SecureRandom rnd = new SecureRandom();

    public PosSim(String deviceHsm, String acquirerUrl, String acquirerHsm, RSAPublicKey caKey, String ksnBase) {
        this.device = deviceHsm;
        this.acquirer = acquirerUrl;
        this.acquirerHsm = acquirerHsm;
        this.caKey = caKey;
        if (!ksnBase.matches("[0-9A-F]{16}")) throw new IllegalArgumentException("KSN base: 16 hex");
        this.ksnBase = ksnBase;
    }

    // ---- provisioning ----

    /** The bureau KEK from the issuer's module, RSA-OAEP to the device's key exchange key; returns its check value. */
    public String importBureauKek(String issuerHsm) throws Exception {
        Map<String, String> k = hsm(issuerHsm, "/v1/keys/export", "key", "perso-kek", "publicKey", devicePublicKey());
        Map<String, String> got;
        try {
            got = hsm(device, "/v1/keys/import", "label", "perso-kek", "type", "ZMK", "wrapped", k.get("wrapped"));
        } catch (IllegalStateException e) { // already imported (the device module outlived a pos-sim restart)
            if (!String.valueOf(e.getMessage()).contains("taken")) throw e;
            return k.get("kcv") + " (already loaded)";
        }
        if (!got.get("kcv").equals(k.get("kcv"))) throw new IllegalStateException("KEK check value differs");
        return got.get("kcv");
    }

    /** Loads a DIFME-PERSO/1 bureau file: each card's keys go into the device HSM under the KEK. */
    public List<String> loadCards(String persoFile) throws Exception {
        List<PersoFile.Record> recs = PersoFile.parse(persoFile);
        header = recs.get(0);
        issuerKey = caKey == null ? null : EmvPerso.recoverPublicKey(caKey, hx(header.get("ISSUER_CERT")), hx(header.get("ISSUER_REM")),
                hx(header.get("ISSUER_EXP")), 2, null);
        if (caKey != null && issuerKey == null) throw new IllegalStateException("issuer certificate does not verify under the CA key");
        List<String> loaded = new ArrayList<>();
        for (PersoFile.Record r : recs.subList(1, recs.size())) {
            hsm(device, "/v1/card/load", "pan", r.get("PAN"), "psn", r.get("PSN"), "mkAc", r.get("MK_AC"), "mkSmi", r.get("MK_SMI"),
                    "mkSmc", r.get("MK_SMC"), "iccKey", r.get("ICC_KEY"));
            cards.put(r.get("PAN"), new Card(r.get("PAN"), r.get("PSN"), r.get("EXP"), r.get("SVC"), r.get("ICVV"), r.get("SAD"), r.get("SSAD"),
                    r.get("ICC_CERT"), r.get("ICC_REM"), r.get("ICC_EXP")));
            atc.putIfAbsent(r.get("PAN"), (int) (System.currentTimeMillis() / 60_000 % 0x7000) + 1);
            loaded.add(r.get("PAN").substring(0, 6) + "******" + r.get("PAN").substring(r.get("PAN").length() - 4));
        }
        return loaded;
    }

    /** The acquirer's DUKPT Initial Key for this terminal (TR-34-like: RSA-OAEP to the device key). */
    public void loadTerminalKey() throws Exception {
        Map<String, String> w = hsm(acquirerHsm, "/v1/dukpt/initial-key/export", "ksn", ksnBase + "00000000", "publicKey", devicePublicKey());
        try {
            hsm(device, "/v1/terminal/load", "wrapped", w.get("wrapped"));
        } catch (IllegalStateException e) {
            if (!String.valueOf(e.getMessage()).contains("already loaded")) throw e;
        }
    }

    // ---- a transaction ----

    public synchronized Map<String, Object> transact(Txn t) throws Exception {
        Card c = cards.get(t.pan());
        if (c == null) throw new IllegalArgumentException("no such card in the terminal");
        String cvn = t.cvn() != null ? t.cvn() : t.pan().startsWith("4") ? "VISA_10" : "MASTERCARD_16";
        String iad = switch (cvn) {
            case "VISA_10" -> "06010A03A00000";
            case "VISA_18" -> "06011203A00000";
            case "MASTERCARD_16" -> "0110A00002000000AABB0000000000000000FF";
            default -> throw new IllegalArgumentException("cvn: VISA_10, VISA_18 or MASTERCARD_16");
        };
        String cvr = switch (cvn) { case "VISA_10" -> iad.substring(6, 14); case "VISA_18" -> iad; default -> iad.substring(4, 16); };
        int n = atc.merge(t.pan(), 1, Integer::sum);
        String atcHex = String.format("%04X", n), un = String.format("%08X", rnd.nextInt()), cur = t.currency() == null ? "0356" : "0" + t.currency();
        String tvr = "0000000000", aip = caKey == null ? "1800" : "3900", date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyMMdd"));
        String amount = String.format("%012d", t.amountMinor());
        Map<String, Object> out = new LinkedHashMap<>();
        // offline data authentication: SDA over the static data first (a failure sets TVR byte 1 bit 7, which the
        // card's cryptogram then covers); CDA (a DDA signature over the AC) after GENERATE AC
        String oda = t.remote() ? "not applicable (remote)" : "none";
        if (caKey != null && !t.remote()) {
            if (EmvPerso.verifyStatic(issuerKey, hx(c.ssad()), hx(c.sad())) == null) { oda = "SDA failed"; tvr = "4000000000"; }
            else oda = "SDA";
        }
        String cdol = amount + "000000000000" + "0356" + tvr + cur + date + "00" + un + aip + atcHex;
        String arqc = hsm(device, "/v1/card/ac", "cvn", cvn, "pan", c.pan(), "psn", c.psn(), "atc", atcHex, "upn", un, "txnData", cdol + cvr).get("ac");
        if (caKey != null && oda.equals("SDA") && !t.remote()) {
            RSAPublicKey icc = EmvPerso.recoverPublicKey(issuerKey, hx(c.iccCert()), hx(c.iccRem()), hx(c.iccExp()), 4, hx(c.sad()));
            String idn = "08" + String.format("%016X", rnd.nextLong());
            String hash = Tlv.HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(hx(cdol)));
            String iccDD = idn + "80" + arqc + hash; // EMV Book 2 6.6.1: IDN, CID, AC, transaction data hash
            String sdad = hsm(device, "/v1/card/sign", "pan", c.pan(), "psn", c.psn(), "iccDynamicData", iccDD, "terminalDynamicData", un).get("sdad");
            byte[] rec = icc == null ? null : EmvPerso.verifyDynamic(icc, hx(sdad), hx(un));
            oda = rec != null && Tlv.HEX.formatHex(rec).equals(iccDD) ? "CDA" : "CDA failed";
        }
        out.put("oda", oda);

        String f55 = Tlv.of("9F26", arqc) + Tlv.of("9F27", "80") + Tlv.of("9F10", iad) + Tlv.of("9F36", atcHex) + Tlv.of("9F37", un)
                + Tlv.of("9F02", amount) + Tlv.of("9F03", "000000000000") + Tlv.of("9F1A", "0356") + Tlv.of("95", tvr) + Tlv.of("5F2A", cur)
                + Tlv.of("9A", date) + Tlv.of("9C", "00") + Tlv.of("82", aip) + Tlv.of("5F34", c.psn());

        Map<String, String> req = new LinkedHashMap<>();
        req.put("amountMinor", Long.toString(t.amountMinor()));
        req.put("currency", t.currency() == null ? "356" : t.currency());
        req.put("merchantId", t.merchantId() == null ? "DIFMEPOS0000001" : t.merchantId());
        req.put("terminalId", t.terminalId() == null ? "POSSIM01" : t.terminalId());
        req.put("icc", f55);
        if (t.remote()) {
            // DSRP: the wallet's chip application makes the same ARQC for an in-app / remote payment (no terminal, no
            // track data, no PIN); it travels as e-commerce (entry mode 81x) with the full chip data in field 55, and
            // the issuer verifies the cryptogram exactly as for a terminal
            if (t.pin() != null) throw new IllegalArgumentException("no PIN on a remote payment");
            req.put("entryMode", "812");
            req.put("pan", c.pan());
            req.put("expiry", c.expiry());
        } else {
        // PIN pad and P2PE: one KSN for the transaction
        String ksn = ksnBase + String.format("%08X", ++ksnCounter);
        req.put("entryMode", (t.contactless() ? "07" : "05") + (t.pin() != null ? "1" : "2"));
        req.put("ksn", ksn);
        String track2 = c.pan() + "=" + c.expiry() + c.service() + "00000" + c.icvv() + "00000";
        req.put("encryptedTrack2", hsm(device, "/v1/terminal/encrypt", "ksn", ksn, "data", Tlv.HEX.formatHex(track2.getBytes(java.nio.charset.StandardCharsets.US_ASCII))).get("data"));
        if (t.pin() != null) req.put("pinBlock", hsm(device, "/v1/terminal/pin", "ksn", ksn, "pin", t.pin(), "pan", c.pan()).get("pinBlock"));
        }
        Map<String, String> resp = post(acquirer + "/v1/authorize", toJson(req, t.capture()));
        out.put("responseCode", resp.get("responseCode"));
        out.put("approved", "00".equals(resp.get("responseCode")));
        out.put("rrn", resp.get("rrn"));

        // the card's side of the answer: ARPC, then issuer scripts
        String icc = resp.getOrDefault("icc", "");
        boolean m2 = cvn.equals("VISA_18");
        List<Map<String, String>> scripts = new ArrayList<>();
        String arpcResult = "absent";
        for (Tlv.Item i : Tlv.parse(hx(icc))) {
            if (i.tag().equals("91")) {
                String v = i.hex(), arpc = v.substring(0, m2 ? 8 : 16), arc = v.substring(m2 ? 8 : 16);
                arpcResult = "true".equals(hsm(device, "/v1/card/arpc/verify", "cvn", cvn, "pan", c.pan(), "psn", c.psn(), "atc", atcHex, "upn", un,
                        "arqc", arqc, "arc", arc, "arpc", arpc).get("valid")) ? "valid" : "invalid";
            } else if (i.tag().equals("71") || i.tag().equals("72")) {
                for (Tlv.Item s : Tlv.parse(i.value())) {
                    if (!s.tag().equals("86")) continue;
                    String cmd = s.hex();
                    boolean ok = "true".equals(hsm(device, "/v1/card/script/verify", "cvn", cvn, "pan", c.pan(), "psn", c.psn(), "atc", atcHex,
                            "arqc", arqc, "command", cmd).get("valid"));
                    String ins = cmd.substring(2, 4), result = ok ? "performed" : "MAC failed";
                    if (ok && ins.equals("24")) { // PIN CHANGE / UNBLOCK: the enciphered PIN data is the command data
                        hsm(device, "/v1/card/pin-change", "cvn", cvn, "pan", c.pan(), "psn", c.psn(), "atc", atcHex, "arqc", arqc,
                                "pinData", cmd.substring(10, cmd.length() - 16));
                        result = "PIN changed";
                    }
                    scripts.add(Map.of("command", cmd.substring(0, 10), "result", result));
                }
            }
        }
        out.put("arpc", arpcResult);
        out.put("scripts", scripts);
        out.put("atc", atcHex);
        return out;
    }

    // ---- plumbing ----

    /**
     * The device module's key exchange key. Checked here: a missing one used to reach the issuer's module as an empty
     * publicKey and come back as an opaque 500 (cluster run 2026-12-06, the device module restarting or not yet
     * admitted by the waypoint). A few tries cover a module that is still starting.
     */
    String devicePublicKey() throws Exception {
        String last = "";
        for (int i = 0; i < 5; i++) {
            if (i > 0) Thread.sleep(2000);
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(device + "/v1/certs/kex-rsa")).timeout(Duration.ofSeconds(10)).build(),
                        HttpResponse.BodyHandlers.ofString());
                String x5c = r.statusCode() == 200 ? HsmServer.parse(r.body()).get("x5c") : null;
                if (x5c != null && !x5c.isBlank()) return x5c;
                last = "HTTP " + r.statusCode() + " " + r.body().substring(0, Math.min(120, r.body().length()));
            } catch (java.io.IOException e) {
                last = e.toString();
            }
        }
        throw new IllegalStateException("device module key exchange key unavailable: " + last);
    }

    Map<String, String> hsm(String base, String path, String... kv) throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return post(base + path, HsmServer.toJson(m));
    }

    Map<String, String> post(String url, String json) throws Exception {
        // 20 s: longer than the acquirer adapter waits for the network (15 s), so the adapter answers first
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException(URI.create(url).getPath() + ": HTTP " + r.statusCode() + " " + r.body());
        return HsmServer.parse(r.body());
    }

    static String toJson(Map<String, String> m, boolean capture) {
        String j = HsmServer.toJson(m);
        return j.replace("\"amountMinor\":\"" + m.get("amountMinor") + "\"", "\"amountMinor\":" + m.get("amountMinor"))
                .replaceFirst("}$", ",\"capture\":" + capture + "}");
    }

    static byte[] hx(String h) { return Tlv.HEX.parseHex(h == null ? "" : h); }

    public static RSAPublicKey caKey(String b64) throws Exception {
        return b64 == null || b64.isBlank() ? null
                : (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(b64.trim())));
    }
}
