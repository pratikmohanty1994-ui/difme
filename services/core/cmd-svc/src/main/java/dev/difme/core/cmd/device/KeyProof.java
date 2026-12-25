package dev.difme.core.cmd.device;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Whether a phone's key is in its chip (ADR-016): Android Key Attestation. When the chip makes the key it signs a
 * certificate about it, whose chain ends at a root of Google's: which chip holds the key, which app asked for it, and
 * that the phone runs the maker's own system. A copied key can't have one, nor can a key made in the app's storage.
 *
 * <p>The proof needs no fresh number from the bank: it is about the very key that is linked, and whoever repeats
 * somebody else's proof can sign nothing with the key it names.
 */
@ApplicationScoped
public class KeyProof {
    private static final Logger LOG = Logger.getLogger(KeyProof.class);
    private static final String EXTENSION = "1.3.6.1.4.1.11129.2.1.17";
    private static final int MOST = 8, SIGN = 2, VERIFY = 3, GENERATED = 0, VERIFIED = 0;
    private static final Duration ASK_AGAIN = Duration.ofHours(24), STILL_GOOD = Duration.ofDays(7);

    /** "record": a phone without a proof is linked too, and it is written down. "require": it is not. */
    @ConfigProperty(name = "difme.phones.key-proof") String mode;
    @ConfigProperty(name = "difme.phones.app-packages") Optional<List<String>> packages;
    /** SHA-256 of the certificates that sign the app, hex. */
    @ConfigProperty(name = "difme.phones.app-signers") Optional<List<String>> signers;
    /** Google's list of chips whose keys leaked, or a mirror of it. */
    @ConfigProperty(name = "difme.phones.revoked-url") Optional<String> revokedUrl;
    @Inject MeterRegistry metrics;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    Set<String> roots;
    private record Revoked(Set<String> serials, Instant at) {}
    private Revoked revoked;

    @PostConstruct
    void start() {
        if (!Set.of("record", "require").contains(mode)) throw new IllegalStateException("difme.phones.key-proof: record or require");
        if (required() && (packages.isEmpty() || signers.isEmpty() || revokedUrl.isEmpty()))
            throw new IllegalStateException("difme.phones.key-proof=require needs app-packages, app-signers and revoked-url");
        try (InputStream in = KeyProof.class.getResourceAsStream("/android-attestation-roots.json")) {
            Set<String> keys = new HashSet<>();
            CertificateFactory f = CertificateFactory.getInstance("X.509");
            for (JsonNode pem : new ObjectMapper().readTree(in))
                keys.add(hex(f.generateCertificate(new ByteArrayInputStream(pem.asText().getBytes(StandardCharsets.US_ASCII))).getPublicKey().getEncoded()));
            roots = keys;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("the attestation roots", e);
        }
    }

    public boolean required() { return "require".equals(mode); }

    /** What the app gives the chip to put into the proof: the phone's name at the bank. */
    static byte[] challenge(String device) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(("difme-phone-key/1\n" + device).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // every JDK has it
        }
    }

    /** Where the key is: "STRONGBOX" or "TEE"; null when the phone did not show it. */
    public String holder(String device, byte[] key, List<byte[]> chain) {
        String held = null, why = "none given";
        if (chain != null && !chain.isEmpty()) {
            try {
                held = check(challenge(device), key, chain);
            } catch (GeneralSecurityException | IllegalArgumentException | IndexOutOfBoundsException | java.util.NoSuchElementException | ArithmeticException e) {
                why = e.getMessage();
                LOG.infof("the proof of phone %s's key is no good: %s", device, why);
            }
        }
        metrics.counter("difme_phone_key_proofs_total", "held", held == null ? "unproven" : held.toLowerCase(Locale.ROOT)).increment();
        return held;
    }

    String check(byte[] challenge, byte[] key, List<byte[]> chain) throws GeneralSecurityException {
        if (packages.isEmpty() || signers.isEmpty()) throw new GeneralSecurityException("the bank's app is not configured");
        if (chain.size() < 2 || chain.size() > MOST) throw new GeneralSecurityException("a chain of 2 to " + MOST + " certificates");
        CertificateFactory f = CertificateFactory.getInstance("X.509");
        List<X509Certificate> certs = new ArrayList<>();
        for (byte[] der : chain) certs.add((X509Certificate) f.generateCertificate(new ByteArrayInputStream(der)));
        X509Certificate leaf = certs.getFirst();
        byte[] spki = leaf.getPublicKey().getEncoded();
        if (spki.length != 91 || !Arrays.equals(key, Arrays.copyOfRange(spki, 26, 91))) throw new GeneralSecurityException("about another key");
        for (int i = 0; i < certs.size(); i++) {
            X509Certificate c = certs.get(i), by = certs.get(Math.min(i + 1, certs.size() - 1));
            if (!c.getIssuerX500Principal().equals(by.getSubjectX500Principal())) throw new GeneralSecurityException("the chain is broken");
            c.verify(by.getPublicKey());
            // a key in a chip can sign what its owner likes, a certificate too: only the first may speak about a key
            if (i > 0 && c.getExtensionValue(EXTENSION) != null) throw new GeneralSecurityException("signed by a phone's own key");
        }
        if (!roots.contains(hex(certs.getLast().getPublicKey().getEncoded()))) throw new GeneralSecurityException("not from a root of Google's");
        String held = read(challenge, leaf, certs);
        Set<String> bad = revoked();
        for (X509Certificate c : certs)
            if (bad.contains(c.getSerialNumber().toString(16)) || bad.contains(c.getSerialNumber().toString())) throw new GeneralSecurityException("its chip's keys leaked");
        return held;
    }

    /** The chip's statement: KeyDescription of the Android key attestation schema. */
    private String read(byte[] challenge, X509Certificate leaf, List<X509Certificate> certs) throws GeneralSecurityException {
        byte[] ext = leaf.getExtensionValue(EXTENSION);
        if (ext == null) throw new GeneralSecurityException("says nothing about its key");
        List<Der> d = new Der(new Der(ext, 0, ext.length).first().content()).first().list();
        int level = d.get(1).number();
        if (level != 1 && level != 2 || d.get(3).number() != level) throw new GeneralSecurityException("the key is not in a chip");
        if (!Arrays.equals(challenge, d.get(4).content())) throw new GeneralSecurityException("made for another phone");
        Der system = d.get(6), chip = d.get(7);
        // what the chip itself enforces: it made the key, for signing alone
        if (chip.tagged(702).number() != GENERATED) throw new GeneralSecurityException("the key was not made in the chip");
        Set<Integer> purposes = chip.tagged(1).list().stream().map(Der::number).collect(Collectors.toSet());
        if (!purposes.contains(SIGN) || !Set.of(SIGN, VERIFY).containsAll(purposes)) throw new GeneralSecurityException("the key is not for signing alone");
        List<Der> boot = chip.tagged(704).list();
        if (boot.get(1).content()[0] == 0 || boot.get(2).number() != VERIFIED) throw new GeneralSecurityException("the phone runs a system that is not its maker's");
        // what the system says is as good as that system, which was checked in the line above
        List<Der> app = new Der(system.tagged(709).content()).first().list();
        Set<String> names = app.get(0).list().stream().map(p -> new String(p.list().getFirst().content(), StandardCharsets.UTF_8)).collect(Collectors.toSet());
        Set<String> by = app.get(1).list().stream().map(s -> hex(s.content())).collect(Collectors.toSet());
        if (names.isEmpty() || by.isEmpty() || !Set.copyOf(packages.get()).containsAll(names)
                || !signers.get().stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet()).containsAll(by))
            throw new GeneralSecurityException("made by another app: " + names);
        // Google's certificates for a chip live for weeks, and a phone may be linked long after its key was made
        Instant made = Instant.ofEpochMilli(new java.math.BigInteger(1, system.tagged(701).content()).longValueExact());
        if (made.isAfter(Instant.now().plus(Duration.ofDays(1)))) throw new GeneralSecurityException("made in the future");
        for (X509Certificate c : certs.subList(1, certs.size() - 1)) c.checkValidity(Date.from(made));
        return level == 2 ? "STRONGBOX" : "TEE";
    }

    /** The chips that are no longer believed; throws when that can't be known. */
    private synchronized Set<String> revoked() {
        if (revokedUrl.isEmpty()) return Set.of();
        Instant now = Instant.now();
        if (revoked != null && revoked.at().plus(ASK_AGAIN).isAfter(now)) return revoked.serials();
        try {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(revokedUrl.get())).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                JsonNode entries = r.statusCode() == 200 ? new ObjectMapper().readTree(in).path("entries") : null;
                if (entries == null || !entries.isObject()) throw new IOException("HTTP " + r.statusCode());
                Set<String> serials = new HashSet<>();
                entries.fieldNames().forEachRemaining(s -> serials.add(s.toLowerCase(Locale.ROOT)));
                revoked = new Revoked(serials, now);
            }
        } catch (IOException e) {
            LOG.warnf("the list of leaked chips: %s", e.getMessage());
            if (revoked == null || revoked.at().plus(STILL_GOOD).isBefore(now)) throw new IllegalStateException("the list of leaked chips can't be read", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return revoked.serials();
    }

    private static String hex(byte[] b) { return HexFormat.of().formatHex(b); }

    /** Just enough DER for the statement: definite lengths, tags of any size. */
    private record Der(byte[] all, int from, int to) {
        Der(byte[] all) { this(all, 0, all.length); }

        private record At(int tag, int start, int end) {}

        private At at(int i) {
            int tag = all[i++] & 0x1f;
            if (tag == 0x1f) {
                tag = 0;
                int b;
                do {
                    if (i >= to || tag > 0xffff) throw new IllegalArgumentException("not DER");
                    b = all[i++];
                    tag = tag << 7 | b & 0x7f;
                } while (b < 0);
            }
            if (i >= to) throw new IllegalArgumentException("not DER");
            int n = all[i++] & 0xff;
            if (n >= 0x80) {
                int bytes = n & 0x7f;
                if (bytes == 0 || bytes > 3 || i + bytes > to) throw new IllegalArgumentException("not DER");
                n = 0;
                while (bytes-- > 0) n = n << 8 | all[i++] & 0xff;
            }
            if (i + n > to) throw new IllegalArgumentException("not DER");
            return new At(tag, i, i + n);
        }

        private List<At> parts() {
            List<At> out = new ArrayList<>();
            for (int i = from; i < to; i = out.getLast().end()) out.add(at(i));
            return out;
        }

        /** The value itself, without its tag and length: {@code this} holds only contents. */
        Der first() {
            At a = at(from);
            return new Der(all, a.start(), a.end());
        }

        List<Der> list() { return parts().stream().map(a -> new Der(all, a.start(), a.end())).toList(); }

        /** The value under an explicit context tag. */
        Der tagged(int tag) {
            return parts().stream().filter(a -> a.tag() == tag).findFirst().map(a -> new Der(all, a.start(), a.end()).first())
                    .orElseThrow(() -> new IllegalArgumentException("the statement lacks [" + tag + "]"));
        }

        byte[] content() { return Arrays.copyOfRange(all, from, to); }

        int number() {
            if (to - from < 1 || to - from > 4) throw new IllegalArgumentException("not a small number");
            return new java.math.BigInteger(content()).intValueExact();
        }
    }
}
