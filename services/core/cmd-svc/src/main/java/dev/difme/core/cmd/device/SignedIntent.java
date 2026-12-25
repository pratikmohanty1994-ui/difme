package dev.difme.core.cmd.device;

import dev.difme.grpc.payments.v1.RehydrateRequest;
import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;

/**
 * What a phone signs when its owner pays, and when it asks for what it missed (edge/core tee.rs): a COSE_Sign1 (RFC 9052,
 * ES256) over canonical CBOR. The bytes are rebuilt here from the payment that is about to be made or the request being
 * answered, never read from the caller, so the signature can't be about anything else. Both sides are held to the
 * vectors in edge/core/tests/vectors.
 */
public final class SignedIntent {

    private SignedIntent() {}

    /** Whether {@code r} carries the signature of the holder of {@code sec1} (P-256, uncompressed) over this very payment. */
    public static boolean verify(byte[] sec1, SubmitPaymentRequest r) {
        return verify(sec1, signed(r), r.getIntentSignature().toByteArray());
    }

    /** Whether the holder of {@code sec1} asks for this account's missed events, from this position, with these wallet changes. */
    public static boolean verify(byte[] sec1, RehydrateRequest r) {
        return verify(sec1, signed(r), r.getSignature().toByteArray());
    }

    /** Whether the holder of {@code sec1}, phone {@code by}, says yes or no to linking this very phone and key (ADR-016). */
    public static boolean verify(byte[] sec1, java.util.UUID account, String by, java.util.UUID request, String device, byte[] key, boolean approve, byte[] signature) {
        return verify(sec1, signed(account, by, request, device, key, approve), signature);
    }

    private static byte[] signed(java.util.UUID account, String by, java.util.UUID request, String device, byte[] key, boolean approve) {
        Cbor payload = new Cbor().head(5, 6).integer(1).text(account.toString()).integer(2).text(by).integer(3).text(request.toString())
                .integer(4).text(device).integer(5).bytes(key).integer(6).integer(approve ? 1 : 0);
        return sign1("application/vnd.difme.phone-link+cbor", payload);
    }

    /** What a phone does; for the tests. */
    static byte[] signed(java.security.PrivateKey own, java.util.UUID account, String by, java.util.UUID request, String device, byte[] key, boolean approve) {
        try {
            Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
            s.initSign(own);
            s.update(signed(account, by, request, device, key, approve));
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean verify(byte[] sec1, byte[] signed, byte[] signature) {
        if (signature.length != 64) return false;
        try {
            Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
            s.initVerify(key(sec1));
            s.update(signed);
            return s.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static byte[] signed(SubmitPaymentRequest r) {
        Cbor payload = new Cbor().head(5, 7).integer(1).text(r.getIdempotencyKey()).integer(2).text(r.getDebitAccountId())
                .integer(3).text(r.getDeviceId()).integer(4).text(r.getCreditAccountId())
                .integer(5).integer(r.getAmount().getAmountMinor()).integer(6).text(r.getAmount().getCurrency())
                .integer(7).integer(r.getClientTimestampMs());
        return sign1("application/vnd.difme.payment-intent+cbor", payload);
    }

    private static byte[] signed(RehydrateRequest r) {
        Cbor payload = new Cbor().head(5, 6).integer(1).text(r.getClientId()).integer(2).text(r.getDeviceId())
                .integer(3).integer(r.getClientTimestampMs()).integer(4).integer(r.getPosition())
                .integer(5).bytes(sha256(r.getAutomergeChanges().toByteArray())).integer(6).bytes(sha256(r.getWalletHeads().toByteArray()));
        return sign1("application/vnd.difme.catch-up+cbor", payload);
    }

    /** RFC 9052 section 4.4: ["Signature1", protected header, no external data, payload]. */
    private static byte[] sign1(String contentType, Cbor payload) {
        Cbor header = new Cbor().head(5, 2).integer(1).integer(-7).integer(3).text(contentType);
        return new Cbor().head(4, 4).text("Signature1").bytes(header.done()).bytes(new byte[0]).bytes(payload.done()).done();
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has it
        }
    }

    /** Whether these bytes are a point on P-256, uncompressed. */
    public static boolean isKey(byte[] sec1) {
        try {
            Signature.getInstance("SHA256withECDSAinP1363Format").initVerify(key(sec1));
            return true;
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static PublicKey key(byte[] sec1) throws GeneralSecurityException {
        if (sec1.length != 65 || sec1[0] != 4) throw new GeneralSecurityException("not an uncompressed P-256 key");
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        ECPoint point = new ECPoint(new BigInteger(1, Arrays.copyOfRange(sec1, 1, 33)), new BigInteger(1, Arrays.copyOfRange(sec1, 33, 65)));
        ECParameterSpec curve = p.getParameterSpec(ECParameterSpec.class);
        // y² = x³ + ax + b: the JDK takes any pair of numbers here
        BigInteger q = ((ECFieldFp) curve.getCurve().getField()).getP(), x = point.getAffineX(), y = point.getAffineY();
        BigInteger right = x.pow(3).add(curve.getCurve().getA().multiply(x)).add(curve.getCurve().getB()).mod(q);
        if (x.compareTo(q) >= 0 || y.compareTo(q) >= 0 || !y.pow(2).mod(q).equals(right)) throw new GeneralSecurityException("not a point on P-256");
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, curve));
    }

    /** The few CBOR items above, in their shortest form (RFC 8949 section 4.2.1). */
    private static final class Cbor {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Cbor head(int major, long n) {
            int size = n < 24 ? 0 : n <= 0xff ? 1 : n <= 0xffff ? 2 : n <= 0xffff_ffffL ? 4 : 8;
            out.write(major << 5 | (size == 0 ? (int) n : 24 + Integer.numberOfTrailingZeros(size)));
            for (int i = size - 1; i >= 0; i--) out.write((int) (n >>> (8 * i)));
            return this;
        }

        Cbor integer(long v) { return v >= 0 ? head(0, v) : head(1, -1 - v); }

        Cbor text(String s) { return string(3, s.getBytes(StandardCharsets.UTF_8)); }

        Cbor bytes(byte[] b) { return string(2, b); }

        private Cbor string(int major, byte[] b) {
            head(major, b.length).out.writeBytes(b);
            return this;
        }

        byte[] done() { return out.toByteArray(); }
    }
}
