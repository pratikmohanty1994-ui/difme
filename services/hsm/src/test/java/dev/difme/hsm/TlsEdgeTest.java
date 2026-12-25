package dev.difme.hsm;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    /** The key release store: what exists can be read, never replaced (the create-only role). */
    private static final class Kept implements TlsEdge.Store {
        final Map<String, byte[]> entries = new HashMap<>();
        String refuse = "";

        @Override
        public byte[] fetch(String name) {
            byte[] v = entries.get(name);
            return v == null ? null : v.clone();
        }

        @Override
        public void create(String name, byte[] value) throws IOException {
            if (name.equals(refuse) || entries.containsKey(name)) throw new IOException("OpenBao create " + name + ": HTTP 403");
            entries.put(name, value.clone());
        }
    }

    private static final List<String> NAMES = List.of("fix.difme.local");

    private static TlsEdge.Material kept(Kept store, String sfx) throws Exception {
        return TlsEdge.load(store.fetch("key" + sfx), store.fetch("cert" + sfx));
    }

    /** A store whose first certificate, already near its end, expires in {@code days}. */
    private static Kept endingIn(int days) throws Exception {
        Kept store = new Kept();
        TlsEdge.Material m = TlsEdge.generate(NAMES, days);
        store.create("key", m.key().getEncoded());
        store.create("cert", m.cert().getEncoded());
        return store;
    }

    private static void echoes(SSLSocket s, String text) throws Exception {
        byte[] b = text.getBytes(StandardCharsets.US_ASCII);
        s.getOutputStream().write(b);
        s.getOutputStream().flush();
        assertArrayEquals(b, s.getInputStream().readNBytes(b.length));
    }

    @Test
    void renewsWithoutEndingAnOpenSession() throws Exception {
        Kept store = endingIn(10);
        Instant now = Instant.now();
        try (ServerSocket up = echo()) {
            TlsEdge edge = TlsEdge.open(store, NAMES, now, "127.0.0.1:" + up.getLocalPort(), 8, 30);
            int port = edge.listen(new InetSocketAddress("127.0.0.1", 0));
            TlsEdge.Material first = kept(store, "");
            try (SSLSocket open = connect(first, port, "fix.difme.local", "TLSv1.3")) {
                echoes(open, "before");
                assertTrue(edge.renew(store, NAMES, now), "within 30 days of the end: the next one is made");
                TlsEdge.Material second = kept(store, "-g2");
                assertNotEquals(first.cert().getPublicKey(), second.cert().getPublicKey(), "a new key, not only a new certificate");
                assertTrue(edge.pem().startsWith(pem(first)) && edge.pem().endsWith(pem(second)), "partners can pin both");
                assertFalse(edge.renew(store, NAMES, now), "nothing more to do");
                try (SSLSocket s = connect(first, port, "fix.difme.local", "TLSv1.3")) {
                    echoes(s, "partners who haven't pinned the next one yet still get in");
                }
                assertTrue(edge.renew(store, NAMES, now.plus(Duration.ofDays(10)).minusSeconds(1800)), "the first one is about to end");
                assertEquals(pem(second), edge.pem());
                try (SSLSocket s = connect(second, port, "fix.difme.local", "TLSv1.3")) {
                    echoes(s, "new sessions get the next certificate");
                }
                try (SSLSocket s = connect(first, port, "fix.difme.local", "TLSv1.3")) {
                    assertThrows(SSLHandshakeException.class, s::startHandshake, "and no longer the first");
                }
                echoes(open, "the session opened before goes on");
            } finally {
                edge.close();
            }
        }
    }

    private static String pem(TlsEdge.Material m) throws Exception {
        return new TlsEdge(m, "127.0.0.1:1", 1, 1).pem();
    }

    @Test
    void followsTheCalendarAndFindsItsPlaceAfterARestart() throws Exception {
        Kept store = new Kept();
        Instant t0 = Instant.now(), end = t0.plus(Duration.ofDays(TlsEdge.VALID_DAYS));
        TlsEdge edge = TlsEdge.open(store, NAMES, t0, "127.0.0.1:1", 1, 1);
        assertEquals(Set.of("key", "cert"), store.entries.keySet());
        assertFalse(edge.renew(store, NAMES, end.minus(Duration.ofDays(31))));
        assertTrue(edge.renew(store, NAMES, end.minus(Duration.ofDays(29))));
        String first = pem(kept(store, "")), second = pem(kept(store, "-g2"));
        assertEquals(first + second, edge.pem());
        // made a day late: partners still get their 23 days, so the switch is a day late too
        assertFalse(edge.renew(store, NAMES, end.minus(Duration.ofDays(6)).minus(Duration.ofHours(2))));
        assertEquals(first + second, TlsEdge.open(store, NAMES, end.minus(Duration.ofDays(20)), "127.0.0.1:1", 1, 1).pem(), "restarted between the two");
        assertTrue(edge.renew(store, NAMES, end.minus(Duration.ofDays(6))));
        assertEquals(second, edge.pem());
        assertEquals(second, TlsEdge.open(store, NAMES, end.minus(Duration.ofDays(5)), "127.0.0.1:1", 1, 1).pem(), "restarted after the switch");
        assertTrue(edge.renew(store, NAMES, end.plus(Duration.ofDays(310))), "and the year after");
        assertEquals(Set.of("key", "cert", "key-g2", "cert-g2", "key-g3", "cert-g3"), store.entries.keySet());
    }

    @Test
    void twoInstancesAndAnInterruptedRenewalEndUpWithOneCertificate() throws Exception {
        Kept store = endingIn(10);
        Instant now = Instant.now();
        TlsEdge a = TlsEdge.open(store, NAMES, now, "127.0.0.1:1", 1, 1), b = TlsEdge.open(store, NAMES, now, "127.0.0.1:1", 1, 1);
        store.refuse = "cert-g2";   // the key is stored, then the store is away
        String before = a.pem();
        assertThrows(IOException.class, () -> a.renew(store, NAMES, now));
        assertEquals(before, a.pem(), "goes on with what it has");
        store.refuse = "";
        byte[] key = store.fetch("key-g2");
        assertTrue(b.renew(store, NAMES, now), "completes it with the key that is there");
        assertTrue(a.renew(store, NAMES, now));
        assertArrayEquals(key, store.fetch("key-g2"));
        assertEquals(b.pem(), a.pem());
        // both make one at the same moment: the loser takes the winner's
        Kept race = endingIn(10);
        TlsEdge c = TlsEdge.open(race, NAMES, now, "127.0.0.1:1", 1, 1), d = TlsEdge.open(race, NAMES, now, "127.0.0.1:1", 1, 1);
        assertTrue(c.renew(race, NAMES, now));
        TlsEdge.Store late = new TlsEdge.Store() {
            int asked;

            @Override
            public byte[] fetch(String name) {
                return asked++ < 2 ? null : race.fetch(name);   // looked before the other had stored anything
            }

            @Override
            public void create(String name, byte[] value) throws Exception {
                race.create(name, value);
            }
        };
        assertTrue(d.renew(late, NAMES, now));
        assertEquals(c.pem(), d.pem());
        store.entries.remove("key-g2");
        assertThrows(IllegalStateException.class, () -> TlsEdge.open(store, NAMES, now, "127.0.0.1:1", 1, 1), "a certificate whose key is gone");
    }

    @Test
    void saysWhenTheNewestCertificateExpires() throws Exception {
        Kept store = endingIn(10);
        TlsEdge edge = TlsEdge.open(store, NAMES, Instant.now(), "127.0.0.1:1", 1, 1);
        var http = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", edge::handle);
        http.start();
        try (var c = java.net.http.HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + http.getAddress().getPort();
            for (String sfx : List.of("", "-g2")) {
                String body = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/metrics")).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString()).body();
                assertTrue(body.contains("\ndifme_tls_edge_certificate_expires_seconds " + kept(store, sfx).cert().getNotAfter().getTime() / 1000 + "\n"), body);
                edge.renew(store, NAMES, Instant.now());
            }
            var r = c.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/v1/tls-edge/certificate")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(2, r.body().split("BEGIN CERTIFICATE").length - 1);
            assertTrue(r.headers().firstValue("X-Next-Certificate-Sha256").isPresent());
            assertTrue(Instant.parse(r.headers().firstValue("X-Next-Certificate-From").orElseThrow()).isAfter(Instant.now().plus(Duration.ofDays(9))));
        } finally {
            http.stop(0);
        }
    }
}
