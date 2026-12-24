package dev.difme.vc.issuer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.sdjwt.SdJwt;
import dev.difme.vc.status.StatusList;
import dev.difme.vc.store.Db;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The pre-authorized code flow end to end, and each refusal OpenID4VCI 1.0 names. */
class Oid4vciTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String ISS = "https://vc.difme.local";
    static int seq;
    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final TestKeys.Key platform = TestKeys.ps256(), wallet = TestKeys.es256();
    final DigiLockerPort.Mock locker = new DigiLockerPort.Mock();
    Db db;
    Oid4vci vci;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:vci" + (++seq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2, dev.difme.vc.store.VcSchema.DDL);
        vci = new Oid4vci(db, new BuiltinIssuer(platform.signer(), ISS), locker, now::get, new Oid4vci.Config(ISS, 2, 1024, 600, 300, 300, 60, 5));
    }

    @AfterEach
    void tearDown() { db.close(); }

    static ObjectNode account() {
        return M.createObjectNode().put("account_ref", "XXXXXX4821").put("ifsc", "DIFM0000001").put("account_type", "savings")
                .put("holder_name", "Asha Rao").put("opened_on", "2026-12-06").put("kyc_path", "CAPPED_OTP_EKYC");
    }

    String proof(TestKeys.Key k, String nonce, String aud) {
        ObjectNode h = M.createObjectNode().put("typ", Oid4vci.PROOF_TYP);
        h.set("jwk", k.jwk());
        ObjectNode p = M.createObjectNode().put("aud", aud).put("iat", now.get()).put("nonce", nonce);
        return Jws.sign(h, p, k.signer());
    }

    ObjectNode request(String config, String... proofs) {
        ObjectNode r = M.createObjectNode().put("credential_configuration_id", config);
        var a = r.putObject("proofs").putArray("jwt");
        for (String p : proofs) a.add(p);
        return r;
    }

    String redeem(Oid4vci.Offer o) {
        JsonNode offer = vci.offer(o.offer_id());
        String code = offer.path("grants").path(Oid4vci.PRE_AUTH).path("pre-authorized_code").asText();
        return vci.token(Oid4vci.PRE_AUTH, code, o.tx_code()).path("access_token").asText();
    }

    static String err(Runnable r) {
        try {
            r.run();
            return "none";
        } catch (Oid4vci.Error e) {
            return e.error;
        }
    }

    @Test
    void preAuthorizedFlowIssuesAKeyBoundSdJwtVc() throws Exception {
        Oid4vci.Offer o = vci.createOffer("BankAccountVC", account(), true, false, true);
        assertTrue(o.offer_link().startsWith("openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2F"));
        assertTrue(o.tx_code().matches("[0-9]{6}"));
        JsonNode offer = vci.offer(o.offer_id());
        assertEquals(ISS, offer.path("credential_issuer").asText());
        assertEquals(6, offer.path("grants").path(Oid4vci.PRE_AUTH).path("tx_code").path("length").asInt());
        String code = offer.path("grants").path(Oid4vci.PRE_AUTH).path("pre-authorized_code").asText();
        String token = vci.token(Oid4vci.PRE_AUTH, code, o.tx_code()).path("access_token").asText();
        assertEquals("invalid_grant", err(() -> vci.token(Oid4vci.PRE_AUTH, code, o.tx_code()))); // single use
        Oid4vci.Answer a = vci.credential(token, request("BankAccountVC", proof(wallet, vci.nonce(), ISS)));
        assertEquals(200, a.status());
        String cred = a.body().path("credentials").get(0).path("credential").asText();
        // the wallet can present it; the verifier sees the issuer, vct, status and only what was revealed
        String vp = SdJwt.present(cred, Set.of("ifsc", "kyc_path"), wallet.signer(), "https://rp.example", "n-0123456789abcdef", now.get());
        SdJwt.Verified v = SdJwt.verify(vp, platform.pair().getPublic(), new SdJwt.Expect("dc+sd-jwt", "https://rp.example", "n-0123456789abcdef", now.get(), 60, 300));
        assertEquals(ISS + "/vct/BankAccountVC", v.claims().path("vct").asText());
        assertEquals("DIFM0000001", v.claims().path("ifsc").asText());
        assertFalse(v.claims().has("holder_name"));
        assertEquals(ISS + "/status/2", v.claims().path("status").path("status_list").path("uri").asText());
        // claims are not kept after issuance; DigiLocker got a pointer only
        db.tx(c -> {
            try (var r = c.createStatement().executeQuery("SELECT claims FROM vc_vci_offer")) {
                r.next();
                assertNull(r.getString(1));
            }
            try (var r = c.createStatement().executeQuery("SELECT digilocker_ref FROM vc_vci_credential")) {
                r.next();
                assertTrue(r.getString(1).startsWith("simulated-dl-"));
                assertEquals("BankAccountVC", locker.get(r.getString(1))[0]);
            }
            return null;
        });
        // notification, then revocation shows in the status list
        String nid = a.body().path("notification_id").asText();
        vci.notification(token, M.createObjectNode().put("notification_id", nid).put("event", "credential_accepted"));
        assertEquals("invalid_notification_id", err(() -> vci.notification(token, M.createObjectNode().put("notification_id", "x").put("event", "credential_accepted"))));
        String credId = v.claims().path("jti").asText();
        int idx = v.claims().path("status").path("status_list").path("idx").asInt();
        vci.setStatus(credId, StatusList.INVALID);
        assertEquals(StatusList.INVALID, vci.statusList(2).get(idx));
        assertEquals(409, status(() -> vci.setStatus(credId, StatusList.VALID)));
        assertEquals("credential_request_denied", err(() -> vci.credential(token, request("BankAccountVC", proof(wallet, vci.nonce(), ISS)))));
    }

    static int status(Runnable r) {
        try {
            r.run();
            return 0;
        } catch (Mandates.Problem p) {
            return p.status;
        }
    }

    @Test
    void proofRules() {
        Oid4vci.Offer o = vci.createOffer("BankAccountVC", account(), false, false, false);
        assertNull(o.tx_code());
        String token = redeem(o);
        assertEquals("invalid_token", err(() -> vci.credential("nope", request("BankAccountVC", "a.b.c"))));
        assertEquals("invalid_nonce", err(() -> vci.credential(token, request("BankAccountVC", proof(wallet, "not-a-nonce", ISS)))));
        assertEquals("invalid_proof", err(() -> vci.credential(token, request("BankAccountVC", proof(wallet, vci.nonce(), "https://other")))));
        String used = vci.nonce();
        // wrong typ
        ObjectNode h = M.createObjectNode().put("typ", "JWT");
        h.set("jwk", wallet.jwk());
        String badTyp = Jws.sign(h, M.createObjectNode().put("aud", ISS).put("iat", now.get()).put("nonce", used), wallet.signer());
        assertEquals("invalid_proof", err(() -> vci.credential(token, request("BankAccountVC", badTyp))));
        // iss present for anonymous access
        ObjectNode h2 = M.createObjectNode().put("typ", Oid4vci.PROOF_TYP);
        h2.set("jwk", wallet.jwk());
        String withIss = Jws.sign(h2, M.createObjectNode().put("aud", ISS).put("iat", now.get()).put("nonce", vci.nonce()).put("iss", "client"), wallet.signer());
        assertEquals("invalid_proof", err(() -> vci.credential(token, request("BankAccountVC", withIss))));
        // signed by another key than the one in the header
        ObjectNode h3 = M.createObjectNode().put("typ", Oid4vci.PROOF_TYP);
        h3.set("jwk", TestKeys.es256().jwk());
        String forged = Jws.sign(h3, M.createObjectNode().put("aud", ISS).put("iat", now.get()).put("nonce", vci.nonce()), wallet.signer());
        assertEquals("invalid_proof", err(() -> vci.credential(token, request("BankAccountVC", forged))));
        // request shape
        assertEquals("invalid_proof", err(() -> vci.credential(token, request("BankAccountVC", proof(wallet, vci.nonce(), ISS), proof(wallet, vci.nonce(), ISS)))));
        assertEquals("unknown_credential_configuration", err(() -> vci.credential(token, request("NoSuchVC", proof(wallet, vci.nonce(), ISS)))));
        assertEquals("credential_request_denied", err(() -> vci.credential(token, request("SIPMandateVC", proof(wallet, vci.nonce(), ISS)))));
        ObjectNode both = request("BankAccountVC", proof(wallet, vci.nonce(), ISS)).put("credential_identifier", "x");
        assertEquals("invalid_credential_request", err(() -> vci.credential(token, both)));
        ObjectNode enc = request("BankAccountVC", proof(wallet, vci.nonce(), ISS));
        enc.putObject("credential_response_encryption").put("enc", "A256GCM");
        assertEquals("invalid_encryption_parameters", err(() -> vci.credential(token, enc)));
        // a nonce is spent once
        String n = vci.nonce();
        assertEquals(200, vci.credential(token, request("BankAccountVC", proof(wallet, n, ISS))).status());
    }

    @Test
    void txCodeAndExpiry() {
        Oid4vci.Offer o = vci.createOffer("BankAccountVC", account(), true, false, false);
        String code = vci.offer(o.offer_id()).path("grants").path(Oid4vci.PRE_AUTH).path("pre-authorized_code").asText();
        String wrong = o.tx_code().equals("000000") ? "111111" : "000000";
        assertEquals("invalid_grant", err(() -> vci.token(Oid4vci.PRE_AUTH, code, wrong)));
        assertEquals("invalid_grant", err(() -> vci.token(Oid4vci.PRE_AUTH, code, null)));
        assertEquals("invalid_grant", err(() -> vci.token(Oid4vci.PRE_AUTH, code, wrong)));
        // third wrong code withdrew the offer; the right one no longer works
        assertEquals("invalid_grant", err(() -> vci.token(Oid4vci.PRE_AUTH, code, o.tx_code())));
        assertEquals("unsupported_grant_type", err(() -> vci.token("authorization_code", code, null)));
        Oid4vci.Offer late = vci.createOffer("BankAccountVC", account(), false, false, false);
        now.addAndGet(601);
        assertEquals(404, status(() -> vci.offer(late.offer_id())));
    }

    @Test
    void deferredIssuanceWaitsForTheFlow() {
        ObjectNode partial = account().put("kyc_path", "FULL_KYC_VCIP");
        Oid4vci.Offer o = vci.createOffer("BankAccountVC", partial, false, true, false);
        String token = redeem(o);
        Oid4vci.Answer a = vci.credential(token, request("BankAccountVC", proof(wallet, vci.nonce(), ISS)));
        assertEquals(202, a.status());
        String txn = a.body().path("transaction_id").asText();
        assertEquals(5, a.body().path("interval").asInt());
        assertEquals(202, vci.deferred(token, M.createObjectNode().put("transaction_id", txn)).status());
        assertEquals("invalid_transaction_id", err(() -> vci.deferred(token, M.createObjectNode().put("transaction_id", "nope"))));
        vci.ready(o.offer_id(), account().put("kyc_path", "FULL_KYC_VCIP").put("bank_name", "DIFME Bank"));
        Oid4vci.Answer done = vci.deferred(token, M.createObjectNode().put("transaction_id", txn));
        assertEquals(200, done.status());
        assertNotNull(done.body().path("notification_id").asText(null));
        assertEquals("invalid_transaction_id", err(() -> vci.deferred(token, M.createObjectNode().put("transaction_id", txn))));
    }

    @Test
    void offersAreCheckedAndNeverCarryAadhaarNumbers() {
        assertEquals(422, status(() -> vci.createOffer("BankAccountVC", M.createObjectNode().put("ifsc", "X"), false, false, false)));
        assertEquals(422, status(() -> vci.createOffer("NoSuchVC", account(), false, false, false)));
        assertEquals(422, status(() -> vci.createOffer("BankAccountVC", account().put("branch", "ref 2345 6789 0123"), false, false, false)));
        assertEquals(422, status(() -> vci.createOffer("BankAccountVC", account().put("extra", "x"), false, false, false)));
        ObjectNode agreement = M.createObjectNode().put("agreement_ref", "agr-1").put("title", "SIP terms").put("executed_at", "2026-12-06T10:00:00Z");
        agreement.putArray("parties").add("did:web:vc.difme.local");
        agreement.putArray("relatedResource").addObject().put("id", "https://vc.difme.local/docs/agr-1.pdf").put("digestSRI", "sha256-bad");
        assertEquals(422, status(() -> vci.createOffer("ExecutedAgreementVC", agreement, false, false, false)));
        ((ObjectNode) agreement.path("relatedResource").get(0)).put("digestSRI",
                "sha256-" + java.util.Base64.getEncoder().encodeToString(B64.sha256("pdf".getBytes())));
        assertNotNull(vci.createOffer("ExecutedAgreementVC", agreement, false, false, false).offer_id());
        JsonNode md = vci.metadata();
        assertEquals(6, md.path("credential_configurations_supported").size());
        assertEquals("dc+sd-jwt", md.path("credential_configurations_supported").path("SIPMandateVC").path("format").asText());
        assertEquals(List.of("ES256"), List.of(md.path("credential_configurations_supported").path("SIPMandateVC").path("proof_types_supported")
                .path("jwt").path("proof_signing_alg_values_supported").get(0).asText()));
    }

    @Test
    void sunbirdRcAdapterReadsTheRegistryAnswer() {
        SunbirdRcAdapter a = new SunbirdRcAdapter(new BuiltinIssuer(platform.signer(), ISS), "http://registry:8081", "IssuedCredential", () -> null);
        ObjectNode ans = M.createObjectNode();
        ans.putObject("result").putObject("IssuedCredential").put("osid", "1-9d6099fc");
        assertEquals("1-9d6099fc", a.osid(ans));
        assertEquals("sunbird-rc", a.name());
    }
}
