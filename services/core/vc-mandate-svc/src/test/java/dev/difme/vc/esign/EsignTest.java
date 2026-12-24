package dev.difme.vc.esign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.EatAppraiser;
import dev.difme.vc.surface.SurfaceEvents;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** NoAutonomousESign (DelegatedMandateLifecycle.tla) as the eSign bridge enforces it, and the mock ESP's CCA 3.3 checks. */
class EsignTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String AGENT_WORKLOAD = "spiffe://difme.local/ns/shop/sa/shop-agent";
    static int dbSeq;

    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final AtomicBoolean eatAffirms = new AtomicBoolean(true);
    final TestKeys.Key human = TestKeys.es256(), agent = TestKeys.es256(), aspKey = TestKeys.es256(), espKey = TestKeys.es256();
    final byte[] aspCert = TestCerts.selfSigned(aspKey, "difme-asp"), espCert = TestCerts.selfSigned(espKey, "mock-esp");
    Db db;
    Mandates mandates;
    MockEsp esp;
    int nextIdx = 1;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:esign" + (++dbSeq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2, dev.difme.vc.store.VcSchema.DDL);
        EatAppraiser fake = (d, e, n, b) -> new EatAppraiser.Appraisal(eatAffirms.get(), eatAffirms.get() ? List.of() : List.of("signature"));
        SurfaceEvents surface = new SurfaceEvents(fake, 300);
        mandates = new Mandates(db, new Schemas(), surface, now::get, new Mandates.Config("did:web:vc.difme.local", "https://vc.difme.local", 1, 1024, 60));
        esp = new MockEsp(espKey.signer(), () -> espCert, () -> espKey.pair().getPublic(), () -> aspKey.pair().getPublic(), "difme-asp", now::get);
    }

    Esign esign(int maxWait) {
        return new Esign(db, mandates, new SurfaceEvents((d, e, n, b) -> new EatAppraiser.Appraisal(eatAffirms.get(), eatAffirms.get() ? List.of() : List.of("signature")), 300),
                esp, aspKey.signer(), () -> aspCert, now::get,
                new Esign.Config("difme-asp", "https://vc.difme.local/v1/esign/response", "https://vc.difme.local", maxWait,
                        Pattern.compile("spiffe://[^/]+/ns/(partner-agent|agent-psp|agents)/.*")));
    }

    @AfterEach
    void tearDown() { db.close(); }

    ObjectNode open(boolean esignStep) {
        String id = Mandates.uuid7();
        ObjectNode m = M.createObjectNode().put("type", "difme.mandate.open.v1").put("mandate_id", id)
                .put("iss", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:" + Jwk.thumbprint(human.jwk()));
        ObjectNode p = m.putObject("principals");
        p.putObject("human").<ObjectNode>set("holder_jwk", human.jwk()).put("foundational_vc_digest", B64.sha256b64("vc"));
        p.putObject("agent").put("workload", AGENT_WORKLOAD).set("agent_jwk", agent.jwk());
        p.put("platform", "did:web:vc.difme.local");
        m.putObject("cnf").set("jwk", agent.jwk());
        m.put("max_delegation_depth", 1).put("action_schema", Schemas.BASE + "difme.action.purchase.v1.json");
        m.putObject("policy_constraints").put("currency", "INR").put("max_order_minor", 50_000).put("cap_minor", 100_000)
                .putArray("allowed_counterparties").add("m-smoke");
        m.putObject("disclosure_hashes").put("tnc", B64.sha256b64("tnc"));
        var st = m.putArray("step_up_triggers");
        if (esignStep) st.add("esign");
        m.put("iat", now.get()).put("exp", now.get() + 86400);
        m.putObject("status").putObject("status_list").put("idx", nextIdx++).put("uri", "https://vc.difme.local/status/1");
        String[] ev = surface(human, "register", id, digest(m));
        mandates.register(Jws.sign(M.createObjectNode().put("typ", "mandate+jwt"), m, human.signer()), ev[0], ev[1]);
        return m;
    }

    static String digest(ObjectNode m) { return B64.enc(Mandates.jcsHash(m)); }

    String[] surface(TestKeys.Key k, String action, String id, String digest) {
        byte[] eat = ("eat-" + Math.random()).getBytes();
        ObjectNode e = M.createObjectNode().put("jti", B64.enc(java.util.UUID.randomUUID().toString())).put("action", action)
                .put("mandate_id", id).put("iat", now.get()).put("device_id", "dev-1").put("eat_nonce", B64.enc("nonce"))
                .put("eat_digest", B64.enc(B64.sha256(eat))).put("binary_sha256", "ab");
        if (digest != null) e.put("digest", digest);
        return new String[] {Jws.sign(M.createObjectNode().put("typ", SurfaceEvents.TYP), e, k.signer()), B64.enc(eat)};
    }

    String closed(ObjectNode open, String nonce) {
        ObjectNode c = M.createObjectNode().put("type", "difme.mandate.closed.v1").put("mandate_id", Mandates.uuid7())
                .put("open_mandate_id", open.path("mandate_id").asText()).put("open_mandate_digest", digest(open))
                .put("nonce", nonce).put("amount_minor", 1_000).put("currency", "INR").put("counterparty", "m-smoke").put("iat", now.get());
        c.putObject("action").put("kind", "purchase").put("item_ref", "sku:coffee").put("quantity", 1);
        c.putObject("document_hashes").put("cart", B64.sha256b64("cart"));
        return Jws.sign(M.createObjectNode().put("typ", "mandate+jwt"), c, agent.signer());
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
    void theHumansConfirmationSignsTheMandate() throws Exception {
        ObjectNode o = open(true);
        String id = o.path("mandate_id").asText();
        assertEquals(List.of("not_signed"), mandates.check(id, closed(o, "nonce-000000000001"), null).reasons());
        String[] ev = surface(human, "esign", id, digest(o));
        Esign.View v = esign(30).start(id, ev[0], ev[1], List.of("spiffe://difme.local/ns/edge/sa/edge-gateway"));
        assertEquals("signed", v.state(), String.valueOf(v.error_code()));
        assertEquals("mock", v.esp());
        assertEquals(HexFormat.of().formatHex(Mandates.jcsHash(o)), v.input_hash());
        assertNotNull(v.pkcs7_digest());
        assertEquals("signed", mandates.get(id).state());
        assertEquals(v.txn_id(), mandates.get(id).esign_txn());
        assertTrue(mandates.check(id, closed(o, "nonce-000000000002"), null).allowed());
        // the document the ESP shows is exactly what was hashed
        assertEquals(v.input_hash(), HexFormat.of().formatHex(B64.sha256(esign(30).document(id))));
        assertEquals(v, esign(30).get(id, v.txn_id()));
        // a second eSign of a signed mandate is refused
        String[] again = surface(human, "esign", id, digest(o));
        assertEquals(409, status(() -> esign(30).start(id, again[0], again[1], List.of())));
    }

    @Test
    void aBanksDocumentIsSignedAsTheCustomerReadIt() throws Exception {
        String ref = Mandates.uuid7(), text = "Account opening \u20b9 terms\n";
        String digest = B64.enc(B64.sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Esign e = esign(30);
        String[] other = surface(human, "esign", ref, B64.sha256b64("another text"));
        assertEquals(403, status(() -> e.startDocument(ref, text, human.jwk(), other[0], other[1], List.of())));
        String[] ev = surface(human, "esign", ref, digest);
        assertEquals(403, status(() -> e.startDocument(ref, text, agent.jwk(), ev[0], ev[1], List.of())), "not that key's event");
        assertEquals(403, status(() -> e.startDocument(ref, text, human.jwk(), ev[0], ev[1], List.of("spiffe://difme.local/ns/agents/sa/x"))));
        Esign.View v = e.startDocument(ref, text, human.jwk(), ev[0], ev[1], List.of());
        assertEquals("signed", v.state(), String.valueOf(v.error_code()));
        assertEquals(HexFormat.of().formatHex(B64.dec(digest)), v.input_hash());
        assertEquals(v, e.get(ref, v.txn_id()));
        assertEquals(text, new String(e.documentOf(v.txn_id()), java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(status(() -> e.startDocument(ref, text, human.jwk(), ev[0], ev[1], List.of())) >= 400, "one event, one signature");
        assertEquals(404, status(() -> e.get(Mandates.uuid7(), v.txn_id())));
    }

    @Test
    void noAutonomousESign() {
        ObjectNode o = open(true);
        String id = o.path("mandate_id").asText();
        Esign e = esign(30);
        String[] ev = surface(human, "esign", id, digest(o));
        // an agent workload, even with a genuine human event
        assertEquals(403, status(() -> e.start(id, ev[0], ev[1], List.of("spiffe://difme.local/ns/partner-agent/sa/partner"))));
        assertEquals(403, status(() -> e.start(id, ev[0], ev[1], List.of(AGENT_WORKLOAD))));
        // an event the agent signed with its own key
        String[] byAgent = surface(agent, "esign", id, digest(o));
        assertEquals(403, status(() -> e.start(id, byAgent[0], byAgent[1], List.of())));
        // no event, an event for another action, another digest, a stale event, a non-affirming EAT
        assertEquals(403, status(() -> e.start(id, null, null, List.of())));
        String[] reg = surface(human, "register", id, digest(o));
        assertEquals(403, status(() -> e.start(id, reg[0], reg[1], List.of())));
        String[] other = surface(human, "esign", id, B64.sha256b64("something else"));
        assertEquals(403, status(() -> e.start(id, other[0], other[1], List.of())));
        String[] old = surface(human, "esign", id, digest(o));
        now.addAndGet(301);
        assertEquals(403, status(() -> e.start(id, old[0], old[1], List.of())));
        eatAffirms.set(false);
        String[] fresh = surface(human, "esign", id, digest(o));
        assertEquals(403, status(() -> e.start(id, fresh[0], fresh[1], List.of())));
        assertEquals("registered", mandates.get(id).state());
    }

    @Test
    void theEventIsSpentOnceEvenWhenTheEspRefuses() {
        ObjectNode o = open(true);
        String id = o.path("mandate_id").asText();
        String[] ev = surface(human, "esign", id, digest(o));
        Esign.View v = esign(0).start(id, ev[0], ev[1], List.of()); // maxWaitPeriod 0: the ESP answers 111
        assertEquals("failed", v.state());
        assertEquals("111", v.error_code());
        assertEquals(403, status(() -> esign(30).start(id, ev[0], ev[1], List.of())));
        String[] next = surface(human, "esign", id, digest(o));
        assertEquals("signed", esign(30).start(id, next[0], next[1], List.of()).state());
    }

    @Test
    void revokedOrUnknownMandates() {
        ObjectNode o = open(true);
        String id = o.path("mandate_id").asText();
        String[] k = surface(human, "revoke", id, null);
        mandates.revoke(id, k[0], k[1]);
        String[] ev = surface(human, "esign", id, digest(o));
        assertEquals(409, status(() -> esign(30).start(id, ev[0], ev[1], List.of())));
        assertEquals(404, status(() -> esign(30).start(Mandates.uuid7(), ev[0], ev[1], List.of())));
    }

    @Test
    void forgedResponsesAreRefused() {
        ObjectNode o = open(true);
        String id = o.path("mandate_id").asText();
        String[] ev = surface(human, "esign", id, digest(o));
        Esign e = esign(30);
        // a response signed by someone other than the ESP never reaches the transaction
        TestKeys.Key mallory = TestKeys.es256();
        String forged = Xml.sign(new Xml.El("EsignResp").attr("ver", "3.3").attr("status", "1").attr("txn", "x"), mallory.signer(),
                TestCerts.selfSigned(mallory, "mallory"));
        assertEquals(400, status(() -> e.onResponse(forged)));
        assertEquals("signed", e.start(id, ev[0], ev[1], List.of()).state());
    }

    @Test
    void mockEspAppliesTheCcaChecks() {
        Esign e = esign(30);
        String hex = "ab".repeat(32);
        String ok = Xml.sign(e.request("t-1", hex, Mandates.uuid7(), false, now.get()), aspKey.signer(), aspCert);
        String ack = esp.submit(ok);
        assertEquals("2", Xml.verify(ack, espKey.pair().getPublic()).getAttribute("status"));
        assertEquals("112", Xml.parse(esp.submit(ok)).getDocumentElement().getAttribute("error"));
        // tampered after signing
        assertEquals("104", Xml.parse(esp.submit(ok.replace(hex, "cd".repeat(32)))).getDocumentElement().getAttribute("error"));
        // signed by a key the ESP doesn't know for this ASP
        TestKeys.Key other = TestKeys.es256();
        assertEquals("104", Xml.parse(esp.submit(Xml.sign(e.request("t-2", hex, "m", false, now.get()), other.signer(), TestCerts.selfSigned(other, "o"))))
                .getDocumentElement().getAttribute("error"));
        // field checks
        Xml.El badHash = e.request("t-3", "zz", "m", false, now.get());
        assertEquals("201", err(badHash));
        assertEquals("110", err(e.request("t-4", hex, "m", false, now.get() - 31 * 60)));
        assertEquals("106", err(e.request("t-5", hex, "m", false, now.get()).attr("aspId", "someone-else")));
        assertEquals("103", err(e.request("t-6", hex, "m", false, now.get()).attr("ver", "2.1")));
        // status: unknown txn, then completion, then timeout
        assertEquals("302", Xml.parse(esp.status(Xml.sign(e.statusRequest("nope"), aspKey.signer(), aspCert))).getDocumentElement().getAttribute("error"));
        String done = esp.status(Xml.sign(e.statusRequest("t-1"), aspKey.signer(), aspCert));
        var r = Xml.verify(done, espKey.pair().getPublic());
        assertEquals("1", r.getAttribute("status"));
        byte[] cms = java.util.Base64.getDecoder().decode(Xml.child(Xml.child(r, "Signatures"), "DocSignature").getTextContent());
        Cms.Verified v = Cms.verifyDetached(cms, HexFormat.of().parseHex(hex));
        assertEquals(now.get(), v.signingTime());
        assertThrows(IllegalArgumentException.class, () -> Cms.verifyDetached(cms, HexFormat.of().parseHex("cd".repeat(32))));
        now.addAndGet(31 * 60);
        assertEquals("113", Xml.parse(esp.status(Xml.sign(e.statusRequest("t-1"), aspKey.signer(), aspCert))).getDocumentElement().getAttribute("error"));
        assertFalse(esp.issues(Cms.cert(aspCert)));
    }

    String err(Xml.El req) {
        return Xml.parse(esp.submit(Xml.sign(req, aspKey.signer(), aspCert))).getDocumentElement().getAttribute("error");
    }
}
