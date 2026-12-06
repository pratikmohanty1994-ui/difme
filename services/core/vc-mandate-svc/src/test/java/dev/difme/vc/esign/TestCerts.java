package dev.difme.vc.esign;

import dev.difme.vc.TestKeys;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/** Test-only: a self-signed ECDSA certificate for a test key (the security module issues these in deployment). */
final class TestCerts {
    private TestCerts() {}

    static byte[] selfSigned(TestKeys.Key k, String cn) {
        byte[] alg = Der.seq(Der.oid(Cms.ECDSA_SHA256));
        byte[] name = Der.seq(Der.setOf(Der.seq(Der.oid("2.5.4.3"), Der.tlv(0x0C, cn.getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = Der.seq(Der.tlv(Der.UTC_TIME, "260101000000Z".getBytes(StandardCharsets.US_ASCII)),
                Der.tlv(Der.UTC_TIME, "361231000000Z".getBytes(StandardCharsets.US_ASCII)));
        byte[] tbs = Der.seq(Der.ctx(0, Der.integer(BigInteger.TWO)), Der.integer(BigInteger.valueOf(Math.abs(cn.hashCode()) + 1L)), alg, name, validity, name,
                k.pair().getPublic().getEncoded());
        byte[] sig = Der.ecdsaDer(k.signer().sign(tbs));
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        return Der.seq(tbs, alg, Der.tlv(0x03, bits));
    }
}
