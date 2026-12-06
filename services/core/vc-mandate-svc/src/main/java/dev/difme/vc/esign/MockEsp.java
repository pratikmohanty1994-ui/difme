package dev.difme.vc.esign;

import dev.difme.vc.jose.Signer;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.w3c.dom.Element;

/**
 * A mock ESP (no licence, no CA, marked {@code esp: "mock"} everywhere). It checks a request the way the CCA eSign API
 * 3.3 lays out (version, ASP signature and id, timestamp window of 30 minutes, wait period, 1–5 documents, SHA256,
 * response signature type) and answers with the published error codes. Signing is simulated in two places, both
 * labelled: the signer's authentication at the ESP (the human already confirmed on the edge trusted surface, which is
 * what DIFME gates on) completes at once, and the "user certificate" is the mock ESP's own self-signed certificate
 * from the security module rather than a per-signer certificate from a licensed CA. The PKCS#7 is a real CMS
 * SignedData over the InputHash, signed in the security module.
 */
public final class MockEsp implements EspPort {
    public static final String VER = "3.3";
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

    private final Signer signer;
    private final Supplier<byte[]> cert;
    private final Supplier<PublicKey> key;
    private final Supplier<PublicKey> aspKey;
    private final String aspId;
    private final LongSupplier now;
    private final Map<String, Pending> txns = new ConcurrentHashMap<>();

    record Pending(String resCode, long at, int maxWaitMinutes, List<String[]> docs) {} // docs: {id, hashHex}

    public MockEsp(Signer signer, Supplier<byte[]> cert, Supplier<PublicKey> key, Supplier<PublicKey> aspKey, String aspId, LongSupplier nowSeconds) {
        this.signer = signer;
        this.cert = cert;
        this.key = key;
        this.aspKey = aspKey;
        this.aspId = aspId;
        this.now = nowSeconds;
    }

    @Override public String name() { return "mock"; }
    @Override public PublicKey responseKey() { return key.get(); }

    @Override
    public boolean issues(X509Certificate signer) {
        return java.util.Arrays.equals(signerCert(), encoded(signer));
    }

    private byte[] signerCert() { return cert.get(); }

    @Override
    public String submit(String xml) {
        Element r;
        try {
            r = Xml.parse(xml).getDocumentElement();
        } catch (IllegalArgumentException e) {
            return fail("", "101");
        }
        String txn = r.getAttribute("txn");
        if (!"Esign".equals(r.getLocalName())) return fail(txn, "101");
        try {
            Xml.verify(xml, aspKey.get());
        } catch (IllegalArgumentException e) {
            return fail(txn, "104");
        }
        if (!VER.equals(r.getAttribute("ver"))) return fail(txn, "103");
        if (txn.isBlank() || txn.length() > 50) return fail(txn, "105");
        if (!aspId.equals(r.getAttribute("aspId"))) return fail(txn, "106");
        if (!fresh(r.getAttribute("ts"))) return fail(txn, "110");
        int wait;
        try {
            wait = Integer.parseInt(r.getAttribute("maxWaitPeriod"));
        } catch (NumberFormatException e) {
            wait = -1;
        }
        if (wait < 1 || wait > 1440) return fail(txn, "111");
        if (r.getAttribute("responseUrl").isBlank()) return fail(txn, "101");
        if (!"ECDSA".equals(r.getAttribute("signingAlgorithm"))) return fail(txn, "199"); // the mock signs with ECDSA only
        if (!r.getAttribute("signerid").isEmpty()) return fail(txn, "102"); // the mock has no signer accounts
        Element docs = Xml.child(r, "Docs");
        List<Element> hashes = docs == null ? List.of() : Xml.children(docs, "InputHash");
        if (hashes.isEmpty()) return fail(txn, "108");
        if (hashes.size() > 5) return fail(txn, "109");
        List<String[]> list = new ArrayList<>();
        int n = 0;
        for (Element h : hashes) {
            String id = h.getAttribute("id");
            if (!id.equals(Integer.toString(++n))) return fail(txn, "101");
            if (!"SHA256".equals(h.getAttribute("hashAlgorithm"))) return fail(txn, "205");
            String hex = h.getTextContent().trim();
            if (!hex.matches("[0-9a-fA-F]{64}")) return fail(txn, "201");
            String info = h.getAttribute("docInfo");
            if (info.isBlank() || info.length() > 50) return fail(txn, "204");
            if (!h.getAttribute("docUrl").matches("https?://\\S+")) return fail(txn, "203");
            if (!"pkcs7".equalsIgnoreCase(h.getAttribute("responseSigType"))) return fail(txn, "202"); // raw / pkcs7pdf / pkcs7complete not offered
            list.add(new String[] {id, hex.toLowerCase(java.util.Locale.ROOT)});
        }
        String resCode = java.util.UUID.randomUUID().toString();
        if (txns.putIfAbsent(txn, new Pending(resCode, now.getAsLong(), wait, list)) != null) return fail(txn, "112");
        return Xml.sign(resp(txn, "2", resCode, ""), signer, signerCert());
    }

    @Override
    public String status(String xml) {
        Element r;
        try {
            r = Xml.parse(xml).getDocumentElement();
        } catch (IllegalArgumentException e) {
            return fail("", "301");
        }
        String txn = r.getAttribute("txn");
        if (!"EsignStatus".equals(r.getLocalName())) return fail(txn, "301");
        try {
            Xml.verify(xml, aspKey.get());
        } catch (IllegalArgumentException e) {
            return fail(txn, "104");
        }
        if (!VER.equals(r.getAttribute("ver"))) return fail(txn, "303");
        if (!aspId.equals(r.getAttribute("aspId"))) return fail(txn, "106");
        Pending p = txns.get(txn);
        if (p == null) return fail(txn, "302");
        long t = now.getAsLong();
        if (t > p.at() + p.maxWaitMinutes() * 60L) return Xml.sign(resp(txn, "0", p.resCode(), "113"), signer, signerCert());
        // Simulated: the signer's authentication at the ESP. DIFME's gate is the trusted-surface event checked before submit.
        Xml.El sigs = new Xml.El("Signatures");
        for (String[] d : p.docs()) {
            byte[] cms = Cms.signDetached(HexFormat.of().parseHex(d[1]), signer, signerCert(), t);
            sigs.add(new Xml.El("DocSignature").attr("id", d[0]).attr("sigHashAlgorithm", "SHA256").attr("error", "")
                    .text(java.util.Base64.getEncoder().encodeToString(cms)));
        }
        Xml.El resp = resp(txn, "1", p.resCode(), "")
                .add(new Xml.El("UserX509Certificate").text(java.util.Base64.getEncoder().encodeToString(signerCert())))
                .add(sigs);
        return Xml.sign(resp, signer, signerCert());
    }

    private String fail(String txn, String code) {
        return Xml.sign(resp(txn, "0", "", code), signer, signerCert());
    }

    private Xml.El resp(String txn, String status, String resCode, String error) {
        return new Xml.El("EsignResp").attr("ver", VER).attr("status", status).attr("ts", ts(now.getAsLong()))
                .attr("txn", txn).attr("resCode", resCode).attr("error", error);
    }

    static String ts(long epoch) {
        return LocalDateTime.ofEpochSecond(epoch, 0, IST).format(TS);
    }

    private boolean fresh(String ts) {
        try {
            long t = LocalDateTime.parse(ts, TS).toEpochSecond(IST);
            return Math.abs(t - now.getAsLong()) <= 30 * 60;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    static byte[] encoded(X509Certificate c) {
        try {
            return c.getEncoded();
        } catch (java.security.cert.CertificateEncodingException e) {
            return new byte[0];
        }
    }
}
