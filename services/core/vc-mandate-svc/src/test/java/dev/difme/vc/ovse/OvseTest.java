package dev.difme.vc.ovse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.AadhaarGuard;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.mdoc.Mdoc;
import dev.difme.vc.sdjwt.SdJwt;
import dev.difme.vc.store.Db;
import dev.difme.vc.uidai.AadhaarVc;
import dev.difme.vc.uidai.Sandbox;
import java.security.PublicKey;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** UIDAI sandbox → holder → OVSE, both formats, with the refusals ADR-034 §§7-9 call for. */
class OvseTest {
    static final String VERIFIER = "https://vc.difme.local/ovse";
    static int seq;
    static final java.util.regex.Pattern UUID_SHAPE = java.util.regex.Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final TestKeys.Key uidai = TestKeys.es256(), platform = TestKeys.ps256(), holder = TestKeys.es256();
    final List<String> logged = new ArrayList<>();
    final Handler capture = new Handler() {
        public void publish(LogRecord r) { logged.add(String.valueOf(r.getMessage()) + " " + java.util.Arrays.toString(r.getParameters())); }
        public void flush() {}
        public void close() {}
    };
    Db db;
    Sandbox sandbox;
    Ovse ovse;

    /** Stand-ins for the security module's ovse-subject (HMAC) and ovse-claims (AES-GCM) keys. */
    static Ovse.Keys localKeys() {
        byte[] k = new byte[32];
        new java.security.SecureRandom().nextBytes(k);
        return new Ovse.Keys() {
            public byte[] subjectMac(byte[] d) {
                try {
                    Mac m = Mac.getInstance("HmacSHA256");
                    m.init(new SecretKeySpec(k, "HmacSHA256"));
                    return m.doFinal(d);
                } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
            }
            public byte[] seal(byte[] pt, byte[] aad) {
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, new byte[12]));
                    c.updateAAD(aad);
                    return c.doFinal(pt);
                } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
            }
        };
    }

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:ovse" + (++seq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2, dev.difme.vc.store.VcSchema.DDL);
        sandbox = new Sandbox(db, signerWithKid(uidai), () -> uidai.pair().getPublic(), () -> null, now::get,
                new Sandbox.Config("https://uidai-sandbox.difme.local", "https://uidai-sandbox.difme.local/uidai-sandbox"));
        ovse = new Ovse(db, new SandboxTrust(sandbox), localKeys(), platform.signer(), now::get, new Ovse.Config(VERIFIER, 60, 300));
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void tearDown() {
        Logger.getLogger("").removeHandler(capture);
        db.close();
    }

    static dev.difme.vc.jose.Signer signerWithKid(TestKeys.Key k) {
        return new dev.difme.vc.jose.Signer() {
            public String alg() { return "ES256"; }
            public String kid() { return "uidai-sandbox"; }
            public byte[] sign(byte[] in) { return k.signer().sign(in); }
        };
    }

    String sdJwt(String resident) { return sandbox.issue(resident, "dc+sd-jwt", holder.jwk()).credential(); }

    String present(String cred, Set<String> reveal, String nonce) {
        return SdJwt.present(cred, reveal, holder.signer(), VERIFIER, nonce, now.get());
    }

    static final Set<String> OPENING = Set.of("ResidentName", "Dob", "Gender", "Address", "MaskedUID", "Pincode");

    @Test
    void sandboxCredentialFollowsWhatUidaiPublishes() {
        String cred = sdJwt("sbx-asha");
        Jws.Parsed j = Jws.parse(SdJwt.Parts.of(cred).jwt());
        assertEquals("vc+sd-jwt", j.header().path("typ").asText());
        assertEquals("ES256", j.header().path("alg").asText());
        assertEquals("uidai-sandbox", j.header().path("kid").asText());
        assertEquals("SHA-256", j.payload().path("_sd_alg").asText());
        assertNotEquals(AadhaarVc.UIDAI_ISS, j.payload().path("iss").asText(), "the sandbox never claims to be UIDAI");
        assertTrue(j.payload().path("status").asText().startsWith("https://uidai-sandbox.difme.local/uidai-sandbox/credentials/status/"));
        for (String plain : List.of("id", "iat", "exp", "cnf")) assertTrue(j.payload().has(plain), plain);
        assertFalse(j.payload().has("ResidentName"), "claims are disclosures only");
        for (String d : SdJwt.Parts.of(cred).disclosures()) assertTrue(AadhaarVc.CLAIMS.contains(SdJwt.Disclosure.parse(d).name()));
        assertThrows(IllegalArgumentException.class, () -> new Sandbox(db, signerWithKid(uidai), () -> null, () -> null, now::get,
                new Sandbox.Config(AadhaarVc.UIDAI_ISS, "x")));
        assertThrows(Sandbox.Problem.class, () -> sandbox.issue("sbx-nobody", "dc+sd-jwt", holder.jwk()));
        assertThrows(Sandbox.Problem.class, () -> sandbox.issue("sbx-asha", "dc+sd-jwt", platform.jwk()), "EC P-256 holders only");
    }

    @Test
    void accountOpeningVerifiesKeepsOnlyThePurposeAndSignsAReceipt() {
        Ovse.Result r = ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), OPENING, "nonce-0000000001"), "account_opening", "nonce-0000000001");
        assertTrue(r.verified());
        assertTrue(r.simulated());
        assertEquals("Asha Verma", r.claims().path("ResidentName").asText());
        assertEquals("xxxxxxxx4821", r.claims().path("MaskedUID").asText());
        assertEquals(OPENING.size(), r.claims().size());
        Jws.Parsed receipt = Jws.verify(r.consent_receipt(), platform.pair().getPublic());
        assertEquals(Ovse.RECEIPT_TYP, receipt.header().path("typ").asText());
        assertEquals(r.consent_receipt_id(), receipt.payload().path("jti").asText());
        assertEquals("account_opening", receipt.payload().path("purpose").asText());
        assertEquals(r.subject_digest(), receipt.payload().path("subject_digest").asText());
        assertFalse(receipt.payload().toString().contains("Asha"), "a receipt names claims, never their values");
        // the subject digest is stable for this holder at this OVSE
        Ovse.Result again = ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), OPENING, "nonce-0000000002"), "account_opening", "nonce-0000000002");
        assertEquals(r.subject_digest(), again.subject_digest());
    }

    @Test
    void partnerKycTakesAnAdultAndAMaskedUidOnly() {
        Ovse.Result r = ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), Set.of("AgeAbove18", "MaskedUID"), "nonce-0000000050"), "partner_kyc", "nonce-0000000050");
        assertTrue(r.verified());
        assertEquals(Set.of("AgeAbove18", "MaskedUID"), names(r.claims().fieldNames()));
        assertProblem(422, "over_disclosure", () -> ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), Set.of("AgeAbove18", "MaskedUID", "ResidentName"),
                "nonce-0000000051"), "partner_kyc", "nonce-0000000051"));
        assertProblem(422, "missing claims", () -> ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), Set.of("AgeAbove18"), "nonce-0000000052"), "partner_kyc", "nonce-0000000052"));
    }

    private static Set<String> names(java.util.Iterator<String> it) {
        Set<String> s = new java.util.TreeSet<>();
        it.forEachRemaining(s::add);
        return s;
    }

    @Test
    void refusals() {
        String cred = sdJwt("sbx-asha");
        assertProblem(422, "over_disclosure", () -> ovse.verify("dc+sd-jwt", present(cred, Set.of("AgeAbove18", "Dob"), "nonce-0000000010"), "age_check", "nonce-0000000010"));
        assertProblem(422, "missing claims", () -> ovse.verify("dc+sd-jwt", present(cred, Set.of("ResidentName"), "nonce-0000000011"), "account_opening", "nonce-0000000011"));
        assertProblem(422, "nonce", () -> ovse.verify("dc+sd-jwt", present(cred, Set.of("AgeAbove18"), "nonce-0000000012"), "age_check", "nonce-0000000099"));
        String p = present(cred, Set.of("AgeAbove18"), "nonce-0000000013");
        ovse.verify("dc+sd-jwt", p, "age_check", "nonce-0000000013");
        assertProblem(422, "nonce already used", () -> ovse.verify("dc+sd-jwt", p, "age_check", "nonce-0000000013"));
        String foreign = SdJwt.present(cred, Set.of("AgeAbove18"), holder.signer(), "https://other-verifier", "nonce-0000000014", now.get());
        assertProblem(422, "aud", () -> ovse.verify("dc+sd-jwt", foreign, "age_check", "nonce-0000000014"));
        String stolen = SdJwt.present(cred, Set.of("AgeAbove18"), TestKeys.es256().signer(), VERIFIER, "nonce-0000000015", now.get());
        assertProblem(422, "signature", () -> ovse.verify("dc+sd-jwt", stolen, "age_check", "nonce-0000000015"));
        assertProblem(400, "purpose", () -> ovse.verify("dc+sd-jwt", p, "marketing", "nonce-0000000016"));
        assertProblem(400, "format", () -> ovse.verify("jwt_vc", p, "age_check", "nonce-0000000017"));
        // another issuer's credential, even well formed
        ObjectNode c = Jwk.JSON.createObjectNode().put("iss", "https://rogue.example").put("AgeAbove18", true);
        String rogue = SdJwt.issue(c, List.of("AgeAbove18"), holder.jwk(), Jwk.JSON.createObjectNode().put("typ", "vc+sd-jwt"), "SHA-256", TestKeys.es256().signer());
        assertProblem(422, "not trusted", () -> ovse.verify("dc+sd-jwt", SdJwt.present(rogue, Set.of("AgeAbove18"), holder.signer(), VERIFIER, "nonce-0000000018", now.get()),
                "age_check", "nonce-0000000018"));
    }

    @Test
    void liveStatusIsCheckedEveryTime() {
        Sandbox.Issued i = sandbox.issue("sbx-ravi", "dc+sd-jwt", holder.jwk());
        ovse.verify("dc+sd-jwt", present(i.credential(), Set.of("AgeAbove18"), "nonce-0000000020"), "age_check", "nonce-0000000020");
        sandbox.setStatus(i.credential_id(), "suspended");
        assertProblem(422, "credential suspended", () -> ovse.verify("dc+sd-jwt", present(i.credential(), Set.of("AgeAbove18"), "nonce-0000000021"), "age_check", "nonce-0000000021"));
        sandbox.setStatus(i.credential_id(), "revoked");
        assertProblem(422, "credential revoked", () -> ovse.verify("dc+sd-jwt", present(i.credential(), Set.of("AgeAbove18"), "nonce-0000000022"), "age_check", "nonce-0000000022"));
        assertThrows(Sandbox.Problem.class, () -> sandbox.setStatus(i.credential_id(), "active"), "revocation is final");
    }

    @Test
    void mdocPresentationForAnAgeCheck() {
        String issuerSigned = sandbox.issue("sbx-meera", "mso_mdoc", holder.jwk()).credential();
        String dr = Mdoc.present(B64.dec(issuerSigned), AadhaarVc.MDOC_DOCTYPE, Set.of("AgeAbove18"), holder.signer(), VERIFIER, "nonce-0000000030");
        Ovse.Result r = ovse.verify("mso_mdoc", dr, "age_check", "nonce-0000000030");
        assertFalse(r.claims().path("AgeAbove18").asBoolean(), "sbx-meera is under 18: the OVSE reports it, the caller decides");
        String opening = Mdoc.present(B64.dec(issuerSigned), AadhaarVc.MDOC_DOCTYPE, Set.of("ResidentName", "Dob", "Gender", "Address", "MaskedUID", "PinCode"),
                holder.signer(), VERIFIER, "nonce-0000000031");
        Ovse.Result o = ovse.verify("mso_mdoc", opening, "account_opening", "nonce-0000000031");
        assertEquals("600004", o.claims().path("Pincode").asText(), "the mdoc PinCode element maps to the SD-JWT claim name");
    }

    @Test
    void withdrawingConsentDeletesTheClaimsAndSignsADeletionReceipt() throws Exception {
        Ovse.Result r = ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), OPENING, "nonce-0000000040"), "account_opening", "nonce-0000000040");
        assertEquals(1, count("SELECT COUNT(*) FROM vc_ovse_consent WHERE id = '" + r.consent_receipt_id() + "'"));
        Ovse.Deletion d = ovse.withdraw(r.consent_receipt_id());
        assertEquals(0, count("SELECT COUNT(*) FROM vc_ovse_consent WHERE id = '" + r.consent_receipt_id() + "'"));
        Jws.Parsed j = Jws.verify(d.jws(), platform.pair().getPublic());
        assertEquals(Ovse.DELETION_TYP, j.header().path("typ").asText());
        assertEquals(r.consent_receipt_id(), j.payload().path("receipt_id").asText());
        assertEquals(OPENING.size(), j.payload().path("claims").size());
        assertProblem(404, "no consent", () -> ovse.withdraw(r.consent_receipt_id()));
        assertEquals("withdrawn", Jws.verify(ovse.deletion(r.consent_receipt_id()).jws(), platform.pair().getPublic()).payload().path("reason").asText());
    }

    /** ADR-034 §9: a consent past its retention is deleted by the purge, with a signed receipt the principal can fetch. */
    @Test
    void consentsPastTheirRetentionArePurgedWithASignedReceipt() throws Exception {
        Ovse.Result r = ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), OPENING, "nonce-0000000060"), "account_opening", "nonce-0000000060");
        ovse.purgeExpired(100); // anything already due from other tests
        assertEquals(0, ovse.purgeExpired(100), "nothing due before the retention ends");
        assertEquals(1, count("SELECT COUNT(*) FROM vc_ovse_consent WHERE id = '" + r.consent_receipt_id() + "'"));
        assertProblem(404, "no deletion", () -> ovse.deletion(r.consent_receipt_id()));
        long retain = Ovse.PURPOSES.get("account_opening").retainSeconds();
        now.addAndGet(retain + 1);
        try {
            assertEquals(1, ovse.purgeExpired(100));
            assertEquals(0, ovse.purgeExpired(100), "a consent is purged once");
            assertEquals(0, count("SELECT COUNT(*) FROM vc_ovse_consent WHERE id = '" + r.consent_receipt_id() + "'"));
            Ovse.Deletion d = ovse.deletion(r.consent_receipt_id());
            Jws.Parsed j = Jws.verify(d.jws(), platform.pair().getPublic());
            assertEquals("retention", j.payload().path("reason").asText());
            assertEquals(OPENING.size(), j.payload().path("claims").size());
            assertProblem(404, "no consent", () -> ovse.withdraw(r.consent_receipt_id()));
        } finally {
            now.addAndGet(-(retain + 1));
        }
    }

    /** ADR-034 §8: nothing stored or logged by these flows could be an Aadhaar number, and one offered is refused. */
    @Test
    void noAadhaarNumberInStoresOrLogs() throws Exception {
        ovse.verify("dc+sd-jwt", present(sdJwt("sbx-asha"), OPENING, "nonce-0000000050"), "account_opening", "nonce-0000000050");
        String issuerSigned = sandbox.issue("sbx-ravi", "mso_mdoc", holder.jwk()).credential();
        ovse.verify("mso_mdoc", Mdoc.present(B64.dec(issuerSigned), AadhaarVc.MDOC_DOCTYPE, Set.of("AgeAbove18"), holder.signer(), VERIFIER, "nonce-0000000051"),
                "age_check", "nonce-0000000051");
        // a credential carrying a 12-digit number in a disclosed claim (assembled here, never written out as a literal)
        String twelve = String.join(" ", "2" + "345", "6789", "0123");
        ObjectNode c = Jwk.JSON.createObjectNode().put("iss", sandbox.issuer()).put("status", "x").put("AgeAbove18", twelve);
        IssuerTrust permissive = new IssuerTrust() {
            public boolean knows(String iss) { return true; }
            public PublicKey key(String iss, String kid) { return uidai.pair().getPublic(); }
            public List<PublicKey> mdocKeys() { return List.of(); }
            public String status(String iss, String url) { return "active"; }
            public boolean simulated(String iss) { return true; }
        };
        Ovse lax = new Ovse(db, permissive, localKeys(), platform.signer(), now::get, new Ovse.Config(VERIFIER, 60, 300));
        String bad = SdJwt.issue(c, List.of("AgeAbove18"), holder.jwk(), Jwk.JSON.createObjectNode().put("typ", "vc+sd-jwt"), "SHA-256", uidai.signer());
        assertProblem(422, "Aadhaar number", () -> lax.verify("dc+sd-jwt", SdJwt.present(bad, Set.of("AgeAbove18"), holder.signer(), VERIFIER, "nonce-0000000052",
                now.get()), "age_check", "nonce-0000000052"));
        for (String table : List.of("vc_ovse_consent", "vc_ovse_nonce", "uidai_sbx_credential", "vc_outbox", "vc_idem")) {
            // row ids are random UUIDs, whose last group is 12 hex characters: about 1 in 300 is all digits and shaped
            // like an Aadhaar number. They are identifiers, not personal data, so they are taken out before the scan.
            for (String row : rows("SELECT * FROM " + table)) {
                String scanned = UUID_SHAPE.matcher(row).replaceAll("<uuid>");
                assertFalse(AadhaarGuard.matches(scanned), table + ": " + row.length() + " chars");
            }
        }
        for (String l : logged) assertFalse(AadhaarGuard.matches(l), "log line");
    }

    @Test
    void guardPattern() {
        assertTrue(AadhaarGuard.matches(String.join("", "2" + "345", "6789", "0123")));
        assertTrue(AadhaarGuard.matches("uid " + String.join("-", "9" + "876", "5432", "1098") + "."));
        assertFalse(AadhaarGuard.matches("xxxxxxxx4821"));
        assertFalse(AadhaarGuard.matches(String.join("", "1" + "234", "5678", "9012")), "Aadhaar numbers never start with 0 or 1");
        assertFalse(AadhaarGuard.matches("1800000000123"), "a 13-digit run is not one");
        JsonNode n = Jwk.JSON.createObjectNode().set("a", Jwk.JSON.createArrayNode().add(String.join(" ", "3" + "456", "7890", "1234")));
        assertTrue(AadhaarGuard.matches(n));
    }

    private static void assertProblem(int status, String fragment, Runnable r) {
        Mandates.Problem p = assertThrows(Mandates.Problem.class, r::run);
        assertEquals(status, p.status, p.getMessage());
        assertTrue(p.getMessage().contains(fragment), p.getMessage());
    }

    private int count(String sql) {
        return db.tx(c -> {
            try (ResultSet r = c.createStatement().executeQuery(sql)) {
                r.next();
                return r.getInt(1);
            }
        });
    }

    private List<String> rows(String sql) {
        return db.tx(c -> {
            List<String> out = new ArrayList<>();
            try (ResultSet r = c.createStatement().executeQuery(sql)) {
                int n = r.getMetaData().getColumnCount();
                while (r.next()) {
                    StringBuilder b = new StringBuilder();
                    for (int i = 1; i <= n; i++) b.append(r.getString(i)).append('|');
                    out.add(b.toString());
                }
            }
            return out;
        });
    }
}
