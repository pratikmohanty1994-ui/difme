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
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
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
 * The certificate is public and is served at {@code GET /v1/tls-edge/certificate} (PEM) so partners can pin it; the key
 * has no export path. The key store the TLS stack reads is built in memory, never written to disk.
 */
public final class TlsEdge {
    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$");

    /** The edge's key and certificate. */
    public record Material(PrivateKey key, X509Certificate cert, boolean generated) {}

    private final SSLContext tls;
    private final X509Certificate cert;
    private final String upstreamHost;
    private final int upstreamPort;
    private final Semaphore slots;
    private final int idleMillis;
    private volatile ServerSocket listener;

    public TlsEdge(Material m, String upstream, int maxConnections, int idleSeconds) throws Exception {
        this.cert = m.cert();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        char[] pw = new char[0];
        ks.setKeyEntry("edge", m.key(), pw, new java.security.cert.Certificate[] {m.cert()});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
        kmf.init(ks, pw);
        tls = SSLContext.getInstance("TLSv1.3");
        tls.init(kmf.getKeyManagers(), null, new SecureRandom());
        int c = upstream.lastIndexOf(':');
        if (c < 1) throw new IllegalArgumentException("TLS_EDGE_UPSTREAM must be host:port");
        upstreamHost = upstream.substring(0, c);
        upstreamPort = Integer.parseInt(upstream.substring(c + 1));
        slots = new Semaphore(maxConnections);
        idleMillis = idleSeconds * 1000;
    }

    /** Starts TLS edge mode: key release, the TLS listener and the certificate endpoint. */
    public static HttpServer start(Map<String, String> env) throws Exception {
        String prefix = env.getOrDefault("HSM_KBS_PREFIX", "difme/fix-edge");
        KbsClient kbs = new KbsClient(env.get("HSM_KBS_URL"), env.getOrDefault("HSM_TEE_SVN", "12"));
        byte[] key = KeyRelease.fetch(kbs, prefix + "/key"), der = KeyRelease.fetch(kbs, prefix + "/cert");
        Material m;
        if (key == null && der == null) {
            if (env.get("HSM_BOOTSTRAP_OPENBAO") == null)
                throw new IllegalStateException("edge key missing in the key release store and bootstrap not enabled");
            KeyRelease.OpenBao bao = KeyRelease.OpenBao.login(env.get("HSM_BOOTSTRAP_OPENBAO"), env.getOrDefault("HSM_BOOTSTRAP_ROLE", "fix-edge-bootstrap"),
                    Files.readString(Path.of(env.getOrDefault("HSM_BOOTSTRAP_JWT", "/var/run/secrets/openbao/token"))).trim());
            m = generate(names(env.getOrDefault("TLS_EDGE_NAMES", "fix.difme.local")), 365);
            byte[] pk = m.key().getEncoded();
            bao.create("kbs/" + prefix + "/key", pk);
            Arrays.fill(pk, (byte) 0);
            bao.create("kbs/" + prefix + "/cert", m.cert().getEncoded());
        } else if (key == null || der == null) {
            throw new IllegalStateException("edge " + (key == null ? "key" : "certificate") + " missing while the other exists: refusing to replace it");
        } else {
            m = load(key, der);
            Arrays.fill(key, (byte) 0);
        }
        TlsEdge edge = new TlsEdge(m, env.getOrDefault("TLS_EDGE_UPSTREAM", "exchange-svc.core-platform.svc:9878"),
                Integer.parseInt(env.getOrDefault("TLS_EDGE_MAX_CONNECTIONS", "256")), Integer.parseInt(env.getOrDefault("TLS_EDGE_IDLE_SECONDS", "300")));
        String[] lp = env.getOrDefault("TLS_EDGE_LISTEN", "0.0.0.0:9878").split(":");
        edge.listen(new InetSocketAddress(lp[0], Integer.parseInt(lp[1])));
        System.out.println("hsm: tls edge mode: key released by attestation from " + env.get("HSM_KBS_URL") + " (" + prefix + ")"
                + (m.generated() ? " (first start: generated in the module, stored create-only)" : "") + "; certificate sha256 " + edge.fingerprint()
                + ", valid to " + m.cert().getNotAfter().toInstant() + "; forwarding to " + edge.upstreamHost + ":" + edge.upstreamPort);
        System.out.flush();
        String[] hp = env.getOrDefault("HSM_ADDR", "127.0.0.1:8700").split(":");
        HttpServer http = HttpServer.create(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 0);
        http.createContext("/", edge::handle);
        http.start();
        return http;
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
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair kp = g.generateKeyPair();
        X500Name subject = new X500Name("CN=" + names.get(0) + ",O=DIFME FIX edge");
        long now = System.currentTimeMillis();
        byte[] serial = new byte[16];
        new SecureRandom().nextBytes(serial);
        var b = new JcaX509v3CertificateBuilder(subject, new BigInteger(1, serial), new Date(now - 3_600_000L), new Date(now + days * 86_400_000L), subject, kp.getPublic());
        GeneralName[] san = names.stream().map(n -> new GeneralName(GeneralName.dNSName, n)).toArray(GeneralName[]::new);
        b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(san));
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        b.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        byte[] der = b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())).getEncoded();
        return new Material(kp.getPrivate(), certificate(der), true);
    }

    static Material load(byte[] pkcs8, byte[] der) throws Exception {
        PrivateKey k = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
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

    public String fingerprint() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }

    public String pem() throws Exception {
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded())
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
                        try {
                            relay((SSLSocket) c);
                        } finally {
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
                x.getResponseHeaders().add("X-Certificate-Sha256", fingerprint());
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
