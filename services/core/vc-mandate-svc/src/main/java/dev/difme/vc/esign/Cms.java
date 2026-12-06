package dev.difme.vc.esign;

import dev.difme.vc.jose.Signer;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * A detached CMS SignedData (RFC 5652) over a document hash, as the eSign response's {@code DocSignature} carries it
 * when the request asks for {@code responseSigType="pkcs7"} (CCA eSign API 3.3 §3.3.1.1: only the signer certificate,
 * no revocation information). Signed attributes: contentType (id-data), messageDigest (the InputHash), signingTime. The
 * signature is ECDSA P-256 with SHA-256, made by a {@link Signer} (the security module), so no key is held here.
 */
public final class Cms {
    private Cms() {}

    static final String ID_DATA = "1.2.840.113549.1.7.1", ID_SIGNED_DATA = "1.2.840.113549.1.7.2";
    static final String CONTENT_TYPE = "1.2.840.113549.1.9.3", MESSAGE_DIGEST = "1.2.840.113549.1.9.4", SIGNING_TIME = "1.2.840.113549.1.9.5";
    static final String SHA256 = "2.16.840.1.101.3.4.2.1", ECDSA_SHA256 = "1.2.840.10045.4.3.2";
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);

    /** Signs {@code messageDigest} (the SHA-256 of the document) with an ES256 {@code signer} whose certificate is {@code certDer}. */
    public static byte[] signDetached(byte[] messageDigest, Signer signer, byte[] certDer, long signingTime) {
        if (!"ES256".equals(signer.alg())) throw new IllegalArgumentException("CMS: an ES256 signer is required");
        if (messageDigest.length != 32) throw new IllegalArgumentException("CMS: a SHA-256 digest is required");
        X509Certificate cert = cert(certDer);
        byte[][] attrs = {
                Der.seq(Der.oid(CONTENT_TYPE), Der.setOf(Der.oid(ID_DATA))),
                Der.seq(Der.oid(MESSAGE_DIGEST), Der.setOf(Der.octets(messageDigest))),
                Der.seq(Der.oid(SIGNING_TIME), Der.setOf(Der.tlv(Der.UTC_TIME, UTC.format(Instant.ofEpochSecond(signingTime)).getBytes(StandardCharsets.US_ASCII))))};
        byte[] signedAttrs = Der.setOf(attrs); // what is signed: the SET OF with its universal tag (RFC 5652 §5.4)
        byte[] sig = Der.ecdsaDer(signer.sign(signedAttrs));
        byte[] sha256 = Der.seq(Der.oid(SHA256));
        byte[] sid = Der.seq(cert.getIssuerX500Principal().getEncoded(), Der.integer(cert.getSerialNumber()));
        byte[] implicitAttrs = signedAttrs.clone();
        implicitAttrs[0] = (byte) 0xA0; // [0] IMPLICIT
        byte[] signerInfo = Der.seq(Der.integer(java.math.BigInteger.ONE), sid, sha256, implicitAttrs, Der.seq(Der.oid(ECDSA_SHA256)), Der.octets(sig));
        byte[] signedData = Der.seq(Der.integer(java.math.BigInteger.ONE), Der.setOf(sha256), Der.seq(Der.oid(ID_DATA)),
                Der.ctx(0, certDer), Der.setOf(signerInfo));
        return Der.seq(Der.oid(ID_SIGNED_DATA), Der.ctx(0, signedData));
    }

    /** What a verified signature says: the signer's certificate and its signing time (epoch seconds, or -1). */
    public record Verified(X509Certificate signer, long signingTime) {}

    /**
     * Verifies a detached SignedData over {@code expectedDigest}: one signer, SHA-256, the messageDigest attribute equal
     * to the expected digest, and the signature valid under the certificate the SignedData carries for that signer.
     * Whether that certificate is trusted is the caller's decision.
     */
    public static Verified verifyDetached(byte[] cms, byte[] expectedDigest) {
        try {
            Der.Node ci = Der.parse(cms);
            if (!ID_SIGNED_DATA.equals(Der.oidText(ci.child(0)))) throw new IllegalArgumentException("CMS: not SignedData");
            Der.Node sd = ci.child(1).child(0);
            List<Der.Node> parts = sd.children();
            Der.Node encap = parts.get(2);
            if (!ID_DATA.equals(Der.oidText(encap.child(0))) || encap.children().size() != 1) throw new IllegalArgumentException("CMS: not detached id-data");
            Der.Node certs = null, infos = parts.get(parts.size() - 1);
            for (Der.Node n : parts) if (n.tag() == 0xA0) certs = n;
            if (certs == null) throw new IllegalArgumentException("CMS: no signer certificate");
            List<Der.Node> si = infos.children();
            if (si.size() != 1) throw new IllegalArgumentException("CMS: exactly one signer is expected");
            Der.Node info = si.get(0);
            List<Der.Node> f = info.children();
            if (!SHA256.equals(Der.oidText(f.get(2).child(0)))) throw new IllegalArgumentException("CMS: digest algorithm is not SHA-256");
            Der.Node attrs = f.get(3);
            if (attrs.tag() != 0xA0) throw new IllegalArgumentException("CMS: signed attributes required");
            if (!ECDSA_SHA256.equals(Der.oidText(f.get(4).child(0)))) throw new IllegalArgumentException("CMS: signature algorithm is not ecdsa-with-SHA256");
            byte[] sig = f.get(5).value();
            Der.Node sid = f.get(1);
            X509Certificate signer = null;
            for (Der.Node c : certs.children()) {
                X509Certificate x = cert(c.encoded());
                if (java.util.Arrays.equals(x.getIssuerX500Principal().getEncoded(), sid.child(0).encoded())
                        && x.getSerialNumber().equals(new java.math.BigInteger(sid.child(1).value()))) signer = x;
            }
            if (signer == null) throw new IllegalArgumentException("CMS: the signer's certificate is missing");
            byte[] md = null, ct = null;
            long time = -1;
            for (Der.Node a : attrs.children()) {
                String type = Der.oidText(a.child(0));
                Der.Node v = a.child(1).child(0);
                switch (type) {
                    case MESSAGE_DIGEST -> md = v.value();
                    case CONTENT_TYPE -> ct = v.encoded();
                    case SIGNING_TIME -> time = UTC.parse(new String(v.value(), StandardCharsets.US_ASCII), Instant::from).getEpochSecond();
                    default -> { }
                }
            }
            if (ct == null || !java.util.Arrays.equals(ct, Der.oid(ID_DATA))) throw new IllegalArgumentException("CMS: contentType attribute is not id-data");
            if (md == null || !MessageDigest.isEqual(md, expectedDigest)) throw new IllegalArgumentException("CMS: messageDigest differs from the document hash");
            byte[] signed = attrs.encoded();
            signed[0] = (byte) Der.SET;
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(signer.getPublicKey());
            s.update(signed);
            if (!s.verify(sig)) throw new IllegalArgumentException("CMS: signature does not verify");
            return new Verified(signer, time);
        } catch (java.security.GeneralSecurityException | IndexOutOfBoundsException | java.time.DateTimeException e) {
            throw new IllegalArgumentException("CMS: " + e.getMessage(), e);
        }
    }

    static X509Certificate cert(byte[] der) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
        } catch (java.security.cert.CertificateException e) {
            throw new IllegalArgumentException("unreadable certificate", e);
        }
    }
}
