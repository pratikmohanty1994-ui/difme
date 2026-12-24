package dev.difme.aa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.core.Refused;
import dev.difme.aa.ports.Ports;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/** The platform around the enclave, for tests: its keys, the customer's confirmations and one tool server. */
public class Fakes {
    record Key(KeyPair pair, Signer signer) {
        ObjectNode jwk() { return Jwk.fromKey(pair.getPublic()); }
    }

    static KeyPair pair(String alg) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance(alg);
            if (alg.equals("EC")) g.initialize(new ECGenParameterSpec("secp256r1"));
            else g.initialize(2048);
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static Key es256(String kid) {
        KeyPair kp = pair("EC");
        return new Key(kp, new Signer() {
            public String alg() { return "ES256"; }
            public String kid() { return kid; }
            public byte[] sign(byte[] in) {
                try {
                    Signature s = Signature.getInstance("SHA256withECDSA");
                    s.initSign(kp.getPrivate());
                    s.update(in);
                    return Jws.rs(s.sign());
                } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
            }
        });
    }

    static byte[] unwrap(PrivateKey k, byte[] wrapped) {
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
            c.init(Cipher.DECRYPT_MODE, k, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            return c.doFinal(wrapped);
        } catch (GeneralSecurityException e) { throw new IllegalArgumentException(e); }
    }

    static final Key RECEIPTS = es256("aa-receipts");
    static final KeyPair DATA = pair("RSA");

    /** What the tool server got, and what happens while it is answering. */
    static final List<ObjectNode> TOOL_CALLS = new CopyOnWriteArrayList<>();
    static volatile Runnable meanwhile;
    static volatile boolean toolDown;
    /** The verifier node, or null: then the certifier's word is taken. */
    static volatile Key verifier;

    @Produces @Singleton
    Ports.Keys keys() {
        return new Ports.Keys() {
            public Signer signer() { return RECEIPTS.signer(); }
            public PublicKey signingKey() { return RECEIPTS.pair().getPublic(); }
            public String dataKid() { return "aa-data"; }
            public PublicKey dataKey() { return DATA.getPublic(); }
            public byte[] unwrap(byte[] w) { return Fakes.unwrap(DATA.getPrivate(), w); }
            public PublicKey verifier() { return verifier == null ? null : verifier.pair().getPublic(); }
        };
    }

    /** Checks what vc-mandate-svc checks: the holder's signature over action, subject and digest, once. */
    @Produces @Singleton
    Ports.Surface surface() {
        Set<String> spent = ConcurrentHashMap.newKeySet();
        return (action, subject, digest, jwk, event, eat) -> {
            JsonNode p;
            try {
                p = Jws.verify(event, Jwk.toKey(jwk)).payload();
            } catch (IllegalArgumentException e) {
                throw new Refused(403, "not confirmed: bad signature");
            }
            if (!action.equals(p.path("action").asText()) || !subject.equals(p.path("mandate_id").asText()) || !digest.equals(p.path("digest").asText()))
                throw new Refused(403, "not confirmed: for something else");
            if (!spent.add(p.path("jti").asText())) throw new Refused(403, "not confirmed: used");
            return Jwk.thumbprint(jwk);
        };
    }

    @Produces @Singleton
    Ports.Tools tools() {
        return (url, id, tool, arguments) -> {
            TOOL_CALLS.add(Jwk.JSON.createObjectNode().put("tool", tool).set("arguments", arguments));
            Runnable m = meanwhile;
            if (m != null) m.run();
            if (toolDown) throw new Ports.Unavailable("down", null);
            return new Ports.Answer(false, Jwk.JSON.createObjectNode().put("rate_percent", "9.5"));
        };
    }
}
