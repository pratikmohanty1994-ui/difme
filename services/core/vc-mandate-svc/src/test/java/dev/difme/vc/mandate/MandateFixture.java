package dev.difme.vc.mandate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.TestKeys;
import dev.difme.vc.delegation.DelegationChain;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.status.StatusList;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.EatAppraiser;
import dev.difme.vc.surface.SurfaceEvents;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** The mandate tests' database, keys and document builders (MandatesTest, AccountOpenMandateTest). */
abstract class MandateFixture {
    static final ObjectMapper M = new ObjectMapper();
    static final String PURCHASE = Schemas.BASE + "difme.action.purchase.v1.json";
    static int dbSeq;

    final AtomicLong now = new AtomicLong(1_800_000_000L);
    final AtomicBoolean eatAffirms = new AtomicBoolean(true);
    final TestKeys.Key human = TestKeys.es256(), agent = TestKeys.es256();
    Db db;
    Mandates mandates;
    int nextIdx = 1;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db("jdbc:h2:mem:mandates" + (++dbSeq) + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2, dev.difme.vc.store.VcSchema.DDL);
        EatAppraiser fake = (device, eat, nonce, bin) -> new EatAppraiser.Appraisal(eatAffirms.get(), eatAffirms.get() ? List.of() : List.of("signature"));
        mandates = new Mandates(db, new Schemas(), new SurfaceEvents(fake, 300), now::get,
                new Mandates.Config("did:web:vc.difme.local", "https://vc.difme.local", 1, 1024, 60));
    }

    @AfterEach
    void tearDown() { db.close(); }

    // ------------------------------------------------------------------------------------------------------ builders

    ObjectNode open(String id, long maxOrder, long cap, boolean esign) {
        ObjectNode m = M.createObjectNode().put("type", "difme.mandate.open.v1").put("mandate_id", id)
                .put("iss", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:" + Jwk.thumbprint(human.jwk()));
        ObjectNode p = m.putObject("principals");
        p.putObject("human").<ObjectNode>set("holder_jwk", human.jwk()).put("foundational_vc_digest", B64.sha256b64("vc"));
        p.putObject("agent").put("workload", "spiffe://difme.local/ns/agents/sa/shop-agent").set("agent_jwk", agent.jwk());
        p.put("platform", "did:web:vc.difme.local");
        m.putObject("cnf").set("jwk", agent.jwk());
        m.put("max_delegation_depth", 1).put("action_schema", PURCHASE);
        m.putObject("policy_constraints").put("currency", "INR").put("max_order_minor", maxOrder).put("cap_minor", cap)
                .putArray("allowed_counterparties").add("m-smoke");
        m.putObject("disclosure_hashes").put("tnc", B64.sha256b64("tnc"));
        var st = m.putArray("step_up_triggers");
        if (esign) st.add("esign");
        m.put("iat", now.get()).put("exp", now.get() + 86400);
        m.putObject("status").putObject("status_list").put("idx", nextIdx++).put("uri", "https://vc.difme.local/status/1");
        return m;
    }

    String sign(ObjectNode payload, TestKeys.Key k) {
        return Jws.sign(M.createObjectNode().put("typ", "mandate+jwt"), payload, k.signer());
    }

    String[] surface(TestKeys.Key k, String action, String id, String digest) {
        byte[] eat = ("eat-" + Math.random()).getBytes();
        ObjectNode e = M.createObjectNode().put("jti", B64.enc(java.util.UUID.randomUUID().toString())).put("action", action)
                .put("mandate_id", id).put("iat", now.get()).put("device_id", "dev-1").put("eat_nonce", B64.enc("nonce"))
                .put("eat_digest", B64.enc(B64.sha256(eat))).put("binary_sha256", "ab");
        if (digest != null) e.put("digest", digest);
        return new String[] {Jws.sign(M.createObjectNode().put("typ", SurfaceEvents.TYP), e, k.signer()), B64.enc(eat)};
    }

    Mandates.View register(ObjectNode m) {
        String[] ev = surface(human, "register", m.path("mandate_id").asText(), B64.enc(Mandates.jcsHash(m)));
        return mandates.register(sign(m, human), ev[0], ev[1]);
    }

    ObjectNode closed(ObjectNode open, long amount, String nonce) {
        ObjectNode c = M.createObjectNode().put("type", "difme.mandate.closed.v1").put("mandate_id", Mandates.uuid7())
                .put("open_mandate_id", open.path("mandate_id").asText()).put("open_mandate_digest", B64.enc(Mandates.jcsHash(open)))
                .put("nonce", nonce).put("amount_minor", amount).put("currency", "INR").put("counterparty", "m-smoke").put("iat", now.get());
        c.putObject("action").put("kind", "purchase").put("item_ref", "sku:coffee").put("quantity", 1);
        c.putObject("document_hashes").put("cart", B64.sha256b64("cart"));
        return c;
    }

}
