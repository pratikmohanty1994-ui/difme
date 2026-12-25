package dev.difme.vc.ovse;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.sdjwt.SdJwt;
import dev.difme.vc.store.Db;
import dev.difme.vc.uidai.Sandbox;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** OpenID4VP 1.0 request → wallet direct_post → relying party result, over the OVSE checks (ADR-039). */
class Oid4vpTest {
    static final String DID = "did:web:vc.difme.local";
    static int seq;
    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final TestKeys.Key uidai = TestKeys.es256(), platform = TestKeys.ps256(), holder = TestKeys.es256(), verifier = TestKeys.es256();
    Db db;
    Sandbox sandbox;
    Oid4vp vp;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:oid4vp" + (++seq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2, dev.difme.vc.store.VcSchema.DDL);
        sandbox = new Sandbox(db, OvseTest.signerWithKid(uidai), () -> uidai.pair().getPublic(), () -> null, now::get,
                new Sandbox.Config("https://uidai-sandbox.difme.local", "https://uidai-sandbox.difme.local/uidai-sandbox"));
        Ovse ovse = new Ovse(db, new SandboxTrust(sandbox), OvseTest.localKeys(), platform.signer(), now::get,
                new Ovse.Config("https://vc.difme.local/ovse", 60, 300));
        vp = new Oid4vp(db, ovse, "https://vc.difme.local/", DID, requests(verifier), verifier.pair()::getPublic, now::get);
    }

    /** The request key as the security module gives it: named by its label. */
    static Signer requests(TestKeys.Key k) {
        return new Signer() {
            public String alg() { return "ES256"; }
            public String kid() { return "vp-request"; }
            public byte[] sign(byte[] in) { return k.signer().sign(in); }
        };
    }

    @AfterEach
    void tearDown() { db.close(); }

    static Map<String, String> link(String link) {
        assertTrue(link.startsWith("openid4vp://?"));
        Map<String, String> m = new LinkedHashMap<>();
        for (String kv : URI.create(link).getRawQuery().split("&")) {
            int i = kv.indexOf('=');
            m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    /** What the wallet reads: the request behind the link, checked under the key the platform's DID document names. */
    Map<String, String> params(String link) {
        Map<String, String> l = link(link);
        String uri = l.get("request_uri");
        String jwt = vp.requestObject(uri.substring(uri.lastIndexOf('/') + 1));
        JsonNode m = vp.didDocument().path("verificationMethod").get(0);
        Jws.Parsed j = Jws.verify(jwt, Jwk.toKey(m.path("publicKeyJwk")));
        assertEquals(m.path("id").asText(), j.header().path("kid").asText());
        assertEquals(l.get("client_id"), j.payload().path("client_id").asText());
        Map<String, String> out = new LinkedHashMap<>();
        j.payload().fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString()));
        return out;
    }

    String credential() { return sandbox.issue("sbx-asha", "dc+sd-jwt", holder.jwk()).credential(); }

    Map<String, String> answer(Map<String, String> req, Set<String> reveal, String aud, String nonce) {
        String pres = SdJwt.present(credential(), reveal, holder.signer(), aud, nonce, now.get());
        Map<String, String> f = new HashMap<>();
        f.put("vp_token", Jwk.JSON.createObjectNode().set(Oid4vp.QUERY_ID, Jwk.JSON.createArrayNode().add(pres)).toString());
        f.put("state", req.get("state"));
        return f;
    }

    static final Set<String> REQUIRED = Set.of("ResidentName", "Dob", "Gender", "Address", "MaskedUID");

    @Test
    void requestFollowsTheSpecificationsShape() throws Exception {
        Oid4vp.Created c = vp.create("account_opening", null);
        Map<String, String> p = params(c.authorization_request());
        String ru = "https://vc.difme.local/oid4vp/response/" + c.request_id();
        assertEquals("decentralized_identifier:" + DID, p.get("client_id"), "Client Identifier Prefix decentralized_identifier (5.9.3)");
        assertEquals(p.get("client_id"), c.client_id());
        assertEquals(Set.of("client_id", "request_uri"), link(c.authorization_request()).keySet(), "nothing unsigned in the link");
        assertEquals("https://vc.difme.local/oid4vp/request/" + c.request_id(), link(c.authorization_request()).get("request_uri"));
        assertEquals("https://self-issued.me/v2", p.get("aud"));
        assertEquals(String.valueOf(now.get() + 300), p.get("exp"));
        assertEquals("oauth-authz-req+jwt", Jws.parse(vp.requestObject(c.request_id())).header().path("typ").asText());
        assertEquals(ru, p.get("response_uri"));
        assertEquals("vp_token", p.get("response_type"));
        assertEquals("direct_post", p.get("response_mode"));
        assertFalse(p.containsKey("redirect_uri"), "redirect_uri must not be present with response_uri");
        assertTrue(p.get("nonce").matches("[A-Za-z0-9_-]{43}"));
        assertTrue(p.get("state").matches("[A-Za-z0-9_-]{43}"));
        JsonNode q = Jwk.JSON.readTree(p.get("dcql_query"));
        JsonNode cred = q.path("credentials").get(0);
        assertEquals("aadhaar", cred.path("id").asText());
        assertEquals("dc+sd-jwt", cred.path("format").asText());
        assertEquals(Oid4vp.AADHAAR_VCT, cred.path("meta").path("vct_values").get(0).asText());
        assertEquals(10, cred.path("claims").size(), "5 required + 5 optional, each with an id (claim_sets present)");
        for (JsonNode cl : cred.path("claims")) assertEquals(cl.path("id").asText(), cl.path("path").get(0).asText());
        assertEquals(2, cred.path("claim_sets").size());
        assertEquals(REQUIRED.size(), cred.path("claim_sets").get(1).size(), "the required claims alone as the fallback set");
        assertEquals(c.expires_at(), now.get() + 300);
    }

    @Test
    void theDidDocumentPublishesOnlyTheRequestKey() {
        JsonNode d = vp.didDocument();
        assertEquals(DID, d.path("id").asText());
        assertEquals(1, d.path("verificationMethod").size());
        JsonNode m = d.path("verificationMethod").get(0);
        assertEquals(DID + "#vp-request", m.path("id").asText());
        assertEquals(DID, m.path("controller").asText());
        assertEquals(m.path("id"), d.path("authentication").get(0));
        assertEquals(verifier.jwk().path("x"), m.path("publicKeyJwk").path("x"));
        assertFalse(m.path("publicKeyJwk").has("d"));
    }

    @Test
    void aRequestIsServedOnlyWhileItCanBeAnswered() {
        Oid4vp.Created c = vp.create("age_check", null);
        assertEquals(vp.requestObject(c.request_id()), vp.requestObject(c.request_id()), "signed once");
        vp.respond(c.request_id(), Map.of("error", "access_denied", "state", params(c.authorization_request()).get("state")));
        assertEquals(404, assertThrows(Oid4vp.WalletError.class, () -> vp.requestObject(c.request_id())).status);
        Oid4vp.Created late = vp.create("age_check", null);
        now.addAndGet(301);
        assertEquals(404, assertThrows(Oid4vp.WalletError.class, () -> vp.requestObject(late.request_id())).status);
    }

    @Test
    void noRequestWithoutASignatureAndNoOtherHostsDid() {
        Signer down = new Signer() {
            public String alg() { return "ES256"; }
            public String kid() { return "vp-request"; }
            public byte[] sign(byte[] in) { throw new IllegalStateException("security module unreachable"); }
        };
        Oid4vp off = new Oid4vp(db, null, "https://vc.difme.local", DID, down, () -> null, now::get);
        assertEquals(503, assertThrows(Mandates.Problem.class, () -> off.create("age_check", null)).status);
        assertThrows(IllegalArgumentException.class, () -> new Oid4vp(db, null, "https://vc.difme.local", "did:web:bank.example", down, () -> null, now::get));
        assertDoesNotThrow(() -> new Oid4vp(db, null, "http://localhost:8095", "did:web:localhost%3A8095", down, () -> null, now::get));
    }

    @Test
    void walletAnswersAndTheRelyingPartyCollectsOnce() {
        Oid4vp.Created c = vp.create("account_opening", "https://bank.difme.local/opened");
        Map<String, String> p = params(c.authorization_request());
        var out = vp.respond(c.request_id(), answer(p, REQUIRED, p.get("client_id"), p.get("nonce")));
        String redirect = out.path("redirect_uri").asText();
        assertTrue(redirect.startsWith("https://bank.difme.local/opened#response_code="));
        String code = redirect.substring(redirect.indexOf('=') + 1);
        assertThrows(Mandates.Problem.class, () -> vp.result(c.request_id(), null), "the response code is required (14.2)");
        assertThrows(Mandates.Problem.class, () -> vp.result(c.request_id(), "x" + code));
        JsonNode r = vp.result(c.request_id(), code);
        assertEquals("verified", r.path("status").asText());
        assertEquals(REQUIRED.size(), r.path("result").path("claims").size());
        assertTrue(r.path("result").path("consent_receipt_id").isTextual());
        Mandates.Problem gone = assertThrows(Mandates.Problem.class, () -> vp.result(c.request_id(), code));
        assertEquals(410, gone.status, "claims are handed over once");
        Oid4vp.WalletError again = assertThrows(Oid4vp.WalletError.class, () -> vp.respond(c.request_id(), answer(p, REQUIRED, p.get("client_id"), p.get("nonce"))));
        assertEquals("invalid_request", again.error);
    }

    @Test
    void keyBindingMustNameTheClientIdentifierWithItsPrefixAndTheNonce() {
        for (int i = 0; i < 3; i++) {
            Oid4vp.Created c = vp.create("age_check", null);
            Map<String, String> p = params(c.authorization_request());
            String aud = i == 0 ? p.get("response_uri") : p.get("client_id");   // 0: bare URI, no prefix
            String nonce = i == 1 ? "another-nonce-of-enough-length" : p.get("nonce");
            if (i == 2) {
                assertTrue(vp.respond(c.request_id(), answer(p, Set.of("AgeAbove18"), aud, nonce)).isEmpty(), "cross-device: no redirect");
                assertEquals("verified", vp.result(c.request_id(), null).path("status").asText());
            } else {
                assertThrows(Oid4vp.WalletError.class, () -> vp.respond(c.request_id(), answer(p, Set.of("AgeAbove18"), aud, nonce)));
                JsonNode r = vp.result(c.request_id(), null);
                assertEquals("failed", r.path("status").asText());
                assertFalse(r.has("result"));
            }
        }
    }

    @Test
    void refusesWrongStateOverDisclosureExpiryAndExtraQueries() {
        Oid4vp.Created c = vp.create("age_check", null);
        Map<String, String> p = params(c.authorization_request());
        Map<String, String> bad = answer(p, Set.of("AgeAbove18"), p.get("client_id"), p.get("nonce"));
        bad.put("state", "not-the-state");
        assertThrows(Oid4vp.WalletError.class, () -> vp.respond(c.request_id(), bad));
        assertEquals("pending", vp.result(c.request_id(), null).path("status").asText(), "a wrong state does not use up the request");

        Oid4vp.WalletError over = assertThrows(Oid4vp.WalletError.class,
                () -> vp.respond(c.request_id(), answer(p, Set.of("AgeAbove18", "ResidentName"), p.get("client_id"), p.get("nonce"))));
        assertTrue(over.getMessage().startsWith("over_disclosure"), over.getMessage());
        assertEquals("failed", vp.result(c.request_id(), null).path("status").asText());
    }

    @Test
    void anExpiredOrDeclinedRequestYieldsNoClaims() {
        Oid4vp.Created c = vp.create("age_check", null);
        Map<String, String> p = params(c.authorization_request());
        now.addAndGet(301);
        assertThrows(Oid4vp.WalletError.class, () -> vp.respond(c.request_id(), answer(p, Set.of("AgeAbove18"), p.get("client_id"), p.get("nonce"))));
        assertEquals("expired", vp.result(c.request_id(), null).path("status").asText());

        Oid4vp.Created d = vp.create("age_check", null);
        Map<String, String> q = params(d.authorization_request());
        vp.respond(d.request_id(), Map.of("error", "access_denied", "state", q.get("state")));
        JsonNode r = vp.result(d.request_id(), null);
        assertEquals("declined", r.path("status").asText());
        assertEquals("access_denied", r.path("error").asText());
    }

    @Test
    void vpTokenHoldsOnePresentationForTheAskedQuery() {
        assertThrows(Mandates.Problem.class, () -> Oid4vp.single("[\"x\"]"));
        assertThrows(Mandates.Problem.class, () -> Oid4vp.single("{\"aadhaar\":[\"a\",\"b\"]}"));
        assertThrows(Mandates.Problem.class, () -> Oid4vp.single("{\"aadhaar\":[\"a\"],\"other\":[\"b\"]}"));
        assertEquals("a", Oid4vp.single("{\"aadhaar\":[\"a\"]}"));
        assertThrows(Mandates.Problem.class, () -> vp.create("marketing", null));
        assertThrows(Mandates.Problem.class, () -> vp.create("age_check", "http://bank.difme.local/x"));
    }
}
