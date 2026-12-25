package dev.difme.hsm;

import java.security.Key;
import org.jpos.iso.ISOUtil;
import org.jpos.security.EncryptedPIN;
import org.jpos.security.SMException;
import org.jpos.security.SecureDESKey;
import org.jpos.security.jceadapter.JCESecurityModule;

/**
 * DIFME's extensions to jPOS's software security module, for functions jPOS lacks (see
 * docs/architecture/card-cryptography-plan.md, "ext"). Same rules as jPOS's: keys arrive and leave only under the
 * LMK; clear keys and PINs exist only inside these methods. Written so they could be contributed to jPOS (AGPL-3.0).
 */
public class DifmeSecurityModule extends JCESecurityModule {
    private byte[] kbpk; // AES-256 key block protection key: AES working keys exist only as TR-31 D blocks under it

    /** Sets the AES KBPK (released with the LMK by the attested key release). */
    public void setKbpk(byte[] kbpk) {
        if (kbpk == null || kbpk.length != 32) throw new IllegalArgumentException("KBPK: 32 bytes");
        this.kbpk = kbpk.clone();
    }

    private byte[] kbpk() throws SMException {
        if (kbpk == null) throw new SMException("no AES key block protection key loaded");
        return kbpk;
    }

    /** A new random AES key of {@code bytes} length as a TR-31 version D block; {@code usage} e.g. "P0" PIN, "M7" CMAC, "E0" EMV. */
    public String generateAesKey(String usage, int bytes) throws SMException {
        byte[] k = new byte[bytes];
        new java.security.SecureRandom().nextBytes(k);
        return Tr31.wrap(kbpk(), "D0000" + usage + "AE00E0000", k);
    }

    /** Key ceremony for an AES key: from clear components (XOR), as a key block. */
    public String aesKeyFromComponents(String usage, String... clearHex) throws SMException {
        byte[] k = null;
        for (String c : clearHex) {
            byte[] b = ISOUtil.hex2byte(c);
            if (k == null) k = b; else for (int i = 0; i < k.length; i++) k[i] ^= b[i];
        }
        return Tr31.wrap(kbpk(), "D0000" + usage + "AE00E0000", k);
    }

    private byte[] aes(String keyBlock, String usage) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), keyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals(usage)) throw new SMException("key block usage " + u.header().substring(5, 7) + ", need " + usage);
        return u.key();
    }

    /** ISO 9564 format 4 PIN block under an AES PIN key, translated to format 0 under a TDES ZPK (network side). */
    public EncryptedPIN translateIso4ToZpk(byte[] iso4, String pan, String aesPinKeyBlock, SecureDESKey zpk) throws SMException {
        String pin;
        try {
            pin = Iso4.decipher(aes(aesPinKeyBlock, "P0"), iso4, pan);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        EncryptedPIN underLmk = encryptPIN(pin, pan, true);
        return exportPIN(underLmk, zpk, FORMAT01);
    }

    /**
     * AES DUKPT (ANSI X9.24-3-2017): an ISO 9564 format 4 PIN block from a terminal, enciphered under the PIN
     * encryption key derived from the BDK key block ("B0") and the 12-byte KSN, translated to format 0 under a TDES
     * ZPK. The BDK, Initial Key, transaction key and PIN key exist in clear only inside this call and are zeroed.
     */
    public EncryptedPIN translateDukptAesToZpk(byte[] iso4, String pan, byte[] ksn, String bdkKeyBlock, SecureDESKey zpk) throws SMException {
        byte[] bdk = aes(bdkKeyBlock, "B0"), pinKey = null;
        String pin;
        try {
            pinKey = AesDukpt.pinKey(bdk, ksn);
            pin = Iso4.decipher(pinKey, iso4, pan);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(bdk, (byte) 0);
            if (pinKey != null) java.util.Arrays.fill(pinKey, (byte) 0);
        }
        EncryptedPIN underLmk = encryptPIN(pin, pan, true);
        return exportPIN(underLmk, zpk, FORMAT01);
    }

    /** Common PINs refused at PIN set and never generated (plus repeated digits and ascending/descending runs). */
    static final java.util.Set<String> COMMON = java.util.Set.of("1212", "2580", "0852", "1004", "2000", "6969", "1122", "1313", "4321", "1010",
            "7777", "2001", "1999", "2222", "5683", "0007", "1066", "2468", "1357", "0101");

    /** True for PINs a guesser tries first: all one digit, a straight ascending or descending run, or a common PIN. */
    public static boolean weakPin(String pin) {
        if (pin.chars().distinct().count() == 1 || COMMON.contains(pin)) return true;
        boolean up = true, down = true;
        for (int i = 1; i < pin.length(); i++) {
            int d = pin.charAt(i) - pin.charAt(i - 1);
            up &= d == 1 || d == -9;
            down &= d == -1 || d == 9;
        }
        return up || down;
    }

    /** As {@link #translateIso4ToZpk} but refuses weak PINs (app PIN set). */
    public EncryptedPIN translateIso4ToZpkRejectWeak(byte[] iso4, String pan, String aesPinKeyBlock, SecureDESKey zpk) throws SMException {
        String pin;
        try {
            pin = Iso4.decipher(aes(aesPinKeyBlock, "P0"), iso4, pan);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (weakPin(pin)) throw new WeakPin();
        return exportPIN(encryptPIN(pin, pan, true), zpk, FORMAT01);
    }

    /** The caller's data is not encrypted to the key: nothing is wrong with this module. */
    public static final class NotForThisKey extends SMException {
        NotForThisKey() { super("not encrypted to this key"); }
    }

    /** A weak PIN was refused. */
    public static final class WeakPin extends SMException {
        WeakPin() { super("weak PIN"); }
    }

    /**
     * A random PIN generated in the module (weak PINs excluded): returned under the ZPK (for the PVV) and as an ISO 4
     * block under the app's AES PIN key (shown once in the app). The clear PIN never leaves this method.
     */
    public String[] generatePin(String pan, int length, SecureDESKey zpk, String aesPinKeyBlock) throws SMException {
        java.security.SecureRandom r = new java.security.SecureRandom();
        String pin;
        do {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < length; i++) b.append(r.nextInt(10));
            pin = b.toString();
        } while (weakPin(pin));
        EncryptedPIN underZpk = exportPIN(encryptPIN(pin, pan, true), zpk, FORMAT01);
        byte[] app = Iso4.encipher(aes(aesPinKeyBlock, "P0"), pin, pan);
        return new String[] {ISOUtil.hexString(underZpk.getPINBlock()), ISOUtil.hexString(app)};
    }

    /** A PIN under a TDES ZPK, re-enciphered as an ISO 9564 format 4 block under an AES PIN key (app PIN set / reveal). */
    public byte[] translateZpkToIso4(EncryptedPIN pinUnderZpk, String pan, SecureDESKey zpk, String aesPinKeyBlock) throws SMException {
        String pin = decryptPIN(importPIN(pinUnderZpk, zpk));
        return Iso4.encipher(aes(aesPinKeyBlock, "P0"), pin, pan);
    }

    /**
     * One-time PIN reveal: a PIN held as an ISO 9564 format 4 block under the AES PIN key (as {@link #generatePin}
     * returns it) is deciphered here and leaves only as a JWE encrypted to the app's public key ({@link AppPinReveal}).
     * {@code appSpki}: the app's X.509 SubjectPublicKeyInfo (RSA 2048+ or EC P-256).
     */
    public String revealPinToApp(byte[] iso4, String pan, String aesPinKeyBlock, byte[] appSpki) throws SMException {
        java.security.PublicKey app = AppPinReveal.appKey(appSpki); // IllegalArgumentException: caller's error
        byte[] k = aes(aesPinKeyBlock, "P0");
        byte[] pin = null;
        try {
            pin = Iso4.decipher(k, iso4, pan).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            return AppPinReveal.encrypt(app, pin, pan.substring(pan.length() - 4));
        } catch (IllegalArgumentException | java.security.GeneralSecurityException e) {
            throw new SMException("PIN reveal failed");
        } finally {
            java.util.Arrays.fill(k, (byte) 0);
            if (pin != null) java.util.Arrays.fill(pin, (byte) 0);
        }
    }

    /** AES-CMAC (NIST SP 800-38B) with a MAC key block, e.g. for ISO 8583 / ISO 20022 message authentication. */
    public byte[] aesCmac(String macKeyBlock, byte[] data) throws SMException {
        return Tr31.cmac(aes(macKeyBlock, "M7"), data);
    }

    /**
     * IBM 3624 PIN offset: natural PIN = decimalised 3DES(PVK, validation data), offset = (customer PIN - natural PIN)
     * digit-wise mod 10. Validation data: {@code pan.substring(start, start + length)} padded right with F to 16.
     */
    public String ibm3624Offset(EncryptedPIN pinUnderLmk, String pan, SecureDESKey pvk, String decimalisation, int start, int length) throws SMException {
        if (decimalisation == null || !decimalisation.matches("[0-9]{16}")) throw new SMException("decimalisation table: 16 digits");
        String pin = decryptPIN(pinUnderLmk);
        String vd = pan.substring(start, start + length);
        vd = (vd + "FFFFFFFFFFFFFFFF").substring(0, 16);
        Key k = decryptFromLMK(pvk);
        byte[] enc;
        try {
            enc = jceHandler.encryptData(ISOUtil.hex2byte(vd), k);
        } catch (Exception e) {
            throw new SMException(e);
        }
        String h = ISOUtil.hexString(enc);
        StringBuilder off = new StringBuilder();
        for (int i = 0; i < pin.length(); i++) {
            int natural = decimalisation.charAt(Character.digit(h.charAt(i), 16)) - '0';
            off.append((pin.charAt(i) - '0' - natural + 10) % 10);
        }
        return off.toString();
    }

    /**
     * DIFME dCVV2 profile (no public scheme profile exists): a time-based 3-digit code for card-not-present payments.
     * Per-card key = EMV option A derivation of IMK-DCVV2 with PAN and PSN 00; code = CVV algorithm over the PAN, the
     * time step's digits 4-7 (from the right) in the expiry slot and its last 3 digits in the service-code slot.
     * {@code step} = seconds since the epoch / step length (300 s by default in card-issuer).
     */
    public String dcvv2(SecureDESKey imkDcvv2, String pan, long step) throws SMException {
        String panpsn = (pan + "00");
        panpsn = panpsn.substring(panpsn.length() - 16);
        try {
            Key card = deriveICCMasterKey(decryptFromLMK(imkDcvv2), ISOUtil.hex2byte(panpsn));
            return calculateCVD(pan, card, String.format("%04d", step / 1000 % 10000), String.format("%03d", step % 1000));
        } catch (Exception e) {
            throw e instanceof SMException s ? s : new SMException(e);
        }
    }

    /** Accepts the code for the current step and the {@code window} steps before it (clock skew, typing time). */
    public boolean verifyDcvv2(SecureDESKey imkDcvv2, String pan, long step, int window, String code) throws SMException {
        for (int i = 0; i <= window; i++) if (dcvv2(imkDcvv2, pan, step - i).equals(code)) return true;
        return false;
    }

    /** A new RSA-2048 signing key as a TR-31 D block ("S0", PKCS#8 inside) plus its self-signed certificate (DER). */
    public String[] generateRsaSigningKey(String commonName) throws SMException {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            java.security.KeyPair kp = g.generateKeyPair();
            byte[] cert = SelfSigned.certificate(kp, commonName);
            return new String[] {Tr31.wrap(kbpk(), "D0000S0RN00E0000", kp.getPrivate().getEncoded()), java.util.Base64.getEncoder().encodeToString(cert)};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /**
     * A new EC P-256 signing key (ES256) as a TR-31 D block ("S0", algorithm E, PKCS#8 inside) plus its self-signed
     * certificate (DER): credential issuers whose format fixes ES256 (the UIDAI sandbox's Aadhaar SD-JWT, ADR-034).
     */
    public String[] generateEcSigningKey(String commonName) throws SMException {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            java.security.KeyPair kp = g.generateKeyPair();
            byte[] cert = SelfSigned.certificate(kp, commonName);
            return new String[] {Tr31.wrap(kbpk(), "D0000S0EN00E0000", kp.getPrivate().getEncoded()), java.util.Base64.getEncoder().encodeToString(cert)};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /** ES256 (JWS form: 64-byte R||S) with an EC P-256 signing key block from {@link #generateEcSigningKey}. */
    public byte[] signEs256(String ecKeyBlock, byte[] data) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), ecKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals("S0") || u.header().charAt(7) != 'E') throw new SMException("not an EC signing key");
        try {
            java.security.PrivateKey k = java.security.KeyFactory.getInstance("EC").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
            java.security.Signature sig = java.security.Signature.getInstance("SHA256withECDSAinP1363Format");
            sig.initSign(k);
            sig.update(data);
            return sig.sign();
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /**
     * A new Ed25519 signing key as a TR-31 D block (as {@link #generateEcSigningKey}, PKCS#8 inside) plus its self-signed
     * certificate (DER): an AI agent's key for HTTP message signatures (RFC 9421, Web Bot Auth), whose profile fixes
     * Ed25519; its public key goes to the card network's agent registry.
     */
    public String[] generateEd25519SigningKey(String commonName) throws SMException {
        try {
            java.security.KeyPair kp = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] cert = SelfSigned.certificate(kp, commonName);
            return new String[] {Tr31.wrap(kbpk(), "D0000S0EN00E0000", kp.getPrivate().getEncoded()), java.util.Base64.getEncoder().encodeToString(cert)};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /** Ed25519 (64 bytes) with a key block from {@link #generateEd25519SigningKey}; any other key is refused. */
    public byte[] signEd25519(String keyBlock, byte[] data) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), keyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals("S0") || u.header().charAt(7) != 'E') throw new SMException("not an Ed25519 signing key");
        try {
            java.security.PrivateKey k = java.security.KeyFactory.getInstance("Ed25519").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
            java.security.Signature sig = java.security.Signature.getInstance("Ed25519");
            sig.initSign(k);
            sig.update(data);
            return sig.sign();
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("not an Ed25519 signing key");
        }
    }

    /** A new RSA-3072 CA key ("S0" block, as signing keys) plus its self-signed CA certificate: the card scheme's root. */
    public String[] generateRsaCaKey(String commonName) throws SMException {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(3072);
            java.security.KeyPair kp = g.generateKeyPair();
            byte[] cert = SelfSigned.caCertificate(kp, commonName);
            return new String[] {Tr31.wrap(kbpk(), "D0000S0RN00E0000", kp.getPrivate().getEncoded()), java.util.Base64.getEncoder().encodeToString(cert)};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    private java.security.PrivateKey signingKey(Tr31.Unwrapped u) throws java.security.GeneralSecurityException {
        return java.security.KeyFactory.getInstance("RSA").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
    }

    private Tr31.Unwrapped unwrapSigning(String rsaKeyBlock) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), rsaKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals("S0")) throw new SMException("not a signing key");
        return u;
    }

    /**
     * RSASSA-PKCS1-v1_5 over a SHA-256 digest computed by the caller (sha256WithRSAEncryption, as X.509 certificates are
     * signed): the scheme CA signs a certificate's to-be-signed part, hashed by the CA software.
     */
    public byte[] signDigestRs256(String rsaKeyBlock, byte[] digest) throws SMException {
        if (digest.length != 32) throw new SMException("SHA-256 digest must be 32 bytes");
        Tr31.Unwrapped u = unwrapSigning(rsaKeyBlock);
        try {
            byte[] prefix = {0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20};
            byte[] info = java.util.Arrays.copyOf(prefix, prefix.length + 32);
            System.arraycopy(digest, 0, info, prefix.length, 32);
            java.security.Signature sig = java.security.Signature.getInstance("NONEwithRSA");
            sig.initSign(signingKey(u));
            sig.update(info);
            return sig.sign();
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** A PKCS#10 certificate request for a signing key in the module (its public key from the key's certificate). */
    public byte[] csr(String rsaKeyBlock, String certB64, String cn) throws SMException {
        Tr31.Unwrapped u = unwrapSigning(rsaKeyBlock);
        try {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(certB64)));
            return SelfSigned.csr(signingKey(u), c.getPublicKey(), cn);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** A new RSA-2048 encryption key as a TR-31 D block ("D1", PKCS#8 inside) plus its public key (X.509 SubjectPublicKeyInfo, base64). */
    public String[] generateRsaEncryptionKey() throws SMException {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            java.security.KeyPair kp = g.generateKeyPair();
            return new String[] {Tr31.wrap(kbpk(), "D0000D1RN00E0000", kp.getPrivate().getEncoded()),
                    java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /** RSA-OAEP with SHA-256 (JWE RSA-OAEP-256 key unwrap) with an encryption key block ("D1"). */
    public byte[] rsaOaepDecrypt(String rsaKeyBlock, byte[] data) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), rsaKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals("D1")) throw new SMException("not an encryption key");
        try {
            java.security.PrivateKey k = java.security.KeyFactory.getInstance("RSA").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, k, new javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1",
                    java.security.spec.MGF1ParameterSpec.SHA256, javax.crypto.spec.PSource.PSpecified.DEFAULT));
            return c.doFinal(data);
        } catch (javax.crypto.BadPaddingException | javax.crypto.IllegalBlockSizeException e) {   // one answer for every way it can be wrong
            throw new NotForThisKey();
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("RSA-OAEP decryption failed");
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** RSASSA-PSS with SHA-256 (JWS PS256) with a signing key block; the key exists in clear only inside this call. */
    public byte[] signPs256(String rsaKeyBlock, byte[] data) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), rsaKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!u.header().substring(5, 7).equals("S0")) throw new SMException("not a signing key");
        try {
            java.security.PrivateKey k = java.security.KeyFactory.getInstance("RSA").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
            java.security.Signature sig = java.security.Signature.getInstance("RSASSA-PSS");
            sig.setParameter(new java.security.spec.PSSParameterSpec("SHA-256", "MGF1", java.security.spec.MGF1ParameterSpec.SHA256, 32, 1));
            sig.initSign(k);
            sig.update(data);
            return sig.sign();
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** HMAC-SHA-256 with a MAC key block ("M7"): card references and passcode hashes for the ACS. */
    public byte[] hmacSha256(String macKeyBlock, byte[] data) throws SMException {
        byte[] k = aes(macKeyBlock, "M7");
        try {
            javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
            m.init(new javax.crypto.spec.SecretKeySpec(k, "HmacSHA256"));
            return m.doFinal(data);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        } finally {
            java.util.Arrays.fill(k, (byte) 0);
        }
    }

    /** AES-256-GCM with a data key block ("D0"): the card vault's PAN encryption. Output: 12-byte IV || ciphertext || tag. */
    public byte[] aesGcm(String dataKeyBlock, boolean encrypt, byte[] data, byte[] aad) throws SMException {
        byte[] k = aes(dataKeyBlock, "D0");
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            if (encrypt) {
                byte[] iv = new byte[12];
                new java.security.SecureRandom().nextBytes(iv);
                c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(k, "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv));
                if (aad != null) c.updateAAD(aad);
                byte[] ct = c.doFinal(data);
                byte[] out = java.util.Arrays.copyOf(iv, 12 + ct.length);
                System.arraycopy(ct, 0, out, 12, ct.length);
                return out;
            }
            if (data.length < 28) throw new SMException("ciphertext too short");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(k, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, java.util.Arrays.copyOf(data, 12)));
            if (aad != null) c.updateAAD(aad);
            return c.doFinal(data, 12, data.length - 12);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("data decryption failed");
        } finally {
            java.util.Arrays.fill(k, (byte) 0);
        }
    }

    // ---- issuer RSA key and card personalisation (DIFME-PERSO/1, PersoFile) ----------------------------------------

    /**
     * A new EMV issuer RSA key (exponent 65537, {@code bits} 1024-1984, a multiple of 8) as a TR-31 D block ("S0", PKCS#8
     * inside) under the KBPK, plus its public key (X.509 SubjectPublicKeyInfo, base64) to send to the scheme CA for
     * the issuer public key certificate. The private key never leaves the module in clear.
     */
    public String[] generateIssuerRsaKey(int bits) throws SMException {
        if (bits < 1024 || bits > 1984 || bits % 8 != 0) throw new IllegalArgumentException("issuer key: 1024-1984 bits, a multiple of 8");
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(new java.security.spec.RSAKeyGenParameterSpec(bits, java.security.spec.RSAKeyGenParameterSpec.F4));
            java.security.KeyPair kp = g.generateKeyPair();
            return new String[] {Tr31.wrap(kbpk(), "D0000S0RN00E0000", kp.getPrivate().getEncoded()),
                    java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())};
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        }
    }

    /** The clear 16-byte (two-key) TDES value of a DES key under the LMK, for wrapping under a transport key. */
    private byte[] clear16(SecureDESKey k) throws SMException {
        byte[] b = decryptFromLMK(k).getEncoded();
        return java.util.Arrays.copyOf(b, 16);
    }

    /**
     * One card's DIFME-PERSO/1 record ({@link PersoFile}): ICC master keys (option A) from the issuer master keys and
     * an ICC RSA key pair, all under the bureau transport key {@code kek} (a ZMK) as TR-31 B blocks; the ICC
     * certificate signed with the issuer key block; the iCVV. Clear keys exist only inside this call.
     */
    /**
     * The scheme's EMV CA certifies an issuer public key (EMV Book 2 format 02, the certificate the terminal recovers with
     * the CA key it holds). Both keys are RSA signing keys in this module; the private keys are cleared after use.
     */
    public EmvPerso.Certificate emvIssuerCertificate(String caKeyBlock, String issuerKeyBlock, String bin, byte[] expiryMmyy, byte[] serial)
            throws SMException {
        Tr31.Unwrapped ca, issuer;
        try {
            ca = Tr31.unwrap(kbpk(), caKeyBlock);
            issuer = Tr31.unwrap(kbpk(), issuerKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        try {
            if (!ca.header().substring(5, 8).equals("S0R") || !issuer.header().substring(5, 8).equals("S0R")) throw new SMException("not RSA signing keys");
            var kf = java.security.KeyFactory.getInstance("RSA");
            var caKey = (java.security.interfaces.RSAPrivateKey) kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(ca.key()));
            var ik = (java.security.interfaces.RSAPrivateCrtKey) kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(issuer.key()));
            var issuerPub = (java.security.interfaces.RSAPublicKey) kf.generatePublic(new java.security.spec.RSAPublicKeySpec(ik.getModulus(), ik.getPublicExponent()));
            if (issuerPub.getModulus().bitLength() > caKey.getModulus().bitLength()) throw new SMException("issuer key longer than the CA key");
            return EmvPerso.issuerCertificate(caKey, issuerPub, bin, expiryMmyy, serial);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(ca.key(), (byte) 0);
            java.util.Arrays.fill(issuer.key(), (byte) 0);
        }
    }

    /**
     * The scheme's EMV CA certifying an issuer public key it does not hold the private half of (ADR-031: the CA is in
     * the network's module, the issuer key in the issuer's); {@code issuerSpki} is the X.509 SubjectPublicKeyInfo.
     */
    public EmvPerso.Certificate emvIssuerCertificateFor(String caKeyBlock, byte[] issuerSpki, String bin, byte[] expiryMmyy, byte[] serial)
            throws SMException {
        Tr31.Unwrapped ca;
        try {
            ca = Tr31.unwrap(kbpk(), caKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        try {
            if (!ca.header().substring(5, 8).equals("S0R")) throw new SMException("not an RSA signing key");
            var kf = java.security.KeyFactory.getInstance("RSA");
            var caKey = (java.security.interfaces.RSAPrivateKey) kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(ca.key()));
            var issuerPub = (java.security.interfaces.RSAPublicKey) kf.generatePublic(new java.security.spec.X509EncodedKeySpec(issuerSpki));
            if (issuerPub.getModulus().bitLength() > caKey.getModulus().bitLength()) throw new SMException("issuer key longer than the CA key");
            return EmvPerso.issuerCertificate(caKey, issuerPub, bin, expiryMmyy, serial);
        } catch (java.security.GeneralSecurityException | ClassCastException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(ca.key(), (byte) 0);
        }
    }

    public PersoFile.Record persoRecord(int seq, String pan, String psn, String expiryYymm, String serviceCode, SecureDESKey imkAc,
            SecureDESKey imkSmi, SecureDESKey imkSmc, SecureDESKey cvk, String issuerKeyBlock, SecureDESKey kek, int iccBits, byte[] sad)
            throws SMException {
        if (!psn.matches("[0-9]{2}") || !expiryYymm.matches("[0-9]{4}") || !serviceCode.matches("[0-9]{3}")) throw new IllegalArgumentException("psn, expiry, service code");
        if (!kek.getKeyType().equals(TYPE_ZMK)) throw new SMException("transport key must be a ZMK");
        Tr31.Unwrapped issuer;
        try {
            issuer = Tr31.unwrap(kbpk(), issuerKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        if (!issuer.header().substring(5, 8).equals("S0R")) throw new SMException("not an RSA signing key");
        byte[] t = clear16(kek), ac = null, smi = null, smc = null;
        try {
            String panpsn = pan + psn;
            byte[] pp = ISOUtil.hex2byte(panpsn.substring(panpsn.length() - 16));
            ac = java.util.Arrays.copyOf(deriveICCMasterKey(decryptFromLMK(imkAc), pp).getEncoded(), 16);
            smi = java.util.Arrays.copyOf(deriveICCMasterKey(decryptFromLMK(imkSmi), pp).getEncoded(), 16);
            smc = java.util.Arrays.copyOf(deriveICCMasterKey(decryptFromLMK(imkSmc), pp).getEncoded(), 16);
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(new java.security.spec.RSAKeyGenParameterSpec(iccBits, java.security.spec.RSAKeyGenParameterSpec.F4));
            java.security.KeyPair icc = g.generateKeyPair();
            java.security.interfaces.RSAPrivateKey issuerKey = (java.security.interfaces.RSAPrivateKey) java.security.KeyFactory.getInstance("RSA")
                    .generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(issuer.key()));
            if (iccBits > issuerKey.getModulus().bitLength()) throw new IllegalArgumentException("ICC key longer than the issuer key");
            byte[] serial = new byte[3];
            new java.security.SecureRandom().nextBytes(serial);
            byte[] mmyy = ISOUtil.hex2byte(expiryYymm.substring(2) + expiryYymm.substring(0, 2));
            EmvPerso.Certificate cert = EmvPerso.iccCertificate(issuerKey, (java.security.interfaces.RSAPublicKey) icc.getPublic(), pan, mmyy, serial, sad);
            String icvv = calculateCVD(pan, cvk, null, expiryYymm, "999");
            return PersoFile.record("CARD", "SEQ", Integer.toString(seq), "PAN", pan, "PSN", psn, "EXP", expiryYymm, "SVC", serviceCode, "ICVV", icvv,
                    "MK_AC", Tr31.wrap(t, "B0000E0TN00N0000", ac), "MK_SMI", Tr31.wrap(t, "B0000E2TN00N0000", smi),
                    "MK_SMC", Tr31.wrap(t, "B0000E1TN00N0000", smc), "ICC_KEY", Tr31.wrap(t, "B0000S0RN00N0000", icc.getPrivate().getEncoded()),
                    "ICC_CERT", ISOUtil.hexString(cert.certificate()), "ICC_EXP", ISOUtil.hexString(cert.exponent()),
                    "ICC_REM", ISOUtil.hexString(cert.remainder()), "SAD", ISOUtil.hexString(sad),
                    "SSAD", ISOUtil.hexString(EmvPerso.signedStaticData(issuerKey, java.util.Arrays.copyOf(serial, 2), sad)));
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException(e);
        } finally {
            java.util.Arrays.fill(t, (byte) 0);
            java.util.Arrays.fill(issuer.key(), (byte) 0);
            for (byte[] k : new byte[][] {ac, smi, smc}) if (k != null) java.util.Arrays.fill(k, (byte) 0);
        }
    }


    // ---- Card side: a chip's secure element, for the card / terminal simulator (pos-sim's own module) ----
    // The card's keys arrive from the issuer's personalisation file under the bureau transport key (KEK) and are held
    // here under this module's LMK / KBPK; clear values exist only inside each call.

    /** A card's keys under this module: ICC master keys (LMK) and the ICC RSA key (TR-31 D block under the KBPK). */
    public record CardKeys(SecureDESKey ac, SecureDESKey smi, SecureDESKey smc, String icc) {}

    private static javax.crypto.spec.SecretKeySpec des(byte[] k16) {
        byte[] k = java.util.Arrays.copyOf(k16, 24);
        System.arraycopy(k16, 0, k, 16, 8);
        return new javax.crypto.spec.SecretKeySpec(k, "DESede");
    }

    private SecureDESKey importDes(byte[] kek, String block, String usage, String type) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kek, block);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        try {
            if (!u.header().substring(5, 7).equals(usage) || u.key().length != 16) throw new SMException("key block usage " + u.header().substring(5, 7) + ", need " + usage);
            return encryptToLMK(LENGTH_DES3_2KEY, type, des(u.key()));
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** Imports one card's keys from its DIFME-PERSO/1 record fields (TR-31 B blocks under the KEK, a ZMK here). */
    public CardKeys importCard(SecureDESKey kek, String mkAc, String mkSmi, String mkSmc, String iccKey) throws SMException {
        if (!kek.getKeyType().equals(TYPE_ZMK)) throw new SMException("transport key must be a ZMK");
        byte[] t = clear16(kek);
        Tr31.Unwrapped icc = null;
        try {
            SecureDESKey ac = importDes(t, mkAc, "E0", TYPE_MK_AC), smi = importDes(t, mkSmi, "E2", TYPE_MK_SMI), smc = importDes(t, mkSmc, "E1", TYPE_MK_SMC);
            icc = Tr31.unwrap(t, iccKey);
            if (!icc.header().substring(5, 8).equals("S0R")) throw new SMException("ICC key: not an RSA signing key");
            return new CardKeys(ac, smi, smc, Tr31.wrap(kbpk(), "D0000S0RN00E0000", icc.key()));
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(t, (byte) 0);
            if (icc != null) java.util.Arrays.fill(icc.key(), (byte) 0);
        }
    }

    private java.security.Key acSessionKey(org.jpos.security.SKDMethod skd, java.security.Key mk, byte[] atc, byte[] upn) throws SMException {
        return switch (skd) {
            case VSDC -> mk;
            case MCHIP -> deriveSK_MK(mk, atc, upn);
            case EMV_CSKD -> deriveSK_MK(mk, atc, new byte[4]);
            default -> throw new SMException("session key derivation " + skd);
        };
    }

    private java.security.Key smSessionKey(org.jpos.security.SKDMethod smSkd, java.security.Key mk, byte[] atc, byte[] arqc) throws SMException {
        return smSkd == org.jpos.security.SKDMethod.VSDC ? deriveSK_VISA(mk, atc) : deriveCommonSK_SM(mk, arqc);
    }

    /** GENERATE AC on the card: the cryptogram over the (already padded) transaction data. */
    public byte[] cardAc(org.jpos.security.SKDMethod skd, SecureDESKey mkAc, byte[] atc, byte[] upn, byte[] txnData) throws SMException {
        return calculateMACISO9797Alg3(acSessionKey(skd, decryptFromLMK(mkAc), atc, upn), txnData);
    }

    /** EXTERNAL AUTHENTICATE / second GENERATE AC on the card: is this the issuer's ARPC for the card's ARQC? */
    public boolean cardVerifyArpc(org.jpos.security.SKDMethod skd, org.jpos.security.ARPCMethod method, SecureDESKey mkAc, byte[] atc, byte[] upn,
            byte[] arqc, byte[] arcOrCsu, byte[] arpc) throws SMException {
        java.security.Key mk = decryptFromLMK(mkAc);
        java.security.Key sk = skd == org.jpos.security.SKDMethod.EMV_CSKD ? acSessionKey(skd, mk, atc, upn) : mk;
        return java.security.MessageDigest.isEqual(calculateARPC(sk, arqc, method, arcOrCsu, null), arpc);
    }

    /** The card checks an issuer script command's MAC (input: header || ATC || ARQC || data, as the issuer MACs it). */
    public boolean cardVerifyScriptMac(org.jpos.security.SKDMethod smSkd, SecureDESKey mkSmi, byte[] atc, byte[] arqc, byte[] macInput, byte[] mac)
            throws SMException {
        byte[] m = calculateMACISO9797Alg3(smSessionKey(smSkd, decryptFromLMK(mkSmi), atc, arqc), paddingISO9797Method2(macInput));
        return java.security.MessageDigest.isEqual(m, mac);
    }

    /**
     * PIN CHANGE on the card: deciphers the PIN data with the card's MK-SMC session key (Visa: 16 bytes, length prefix and
     * method 2 padding, the VIS PIN block; Mastercard: the EMV PIN block, ECB for M/Chip, CBC for CCD) and returns the
     * new reference PIN under this module's LMK; the card keeps only that.
     */
    public EncryptedPIN cardPinChange(org.jpos.security.SKDMethod smSkd, org.jpos.security.PaddingMethod pad, SecureDESKey mkSmc, SecureDESKey mkAc,
            String pan, byte[] atc, byte[] arqc, byte[] pinData) throws SMException {
        java.security.Key sk = smSessionKey(smSkd, decryptFromLMK(mkSmc), atc, arqc);
        byte[] clear = pad == org.jpos.security.PaddingMethod.CCD ? jceHandler.decryptDataCBC(pinData, sk, new byte[8]) : jceHandler.decryptData(pinData, sk);
        String pin;
        if (pad == org.jpos.security.PaddingMethod.VSDC) {
            if (clear.length != 16 || clear[0] != 8 || (clear[9] & 0xff) != 0x80) throw new SMException("PIN data format");
            String udka = ISOUtil.hexString(java.util.Arrays.copyOf(decryptFromLMK(mkAc).getEncoded(), 8));
            pin = calculatePIN(java.util.Arrays.copyOfRange(clear, 1, 9), FORMAT41, udka);
        } else {
            pin = calculatePIN(java.util.Arrays.copyOf(clear, 8), FORMAT34, pan.substring(pan.length() - 13, pan.length() - 1));
        }
        java.util.Arrays.fill(clear, (byte) 0);
        return encryptPIN(pin, pan, true);
    }

    /** DDA / CDA on the card: Signed Dynamic Application Data (tag 9F4B, format 05) with the ICC key. */
    public byte[] cardSignDynamic(String iccKeyBlock, byte[] iccDynamicData, byte[] terminalDynamicData) throws SMException {
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(kbpk(), iccKeyBlock);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        try {
            if (!u.header().substring(5, 8).equals("S0R")) throw new SMException("not an RSA signing key");
            var k = (java.security.interfaces.RSAPrivateKey) java.security.KeyFactory.getInstance("RSA").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(u.key()));
            return EmvPerso.signedDynamicData(k, iccDynamicData, terminalDynamicData);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    // ---- Key exchange: a key wrapped for another module's RSA encryption key (RSA-OAEP, SHA-256) ----

    private static byte[] oaep(int mode, java.security.Key k, byte[] data) throws java.security.GeneralSecurityException {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPPadding");
        c.init(mode, k, new javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1", java.security.spec.MGF1ParameterSpec.SHA256,
                javax.crypto.spec.PSource.PSpecified.DEFAULT));
        return c.doFinal(data);
    }

    /** A TDES key (e.g. the bureau KEK, a zone key) for the module whose RSA public key (X.509 SPKI) is given. */
    public byte[] exportDesKey(SecureDESKey k, byte[] recipientSpki) throws SMException {
        byte[] t = clear16(k);
        try {
            return oaep(javax.crypto.Cipher.ENCRYPT_MODE, java.security.KeyFactory.getInstance("RSA").generatePublic(new java.security.spec.X509EncodedKeySpec(recipientSpki)), t);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("recipient key: " + e.getMessage());
        } finally {
            java.util.Arrays.fill(t, (byte) 0);
        }
    }

    /** Imports a TDES key another module exported to this one's RSA encryption key ("D1"), under the LMK as {@code type}. */
    public SecureDESKey importDesKey(String rsaKeyBlock, byte[] wrapped, String type) throws SMException {
        byte[] t = rsaOaepDecrypt(rsaKeyBlock, wrapped);
        try {
            if (t.length != 16) throw new SMException("not a two-key TDES key");
            return encryptToLMK(LENGTH_DES3_2KEY, type, des(t));
        } finally {
            java.util.Arrays.fill(t, (byte) 0);
        }
    }

    // ---- Terminal (AES DUKPT, X9.24-3): Initial Key loading, PIN and data encryption; acquirer data decryption ----

    static final int USAGE_DATA_BOTH_WAYS = 0x3002;

    /** The acquirer's side of terminal key loading: the Initial Key for {@code ksn} from the BDK, for the terminal's RSA key. */
    public byte[] exportInitialKey(String bdkKeyBlock, byte[] ksn, byte[] terminalSpki) throws SMException {
        byte[] bdk = aes(bdkKeyBlock, "B0"), ik = null;
        try {
            ik = AesDukpt.initialKey(bdk, ksn);
            return oaep(javax.crypto.Cipher.ENCRYPT_MODE, java.security.KeyFactory.getInstance("RSA").generatePublic(new java.security.spec.X509EncodedKeySpec(terminalSpki)), ik);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("terminal key: " + e.getMessage());
        } finally {
            java.util.Arrays.fill(bdk, (byte) 0);
            if (ik != null) java.util.Arrays.fill(ik, (byte) 0);
        }
    }

    /** The terminal's side: the Initial Key, unwrapped with its RSA key, kept as a TR-31 "B1" block under the KBPK. */
    public String importInitialKey(String rsaKeyBlock, byte[] wrapped) throws SMException {
        byte[] ik = rsaOaepDecrypt(rsaKeyBlock, wrapped);
        try {
            if (ik.length != 16 && ik.length != 24 && ik.length != 32) throw new SMException("not an AES key");
            return Tr31.wrap(kbpk(), "D0000B1AN00E0000", ik);
        } finally {
            java.util.Arrays.fill(ik, (byte) 0);
        }
    }

    private byte[] terminalWorkingKey(String ikBlock, byte[] ksn, int usage) throws SMException {
        byte[] ik = aes(ikBlock, "B1"), tk = null;
        try {
            tk = AesDukpt.transactionKey(ik, ksn);
            return AesDukpt.workingKey(tk, ksn, usage);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        } finally {
            java.util.Arrays.fill(ik, (byte) 0);
            if (tk != null) java.util.Arrays.fill(tk, (byte) 0);
        }
    }

    /** PIN pad: the cardholder's PIN as an ISO 9564 format 4 block under the PIN key for this KSN. */
    public byte[] terminalPinBlock(String ikBlock, byte[] ksn, String pin, String pan) throws SMException {
        if (!pin.matches("[0-9]{4,12}")) throw new SMException("PIN: 4-12 digits");
        byte[] k = terminalWorkingKey(ikBlock, ksn, AesDukpt.USAGE_PIN_ENCRYPTION);
        try {
            return Iso4.encipher(k, pin, pan);
        } finally {
            java.util.Arrays.fill(k, (byte) 0);
        }
    }

    private static byte[] aesCbc(int mode, byte[] key, byte[] data) throws SMException {
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
            c.init(mode, new javax.crypto.spec.SecretKeySpec(key, "AES"), new javax.crypto.spec.IvParameterSpec(new byte[16]));
            return c.doFinal(data);
        } catch (java.security.GeneralSecurityException e) {
            throw new SMException("data: " + e.getMessage());
        }
    }

    /** P2PE at the terminal: card data (e.g. track 2) under the data key for this KSN, AES-CBC, ISO 9797 method 2 padding. */
    public byte[] terminalEncrypt(String ikBlock, byte[] ksn, byte[] data) throws SMException {
        byte[] k = terminalWorkingKey(ikBlock, ksn, USAGE_DATA_BOTH_WAYS);
        try {
            byte[] p = java.util.Arrays.copyOf(data, (data.length / 16 + 1) * 16);
            p[data.length] = (byte) 0x80;
            return aesCbc(javax.crypto.Cipher.ENCRYPT_MODE, k, p);
        } finally {
            java.util.Arrays.fill(k, (byte) 0);
        }
    }

    /** P2PE at the acquirer: the terminal's data deciphered with the data key derived from the BDK and KSN. */
    public byte[] acquirerDecrypt(String bdkKeyBlock, byte[] ksn, byte[] data) throws SMException {
        byte[] bdk = aes(bdkKeyBlock, "B0"), ik = null, tk = null, k = null;
        try {
            AesDukpt.checkKsn(ksn);
            ik = AesDukpt.initialKey(bdk, ksn);
            tk = AesDukpt.transactionKey(ik, ksn);
            k = AesDukpt.workingKey(tk, ksn, USAGE_DATA_BOTH_WAYS);
            byte[] p = aesCbc(javax.crypto.Cipher.DECRYPT_MODE, k, data);
            int n = p.length - 1;
            while (n >= 0 && p[n] == 0) n--;
            if (n < 0 || (p[n] & 0xff) != 0x80) throw new SMException("data: padding");
            return java.util.Arrays.copyOf(p, n);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        } finally {
            for (byte[] b : new byte[][] {bdk, ik, tk, k}) if (b != null) java.util.Arrays.fill(b, (byte) 0);
        }
    }

    // ---- LMK / KBPK rotation (jPOS's software module declares translateKeyFromOldLMK but does not implement it) ----

    private DifmeSecurityModule oldLmk; // the previous LMK, loaded only for a rotation drill
    private byte[] oldKbpk;

    /** Loads the previous LMK (file, jPOS format) and KBPK for {@link #translateKeyFromOldLMK} / {@link #translateFromOldKbpk}. */
    public void setOldKeys(java.nio.file.Path oldLmkFile, byte[] oldKbpk) throws SMException {
        try {
            DifmeSecurityModule m = new DifmeSecurityModule();
            java.util.Properties p = new java.util.Properties();
            p.setProperty("lmk", oldLmkFile.toString());
            p.setProperty("rebuildlmk", "false");
            p.setProperty("provider", "org.bouncycastle.jce.provider.BouncyCastleProvider");
            m.setConfiguration(new org.jpos.core.SimpleConfiguration(p));
            this.oldLmk = m;
        } catch (org.jpos.core.ConfigurationException e) {
            throw new SMException(e);
        }
        if (oldKbpk != null) {
            if (oldKbpk.length != 32) throw new IllegalArgumentException("old KBPK: 32 bytes");
            this.oldKbpk = oldKbpk.clone();
        }
    }

    /** A key under the old LMK, re-encrypted under the current one (same type, length and check value). */
    @Override
    protected SecureDESKey translateKeyFromOldLMKImpl(SecureDESKey kd) throws SMException {
        if (oldLmk == null) throw new SMException("no old LMK loaded");
        Key clear = oldLmk.decryptFromLMK(kd);
        return encryptToLMK(kd.getKeyLength(), kd.getKeyType(), clear);
    }

    /** Forgets the old LMK and KBPK after a rotation; translations fail from then on. */
    @Override
    protected void eraseOldLMKImpl() {
        oldLmk = null;
        if (oldKbpk != null) java.util.Arrays.fill(oldKbpk, (byte) 0);
        oldKbpk = null;
    }

    /** A TR-31 key block under the old KBPK, re-wrapped under the current one with the same header. */
    public String translateFromOldKbpk(String block) throws SMException {
        if (oldKbpk == null) throw new SMException("no old KBPK loaded");
        Tr31.Unwrapped u;
        try {
            u = Tr31.unwrap(oldKbpk, block);
        } catch (IllegalArgumentException e) {
            throw new SMException(e.getMessage());
        }
        try {
            return Tr31.wrap(kbpk(), "D0000" + u.header().substring(5), u.key());
        } finally {
            java.util.Arrays.fill(u.key(), (byte) 0);
        }
    }

    /** The KBPK in a form for the key release store (bootstrap only, inside the TEE). */
    byte[] kbpkForRelease() throws SMException { return kbpk().clone(); }
}
