package dev.difme.vc.mdoc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Signer;
import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ISO/IEC 18013-5 {@code mso_mdoc}, the parts an issuer, a holder and an online verifier need: IssuerSignedItems with
 * per-item salts, the Mobile Security Object (SHA-256 value digests, device key, validity) signed as COSE_Sign1 with
 * ES256 (RFC 9052, alg -7), and a DeviceResponse whose device signature covers the SessionTranscript. The online
 * handover is OpenID4VP 1.0's ({@code OpenID4VPHandover}: client_id, nonce, no response encryption key, response_uri).
 * Digests are over the Tag 24 IssuerSignedItemBytes, as ISO 18013-5 §9.1.2.4 defines (UIDAI's mdoc page shows a
 * simplified {@code hash(random || CBOR(elementValue))}; ISO's form is what is implemented, see ADR-034).
 */
public final class Mdoc {
    private Mdoc() {}

    static final int ES256 = -7;
    private static final SecureRandom RANDOM = new SecureRandom();

    // ---- issuer ----

    /** IssuerSigned ({nameSpaces, issuerAuth}) as CBOR: every element a salted item, the MSO signed by {@code issuer}. */
    public static byte[] issue(String docType, String namespace, Map<String, Object> elements, PublicKey deviceKey, Instant validFrom,
                               Instant validUntil, Signer issuer, byte[] issuerCertDer) {
        if (!"ES256".equals(issuer.alg())) throw new IllegalArgumentException("mdoc: ES256 issuer key");
        List<Object> items = new ArrayList<>();
        Map<Object, Object> digests = new LinkedHashMap<>();
        int id = 0;
        for (var e : elements.entrySet()) {
            byte[] salt = new byte[16];
            RANDOM.nextBytes(salt);
            Map<Object, Object> item = new LinkedHashMap<>();
            item.put("digestID", id);
            item.put("random", salt);
            item.put("elementIdentifier", e.getKey());
            item.put("elementValue", e.getValue());
            Cbor.Tag bytes = Cbor.embed(item);
            items.add(bytes);
            digests.put(id, B64.sha256(Cbor.encode(bytes)));
            id++;
        }
        Map<Object, Object> validity = new LinkedHashMap<>();
        validity.put("signed", tdate(Instant.now()));
        validity.put("validFrom", tdate(validFrom));
        validity.put("validUntil", tdate(validUntil));
        Map<Object, Object> mso = new LinkedHashMap<>();
        mso.put("version", "1.0");
        mso.put("digestAlgorithm", "SHA-256");
        mso.put("valueDigests", Map.of(namespace, digests));
        mso.put("deviceKeyInfo", Map.of("deviceKey", coseKey((ECPublicKey) deviceKey)));
        mso.put("docType", docType);
        mso.put("validityInfo", validity);
        byte[] payload = Cbor.encode(Cbor.embed(mso));
        Map<Object, Object> unprotected = new LinkedHashMap<>();
        if (issuerCertDer != null) unprotected.put(33, issuerCertDer); // x5chain
        Map<Object, Object> issuerSigned = new LinkedHashMap<>();
        issuerSigned.put("nameSpaces", Map.of(namespace, items));
        issuerSigned.put("issuerAuth", sign1(issuer, unprotected, payload, payload));
        return Cbor.encode(issuerSigned);
    }

    // ---- holder ----

    /**
     * The holder's DeviceResponse: only the items named in {@code reveal}, and a device signature with the holder key over
     * the OpenID4VP SessionTranscript for {@code clientId} and {@code nonce}. Returned as base64url.
     */
    public static String present(byte[] issuerSigned, String docType, Set<String> reveal, Signer holder, String clientId, String nonce) {
        JsonNode is = Cbor.decode(issuerSigned);
        JsonNode auth = is.path("issuerAuth");
        Map<Object, Object> ns = new LinkedHashMap<>();
        is.path("nameSpaces").properties().forEach(e -> {
            List<Object> keep = new ArrayList<>();
            for (JsonNode it : e.getValue()) {
                byte[] b = binary(it);
                if (reveal.contains(Cbor.decode(b).path("elementIdentifier").asText())) keep.add(new Cbor.Tag(24, b));
            }
            ns.put(e.getKey(), keep);
        });
        Map<Object, Object> issued = new LinkedHashMap<>();
        issued.put("nameSpaces", ns);
        issued.put("issuerAuth", reencodeSign1(auth));
        byte[] deviceNs = Cbor.encode(Map.of());
        byte[] da = deviceAuthenticationBytes(docType, deviceNs, clientId, nonce);
        Map<Object, Object> deviceSigned = new LinkedHashMap<>();
        deviceSigned.put("nameSpaces", new Cbor.Tag(24, deviceNs));
        deviceSigned.put("deviceAuth", Map.of("deviceSignature", sign1(holder, Map.of(), da, null)));
        Map<Object, Object> doc = new LinkedHashMap<>();
        doc.put("docType", docType);
        doc.put("issuerSigned", issued);
        doc.put("deviceSigned", deviceSigned);
        Map<Object, Object> resp = new LinkedHashMap<>();
        resp.put("version", "1.0");
        resp.put("documents", List.of(doc));
        resp.put("status", 0);
        return B64.enc(Cbor.encode(resp));
    }

    // ---- verifier ----

    /** What a verifier learns: the disclosed elements (binary values as base64url), the device key and the validity end. */
    public record Verified(ObjectNode claims, ObjectNode deviceJwk, Instant validUntil) {}

    /**
     * Verifies a DeviceResponse (base64url): one document of {@code docType}; issuerAuth ES256 under one of
     * {@code trustedIssuerKeys}; MSO docType, SHA-256 and validity window; every disclosed item's digest in the MSO, no
     * element twice; no device-signed elements; the device signature with the MSO's device key over the OpenID4VP
     * SessionTranscript for {@code clientId} and {@code nonce}.
     */
    public static Verified verify(String deviceResponse, String docType, List<PublicKey> trustedIssuerKeys, String clientId, String nonce, Instant now) {
        JsonNode r;
        try {
            r = Cbor.decode(B64.dec(deviceResponse));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("mdoc: unreadable DeviceResponse");
        }
        if (!"1.0".equals(r.path("version").asText()) || r.path("documents").size() != 1) throw new IllegalArgumentException("mdoc: one document, version 1.0");
        JsonNode doc = r.path("documents").get(0);
        if (!docType.equals(doc.path("docType").asText())) throw new IllegalArgumentException("mdoc: docType " + doc.path("docType").asText());
        JsonNode auth = doc.path("issuerSigned").path("issuerAuth");
        byte[] payload = checkSign1(auth, null, trustedIssuerKeys);
        JsonNode mso = Cbor.decode(binary(Cbor.decode(payload)));
        if (!docType.equals(mso.path("docType").asText())) throw new IllegalArgumentException("mdoc: MSO docType");
        if (!"SHA-256".equals(mso.path("digestAlgorithm").asText())) throw new IllegalArgumentException("mdoc: digestAlgorithm");
        JsonNode vi = mso.path("validityInfo");
        Instant from = Instant.parse(vi.path("validFrom").asText()), until = Instant.parse(vi.path("validUntil").asText());
        if (now.isBefore(from) || now.isAfter(until)) throw new IllegalArgumentException("mdoc: outside its validity");
        ObjectNode claims = Jwk.JSON.createObjectNode();
        doc.path("issuerSigned").path("nameSpaces").properties().forEach(e -> {
            JsonNode digests = mso.path("valueDigests").path(e.getKey());
            Set<Integer> ids = new HashSet<>();
            for (JsonNode it : e.getValue()) {
                byte[] b = binary(it);
                JsonNode item = Cbor.decode(b);
                int id = item.path("digestID").asInt(-1);
                JsonNode want = digests.path(String.valueOf(id));
                if (id < 0 || !ids.add(id) || !want.isBinary() || !Arrays.equals(binary(want), B64.sha256(Cbor.encode(new Cbor.Tag(24, b)))))
                    throw new IllegalArgumentException("mdoc: item digest does not match the MSO");
                String name = item.path("elementIdentifier").asText();
                if (claims.has(name)) throw new IllegalArgumentException("mdoc: element repeated");
                JsonNode v = item.path("elementValue");
                if (v.isBinary()) claims.put(name, B64.enc(binary(v)));
                else claims.set(name, v);
            }
        });
        JsonNode ds = doc.path("deviceSigned");
        byte[] deviceNs = binary(ds.path("nameSpaces"));
        if (Cbor.decode(deviceNs).size() != 0) throw new IllegalArgumentException("mdoc: device-signed elements are not accepted");
        PublicKey device = fromCoseKey(mso.path("deviceKeyInfo").path("deviceKey"));
        checkSign1(ds.path("deviceAuth").path("deviceSignature"), deviceAuthenticationBytes(docType, deviceNs, clientId, nonce), List.of(device));
        return new Verified(claims, Jwk.fromKey(device), until);
    }

    // ---- COSE ----

    static byte[] deviceAuthenticationBytes(String docType, byte[] deviceNs, String clientId, String nonce) {
        List<Object> info = Arrays.asList(clientId, nonce, null, clientId);
        List<Object> handover = List.of("OpenID4VPHandover", B64.sha256(Cbor.encode(info)));
        List<Object> transcript = Arrays.asList(null, null, handover);
        return Cbor.encode(Cbor.embed(List.of("DeviceAuthentication", transcript, docType, new Cbor.Tag(24, deviceNs))));
    }

    /** COSE_Sign1 [protected, unprotected, payload or nil, signature]; {@code payload} null makes it detached. */
    static List<Object> sign1(Signer s, Map<Object, Object> unprotected, byte[] signed, byte[] payload) {
        if (!"ES256".equals(s.alg())) throw new IllegalArgumentException("cose: ES256 only");
        byte[] prot = Cbor.encode(Map.of(1, ES256));
        byte[] sig = s.sign(Cbor.encode(List.of("Signature1", prot, new byte[0], signed)));
        return Arrays.asList(prot, unprotected, payload, sig);
    }

    /** Verifies a COSE_Sign1 (ES256) under one of {@code keys}; returns its payload (the attached one, or {@code detached}). */
    static byte[] checkSign1(JsonNode a, byte[] detached, List<PublicKey> keys) {
        if (!a.isArray() || a.size() != 4) throw new IllegalArgumentException("cose: COSE_Sign1 expected");
        byte[] prot = binary(a.get(0));
        if (Cbor.decode(prot).path("1").asInt() != ES256) throw new IllegalArgumentException("cose: alg ES256 only");
        byte[] payload = detached != null ? detached : binary(a.get(2));
        if (detached != null && !a.get(2).isNull()) throw new IllegalArgumentException("cose: detached payload expected");
        byte[] sig = binary(a.get(3));
        byte[] tbs = Cbor.encode(List.of("Signature1", prot, new byte[0], payload));
        for (PublicKey k : keys) {
            try {
                Signature v = Signature.getInstance("SHA256withECDSAinP1363Format");
                v.initVerify(k);
                v.update(tbs);
                if (sig.length == 64 && v.verify(sig)) return payload;
            } catch (java.security.GeneralSecurityException ignored) {
                // not this key
            }
        }
        throw new IllegalArgumentException("cose: signature does not verify");
    }

    private static List<Object> reencodeSign1(JsonNode a) {
        Map<Object, Object> unprotected = new LinkedHashMap<>();
        a.get(1).properties().forEach(e -> unprotected.put(Integer.parseInt(e.getKey()), binary(e.getValue())));
        return Arrays.asList(binary(a.get(0)), unprotected, binary(a.get(2)), binary(a.get(3)));
    }

    static Map<Object, Object> coseKey(ECPublicKey k) {
        Map<Object, Object> m = new LinkedHashMap<>();
        m.put(1, 2);   // kty EC2
        m.put(-1, 1);  // crv P-256
        m.put(-2, fixed(k.getW().getAffineX()));
        m.put(-3, fixed(k.getW().getAffineY()));
        return m;
    }

    static PublicKey fromCoseKey(JsonNode k) {
        if (k.path("1").asInt() != 2 || k.path("-1").asInt() != 1) throw new IllegalArgumentException("mdoc: device key: EC2 P-256 only");
        try {
            AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
            p.init(new ECGenParameterSpec("secp256r1"));
            ECPoint w = new ECPoint(new BigInteger(1, binary(k.path("-2"))), new BigInteger(1, binary(k.path("-3"))));
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, p.getParameterSpec(ECParameterSpec.class)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalArgumentException("mdoc: device key unusable", e);
        }
    }

    private static byte[] fixed(BigInteger n) {
        byte[] b = n.toByteArray(), out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    private static Cbor.Tag tdate(Instant t) { return new Cbor.Tag(0, t.truncatedTo(ChronoUnit.SECONDS).toString()); }

    static byte[] binary(JsonNode n) {
        try {
            if (n == null || !n.isBinary()) throw new IllegalArgumentException("mdoc: byte string expected");
            return n.binaryValue();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("mdoc: byte string expected", e);
        }
    }

}
