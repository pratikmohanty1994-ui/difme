package dev.difme.hsm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jpos.iso.ISOUtil;
import org.jpos.security.SMAdapter;
import org.jpos.security.SMException;
import org.jpos.security.SecureDESKey;

/**
 * The security module's HTTP interface (ADR-026) for the ACS, the authorisation switch and card management.
 * Function-level only: no endpoint returns a key, clear or encrypted; callers name keys by label. Bodies are flat JSON
 * objects of strings (binary values in hex). In the cluster it sits behind the mesh with mTLS and an
 * AuthorizationPolicy per path naming its callers; it binds to HSM_ADDR.
 *
 * <p>Keys ({@link KeyStore}): in a cluster only through attested key release ({@link KeyRelease}: HSM_KBS_URL,
 * HSM_TEE_SVN; first start HSM_BOOTSTRAP_OPENBAO + HSM_BOOTSTRAP_KEYS; LMK rotation HSM_KEY_GENERATION + HSM_ROTATE). Local tests only, with HSM_DEV_INSECURE=true:
 * HSM_LMK/HSM_KEYS files, or HSM_DEV_REBUILD_LMK=true with HSM_DEV_KEYS ("label=TYPE:component,…;…") or
 * HSM_DEV_CVK_COMPONENTS.
 */
public final class HsmServer {
    private final SecurityModule hsm;
    private final KeyStore keys;

    public HsmServer(SecurityModule hsm, KeyStore keys) { this.hsm = hsm; this.keys = keys; }

    // Card side (pos-sim's module only): the cards loaded from personalisation records, keys under this module's LMK / KBPK
    private final Map<String, DifmeSecurityModule.CardKeys> cards = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, org.jpos.security.EncryptedPIN> offlinePins = new java.util.concurrent.ConcurrentHashMap<>();
    // keys another module may receive (HSM_EXPORTABLE, e.g. "perso-kek,zpk-acq"); everything else never leaves
    private java.util.Set<String> exportable = java.util.Set.of(System.getenv().getOrDefault("HSM_EXPORTABLE", "").split(","));

    public HsmServer exportable(String csv) { exportable = java.util.Set.of(csv.split(",")); return this; }

    org.jpos.security.EncryptedPIN offlinePin(String pan, String psn) { return offlinePins.get(pan + "/" + psn); }

    private DifmeSecurityModule.CardKeys card(Map<String, String> in) {
        DifmeSecurityModule.CardKeys c = cards.get(d(in, "pan") + "/" + in.getOrDefault("psn", "00"));
        if (c == null) throw new IllegalArgumentException("card not loaded");
        return c;
    }

    /** Keys by label: DES keys under the LMK, AES keys as TR-31 blocks under the KBPK. */
    public static final class KeyStore {
        final Map<String, SecureDESKey> des = new LinkedHashMap<>();
        final Map<String, String> aes = new LinkedHashMap<>();
        final Map<String, String> rsa = new LinkedHashMap<>();   // signing keys as TR-31 D "S0" blocks
        final Map<String, String> certs = new LinkedHashMap<>(); // their certificates (base64 DER)

        public KeyStore put(String label, SecureDESKey k) { des.put(label, k); return this; }

        public KeyStore putRsa(String label, String block, String certB64) { rsa.put(label, block); certs.put(label, certB64); return this; }

        String rsa(String label) {
            String k = rsa.get(label);
            if (k == null) throw new IllegalArgumentException("no signing key '" + label + "'");
            return k;
        }

        /** The key list as stored in the key release store: values are encrypted (under the LMK / KBPK) or public. */
        String toJson() {
            Map<String, String> m = new LinkedHashMap<>();
            des.forEach((l, k) -> m.put(l, k.getKeyType() + ":" + ISOUtil.hexString(k.getKeyBytes())));
            aes.forEach((l, b) -> m.put(l, "AES:" + b));
            rsa.forEach((l, b) -> m.put(l, "RSA:" + b));
            certs.forEach((l, c) -> m.put(l + ".cert", "CERT:" + c));
            return HsmServer.toJson(m);
        }

        public KeyStore putAes(String label, String block) { aes.put(label, block); return this; }

        /** Whether any key carries this label. */
        public boolean has(String label) { return des.containsKey(label) || aes.containsKey(label) || rsa.containsKey(label); }

        /** Adds the other store's keys (labels this store doesn't have yet); returns this. */
        public KeyStore merge(KeyStore other) {
            other.des.forEach(des::putIfAbsent);
            other.aes.forEach(aes::putIfAbsent);
            other.rsa.forEach(rsa::putIfAbsent);
            other.certs.forEach(certs::putIfAbsent);
            return this;
        }

        /**
         * LMK rotation over the whole store: every DES key through {@code translateKeyFromOldLMK}, every AES/RSA key
         * block re-wrapped under the new KBPK, certificates and public keys copied. {@code hsm} holds the new LMK/KBPK
         * with the old ones loaded ({@link SecurityModule#setOldKeys}); nothing leaves it in clear.
         */
        KeyStore rotated(SecurityModule hsm) throws SMException {
            KeyStore n = new KeyStore();
            for (var e : des.entrySet()) n.put(e.getKey(), hsm.translateKeyFromOldLmk(e.getValue()));
            for (var e : aes.entrySet()) n.putAes(e.getKey(), hsm.translateFromOldKbpk(e.getValue()));
            for (var e : rsa.entrySet()) n.rsa.put(e.getKey(), hsm.translateFromOldKbpk(e.getValue()));
            n.certs.putAll(certs);
            return n;
        }

        SecureDESKey des(String label, String type) {
            SecureDESKey k = des.get(label);
            if (k == null || !k.getKeyType().equals(type)) throw new IllegalArgumentException("no " + type + " key '" + label + "'");
            return k;
        }

        String aes(String label) {
            String k = aes.get(label);
            if (k == null) throw new IllegalArgumentException("no AES key '" + label + "'");
            return k;
        }

        static KeyStore load(String json) {
            KeyStore ks = new KeyStore();
            parse(json).forEach((label, v) -> {
                int c = v.indexOf(':');
                String type = v.substring(0, c), val = v.substring(c + 1);
                if (type.equals("AES")) ks.putAes(label, val);
                else if (type.equals("RSA")) ks.rsa.put(label, val);
                else if (type.equals("CERT")) ks.certs.put(label.replaceFirst("\\.cert$", ""), val);
                else ks.put(label, new SecureDESKey(SMAdapter.LENGTH_DES3_2KEY, type, ISOUtil.hex2byte(val), null));
            });
            return ks;
        }

        public static KeyStore ceremony(SecurityModule hsm, String spec) throws SMException {
            KeyStore ks = new KeyStore();
            for (String entry : spec.split(";")) {
                if (entry.isBlank()) continue;
                String[] lv = entry.trim().split("=", 2), tc = lv[1].split(":", 2);
                if (tc.length == 1) { // type only: generated inside the module
                    HsmServer.KeyStore g = KeyRelease.generate(hsm, entry.trim());
                    ks.des.putAll(g.des); ks.aes.putAll(g.aes); ks.rsa.putAll(g.rsa); ks.certs.putAll(g.certs);
                    continue;
                }
                String[] comps = tc[1].split(",");
                if (tc[0].startsWith("AES/")) ks.putAes(lv[0], hsm.aesKeyFromComponents(tc[0].substring(4), comps));
                else ks.put(lv[0], hsm.keyFromComponents(tc[0], comps));
            }
            return ks;
        }
    }

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        if ("seal".equals(env.get("HSM_MODE"))) { // OpenBao's seal key only, from the root Trustee (ADR-026)
            SealServer.start(env);
            return;
        }
        if ("tls-edge".equals(env.get("HSM_MODE"))) { // the FIX edge's TLS key only, terminated here (ADR-032)
            TlsEdge.start(env);
            return;
        }
        if (env.get("HSM_KBS_URL") != null) { // the only mode for clusters: keys through attested release (ADR-026)
            KeyRelease.Loaded l = KeyRelease.start(env);
            System.out.println("hsm: keys released by attestation" + (l.bootstrapped() ? " (first start: generated in the module, stored create-only)" : ""));
            report(l.hsm(), l.keys());
            serve(new HsmServer(l.hsm(), l.keys()), env.getOrDefault("HSM_ADDR", "127.0.0.1:8700"));
            return;
        }
        // Local development and tests only: clear test keys / a throw-away LMK. Refused unless explicitly asked for.
        if (!"true".equals(env.get("HSM_DEV_INSECURE"))) {
            System.err.println("hsm: HSM_KBS_URL not set; refusing to start without attested key release (HSM_DEV_INSECURE=true for local tests)");
            System.exit(2);
        }
        boolean rebuild = Boolean.parseBoolean(env.getOrDefault("HSM_DEV_REBUILD_LMK", "false"));
        Path lmk = Path.of(env.getOrDefault("HSM_LMK", rebuild ? Files.createTempDirectory("lmk") + "/lmk" : "/run/hsm/lmk"));
        SecurityModule hsm = SecurityModule.software(lmk, rebuild);
        KeyStore keys;
        if (rebuild && env.get("HSM_DEV_KEYS") != null) {
            keys = KeyStore.ceremony(hsm, env.get("HSM_DEV_KEYS"));
        } else if (rebuild && env.get("HSM_DEV_CVK_COMPONENTS") != null) {
            keys = new KeyStore().put("cvk", hsm.cvkFromComponents(env.get("HSM_DEV_CVK_COMPONENTS").split(",")));
        } else if (env.get("HSM_KEYS") != null) {
            keys = KeyStore.load(Files.readString(Path.of(env.get("HSM_KEYS"))));
        } else {
            keys = new KeyStore().put("cvk", SecurityModule.cvkUnderLmk(env.get("HSM_CVK_UNDER_LMK")));
        }
        report(hsm, keys);
        serve(new HsmServer(hsm, keys), env.getOrDefault("HSM_ADDR", "127.0.0.1:8700"));
    }

    static void report(SecurityModule hsm, KeyStore keys) throws SMException {
        for (var e : keys.des.entrySet()) System.out.println("hsm: key " + e.getKey() + " " + e.getValue().getKeyType() + " check value " + hsm.checkValue(e.getValue()));
        for (String l : keys.aes.keySet()) System.out.println("hsm: AES key " + l);
        for (String l : keys.rsa.keySet()) System.out.println("hsm: signing key " + l);
        System.out.flush();
    }

    public static HttpServer serve(HsmServer s, String addr) throws IOException {
        String[] hp = addr.split(":");
        HttpServer http = HttpServer.create(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 0);
        http.createContext("/", s::handle);
        http.start();
        return http;
    }

    private static final Pattern WORKING_LABEL = Pattern.compile("[a-z0-9-]{1,24}-g[0-9]{1,6}");

    /** Working-key labels end in their generation; any other label (bootstrap keys, the ZMK itself) can't be replaced. */
    static String workingLabel(String label) {
        if (label == null || !WORKING_LABEL.matcher(label).matches()) throw new IllegalArgumentException("label: <name>-g<generation>");
        return label;
    }

    static String workingType(Map<String, String> in) {
        String type = in.getOrDefault("type", SMAdapter.TYPE_ZPK);
        if (!java.util.Set.of(SMAdapter.TYPE_ZPK, SMAdapter.TYPE_TAK).contains(type)) throw new IllegalArgumentException("type: ZPK or TAK");
        return type;
    }

    /** dCVV2 time step: 5 minutes. */
    static final long DCVV2_STEP_SECONDS = 300;

    private Map<String, String> call(String path, Map<String, String> in) throws SMException {
        Map<String, String> out = new LinkedHashMap<>();
        switch (path) {
            case "/v1/cavv" -> out.put("cavv", hsm.cavv(d(in, "pan"), cvk(in), d(in, "upn"), d(in, "authrc"), d(in, "sfarc")));
            case "/v1/cavv/verify" -> valid(out, hsm.verifyCavv(d(in, "pan"), cvk(in), d(in, "cavv"), d(in, "upn"), d(in, "authrc"), d(in, "sfarc")));
            case "/v1/cvv2" -> out.put("cvv2", hsm.cvv2(d(in, "pan"), d(in, "expiry"), cvk(in))); // card issuance (card-issuer only)
            case "/v1/cvv2/verify" -> valid(out, hsm.verifyCvv2(d(in, "pan"), d(in, "expiry"), cvk(in), d(in, "cvv2")));
            case "/v1/cvv/verify" -> valid(out, hsm.cvv(d(in, "pan"), d(in, "expiry"), d(in, "serviceCode"), cvk(in)).equals(d(in, "cvv")));
            case "/v1/dcvv2" -> out.put("code", hsm.dcvv2(key(in, "key", "dcvv2", SMAdapter.TYPE_CVK), d(in, "pan"), step()));
            case "/v1/dcvv2/verify" -> valid(out, hsm.verifyDcvv2(key(in, "key", "dcvv2", SMAdapter.TYPE_CVK), d(in, "pan"), step(), 1, d(in, "code")));
            case "/v1/dcvv/verify" -> valid(out, hsm.verifyDcvv(key(in, "key", "imk-dcvv", SMAdapter.TYPE_MK_AC), d(in, "pan"), d(in, "dcvv"),
                    d(in, "expiry"), d(in, "serviceCode"), h(in, "atc")));
            case "/v1/cvc3/verify" -> valid(out, hsm.verifyCvc3(key(in, "key", "imk-cvc3", SMAdapter.TYPE_MK_CVC3), d(in, "pan"), d(in, "psn"),
                    h(in, "atc"), h(in, "upn"), h(in, "track"), d(in, "cvc3")));
            case "/v1/pin/verify-pvv" -> valid(out, hsm.verifyPvv(SecurityModule.pinBlock(hx(in, "pinBlock"), d(in, "pan")),
                    key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK), key(in, "pvk", "pvk", SMAdapter.TYPE_PVK), Integer.parseInt(d(in, "pvki")), d(in, "pvv")));
            case "/v1/pin/pvv" -> out.put("pvv", hsm.pvv(SecurityModule.pinBlock(hx(in, "pinBlock"), d(in, "pan")),
                    key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK), key(in, "pvk", "pvk", SMAdapter.TYPE_PVK), Integer.parseInt(d(in, "pvki"))));
            case "/v1/pin/translate" -> out.put("pinBlock", hsm.translatePin(SecurityModule.pinBlock(hx(in, "pinBlock"), d(in, "pan")),
                    key(in, "from", null, SMAdapter.TYPE_ZPK), key(in, "to", null, SMAdapter.TYPE_ZPK)));
            case "/v1/pin/iso4-to-zpk" -> out.put("pinBlock", "true".equals(in.get("rejectWeak"))
                    ? hsm.translateIso4ToZpkRejectWeak(h(in, "pinBlock"), d(in, "pan"), keys.aes(in.getOrDefault("aesKey", "aes-pin")),
                            key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK))
                    : hsm.translateIso4ToZpk(h(in, "pinBlock"), d(in, "pan"), keys.aes(in.getOrDefault("aesKey", "aes-pin")),
                            key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK)));
            case "/v1/pin/generate" -> {
                String[] g = hsm.generatePin(d(in, "pan"), Integer.parseInt(in.getOrDefault("length", "4")), key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK),
                        keys.aes(in.getOrDefault("aesKey", "aes-pin")));
                out.put("pinBlock", g[0]);
                out.put("appPinBlock", g[1]);
            }
            case "/v1/pin/reveal" -> out.put("jwe", hsm.revealPinToApp(h(in, "pinBlock"), d(in, "pan"), keys.aes(in.getOrDefault("aesKey", "aes-pin")),
                    h(in, "appKey"))); // the PIN encrypted to the app's public key (SPKI, hex); never clear outside the module
            case "/v1/pin/dukpt-aes-to-zpk" -> { // AES DUKPT terminal PIN block (ISO 4) by its 24-hex KSN, to ISO 0 under a ZPK
                byte[] ksn = h(in, "ksn");
                AesDukpt.checkKsn(ksn);
                out.put("pinBlock", hsm.translateDukptAesToZpk(h(in, "pinBlock"), d(in, "pan"), ksn,
                        keys.aes(in.getOrDefault("bdk", "bdk-aes")), key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK)));
            }
            // ---- key exchange between modules (RSA-OAEP to the recipient's "kex-rsa" key, /v1/certs/kex-rsa) ----
            case "/v1/keys/export" -> {
                String label = in.get("key");
                if (label == null || !exportable.contains(label)) throw new IllegalArgumentException("key not exportable");
                if (in.get("publicKey") == null || in.get("publicKey").isBlank()) throw new IllegalArgumentException("publicKey missing");
                // transport keys only: another entity gets working keys (CVK, ZPK) under one, by export-under-zmk
                if (!in.getOrDefault("type", SMAdapter.TYPE_ZMK).equals(SMAdapter.TYPE_ZMK)) throw new IllegalArgumentException("type: ZMK");
                SecureDESKey k = keys.des(label, in.getOrDefault("type", SMAdapter.TYPE_ZMK));
                out.put("wrapped", ISOUtil.hexString(hsm.difme().exportDesKey(k, java.util.Base64.getDecoder().decode(in.get("publicKey")))));
                out.put("kcv", ISOUtil.hexString(k.getKeyCheckValue()));
            }
            case "/v1/keys/import" -> {
                String label = in.get("label"), type = in.getOrDefault("type", SMAdapter.TYPE_ZMK);
                if (label == null || !label.matches("[a-z0-9-]{1,30}") || keys.has(label)) throw new IllegalArgumentException("label missing or taken");
                if (!java.util.Set.of(SMAdapter.TYPE_ZMK, SMAdapter.TYPE_ZPK).contains(type)) throw new IllegalArgumentException("type: ZMK or ZPK");
                SecureDESKey k = hsm.difme().importDesKey(keys.rsa(in.getOrDefault("key", "kex-rsa")), h(in, "wrapped"), type);
                keys.put(label, k);
                out.put("kcv", ISOUtil.hexString(k.getKeyCheckValue()));
            }
            // ---- dynamic key exchange (DKE) of working keys under a zone master key shared with a peer module ----
            // A working key's label carries its generation ("zpk-acq-g7"), so both sides keep old and new apart and a
            // message names the key it was made under (ISO 8583 field 53). Working keys live in memory only: after a
            // restart the peers exchange a new one (sign-on), the ZMK stays.
            case "/v1/keys/generate-under-zmk" -> {
                String label = workingLabel(in.get("label")), type = workingType(in);
                SecureDESKey zmk = keys.des(in.get("zmk"), SMAdapter.TYPE_ZMK);
                SecureDESKey k = hsm.generateKey(type);
                keys.put(label, k);
                out.put("wrapped", ISOUtil.hexString(hsm.exportKey(k, zmk)));
                out.put("kcv", hsm.checkValue(k));
            }
            // a stored key another entity's module needs a copy of (HSM_EXPORTABLE), under the ZMK shared with it:
            // the issuer's CVK and zone PIN key for the network (ADR-031)
            case "/v1/keys/export-under-zmk" -> {
                String label = in.get("key"), type = in.getOrDefault("type", SMAdapter.TYPE_ZPK);
                if (label == null || !exportable.contains(label)) throw new IllegalArgumentException("key not exportable");
                if (!java.util.Set.of(SMAdapter.TYPE_ZPK, SMAdapter.TYPE_TAK, SMAdapter.TYPE_CVK).contains(type)) throw new IllegalArgumentException("type: ZPK, TAK or CVK");
                SecureDESKey k = keys.des(label, type);
                out.put("wrapped", ISOUtil.hexString(hsm.exportKey(k, keys.des(in.get("zmk"), SMAdapter.TYPE_ZMK))));
                out.put("kcv", hsm.checkValue(k));
            }
            case "/v1/keys/import-under-zmk" -> {
                // a generation label (dynamic key exchange) may be replaced; any other label is create-only
                String label = in.get("label"), type = in.getOrDefault("type", SMAdapter.TYPE_ZPK);
                if (label != null && label.matches("[a-z0-9-]{1,30}") && !WORKING_LABEL.matcher(label).matches()) {
                    if (keys.has(label)) throw new IllegalArgumentException("label taken");
                    if (!java.util.Set.of(SMAdapter.TYPE_ZPK, SMAdapter.TYPE_TAK, SMAdapter.TYPE_CVK).contains(type)) throw new IllegalArgumentException("type: ZPK, TAK or CVK");
                } else {
                    label = workingLabel(label);
                    type = workingType(in);
                }
                SecureDESKey k = hsm.importKey(type, h(in, "wrapped"), keys.des(in.get("zmk"), SMAdapter.TYPE_ZMK));
                String kcv = hsm.checkValue(k);
                if (in.get("kcv") != null && !in.get("kcv").equalsIgnoreCase(kcv)) throw new IllegalArgumentException("check value differs");
                keys.put(label, k);
                out.put("kcv", kcv);
            }
            // ---- the scheme's EMV CA (network role): issuer public key certificate for card personalisation ----
            case "/v1/emv-ca/issuer-cert" -> {
                String bin = d(in, "bin");
                if (!bin.matches("[0-9]{6,8}")) throw new IllegalArgumentException("bin: 6-8 digits");
                byte[] serial = new byte[3];
                new java.security.SecureRandom().nextBytes(serial);
                String caKey = keys.rsa(in.getOrDefault("ca", "emv-ca"));
                // the issuer's public key from its own module (ADR-031), or the issuer key here (one module for both)
                var c = in.get("issuerPublicKey") != null
                        ? hsm.difme().emvIssuerCertificateFor(caKey, java.util.Base64.getDecoder().decode(in.get("issuerPublicKey")), bin, h(in, "expiry"), serial)
                        : hsm.difme().emvIssuerCertificate(caKey, keys.rsa(in.getOrDefault("issuerKey", "issuer-rsa")), bin, h(in, "expiry"), serial);
                out.put("caIndex", in.getOrDefault("caIndex", "92"));
                out.put("cert", ISOUtil.hexString(c.certificate()));
                out.put("remainder", ISOUtil.hexString(c.remainder()));
                out.put("exponent", ISOUtil.hexString(c.exponent()));
                out.put("issuerCert", out.get("caIndex") + ":" + out.get("cert") + ":" + out.get("remainder") + ":" + out.get("exponent")); // 8F:90:92:9F32
            }
            // ---- card side: a chip's secure element (pos-sim) ----
            case "/v1/card/load" -> {
                var c = hsm.difme().importCard(key(in, "kek", "perso-kek", SMAdapter.TYPE_ZMK), in.get("mkAc"), in.get("mkSmi"), in.get("mkSmc"), in.get("iccKey"));
                cards.put(d(in, "pan") + "/" + in.getOrDefault("psn", "00"), c);
                out.put("kcvAc", ISOUtil.hexString(c.ac().getKeyCheckValue()));
            }
            // the card bureau: the record's keys open under the transport key; nothing is kept
            case "/v1/card/check" -> {
                SecureDESKey kek = key(in, "kek", "perso-kek", SMAdapter.TYPE_ZMK);
                try {
                    hsm.difme().importCard(kek, in.get("mkAc"), in.get("mkSmi"), in.get("mkSmc"), in.get("iccKey"));
                } catch (SMException | NullPointerException e) { // the caller's record, not this module's trouble
                    throw new IllegalArgumentException("the record's keys do not open under the transport key");
                }
                out.put("kekKcv", hsm.checkValue(kek));
            }
            case "/v1/card/ac" -> {
                SecurityModule.Cvn cvn = SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", ""));
                out.put("ac", ISOUtil.hexString(hsm.difme().cardAc(cvn.skd, card(in).ac(), h(in, "atc"), h(in, "upn"), cvn.pad(h(in, "txnData")))));
            }
            case "/v1/card/arpc/verify" -> {
                SecurityModule.Cvn cvn = SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", ""));
                valid(out, hsm.difme().cardVerifyArpc(cvn.skd, cvn.arpc, card(in).ac(), h(in, "atc"), h(in, "upn"), h(in, "arqc"), h(in, "arc"), h(in, "arpc")));
            }
            case "/v1/card/script/verify" -> { // command = header || data || 8-byte MAC, as tag 86 carries it
                SecurityModule.Cvn cvn = SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", ""));
                byte[] cmd = h(in, "command");
                if (cmd.length < 13) throw new IllegalArgumentException("command");
                byte[] body = java.util.Arrays.copyOf(cmd, cmd.length - 8);
                valid(out, hsm.difme().cardVerifyScriptMac(cvn.smSkd, card(in).smi(), h(in, "atc"), h(in, "arqc"),
                        SecurityModule.scriptMacInput(body, h(in, "atc"), h(in, "arqc")), java.util.Arrays.copyOfRange(cmd, cmd.length - 8, cmd.length)));
            }
            case "/v1/card/pin-change" -> { // the PIN data of a verified PIN CHANGE command; the card keeps the new PIN
                SecurityModule.Cvn cvn = SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", ""));
                var c = card(in);
                offlinePins.put(d(in, "pan") + "/" + in.getOrDefault("psn", "00"), hsm.difme().cardPinChange(cvn.smSkd, SecurityModule.pinPadding(cvn),
                        c.smc(), c.ac(), d(in, "pan"), h(in, "atc"), h(in, "arqc"), h(in, "pinData")));
                valid(out, true);
            }
            case "/v1/card/sign" -> out.put("sdad", ISOUtil.hexString(hsm.difme().cardSignDynamic(card(in).icc(), h(in, "iccDynamicData"),
                    h(in, "terminalDynamicData"))));
            // ---- terminal (pos-sim): AES DUKPT Initial Key from the acquirer, PIN pad and P2PE ----
            case "/v1/terminal/load" -> {
                if (keys.has("terminal-ik")) throw new IllegalArgumentException("terminal key already loaded");
                keys.putAes("terminal-ik", hsm.difme().importInitialKey(keys.rsa(in.getOrDefault("key", "kex-rsa")), h(in, "wrapped")));
                valid(out, true);
            }
            case "/v1/terminal/pin" -> out.put("pinBlock", ISOUtil.hexString(hsm.difme().terminalPinBlock(keys.aes("terminal-ik"), h(in, "ksn"),
                    d(in, "pin"), d(in, "pan"))));
            case "/v1/terminal/encrypt" -> out.put("data", ISOUtil.hexString(hsm.difme().terminalEncrypt(keys.aes("terminal-ik"), h(in, "ksn"), h(in, "data"))));
            // ---- acquirer: terminal key loading and P2PE decryption with the BDK ----
            case "/v1/dukpt/initial-key/export" -> out.put("wrapped", ISOUtil.hexString(hsm.difme().exportInitialKey(keys.aes(in.getOrDefault("bdk", "bdk-aes")),
                    h(in, "ksn"), java.util.Base64.getDecoder().decode(in.get("publicKey")))));
            case "/v1/p2pe/decrypt" -> out.put("data", ISOUtil.hexString(hsm.difme().acquirerDecrypt(keys.aes(in.getOrDefault("bdk", "bdk-aes")), h(in, "ksn"), h(in, "data"))));
            case "/v1/arqc/verify" -> {
                byte[] arpc = hsm.verifyArqcGenerateArpc(SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", "")),
                        key(in, "key", "imk-ac", SMAdapter.TYPE_MK_AC), d(in, "pan"), d(in, "psn"), h(in, "arqc"), h(in, "atc"), h(in, "upn"),
                        h(in, "txnData"), h(in, "arc"));
                valid(out, arpc != null);
                if (arpc != null) out.put("arpc", ISOUtil.hexString(arpc));
            }
            case "/v1/script/mac" -> out.put("mac", ISOUtil.hexString(hsm.scriptMac(SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", "")),
                    key(in, "key", "imk-smi", SMAdapter.TYPE_MK_SMI), d(in, "pan"), d(in, "psn"), h(in, "atc"), h(in, "arqc"), h(in, "command"))));
            // Offline PIN change script (EMV PIN CHANGE/UNBLOCK; header returned): the new PIN arrives under a ZPK and leaves only
            // encrypted for the card (its MK-SMC session key), with the script MAC (MK-SMI)
            case "/v1/script/pin-change" -> {
                SecurityModule.Cvn cvn = SecurityModule.Cvn.valueOf(in.getOrDefault("cvn", ""));
                var r = hsm.pinChangeScript(cvn, key(in, "smi", "imk-smi", SMAdapter.TYPE_MK_SMI),
                        key(in, "smc", "imk-smc", SMAdapter.TYPE_MK_SMC), key(in, "key", "imk-ac", SMAdapter.TYPE_MK_AC), d(in, "pan"), d(in, "psn"),
                        h(in, "atc"), h(in, "arqc"), SecurityModule.pinChangeHeader(cvn), SecurityModule.pinBlock(hx(in, "pinBlock"), d(in, "pan")),
                        key(in, "zpk", "zpk", SMAdapter.TYPE_ZPK));
                out.put("header", ISOUtil.hexString(SecurityModule.pinChangeHeader(cvn)));
                out.put("data", ISOUtil.hexString(r.getValue0().getPINBlock()));
                out.put("mac", ISOUtil.hexString(r.getValue1()));
            }
            case "/v1/mac/retail" -> out.put("mac", ISOUtil.hexString(hsm.retailMac(key(in, "key", "tak", SMAdapter.TYPE_TAK), h(in, "data"))));
            case "/v1/mac/retail/verify" -> valid(out, hsm.verifyRetailMac(key(in, "key", "tak", SMAdapter.TYPE_TAK), h(in, "data"), h(in, "mac")));
            case "/v1/mac/cmac/verify" -> valid(out, hsm.verifyAesCmac(keys.aes(in.getOrDefault("aesKey", "aes-mac")), h(in, "data"), h(in, "mac")));
            case "/v1/perso/batch" -> out.put("file", java.util.Base64.getEncoder().encodeToString(persoBatch(in).getBytes(StandardCharsets.UTF_8)));
            case "/v1/sign/ps256" -> {
                if (in.getOrDefault("key", "acs-sign").startsWith("scheme-ca")) throw new IllegalArgumentException("CA keys only through /v1/ca/<key>/sign-digest");
                if (in.getOrDefault("key", "acs-sign").startsWith("vic-")) throw new IllegalArgumentException("vic-sign only through /v1/vic/sign");
                if (in.getOrDefault("key", "acs-sign").startsWith("agent-psp-")) throw new IllegalArgumentException("agent PSP keys only through /v1/agent-psp/*");
                if (in.getOrDefault("key", "acs-sign").startsWith("shop-")) throw new IllegalArgumentException("the shop's key only through /v1/shop/decrypt");
                out.put("signature", ISOUtil.hexString(hsm.signPs256(keys.rsa(in.getOrDefault("key", "acs-sign")), h(in, "data"))));
            }
            // ES256 with an EC P-256 signing key (bootstrap type EC): issuers whose credential format fixes ES256 (ADR-034)
            case "/v1/sign/es256" -> {
                if (in.getOrDefault("key", "").startsWith("agent-psp-")) throw new IllegalArgumentException("agent PSP keys only through /v1/agent-psp/*");
                out.put("signature", ISOUtil.hexString(hsm.signEs256(keys.rsa(in.get("key")), h(in, "data"))));
            }
            // Ed25519 with an Ed25519 signing key (bootstrap type ED25519): an agent's RFC 9421 request signatures
            case "/v1/sign/ed25519" -> out.put("signature", ISOUtil.hexString(hsm.signEd25519(keys.rsa(in.get("key")), h(in, "data"))));
            // ADR-030: the card network's signature on agent credentials (PS256, key vic-sign); only the scheme simulator
            // reaches this path (AuthorizationPolicy hsm-callers), so no other card caller can sign as the network
            case "/v1/vic/sign" -> out.put("signature", ISOUtil.hexString(hsm.signPs256(keys.rsa("vic-sign"), h(in, "data"))));
            // ADR-031: the buying partners' agents seal their agent PSP keys (AES-GCM, aad = partner) with their own key,
            // only through these paths (AuthorizationPolicy: partner-agent only); /v1/data/* refuses it
            case "/v1/partner-agent/seal" -> out.put("ciphertext", ISOUtil.hexString(hsm.aesGcm(keys.aes("partner-agent-vault"), true, h(in, "data"), h(in, "aad"))));
            case "/v1/partner-agent/open" -> out.put("data", ISOUtil.hexString(hsm.aesGcm(keys.aes("partner-agent-vault"), false, h(in, "ciphertext"), h(in, "aad"))));
            case "/v1/data/encrypt" -> out.put("ciphertext", ISOUtil.hexString(hsm.aesGcm(keys.aes(dataKey(in)), true,
                    h(in, "data"), in.containsKey("aad") ? h(in, "aad") : null)));
            case "/v1/data/decrypt" -> out.put("data", ISOUtil.hexString(hsm.aesGcm(keys.aes(dataKey(in)), false,
                    h(in, "ciphertext"), in.containsKey("aad") ? h(in, "aad") : null)));
            case "/v1/rsa/decrypt" -> {
                if (in.getOrDefault("key", "nts-jwe").startsWith("agent-psp-")) throw new IllegalArgumentException("agent PSP keys only through /v1/agent-psp/*");
                if (in.getOrDefault("key", "nts-jwe").startsWith("shop-")) throw new IllegalArgumentException("the shop's key only through /v1/shop/decrypt");
                out.put("data", ISOUtil.hexString(hsm.rsaOaepDecrypt(keys.rsa(in.getOrDefault("key", "nts-jwe")), h(in, "data"))));
            }
            // ADR-030: the agent PSP's own keys, reachable only by the agent PSP (AuthorizationPolicy hsm-callers): its
            // signature for its agents and on mandates (ES256, agent-psp-es256), and the content key of credentials the
            // network encrypted to it (RSA-OAEP-256, agent-psp-mle)
            case "/v1/agent-psp/sign" -> out.put("signature", ISOUtil.hexString(hsm.signEs256(keys.rsa("agent-psp-es256"), h(in, "data"))));
            case "/v1/agent-psp/decrypt" -> out.put("data", ISOUtil.hexString(hsm.rsaOaepDecrypt(keys.rsa("agent-psp-mle"), h(in, "data"))));
            // ADR-030 MPP card Server Enabler: the content key of agents' payment credentials encrypted to the shop
            // (RSA-OAEP-256, shop-mle), only for the shop (AuthorizationPolicy hsm-possim-callers)
            case "/v1/shop/decrypt" -> out.put("data", ISOUtil.hexString(hsm.rsaOaepDecrypt(keys.rsa("shop-mle"), h(in, "data"))));
            case "/v1/hmac" -> {
                String label = in.getOrDefault("key", "acs-hmac");
                // ILP fulfilment keys only through /v1/ilp/<institution>/hmac, whose AuthorizationPolicy names one caller each
                if (label.startsWith("ilp-")) throw new IllegalArgumentException("key " + label + ": use /v1/ilp/<institution>/hmac");
                out.put("mac", ISOUtil.hexString(hsm.hmacSha256(keys.aes(label), h(in, "data"))));
            }
            case "/v1/mac/cmac" -> out.put("mac", ISOUtil.hexString(hsm.aesCmac(keys.aes(in.getOrDefault("aesKey", "aes-mac")), h(in, "data"))));
            default -> {
                // Mojaloop/ILP (D4, keys only in the TEE): fulfilment = HMAC-SHA256 over the ILP packet with the institution's
                // own key ilp-<institution>; the connector sends the bytes it would have MACed and never holds the key.
                Matcher m = ILP.matcher(path);
                Matcher ca = CA_SIGN.matcher(path);
                Matcher csr = CSR.matcher(path);
                if (m.matches()) {
                    out.put("mac", ISOUtil.hexString(hsm.hmacSha256(keys.aes("ilp-" + m.group(1)), h(in, "data"))));
                } else if (ca.matches()) {
                    // The card scheme's CA (key scheme-ca*): signs a certificate's SHA-256 digest; only the scheme simulator may call
                    out.put("signature", ISOUtil.hexString(hsm.signDigestRs256(keys.rsa(ca.group(1)), h(in, "digest"))));
                } else if (csr.matches()) {
                    String label = csr.group(1);
                    if (label.startsWith("scheme-ca")) throw new IllegalArgumentException("no certificate requests for CA keys");
                    String cert = keys.certs.get(label);
                    if (cert == null) throw new IllegalArgumentException("no signing key '" + label + "'");
                    out.put("csr", java.util.Base64.getEncoder().encodeToString(hsm.csr(keys.rsa(label), cert, cn(in))));
                } else {
                    return null;
                }
            }
        }
        return out;
    }

    /** The AES key of /v1/data/*: card-vault by default; never another entity's own key (partner-agent-vault). */
    private static String dataKey(Map<String, String> in) {
        String k = in.getOrDefault("key", "card-vault");
        if (k.startsWith("partner-agent-")) throw new IllegalArgumentException("partner agent keys only through /v1/partner-agent/*");
        return k;
    }

    private static final Pattern ILP = Pattern.compile("/v1/ilp/([a-z0-9][a-z0-9-]{0,30})/hmac");
    private static final Pattern CA_SIGN = Pattern.compile("/v1/ca/(scheme-ca[a-z0-9-]{0,20})/sign-digest");
    private static final Pattern CSR = Pattern.compile("/v1/csr/([a-z0-9][a-z0-9-]{0,30})");

    private static final Pattern PERSO_CARD = Pattern.compile("([0-9]{12,19}):([0-9]{2}):([0-9]{4})");

    /**
     * A DIFME-PERSO/1 file ({@link PersoFile}) for {@code cards} ("PAN:PSN:YYMM;…", at most 500), with the issuer
     * public key certificate from the scheme CA (caIndex, issuerCert, issuerRemainder, issuerExponent; public data).
     */
    private String persoBatch(Map<String, String> in) throws SMException {
        String[] cards = in.getOrDefault("cards", "").split(";");
        if (cards.length == 0 || cards.length > 500 || cards[0].isEmpty()) throw new IllegalArgumentException("cards: PAN:PSN:YYMM;… (1-500)");
        String svc = in.getOrDefault("serviceCode", "201");
        if (!svc.matches("[0-9]{3}")) throw new IllegalArgumentException("serviceCode: 3 digits");
        int bits = Integer.parseInt(in.getOrDefault("iccBits", "1024"));
        if (bits < 768 || bits > 1984 || bits % 8 != 0) throw new IllegalArgumentException("iccBits: 768-1984, a multiple of 8");
        SecureDESKey ac = key(in, "imkAc", "imk-ac", SMAdapter.TYPE_MK_AC), smi = key(in, "imkSmi", "imk-smi", SMAdapter.TYPE_MK_SMI),
                smc = key(in, "imkSmc", "imk-smc", SMAdapter.TYPE_MK_SMC), cvk = key(in, "cvk", "cvk", SMAdapter.TYPE_CVK),
                kek = key(in, "kek", "perso-kek", SMAdapter.TYPE_ZMK);
        String issuer = keys.rsa(in.getOrDefault("issuerKey", "issuer-rsa"));
        PersoFile.Record hdr = PersoFile.record("HDR", "FORMAT", PersoFile.FORMAT, "ISSUER", d(in, "issuer"), "CREATED", Instant.now().toString(),
                "KEK_KCV", hsm.checkValue(kek), "CA_INDEX", hx(in, "caIndex"), "ISSUER_CERT", hx(in, "issuerCert"),
                "ISSUER_REM", in.getOrDefault("issuerRemainder", "").isEmpty() ? "" : hx(in, "issuerRemainder"), "ISSUER_EXP", hx(in, "issuerExponent"));
        java.util.List<PersoFile.Record> recs = new java.util.ArrayList<>();
        for (String c : cards) {
            Matcher m = PERSO_CARD.matcher(c);
            if (!m.matches()) throw new IllegalArgumentException("card entry: PAN:PSN:YYMM");
            recs.add(hsm.persoRecord(recs.size() + 1, m.group(1), m.group(2), m.group(3), svc, ac, smi, smc, cvk, issuer, kek, bits,
                    SecurityModule.staticApplicationData(m.group(1), m.group(2), m.group(3))));
        }
        return PersoFile.write(hdr, recs);
    }

    private static long step() { return Instant.now().getEpochSecond() / DCVV2_STEP_SECONDS; }

    private SecureDESKey cvk(Map<String, String> in) { return key(in, "key", "cvk", SMAdapter.TYPE_CVK); }

    private SecureDESKey key(Map<String, String> in, String field, String dflt, String type) {
        String label = in.getOrDefault(field, dflt);
        if (label == null) throw new IllegalArgumentException(field + " (key label) required");
        return keys.des(label, type);
    }

    private static void valid(Map<String, String> out, boolean v) { out.put("valid", Boolean.toString(v)); }

    private void handle(HttpExchange x) throws IOException {
        int status = 200;
        Map<String, String> out = new LinkedHashMap<>();
        try {
            String path = x.getRequestURI().getPath();
            if (path.equals("/healthz")) {
                out.put("status", "ok");
            } else if (path.startsWith("/v1/certs/") && "GET".equals(x.getRequestMethod())) {
                String c = keys.certs.get(path.substring("/v1/certs/".length()));
                if (c == null) status = 404; else out.put("x5c", c);
            } else if (!"POST".equals(x.getRequestMethod())) {
                status = 405;
            } else {
                Map<String, String> r = call(path, parse(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                if (r == null) status = 404; else out = r;
            }
        } catch (IllegalArgumentException e) {
            status = 400;
            out.put("error", e.getMessage());
        } catch (DifmeSecurityModule.WeakPin e) {
            status = 422;
            out.put("error", "weak PIN");
        } catch (DifmeSecurityModule.NotForThisKey e) {
            status = 422;
            out.put("error", e.getMessage());
        } catch (Exception e) {
            status = 500;
            out.put("error", "security module error"); // no detail: may concern key material
        }
        byte[] b = toJson(out).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("content-type", "application/json");
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,19}"), HEX = Pattern.compile("([0-9A-Fa-f]{2}){1,8192}");

    /** A certificate subject common name: letters, digits, space, dot, dash; 1-64 (no DN injection). */
    private static String cn(Map<String, String> in) {
        String v = in.get("cn");
        if (v == null || !v.matches("[A-Za-z0-9 .-]{1,64}")) throw new IllegalArgumentException("cn: letters, digits, space, dot, dash (1-64)");
        return v;
    }

    private static String d(Map<String, String> in, String k) {
        String v = in.get(k);
        if (v == null || !DIGITS.matcher(v).matches()) throw new IllegalArgumentException(k + " must be digits");
        return v;
    }

    private static String hx(Map<String, String> in, String k) {
        String v = in.get(k);
        if (v == null || !HEX.matcher(v).matches()) throw new IllegalArgumentException(k + " must be hex");
        return v.toUpperCase();
    }

    private static byte[] h(Map<String, String> in, String k) { return ISOUtil.hex2byte(hx(in, k)); }

    static final Pattern PAIR = Pattern.compile("\"([A-Za-z0-9_.-]+)\"\\s*:\\s*\"([^\"\\\\]*)\"");

    public static Map<String, String> parse(String json) {
        Map<String, String> m = new LinkedHashMap<>();
        Matcher mt = PAIR.matcher(json);
        while (mt.find()) m.put(mt.group(1), mt.group(2));
        return m;
    }

    public static String toJson(Map<String, String> m) {
        StringBuilder b = new StringBuilder("{");
        m.forEach((k, v) -> b.append(b.length() > 1 ? "," : "").append('"').append(k).append("\":\"").append(v).append('"'));
        return b.append('}').toString();
    }
}
