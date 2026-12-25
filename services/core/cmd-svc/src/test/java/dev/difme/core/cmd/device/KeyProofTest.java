package dev.difme.core.cmd.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The proof of real phones, and what somebody without such a phone might send instead. */
class KeyProofTest {
    private static final byte[] CHALLENGE = "90578e1d-f5bf-4ccf-a27f-a4f4d89ee21f".getBytes(), OLD = "challenge".getBytes();
    private static final String PACKAGE = "com.google.android.attestation";
    private final KeyProof proof = new KeyProof();
    private List<X509Certificate> phone;

    @BeforeEach
    void setUp() throws Exception {
        phone = chain("genuine-phone.pem");
        proof.mode = "record";
        proof.packages = Optional.of(List.of(PACKAGE));
        proof.signers = Optional.of(List.of(signer()));
        proof.revokedUrl = Optional.empty();
        proof.metrics = new SimpleMeterRegistry();
        proof.start();
    }

    private static String signer() { return HexFormat.of().formatHex(java.util.Base64.getDecoder().decode("EDk47kU35Z6O55L2VFBPuDRvxrNG0LvEQV/DOfz8jsE=")); }

    private static List<X509Certificate> chain(String name) throws Exception {
        try (var in = KeyProofTest.class.getResourceAsStream("/key-proof/" + name)) {
            List<X509Certificate> l = new ArrayList<>();
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) l.add((X509Certificate) c);
            return l;
        }
    }

    private static byte[] key(X509Certificate c) {
        byte[] spki = c.getPublicKey().getEncoded();
        return Arrays.copyOfRange(spki, spki.length - 65, spki.length);
    }

    private static List<byte[]> der(List<X509Certificate> l) throws GeneralSecurityException {
        List<byte[]> out = new ArrayList<>();
        for (X509Certificate c : l) out.add(c.getEncoded());
        return out;
    }

    private String refused(byte[] challenge, List<X509Certificate> l) {
        return assertThrows(GeneralSecurityException.class, () -> proof.check(challenge, key(l.getFirst()), der(l))).getMessage();
    }

    @Test
    void aGenuinePhoneShowsWhereItsKeyIs() throws Exception {
        assertEquals("STRONGBOX", proof.check(CHALLENGE, key(phone.getFirst()), der(phone)));
    }

    @Test
    void anythingElseIsRefused() throws Exception {
        assertTrue(refused("another".getBytes(), phone).contains("another phone"));
        assertTrue(assertThrows(GeneralSecurityException.class, () -> proof.check(CHALLENGE, new byte[65], der(phone))).getMessage().contains("another key"));
        assertTrue(refused(CHALLENGE, phone.subList(0, 4)).contains("broken"));
        Set<String> roots = proof.roots;
        proof.roots = Set.of();
        assertTrue(refused(CHALLENGE, phone).contains("not from a root"));
        proof.roots = roots;
        assertTrue(refused(CHALLENGE, List.of(phone.get(0), phone.get(2), phone.get(3), phone.get(4))).contains("broken"));
        List<X509Certificate> unlocked = chain("unlocked-phone.pem");
        proof.packages = Optional.of(List.of("com.google.wireless.android.security.attestationverifier.collector"));
        assertTrue(refused(OLD, unlocked).contains("not its maker's"));
        assertTrue(refused(CHALLENGE, phone).contains("another app"));
        proof.packages = Optional.of(List.of(PACKAGE));
        proof.signers = Optional.of(List.of("00".repeat(32)));
        assertTrue(refused(CHALLENGE, phone).contains("another app"));
        // broken bytes are no proof, and no error either
        proof.signers = Optional.of(List.of(signer()));
        assertNull(proof.holder("phone-1", key(phone.getFirst()), der(phone)), "the sample was not made for phone-1");
        assertNull(proof.holder("phone-1", key(phone.getFirst()), List.of(new byte[] {48, 1}, new byte[0])));
        assertNull(proof.holder("phone-1", key(phone.getFirst()), List.of()));
    }

    /** The owner of a genuine phone has its chip sign a certificate of their own that says what they like. */
    @Test
    void aStatementSignedByAPhonesOwnKeyIsRefused(@TempDir Path dir) throws Exception {
        String statement = "1.3.6.1.4.1.11129.2.1.17=" + HexFormat.of().formatHex(statement(phone.getFirst()));
        tool(dir, "-genkeypair", "-alias", "root", "-dname", "CN=root", "-ext", "bc:c");
        for (String a : List.of("mid", "leaf")) tool(dir, "-genkeypair", "-alias", a, "-dname", "CN=" + a);
        for (String[] s : new String[][] {{"mid", "root"}, {"leaf", "mid"}}) {
            tool(dir, "-certreq", "-alias", s[0], "-file", dir.resolve(s[0] + ".csr").toString());
            tool(dir, "-gencert", "-alias", s[1], "-infile", dir.resolve(s[0] + ".csr").toString(), "-outfile", dir.resolve(s[0] + ".der").toString(), "-ext", statement);
        }
        tool(dir, "-exportcert", "-alias", "root", "-file", dir.resolve("root.der").toString());
        List<X509Certificate> made = new ArrayList<>();
        for (String a : List.of("leaf", "mid", "root"))
            made.add((X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(Files.newInputStream(dir.resolve(a + ".der"))));
        Set<String> roots = new HashSet<>(proof.roots);
        roots.add(HexFormat.of().formatHex(made.getLast().getPublicKey().getEncoded()));
        proof.roots = roots;
        assertEquals("STRONGBOX", proof.check(CHALLENGE, key(made.get(1)), der(made.subList(1, 3))), "what the chip itself signed is good");
        assertTrue(refused(CHALLENGE, made).contains("phone's own key"));
    }

    private static byte[] statement(X509Certificate c) {
        byte[] wrapped = c.getExtensionValue("1.3.6.1.4.1.11129.2.1.17");   // an OCTET STRING of more than 255 bytes, or of up to 255
        return Arrays.copyOfRange(wrapped, 2 + ((wrapped[1] & 0x80) == 0 ? 0 : wrapped[1] & 0x7f), wrapped.length);
    }

    private static void tool(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
        cmd.addAll(List.of(args));
        cmd.addAll(List.of("-keystore", dir.resolve("k.p12").toString(), "-storepass", "test-only"));
        if (args[0].equals("-genkeypair")) cmd.addAll(List.of("-keyalg", "EC", "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA"));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), said);
    }

    @Test
    void aChipWhoseKeysLeakedIsNotBelieved() throws Exception {
        String[] list = {"{\"entries\":{\"" + phone.get(1).getSerialNumber().toString(16) + "\":{\"status\":\"REVOKED\"}}}"};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            x.sendResponseHeaders(list[0] == null ? 503 : 200, 0);
            if (list[0] != null) x.getResponseBody().write(list[0].getBytes());
            x.close();
        });
        s.start();
        try {
            proof.revokedUrl = Optional.of("http://127.0.0.1:" + s.getAddress().getPort() + "/status");
            assertTrue(refused(CHALLENGE, phone).contains("leaked"));
            KeyProof fresh = new KeyProof();
            fresh.mode = "require";
            fresh.packages = proof.packages;
            fresh.signers = proof.signers;
            fresh.revokedUrl = proof.revokedUrl;
            fresh.metrics = proof.metrics;
            fresh.start();
            list[0] = null;   // not known is not a yes
            assertThrows(IllegalStateException.class, () -> fresh.check(CHALLENGE, key(phone.getFirst()), der(phone)));
            list[0] = "{\"entries\":{}}";
            assertEquals("STRONGBOX", fresh.check(CHALLENGE, key(phone.getFirst()), der(phone)));
        } finally {
            s.stop(0);
        }
    }

    @Test
    void requiringItNeedsEverythingItIsCheckedAgainst() {
        proof.mode = "require";
        assertThrows(IllegalStateException.class, proof::start);
        proof.mode = "sometimes";
        assertThrows(IllegalStateException.class, proof::start);
    }

    /** The phone's side (edge/core hardware.rs) works out the same. */
    @Test
    void theChallengeIsThePhones() throws Exception {
        assertEquals("7f00bc193f6576c75db55fb985f5d40444c9139e4b2c3355c80d7b375986f560", HexFormat.of().formatHex(KeyProof.challenge("d")));
    }
}
