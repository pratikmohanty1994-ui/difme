package dev.difme.hsm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509ExtendedKeyManager;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * TLS edge mode (ADR-032): terminates buying partners' FIX sessions over TLS with a key that exists only in this
 * process. Envoy cannot sign a handshake with a key it does not hold, so the edge gateway's {@code fix} listener passes
 * TLS through to this module, which completes the TLS 1.3 handshake and forwards the plain FIX byte stream to
 * exchange-svc's Artio acceptor over the mesh (ztunnel mTLS).
 *
 * <ol>
 *   <li>Attest to Trustee's KBS and fetch {@code <prefix>/key} (PKCS#8, EC P-256) and {@code <prefix>/cert} (X.509
 *       DER), both released as JWE to the TEE's key and only to this module's measurement.</li>
 *   <li>First start only (both missing, attestation affirming): generate the key pair here, issue a self-signed
 *       certificate for {@code TLS_EDGE_NAMES} (subjectAltName dNSName, serverAuth) and store both through the
 *       create-only bootstrap role. One of the two missing alone is refused: a new key must never silently replace a
 *       certificate partners have pinned.</li>
 * </ol>
 * Renewal: 30 days before the certificate expires the module generates the next key pair, issues its certificate and
 * stores both create-only as the next generation ({@code key-g2}, {@code cert-g2}, …; the ones before are never
 * touched). Both certificates are published at once, and new handshakes get the new one 7 days before the old one
 * expires, so partners have the weeks between to pin it. Sessions that are open go on: TLS looks at the certificate in
 * the handshake only, and nothing here restarts or closes them.
 *
 * <p>The certificate is public and is served at {@code GET /v1/tls-edge/certificate} (PEM, the next one after it once there is one) so partners can pin it; the key
 * has no export path. The key store the TLS stack reads is built in memory, never written to disk.
 */
public final class TlsEdge {
    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$");

    private static final String EXPIRES = "difme_tls_edge_certificate_expires_seconds", SESSIONS = "difme_tls_edge_sessions";

    /** The edge's key and certificate. */
    public record Material(PrivateKey key, X509Certificate cert, boolean generated) {}

    static final Duration RENEW_BEFORE = Duration.ofDays(30), SWITCH_BEFORE = Duration.ofDays(7), MARGIN = Duration.ofHours(1);
    static final int VALID_DAYS = 365;

    /** Where generations of key and certificate are kept: attested release to read, the create-only role to write. */
    interface Store {
        /** null when there is no such entry. */
        byte[] fetch(String name) throws Exception;

        void create(String name, byte[] value) throws Exception;
    }

    /**
     * The generation new handshakes get and, once made, the one that follows it. {@code old} is the one before, for
     * handshakes that chose it a moment ago.
     */
    private record Generations(int number, Material now, Material next, Material old) {
        Material of(int n) {
            return n == number ? now : n == number + 1 ? next : n == number - 1 ? old : null;
        }

        /** The certificate's successor takes over then: 7 days before the end, later when partners had less than 23 days to pin it. */
        Instant switchAt() {
            Instant end = now.cert().getNotAfter().toInstant();
            Instant noticed = next.cert().getNotBefore().toInstant().plus(RENEW_BEFORE).minus(SWITCH_BEFORE);
            Instant at = end.minus(SWITCH_BEFORE);
            if (noticed.isAfter(at)) at = noticed;
            return at.isBefore(end.minus(MARGIN)) ? at : end.minus(MARGIN);
        }

        Generations at(Instant t) {
            return next != null && !t.isBefore(switchAt()) ? new Generations(number + 1, next, null, now) : this;
        }

        X509Certificate newest() {
            return (next != null ? next : now).cert();
        }
    }

    private final SSLContext tls;
    private volatile Generations certs;
    private final java.util.concurrent.atomic.AtomicInteger sessions = new java.util.concurrent.atomic.AtomicInteger();
    private final String upstreamHost;
    private final int upstreamPort;
    private final Semaphore slots;
    private final int idleMillis;
    private volatile ServerSocket listener;

    public TlsEdge(Material m, String upstream, int maxConnections, int idleSeconds) throws Exception {
        this(new Generations(1, m, null, null), upstream, maxConnections, idleSeconds);
    }

    private TlsEdge(Generations g, String upstream, int maxConnections, int idleSeconds) throws Exception {
        certs = g;
        tls = SSLContext.getInstance("TLSv1.3");
        tls.init(new KeyManager[] {new CurrentKey()}, null, new SecureRandom());
        int c = upstream.lastIndexOf(':');
        if (c < 1) throw new IllegalArgumentException("TLS_EDGE_UPSTREAM must be host:port");
        upstreamHost = upstream.substring(0, c);
        upstreamPort = Integer.parseInt(upstream.substring(c + 1));
        slots = new Semaphore(maxConnections);
        idleMillis = idleSeconds * 1000;
    }

    /** Gives every handshake the generation in use at that moment. */
    private final class CurrentKey extends X509ExtendedKeyManager {
        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return "EC".equals(keyType) ? Integer.toString(certs.number()) : null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            Material m = certs.of(Integer.parseInt(alias));
            return m == null ? null : new X509Certificate[] {m.cert()};
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            Material m = certs.of(Integer.parseInt(alias));
            return m == null ? null : m.key();
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return new String[] {Integer.toString(certs.number())};
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return null;
        }
    }

    /** The edge on what the store holds at {@code now}; the first generation is made when there is none. */
    static TlsEdge open(Store store, List<String> names, Instant now, String upstream, int maxConnections, int idleSeconds) throws Exception {
        Material m = stored(store, 1, names, now), before = null;
        if (m == null) m = issue(store, 1, names, now);
        int n = 1;
        for (Material next; (next = stored(store, n + 1, names, now)) != null; n++) {
            before = m;
            m = next;
        }
        Generations g = before == null ? new Generations(n, m, null, null) : new Generations(n - 1, before, m, null).at(now);
        return new TlsEdge(g, upstream, maxConnections, idleSeconds);
    }

    /**
     * Makes the next generation when it is time, and moves new handshakes to it when that is due. Another instance of
     * this module may have made it first: then that one is used. Returns whether anything changed.
     */
    synchronized boolean renew(Store store, List<String> names, Instant now) throws Exception {
        Generations g = certs, to = g;
        if (g.next() == null && !now.isBefore(g.now().cert().getNotAfter().toInstant().minus(RENEW_BEFORE))) {
            Material m = stored(store, g.number() + 1, names, now);
            if (m == null) m = issue(store, g.number() + 1, names, now);
            to = new Generations(g.number(), g.now(), m, null);
        }
        certs = to = to.at(now);
        return to != g;
    }

    /** A generation from the store; null when it isn't there. */
    private static Material stored(Store store, int n, List<String> names, Instant now) throws Exception {
        String sfx = KeyRelease.suffix(n);
        byte[] key = store.fetch("key" + sfx), der = store.fetch("cert" + sfx);
        if (key == null && der == null) return null;
        if (key == null || (der == null && n == 1))
            throw new IllegalStateException("edge " + (key == null ? "key" : "certificate") + sfx + " missing while the other exists: refusing to replace it");
        try {
            if (der == null) der = certify(store, n, privateKey(key), names, now);   // stopped between the two: nobody has pinned it yet
            return load(key, der);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static Material issue(Store store, int n, List<String> names, Instant now) throws Exception {
        KeyPair kp = keyPair();
        byte[] pk = kp.getPrivate().getEncoded();
        try {
            store.create("key" + KeyRelease.suffix(n), pk);
        } catch (IOException e) {   // create-only: refused when another instance was first
            Material theirs = n == 1 ? null : stored(store, n, names, now);
            if (theirs == null) throw e;
            return theirs;
        } finally {
            Arrays.fill(pk, (byte) 0);
        }
        return new Material(kp.getPrivate(), certificate(certify(store, n, kp.getPrivate(), names, now)), true);
    }

    /** Issues and stores the certificate of a generation's stored key; the one stored first counts. */
    private static byte[] certify(Store store, int n, PrivateKey key, List<String> names, Instant now) throws Exception {
        String name = "cert" + KeyRelease.suffix(n);
        byte[] der = selfSigned(key, publicKey(key), names, now, VALID_DAYS);
        try {
            store.create(name, der);
            return der;
        } catch (IOException e) {
            byte[] theirs = n == 1 ? null : store.fetch(name);
            if (theirs == null) throw e;
            return theirs;
        }
    }

    /** The key release store of a cluster. Every use attests anew: renewals are months apart, a KBS session lasts minutes. */
    private static Store attested(Map<String, String> env, String prefix) {
        KbsClient kbs = new KbsClient(env.get("HSM_KBS_URL"), env.getOrDefault("HSM_TEE_SVN", "12"));
        return new Store() {
            @Override
            public byte[] fetch(String name) throws Exception {
                return KeyRelease.fetch(kbs, prefix + "/" + name);
            }

            @Override
            public void create(String name, byte[] value) throws Exception {
                if (env.get("HSM_BOOTSTRAP_OPENBAO") == null)
                    throw new IllegalStateException("edge key missing in the key release store and bootstrap not enabled");
                KeyRelease.OpenBao.login(env.get("HSM_BOOTSTRAP_OPENBAO"), env.getOrDefault("HSM_BOOTSTRAP_ROLE", "fix-edge-bootstrap"),
                        Files.readString(Path.of(env.getOrDefault("HSM_BOOTSTRAP_JWT", "/var/run/secrets/openbao/token"))).trim())
                        .create("kbs/" + prefix + "/" + name, value);
            }
        };
    }

    /** Starts TLS edge mode: key release, the TLS listener, the certificate endpoint and the hourly look at renewal. */
    public static HttpServer start(Map<String, String> env) throws Exception {
        String prefix = env.getOrDefault("HSM_KBS_PREFIX", "difme/fix-edge");
        List<String> names = names(env.getOrDefault("TLS_EDGE_NAMES", "fix.difme.local"));
        TlsEdge edge = open(attested(env, prefix), names, Instant.now(), env.getOrDefault("TLS_EDGE_UPSTREAM", "exchange-svc.core-platform.svc:9878"),
                Integer.parseInt(env.getOrDefault("TLS_EDGE_MAX_CONNECTIONS", "256")), Integer.parseInt(env.getOrDefault("TLS_EDGE_IDLE_SECONDS", "300")));
        String[] lp = env.getOrDefault("TLS_EDGE_LISTEN", "0.0.0.0:9878").split(":");
        edge.listen(new InetSocketAddress(lp[0], Integer.parseInt(lp[1])));
        System.out.println("hsm: tls edge mode: key released by attestation from " + env.get("HSM_KBS_URL") + " (" + prefix + ")"
                + (edge.certs.now().generated() ? " (first start: generated in the module, stored create-only)" : "") + "; " + edge.state() + "; forwarding to " + edge.upstreamHost + ":" + edge.upstreamPort);
        System.out.flush();
        String[] hp = env.getOrDefault("HSM_ADDR", "127.0.0.1:8700").split(":");
        HttpServer http = HttpServer.create(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 0);
        http.createContext("/", edge::handle);
        http.start();
        Thread.ofVirtual().name("tls-edge-renewal").start(() -> {
            while (true) {
                try {
                    if (edge.renew(attested(env, prefix), names, Instant.now())) System.out.println("hsm: tls edge: certificate renewal: " + edge.state());
                } catch (Exception e) {   // tried again in an hour; the alert FixEdgeCertificateNotRenewed says so when it goes on
                    System.err.println("hsm: tls edge: certificate renewal: " + e);
                }
                try {
                    Thread.sleep(Duration.ofHours(1));
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        return http;
    }

    private String state() throws Exception {
        Generations g = certs;
        return "certificate sha256 " + fingerprint(g.now().cert()) + ", valid to " + g.now().cert().getNotAfter().toInstant()
                + (g.next() == null ? "" : "; from " + g.switchAt() + " sha256 " + fingerprint(g.next().cert()) + ", valid to " + g.next().cert().getNotAfter().toInstant());
    }

    static List<String> names(String csv) {
        List<String> out = new ArrayList<>();
        for (String n : csv.split(",")) {
            String t = n.trim().toLowerCase(java.util.Locale.ROOT);
            if (t.isEmpty()) continue;
            if (t.length() > 253 || !NAME.matcher(t).matches()) throw new IllegalArgumentException("not a DNS name: " + t);
            out.add(t);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("TLS_EDGE_NAMES is empty");
        return out;
    }

    /** A new EC P-256 key and its self-signed server certificate (subjectAltName = names, serverAuth, not a CA). */
    static Material generate(List<String> names, int days) throws Exception {
        KeyPair kp = keyPair();
        return new Material(kp.getPrivate(), certificate(selfSigned(kp.getPrivate(), kp.getPublic(), names, Instant.now(), days)), true);
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        return g.generateKeyPair();
    }

    private static PrivateKey privateKey(byte[] pkcs8) throws Exception {
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    /** The public half of a stored P-256 key. */
    private static PublicKey publicKey(PrivateKey k) throws Exception {
        var curve = org.bouncycastle.jce.ECNamedCurveTable.getParameterSpec("secp256r1");
        var q = new org.bouncycastle.math.ec.FixedPointCombMultiplier().multiply(curve.getG(), ((ECPrivateKey) k).getS()).normalize();
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(
                new ECPoint(q.getAffineXCoord().toBigInteger(), q.getAffineYCoord().toBigInteger()), ((ECPrivateKey) k).getParams()));
    }

    private static byte[] selfSigned(PrivateKey key, PublicKey pub, List<String> names, Instant now, int days) throws Exception {
        X500Name subject = new X500Name("CN=" + names.get(0) + ",O=DIFME FIX edge");
        byte[] serial = new byte[16];
        new SecureRandom().nextBytes(serial);
        var b = new JcaX509v3CertificateBuilder(subject, new BigInteger(1, serial), Date.from(now.minus(MARGIN)), Date.from(now.plus(Duration.ofDays(days))), subject, pub);
        GeneralName[] san = names.stream().map(n -> new GeneralName(GeneralName.dNSName, n)).toArray(GeneralName[]::new);
        b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(san));
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        b.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        return b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(key)).getEncoded();
    }

    static Material load(byte[] pkcs8, byte[] der) throws Exception {
        PrivateKey k = privateKey(pkcs8);
        X509Certificate c = certificate(der);
        // The pair must match: sign and verify a probe rather than trusting the store.
        var s = java.security.Signature.getInstance("SHA256withECDSA");
        s.initSign(k);
        byte[] probe = "difme fix edge key check".getBytes(StandardCharsets.US_ASCII);
        s.update(probe);
        byte[] sig = s.sign();
        s.initVerify(c.getPublicKey());
        s.update(probe);
        if (!s.verify(sig)) throw new IllegalStateException("edge key and certificate do not match");
        return new Material(k, c, false);
    }

    private static X509Certificate certificate(byte[] der) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    /** SHA-256 of the certificate new handshakes get. */
    public String fingerprint() throws Exception {
        return fingerprint(certs.now().cert());
    }

    private static String fingerprint(X509Certificate c) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
    }

    /** The certificate in use and, once there is one, the next: partners pin both. */
    public String pem() throws Exception {
        Generations g = certs;
        return pem(g.now().cert()) + (g.next() == null ? "" : pem(g.next().cert()));
    }

    private static String pem(X509Certificate c) throws Exception {
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(c.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }

    /** Opens the TLS listener (TLS 1.3 only) and accepts on a virtual thread; returns the bound port. */
    public int listen(InetSocketAddress at) throws IOException {
        SSLServerSocket s = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
        s.setEnabledProtocols(new String[] {"TLSv1.3"});
        s.setNeedClientAuth(false);
        s.bind(at, 128);
        listener = s;
        Thread.ofVirtual().name("tls-edge-accept").start(() -> {
            while (!s.isClosed()) {
                try {
                    Socket c = s.accept();
                    if (!slots.tryAcquire()) {   // over capacity: refuse rather than queue (ADR-017 bounded resources)
                        c.close();
                        continue;
                    }
                    Thread.ofVirtual().start(() -> {
                        sessions.incrementAndGet();
                        try {
                            relay((SSLSocket) c);
                        } finally {
                            sessions.decrementAndGet();
                            slots.release();
                        }
                    });
                } catch (IOException e) {
                    if (!s.isClosed()) System.err.println("hsm: tls edge: accept: " + e.getMessage());
                }
            }
        });
        return s.getLocalPort();
    }

    public void close() throws IOException {
        if (listener != null) listener.close();
    }

    private void relay(SSLSocket client) {
        try (client) {
            client.setSoTimeout(10_000);   // the handshake must finish in 10 s
            client.startHandshake();
            client.setSoTimeout(idleMillis);   // FIX heartbeats keep a live session well inside this
            try (Socket up = new Socket()) {
                up.connect(new InetSocketAddress(upstreamHost, upstreamPort), 5_000);
                up.setSoTimeout(idleMillis);
                up.setTcpNoDelay(true);
                client.setTcpNoDelay(true);
                Thread back = Thread.ofVirtual().start(() -> pump(up, client));
                pump(client, up);
                back.join(idleMillis);
            }
        } catch (IOException e) {
            // handshake failures (wrong protocol, no TLS 1.3, scanners) and closed sessions: nothing to keep
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Copies one direction until EOF or error, then closes both sockets so the other direction ends too. */
    private static void pump(Socket from, Socket to) {
        byte[] buf = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            // either side went away
        } finally {
            try { from.close(); } catch (IOException ignored) {}
            try { to.close(); } catch (IOException ignored) {}
        }
    }

    void handle(HttpExchange x) throws IOException {
        try (x) {
            byte[] body;
            int status;
            String type = "text/plain";
            if (!"GET".equals(x.getRequestMethod())) {
                status = 405;
                body = "method not allowed\n".getBytes(StandardCharsets.US_ASCII);
            } else if ("/v1/tls-edge/certificate".equals(x.getRequestURI().getPath())) {
                status = 200;
                type = "application/x-pem-file";
                body = pem().getBytes(StandardCharsets.US_ASCII);
                Generations g = certs;
                x.getResponseHeaders().add("X-Certificate-Sha256", fingerprint(g.now().cert()));
                if (g.next() != null) {
                    x.getResponseHeaders().add("X-Next-Certificate-Sha256", fingerprint(g.next().cert()));
                    x.getResponseHeaders().add("X-Next-Certificate-From", g.switchAt().toString());
                }
            } else if ("/metrics".equals(x.getRequestURI().getPath())) {
                status = 200;
                type = "text/plain; version=0.0.4";
                body = ("# HELP " + EXPIRES + " when the newest certificate of the FIX edge expires (Unix time)\n# TYPE " + EXPIRES + " gauge\n"
                        + EXPIRES + " " + certs.newest().getNotAfter().getTime() / 1000 + "\n# TYPE " + SESSIONS + " gauge\n" + SESSIONS + " " + sessions.get() + "\n")
                        .getBytes(StandardCharsets.US_ASCII);
            } else if ("/healthz".equals(x.getRequestURI().getPath())) {
                status = 200;
                body = "ok\n".getBytes(StandardCharsets.US_ASCII);
            } else {
                status = 404;
                body = "not found\n".getBytes(StandardCharsets.US_ASCII);
            }
            x.getResponseHeaders().add("Content-Type", type);
            x.sendResponseHeaders(status, body.length);
            x.getResponseBody().write(body);
        } catch (Exception e) {
            x.sendResponseHeaders(500, -1);
        }
    }
}
