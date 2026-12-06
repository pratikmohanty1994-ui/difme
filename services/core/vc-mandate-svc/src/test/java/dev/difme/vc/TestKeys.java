package dev.difme.vc;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;

/** Test-only keys: holders and agents sign on their own devices (ES256); the issuer's PS256 stands in for the security module. */
public final class TestKeys {
    private TestKeys() {}

    public record Key(KeyPair pair, Signer signer) {
        public ObjectNode jwk() { return Jwk.fromKey(pair.getPublic()); }
    }

    public static Key es256() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            return new Key(kp, new Signer() {
                public String alg() { return "ES256"; }
                public String kid() { return null; }
                public byte[] sign(byte[] in) {
                    try {
                        Signature s = Signature.getInstance("SHA256withECDSA");
                        s.initSign(kp.getPrivate());
                        s.update(in);
                        return Jws.rs(s.sign());
                    } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
                }
            });
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    public static Key ps256() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kp = g.generateKeyPair();
            return new Key(kp, new Signer() {
                public String alg() { return "PS256"; }
                public String kid() { return "vc-issuer"; }
                public byte[] sign(byte[] in) {
                    try {
                        Signature s = Signature.getInstance("RSASSA-PSS");
                        s.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
                        s.initSign(kp.getPrivate());
                        s.update(in);
                        return s.sign();
                    } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
                }
            });
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
