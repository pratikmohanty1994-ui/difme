package dev.difme.core.cmd.device;

import dev.difme.grpc.payments.v1.SubmitPaymentRequest;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;

/**
 * What a phone signs when its owner pays (edge/core tee.rs, sign_intent): a COSE_Sign1 (RFC 9052, ES256) over canonical
 * CBOR. The bytes are rebuilt here from the payment that is about to be made, never read from the caller, so the
 * signature can't be about anything else. Both sides are held to edge/core/tests/vectors/payment-intent.json.
 */
public final class SignedIntent {
    private static final String CONTENT_TYPE = "application/vnd.difme.payment-intent+cbor";

    private SignedIntent() {}

    /** Whether {@code r} carries the signature of the holder of {@code sec1} (P-256, uncompressed) over this very payment. */
    public static boolean verify(byte[] sec1, SubmitPaymentRequest r) {
        byte[] signature = r.getIntentSignature().toByteArray();
        if (signature.length != 64) return false;
        try {
            Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
            s.initVerify(key(sec1));
            s.update(signed(r));
            return s.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** RFC 9052 section 4.4: ["Signature1", protected header, no external data, payload]. */
    static byte[] signed(SubmitPaymentRequest r) {
        Cbor header = new Cbor().head(5, 2).integer(1).integer(-7).integer(3).text(CONTENT_TYPE);
        Cbor payload = new Cbor().head(5, 7).integer(1).text(r.getIdempotencyKey()).integer(2).text(r.getDebitAccountId())
                .integer(3).text(r.getDeviceId()).integer(4).text(r.getCreditAccountId())
                .integer(5).integer(r.getAmount().getAmountMinor()).integer(6).text(r.getAmount().getCurrency())
                .integer(7).integer(r.getClientTimestampMs());
        return new Cbor().head(4, 4).text("Signature1").bytes(header.done()).bytes(new byte[0]).bytes(payload.done()).done();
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
