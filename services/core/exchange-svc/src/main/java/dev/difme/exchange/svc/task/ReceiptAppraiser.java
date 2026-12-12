package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.difme.exchange.kernel.Canonical;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The exchange's appraisal of a verifier receipt (ADR-037), as the relying party: settlement takes a receipt only when
 * this says it is affirming ({@link TaskMarket#receipt}, NoSettlementWithoutAffirmedReceipt). All of these must hold:
 * <ol>
 *   <li>The receipt is a compact JWS, {@code ES256}, {@code typ difme.verification.receipt.v1+jws}, {@code kid} the
 *       node's receipt key, and its {@code x5c} leaf is the certificate the verifier node's security module publishes
 *       for that key (fetched from the module over the mesh, never taken from the receipt). Header and payload are each
 *       their own JCS form (RFC 8785).
 *   <li>The EAT presented is the one the receipt carries ({@code eat}, base64url): a tagged COSE_Sign1 (RFC 9052),
 *       protected header exactly {@code {alg: ES256, kid: <EAT key>}}, nothing unprotected, signed with the module's
 *       EAT key.
 *   <li>Its claims (RFC 9711): {@code ueid} is {@code 0x01 ‖ SHA-256(EAT certificate)[0..16]}; the kernel claim is the
 *       receipt's {@code kernel_digest}; the receipt claim is {@code SHA-256(JCS(receipt without eat))}, so the EAT
 *       vouches for this receipt and no other; {@code iat} is not in the future; the image claim, when a reference
 *       image digest is configured, is that digest.
 *   <li>Reference values: when kernel reference digests are configured, the receipt's kernel is one of them.
 * </ol>
 * The EAT nonce goes back with the appraisal; the market settles only if it is the challenge it recorded for the
 * current run. Nothing here throws for a bad receipt: it is refused with the reason. Only an unreachable security
 * module answers 503, so the node delivers the receipt again later.
 */
public final class ReceiptAppraiser implements TaskMarket.ReceiptCheck {
    public static final String TYP = "difme.verification.receipt.v1+jws";
    static final long CLAIM_NONCE = 10, CLAIM_IAT = 6, CLAIM_UEID = 256;
    static final long CLAIM_KERNEL = -70001, CLAIM_IMAGE = -70002, CLAIM_RECEIPT = -70003;
    private static final long COSE_TAG_SIGN1 = 18, COSE_ALG = 1, COSE_KID = 4, ES256 = -7;
    private static final long FUTURE_SKEW_S = 300;
    private static final int MAX_JWS = 64 * 1024, MAX_EAT = 16 * 1024;
    private static final long REFETCH_MS = 30_000;
    private static final Pattern B64U = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Set<String> HEADER = Set.of("alg", "kid", "typ", "x5c");
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    /** A key's certificate as the security module publishes it: an x5c entry (base64 DER) and its P-256 public key. */
    public record Certificate(String x5c, PublicKey key) {
        public static Certificate of(String x5c) {
            String der = x5c.replaceAll("\\s", "");
            try {
                X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(der)));
                if (!(c.getPublicKey() instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256)
                    throw new IllegalArgumentException("not an EC P-256 key");
                return new Certificate(der, ec);
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new IllegalArgumentException("certificate: " + e.getMessage(), e);
            }
        }

        byte[] der() { return Base64.getDecoder().decode(x5c); }
    }

    /** Where the node's certificates come from. */
    public interface Certificates {
        Certificate get(String label) throws Exception;
    }

    /** The verifier node's security module: {@code GET <base>/v1/certs/<label>} answers {@code {"x5c": "<base64 DER>"}}. */
    public static Certificates securityModule(String base) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        return label -> {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/certs/" + label)).timeout(Duration.ofSeconds(5))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("GET /v1/certs/" + label + ": HTTP " + r.statusCode());
            JsonNode x5c = JSON.readTree(r.body()).path("x5c");
            if (!x5c.isTextual()) throw new IllegalStateException("GET /v1/certs/" + label + ": no x5c");
            return Certificate.of(x5c.asText());
        };
    }

    private final Certificates source;
    private final String receiptKey, eatKey, image;
    private final Set<String> kernels;
    private final LongSupplier clockMs;
    private volatile Certificate receiptCert, eatCert;
    private volatile long fetchedAtMs;

    /**
     * @param kernels reference kernel digests ({@code sha256:<hex>}); empty takes any kernel the TaskSpec pins
     * @param image   reference image digest of the verifier node, or null when not pinned
     */
    public ReceiptAppraiser(Certificates source, String receiptKey, String eatKey, Set<String> kernels, String image, LongSupplier clockMs) {
        this.source = source;
        this.receiptKey = receiptKey;
        this.eatKey = eatKey;
        this.kernels = Set.copyOf(kernels);
        this.image = image == null || image.isBlank() ? null : image;
        this.clockMs = clockMs;
    }

    @Override
    public TaskMarket.Appraisal appraise(String jws, String eat) {
        Map<String, Object> receipt = Map.of();
        try {
            if (jws == null || jws.length() > MAX_JWS) throw new Refusal("receipt_jws: a compact JWS of at most " + MAX_JWS + " characters");
            String[] part = jws.split("\\.", -1);
            if (part.length != 3 || !Arrays.stream(part).allMatch(p -> B64U.matcher(p).matches()))
                throw new Refusal("receipt_jws: three base64url parts");
            receipt = jcsObject(b64u(part[1]), "payload");
            return new TaskMarket.Appraisal(true, receipt, "affirming", check(part, receipt, eat));
        } catch (Refusal r) {
            return new TaskMarket.Appraisal(false, receipt, r.getMessage());
        }
    }

    private String check(String[] part, Map<String, Object> receipt, String eat) {
        Map<String, Object> header = jcsObject(b64u(part[0]), "header");
        if (!header.keySet().equals(HEADER)) throw new Refusal("JWS header: exactly alg, kid, typ and x5c");
        if (!"ES256".equals(header.get("alg")) || !TYP.equals(header.get("typ")) || !receiptKey.equals(header.get("kid")))
            throw new Refusal("JWS header: alg ES256, typ " + TYP + ", kid " + receiptKey);
        if (!(header.get("x5c") instanceof List<?> x5c) || x5c.isEmpty() || !(x5c.getFirst() instanceof String leaf))
            throw new Refusal("JWS header: x5c with the signing certificate");
        Certificate[] certs = certificates(leaf);
        if (!certs[0].x5c().equals(leaf)) throw new Refusal("the receipt is not signed with the verifier node's receipt key");
        if (!es256(certs[0].key(), (part[0] + "." + part[1]).getBytes(StandardCharsets.US_ASCII), b64u(part[2])))
            throw new Refusal("the receipt's signature does not verify");

        if (eat == null || !eat.equals(receipt.get("eat"))) throw new Refusal("the EAT presented is not the one the receipt carries");
        if (eat.length() > MAX_EAT * 4 / 3 + 4 || !B64U.matcher(eat).matches()) throw new Refusal("eat: base64url, at most " + MAX_EAT + " bytes");
        Object top = Cbor.decode(b64u(eat));
        if (!(top instanceof Cbor.Tagged(long tag, Object body)) || tag != COSE_TAG_SIGN1 || !(body instanceof List<?> sign1) || sign1.size() != 4
                || !(sign1.get(0) instanceof byte[] prot) || !(sign1.get(1) instanceof Map<?, ?> unprot)
                || !(sign1.get(2) instanceof byte[] payload) || !(sign1.get(3) instanceof byte[] sig))
            throw new Refusal("EAT: a tagged COSE_Sign1 with an attached payload");
        if (!(Cbor.decode(prot) instanceof Map<?, ?> ph) || ph.size() != 2 || !Long.valueOf(ES256).equals(ph.get(COSE_ALG))
                || !(ph.get(COSE_KID) instanceof byte[] kid) || !Arrays.equals(kid, eatKey.getBytes(StandardCharsets.UTF_8)) || !unprot.isEmpty())
            throw new Refusal("EAT: protected header exactly {alg: ES256, kid: " + eatKey + "}, nothing unprotected");
        if (!es256(certs[1].key(), Cbor.sigStructure(prot, payload), sig)) throw new Refusal("the EAT's signature does not verify");

        if (!(Cbor.decode(payload) instanceof Map<?, ?> claims)) throw new Refusal("EAT: claims are a map");
        if (!(claims.get(CLAIM_NONCE) instanceof byte[] nonce) || nonce.length < 16 || nonce.length > 64)
            throw new Refusal("EAT: nonce of 16 to 64 bytes");
        if (!(claims.get(CLAIM_IAT) instanceof Long iat) || iat > clockMs.getAsLong() / 1000 + FUTURE_SKEW_S)
            throw new Refusal("EAT: iat missing or in the future");
        byte[] ueid = new byte[17];
        ueid[0] = 0x01;
        System.arraycopy(sha256(certs[1].der()), 0, ueid, 1, 16);
        if (!(claims.get(CLAIM_UEID) instanceof byte[] u) || !Arrays.equals(u, ueid)) throw new Refusal("EAT: ueid is not the verifier node's");
        Object kernel = receipt.get("kernel_digest");
        if (!(kernel instanceof String k) || !k.equals(claims.get(CLAIM_KERNEL))) throw new Refusal("EAT: the kernel claim is not the receipt's kernel_digest");
        Map<String, Object> unsigned = new HashMap<>(receipt);
        unsigned.remove("eat");
        if (!(claims.get(CLAIM_RECEIPT) instanceof byte[] binding) || !Arrays.equals(binding, sha256(Canonical.json(unsigned).getBytes(StandardCharsets.UTF_8))))
            throw new Refusal("EAT: the receipt claim does not bind this receipt");
        if (image != null && !image.equals(claims.get(CLAIM_IMAGE))) throw new Refusal("EAT: the verifier image is not the reference " + image);
        if (!kernels.isEmpty() && !kernels.contains(k)) throw new Refusal("kernel " + k + " is not a reference value");
        return TaskMarket.b64(nonce);
    }

    /** The node's receipt and EAT certificates; fetched again (at most every 30 s) when a receipt names another. */
    private Certificate[] certificates(String presented) {
        Certificate r = receiptCert, e = eatCert;
        long now = clockMs.getAsLong();
        if (r == null || e == null || !r.x5c().equals(presented) && now - fetchedAtMs >= REFETCH_MS) {
            synchronized (this) {
                r = receiptCert;
                e = eatCert;
                if (r == null || e == null || !r.x5c().equals(presented) && now - fetchedAtMs >= REFETCH_MS) {
                    try {
                        r = source.get(receiptKey);
                        e = source.get(eatKey);
                    } catch (Exception x) {
                        throw new TaskMarket.Refused(503, "the verifier node's certificates are unavailable: " + x.getMessage());
                    }
                    receiptCert = r;
                    eatCert = e;
                    fetchedAtMs = now;
                }
            }
        }
        return new Certificate[] {r, e};
    }

    private static Map<String, Object> jcsObject(byte[] bytes, String what) {
        Map<String, Object> m;
        try {
            m = JSON.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (java.io.IOException e) {
            throw new Refusal("JWS " + what + ": not a JSON object");
        }
        String canonical;
        try {
            canonical = Canonical.json(m);
        } catch (IllegalArgumentException e) {
            throw new Refusal("JWS " + what + ": " + e.getMessage());
        }
        if (!Arrays.equals(canonical.getBytes(StandardCharsets.UTF_8), bytes)) throw new Refusal("JWS " + what + ": not in its JCS form");
        return m;
    }

    private static boolean es256(PublicKey key, byte[] data, byte[] sig) {
        if (sig.length != 64) return false;
        try {
            Signature v = Signature.getInstance("SHA256withECDSAinP1363Format");
            v.initVerify(key);
            v.update(data);
            return v.verify(sig);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static byte[] b64u(String s) {
        try {
            return Base64.getUrlDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new Refusal("not base64url");
        }
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Refusal extends RuntimeException {
        Refusal(String message) { super(message, null, false, false); }
    }

    /**
     * The CBOR (RFC 8949) an EAT needs, strictly: definite lengths only, integers within a signed 64-bit range, text
     * that is valid UTF-8, map keys that are integers or text and never repeated, nesting at most 16 deep, and the
     * whole input consumed. Values: Long, byte[], String, List, Map, Boolean, null, {@link Tagged}.
     */
    static final class Cbor {
        record Tagged(long tag, Object value) {}

        private static final int MAX_DEPTH = 16;
        private final ByteBuffer in;

        private Cbor(byte[] b) { in = ByteBuffer.wrap(b); }

        static Object decode(byte[] b) {
            Cbor c = new Cbor(b);
            try {
                Object v = c.item(0);
                if (c.in.hasRemaining()) throw new Refusal("CBOR: trailing bytes");
                return v;
            } catch (java.nio.BufferUnderflowException e) {
                throw new Refusal("CBOR: truncated");
            }
        }

        private Object item(int depth) {
            if (depth > MAX_DEPTH) throw new Refusal("CBOR: nested too deep");
            int ib = in.get() & 0xff, major = ib >>> 5, info = ib & 0x1f;
            if (major == 7) {
                return switch (info) {
                    case 20 -> Boolean.FALSE;
                    case 21 -> Boolean.TRUE;
                    case 22 -> null;
                    default -> throw new Refusal("CBOR: simple value or float " + info + " is not taken");
                };
            }
            long n = argument(info);
            return switch (major) {
                case 0 -> n;
                case 1 -> -1 - n;
                case 2 -> bytes(n);
                case 3 -> text(bytes(n));
                case 4 -> {
                    List<Object> l = new ArrayList<>(count(n));
                    for (long i = 0; i < n; i++) l.add(item(depth + 1));
                    yield l;
                }
                case 5 -> {
                    Map<Object, Object> m = new LinkedHashMap<>(count(n) * 2);
                    for (long i = 0; i < n; i++) {
                        Object k = item(depth + 1);
                        if (!(k instanceof Long) && !(k instanceof String)) throw new Refusal("CBOR: map keys are integers or text");
                        if (m.containsKey(k)) throw new Refusal("CBOR: repeated map key " + k);
                        m.put(k, item(depth + 1));
                    }
                    yield m;
                }
                default -> new Tagged(n, item(depth + 1));
            };
        }

        private long argument(int info) {
            long n = switch (info) {
                case 24 -> in.get() & 0xffL;
                case 25 -> in.getShort() & 0xffffL;
                case 26 -> in.getInt() & 0xffffffffL;
                case 27 -> in.getLong();
                default -> {
                    if (info > 27) throw new Refusal("CBOR: indefinite or reserved length");
                    yield info;
                }
            };
            if (n < 0) throw new Refusal("CBOR: integer outside the signed 64-bit range");
            return n;
        }

        private int count(long n) {
            if (n > in.remaining()) throw new Refusal("CBOR: truncated");
            return (int) n;
        }

        private byte[] bytes(long n) {
            byte[] b = new byte[count(n)];
            in.get(b);
            return b;
        }

        private static String text(byte[] b) {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
            } catch (CharacterCodingException e) {
                throw new Refusal("CBOR: text is not UTF-8");
            }
        }

        /** {@code Sig_structure = ["Signature1", protected, external_aad = h'', payload]} (RFC 9052 §4.4). */
        static byte[] sigStructure(byte[] protectedHeader, byte[] payload) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(payload.length + protectedHeader.length + 32);
            head(o, 4, 4);
            byte[] context = "Signature1".getBytes(StandardCharsets.US_ASCII);
            head(o, 3, context.length);
            o.writeBytes(context);
            head(o, 2, protectedHeader.length);
            o.writeBytes(protectedHeader);
            head(o, 2, 0);
            head(o, 2, payload.length);
            o.writeBytes(payload);
            return o.toByteArray();
        }

        private static void head(ByteArrayOutputStream o, int major, long n) {
            int m = major << 5;
            if (n < 24) o.write(m | (int) n);
            else if (n < 0x100) { o.write(m | 24); o.write((int) n); }
            else if (n < 0x10000) { o.write(m | 25); o.write((int) (n >>> 8)); o.write((int) n); }
            else { o.write(m | 26); for (int s = 24; s >= 0; s -= 8) o.write((int) (n >>> s)); }
        }
    }
}
