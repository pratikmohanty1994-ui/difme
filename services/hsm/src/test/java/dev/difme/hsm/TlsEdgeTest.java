package dev.difme.hsm;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;

class TlsEdgeTest {
    /** A plain TCP echo server standing in for Artio's acceptor. */
    private static ServerSocket echo() throws Exception {
        ServerSocket s = new ServerSocket(0, 16, java.net.InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!s.isClosed()) {
                try {
                    Socket c = s.accept();
                    Thread.ofVirtual().start(() -> {
                        try (c) {
                            c.getInputStream().transferTo(c.getOutputStream());
                        } catch (Exception ignored) {
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
        return s;
    }

    private static SSLSocket connect(TlsEdge.Material trusted, int port, String name, String protocol) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("pinned", trusted.cert());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port);
        SSLParameters p = s.getSSLParameters();
        p.setServerNames(List.of(new SNIHostName(name)));
        p.setEndpointIdentificationAlgorithm("HTTPS");   // check the certificate's subjectAltName against the name
        p.setProtocols(new String[] {protocol});
        s.setSSLParameters(p);
        s.setSoTimeout(5_000);
        return s;
    }

    @Test
    void terminatesTls13WithThePinnedCertificateAndForwardsTheFixStream() throws Exception {
        TlsEdge.Material m = TlsEdge.generate(List.of("fix.difme.local"), 30);
        try (ServerSocket up = echo()) {
            TlsEdge edge = new TlsEdge(m, "127.0.0.1:" + up.getLocalPort(), 4, 30);
            int port = edge.listen(new InetSocketAddress("127.0.0.1", 0));
            try (SSLSocket s = connect(m, port, "fix.difme.local", "TLSv1.3")) {
                s.startHandshake();
                assertEquals("TLSv1.3", s.getSession().getProtocol());
                byte[] logon = "8=FIX.4.4\u00019=5\u000135=A\u000110=000\u0001".getBytes(StandardCharsets.US_ASCII);
                OutputStream out = s.getOutputStream();
                out.write(logon);
                out.flush();
                byte[] back = s.getInputStream().readNBytes(logon.length);
                assertArrayEquals(logon, back, "the plain FIX bytes reach the acceptor and its answer comes back");
            } finally {
                edge.close();
            }
        }
    }

    @Test
    void refusesTls12AndAnotherServerName() throws Exception {
        TlsEdge.Material m = TlsEdge.generate(List.of("fix.difme.local"), 30);
        try (ServerSocket up = echo()) {
            TlsEdge edge = new TlsEdge(m, "127.0.0.1:" + up.getLocalPort(), 4, 30);
            int port = edge.listen(new InetSocketAddress("127.0.0.1", 0));
            try {
                try (SSLSocket s = connect(m, port, "fix.difme.local", "TLSv1.2")) {
                    assertThrows(Exception.class, s::startHandshake, "TLS 1.2 is refused");
                }
                try (SSLSocket s = connect(m, port, "other.difme.local", "TLSv1.3")) {
                    assertThrows(SSLHandshakeException.class, s::startHandshake, "the certificate names fix.difme.local only");
                }
                TlsEdge.Material other = TlsEdge.generate(List.of("fix.difme.local"), 30);
                try (SSLSocket s = connect(other, port, "fix.difme.local", "TLSv1.3")) {
                    assertThrows(SSLHandshakeException.class, s::startHandshake, "a client pinning another certificate refuses this one");
                }
            } finally {
                edge.close();
            }
        }
    }

    @Test
    void certificateIsAServerLeafAndTheStoredPairMustMatch() throws Exception {
        TlsEdge.Material a = TlsEdge.generate(List.of("fix.difme.local", "fix.partner.example"), 365);
        assertEquals(-1, a.cert().getBasicConstraints(), "not a CA");
        assertTrue(a.cert().getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"), "serverAuth");
        assertEquals(2, a.cert().getSubjectAlternativeNames().size());
        TlsEdge.Material back = TlsEdge.load(a.key().getEncoded(), a.cert().getEncoded());
        assertFalse(back.generated());
        TlsEdge.Material b = TlsEdge.generate(List.of("fix.difme.local"), 365);
        assertThrows(IllegalStateException.class, () -> TlsEdge.load(b.key().getEncoded(), a.cert().getEncoded()));
    }

    @Test
    void namesAreDnsNamesOnly() {
        assertEquals(List.of("fix.difme.local"), TlsEdge.names(" FIX.difme.local ,"));
        assertThrows(IllegalArgumentException.class, () -> TlsEdge.names("fix.difme.local,CN=x"));
        assertThrows(IllegalArgumentException.class, () -> TlsEdge.names(""));
    }

    @Test
    void servesTheCertificateButNoKey() throws Exception {
        TlsEdge.Material m = TlsEdge.generate(List.of("fix.difme.local"), 30);
        TlsEdge edge = new TlsEdge(m, "127.0.0.1:1", 1, 30);
        var http = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", edge::handle);
        http.start();
        try {
            var c = java.net.http.HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + http.getAddress().getPort();
            var r = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/v1/tls-edge/certificate")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
            assertTrue(r.body().startsWith("-----BEGIN CERTIFICATE-----"));
            assertFalse(r.body().contains("PRIVATE"));
            assertEquals(edge.fingerprint(), r.headers().firstValue("X-Certificate-Sha256").orElseThrow());
            var pem = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(
                    new java.io.ByteArrayInputStream(r.body().getBytes(StandardCharsets.US_ASCII)));
            assertEquals(m.cert(), pem);
            assertEquals(404, c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/v1/tls-edge/key")).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
        } finally {
            http.stop(0);
        }
    }
}
