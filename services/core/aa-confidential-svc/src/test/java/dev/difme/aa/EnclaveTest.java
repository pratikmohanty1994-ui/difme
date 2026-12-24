package dev.difme.aa;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.aa.core.Consents;
import dev.difme.aa.core.Receipts;
import dev.difme.aa.core.Runs;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Jcs;
import dev.difme.vc.jose.Jwe;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.schema.Schemas;
import dev.difme.vc.store.Db;
import dev.difme.vc.store.Ids;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The enclave end to end over HTTP, as an account aggregator, a provider, an institution and its agents use it. */
@QuarkusTest
class EnclaveTest {
    static final String AUD = "https://aa-enclave.difme.local", IMAGE = "sha256:" + "0a".repeat(32);
    static final Map<String, Fakes.Key> KEYS = new ConcurrentHashMap<>();
    static final KeyPair LENDER = Fakes.pair("RSA");
    static final RestAssuredConfig JOSE = RestAssuredConfig.config().encoderConfig(EncoderConfig.encoderConfig().encodeContentTypeAs("application/jose", ContentType.TEXT).appendDefaultContentCharsetToContentTypeIfUndefined(false));
    static final Schemas SCHEMAS = new Schemas();

    @Inject Db db;
    @Inject Consents consents;
    @Inject Runs runs;

    static long now() { return System.currentTimeMillis() / 1000; }
    static ObjectNode obj() { return Jwk.JSON.createObjectNode(); }
    static JsonNode read(String s) {
        try { return Jwk.JSON.readTree(s); } catch (java.io.IOException e) { throw new AssertionError(s, e); }
    }
    static String hash(JsonNode n) { return B64.enc(B64.sha256(Jcs.canonicalize(n).getBytes(StandardCharsets.UTF_8))); }

    static void party(String id, String role) {
        Fakes.Key k = KEYS.computeIfAbsent(id, Fakes::es256);
        ObjectNode b = obj().put("role", role).put("name", id.replace('-', ' '));
        b.set("jwk", k.jwk());
        if (role.equals("institution")) b.set("enc_jwk", Jwk.fromKey(LENDER.getPublic()));
        given().contentType("application/json").body(b.toString()).put("/internal/parties/" + id).then().statusCode(200);
    }

    @BeforeEach void known() {
        party("aggregator", "aa");
        party("other-aggregator", "aa");
        party("the-bank", "provider");
        party("the-lender", "institution");
        party("helper-co", "operator");
        party("lab", "certifier");
        given().contentType("application/json").body("{\"url\":\"http://rates.test/mcp\",\"image_digest\":\"" + IMAGE + "\",\"tools\":{\"rates.lookup\":\"read_only\",\"review.open\":\"internal_action\"}}")
                .put("/internal/tool-servers/rates").then().statusCode(200);
        Fakes.TOOL_CALLS.clear();
    }

    @AfterEach void quiet() {
        Fakes.meanwhile = null;
        Fakes.toolDown = false;
        Fakes.verifier = null;
    }

    static String signed(String who, String path, ObjectNode body) {
        ObjectNode b = body.deepCopy();
        for (var f : Map.of("aud", AUD, "path", path, "jti", Ids.secret(16)).entrySet()) if (!b.has(f.getKey())) b.put(f.getKey(), f.getValue());
        if (!b.has("iat")) b.put("iat", now());
        return Jws.sign(obj().put("typ", "aa-request+jwt"), b, KEYS.get(who).signer());
    }

    static Response post(String who, String path, ObjectNode body) { return send(path, signed(who, path, body)); }
    static Response send(String path, String jws) { return given().config(JOSE).contentType("application/jose").body(jws).post(path); }

    static JsonNode ok(Response r) {
        assertEquals(200, r.statusCode(), r.asString());
        return read(r.asString());
    }

    /** Refused with a receipt that says why; returns the receipt's payload. */
    static JsonNode refused(String reason, Response r) {
        assertEquals(403, r.statusCode(), r.asString());
        JsonNode p = Jws.verify(read(r.asString()).path("receipt").asText(), Fakes.RECEIPTS.pair().getPublic()).payload();
        assertEquals(reason, p.path("reason").asText());
        return p;
    }

    // ---- agent classes ----

    static ObjectNode manifest(String name, Consumer<ObjectNode> change) {
        ObjectNode m = obj().put("class", name).put("version", "1.0.0").put("name", name.replace('-', ' ')).put("operator", "the-lender").put("shape", "institution").put("deployment_digest", IMAGE)
                .put("vocabulary", "aa-processing/1").put("side_effects", "internal_action");
        m.putArray("institutions").add("the-lender");
        m.putArray("data_scopes").add("deposit.balance").add("deposit.transactions");
        m.putArray("kinds").add("income_summary").add("cashflow_summary").add("affordability_band").add("spending_categories");
        m.putArray("tools").addObject().put("server", "rates").put("image_digest", IMAGE).putArray("names").add("rates.lookup").add("review.open");
        m.putObject("model").put("name", "example").put("version", "1");
        m.putArray("permitted_children");
        change.accept(m);
        return m;
    }

    static String register(ObjectNode m) {
        String h = ok(post(m.path("operator").asText(), "/aa/v1/agent-classes", (ObjectNode) obj().set("manifest", m))).path("manifest_hash").asText();
        assertEquals(hash(m), h);
        return h;
    }

    static void countersign(String h, boolean live) { ok(post("the-lender", "/aa/v1/agent-classes/" + h + "/countersignature", obj().put("manifest_hash", h).put("live", live))); }
    static void certify(String h, String level, boolean live) {
        ok(post("lab", "/aa/v1/agent-classes/" + h + "/certificate", obj().put("manifest_hash", h).put("suite", "aa-conformance/1").put("level", level).put("live", live)));
    }

    static String ready(ObjectNode m) {
        String h = register(m);
        countersign(h, true);
        certify(h, m.path("side_effects").asText(), true);
        return h;
    }

    // ---- consents ----

    static ObjectNode consent(Consumer<ObjectNode> change, ObjectNode... classes) {
        long t = now();
        ObjectNode k = obj().put("consent_handle", Ids.uuid7()).put("aa", "aggregator").put("provider", "the-bank").put("institution", "the-lender").put("data_life_seconds", 3600).put("issued_at", t - 1).put("expires_at", t + 600);
        k.putObject("purpose").put("code", "103").put("text", "To decide on your loan application");
        k.putArray("data_scopes").add("deposit.balance").add("deposit.transactions");
        k.putObject("data_range").put("from", "2026-09-01").put("to", "2026-11-30");
        k.putObject("frequency").put("unit", "DAY").put("value", 2);
        ObjectNode p = k.putObject("processing").put("vocabulary", "aa-processing/1").put("side_effects", "internal_action");
        ArrayNode l = p.putArray("agent_classes");
        for (ObjectNode m : classes) l.addObject().put("class", m.path("class").asText()).put("manifest_hash", hash(m));
        p.putArray("kinds").add("income_summary").add("affordability_band").add("spending_categories");
        p.putArray("retained_outputs").addObject().put("output", "affordability_band").put("ttl_seconds", 600);
        p.putArray("forbidden_transforms").add("classify").add("train_model");
        change.accept(k);
        return k;
    }

    static ObjectNode confirmed(ObjectNode k) {
        Fakes.Key customer = Fakes.es256(null);
        ObjectNode b = obj();
        b.set("consent", k);
        ObjectNode y = b.putObject("confirmation").put("device_eat", "eat").put("event_jws", Jws.sign(obj(), obj().put("action", "consent").put("mandate_id", k.path("consent_handle").asText())
                .put("digest", hash(k)).put("jti", Ids.secret(16)), customer.signer()));
        y.set("holder_jwk", customer.jwk());
        return b;
    }

    static String at(String handle, String what) { return "/aa/v1/consents/" + handle + "/" + what; }

    static ObjectNode data() {
        ObjectNode d = obj().put("simulated", true).put("account_ref", "XXXXXXXX1234").put("currency", "INR");
        d.putObject("balance").put("as_of", "2026-11-30").put("amount_minor", 4_200_000);
        ArrayNode l = d.putArray("transactions");
        for (String m : List.of("2026-09", "2026-10", "2026-11")) {
            l.addObject().put("date", m + "-01").put("type", "CREDIT").put("amount_minor", 9_000_000).put("category", "salary");
            l.addObject().put("date", m + "-05").put("type", "DEBIT").put("amount_minor", 3_000_000).put("category", "rent");
            l.addObject().put("date", m + "-20").put("type", "DEBIT").put("amount_minor", 1_500_000).put("category", "groceries");
        }
        return d;
    }

    static Response deliver(String handle, JsonNode data) {
        byte[] b = data.toString().getBytes(StandardCharsets.UTF_8);
        JsonNode key = read(given().get("/aa/v1/keys").asString()).path("keys").get(1);
        return post("the-bank", at(handle, "data"), obj().put("dataset", Jwe.seal(b, Jwk.toKey(key), key.path("kid").asText())).put("dataset_digest", B64.enc(B64.sha256(b))));
    }

    static String granted(ObjectNode k) {
        ok(post("aggregator", "/aa/v1/consents", confirmed(k)));
        String h = k.path("consent_handle").asText();
        ok(deliver(h, data()));
        return h;
    }

    static Response start(String handle, String hash) { return post("the-lender", at(handle, "runs"), obj().put("manifest_hash", hash)); }
    static String run(String handle, String hash) { return ok(start(handle, hash)).path("run").asText(); }
    static Response process(String run, String kind) { return post("the-lender", "/aa/v1/runs/" + run + "/actions", obj().put("processing", kind)); }
    static Response tool(String run, String name, ObjectNode arguments) {
        ObjectNode b = obj();
        b.putObject("tool").put("server", "rates").put("name", name).set("arguments", arguments);
        return post("the-lender", "/aa/v1/runs/" + run + "/actions", b);
    }
    static void revoke(String handle) { assertEquals("REVOKED", ok(post("aggregator", at(handle, "revoke"), obj())).path("state").asText()); }

    static List<String> texts(JsonNode array) {
        List<String> l = new ArrayList<>();
        array.forEach(n -> l.add(n.asText()));
        return l;
    }

    /** The chain as the aggregator gets it: whole, and every entry in the published form. */
    static List<JsonNode> chain(String handle) {
        JsonNode r = ok(post("aggregator", at(handle, "receipts"), obj()));
        List<JsonNode> l = Receipts.verify(texts(r.path("chain")), r.path("head").asText(), Fakes.RECEIPTS.pair().getPublic());
        for (JsonNode n : l) assertEquals(List.of(), SCHEMAS.validate(Schemas.BASE + "difme.aa.receipt.v1.json", n), n.toString());
        return l;
    }

    static List<String> types(String handle) { return chain(handle).stream().map(n -> n.path("type").asText().replace("Receipt", "")).toList(); }

    // ---- the tests ----

    @Test void anAgentWorksUnderAConsentAndEveryStepIsReceipted() throws Exception {
        ObjectNode m = manifest("analyst", x -> {});
        String hash = ready(m), h = granted(consent(k -> {}, m)), run = run(h, hash);

        JsonNode income = ok(process(run, "income_summary")).path("output");
        assertEquals(9_000_000, income.path("average_salary_minor").asLong());
        JsonNode band = ok(process(run, "affordability_band")).path("output");
        assertEquals("high", band.path("band").asText());
        assertEquals(1_800_000, band.path("largest_instalment_minor").asLong(), "40% of 45,000.00");
        ObjectNode asked = obj().put("band", "high");
        assertEquals("9.5", ok(tool(run, "rates.lookup", asked)).path("output").path("rate_percent").asText());

        List<JsonNode> c = chain(h);
        assertEquals(List.of("Delivery", "Read", "System", "System", "System"), types(h));
        String readId = B64.sha256b64(texts(ok(post("aggregator", at(h, "receipts"), obj())).path("chain")).get(1));
        for (JsonNode s : c.subList(2, 5)) assertEquals(readId, s.path("read").asText(), "chained to the read that started it");
        assertEquals(hash(asked), c.get(4).path("tool").path("arguments_digest").asText());
        assertTrue(c.get(3).has("retained_until") && !c.get(2).has("retained_until"), "only the output the consent names is kept");

        // the institution opens what it may keep with its own key; the data itself is only ciphertext in the database
        JsonNode kept = ok(post("the-lender", at(h, "retained"), obj())).path("outputs");
        assertEquals(1, kept.size());
        assertEquals(band, read(new String(Jwe.open(kept.get(0).path("jwe").asText(), "the-lender", w -> Fakes.unwrap(LENDER.getPrivate(), w)), StandardCharsets.UTF_8)));
        db.tx(x -> {
            try (var s = x.createStatement(); var r = s.executeQuery("SELECT jwe FROM aa_delivery")) {
                while (r.next()) if (r.getString(1) != null) assertFalse(r.getString(1).contains("salary"));
            }
            return null;
        });

        JsonNode told = ok(post("aggregator", at(h, "receipts"), obj()));
        assertTrue(told.path("summary").asText().contains("a summary of your income"), told.path("summary").asText());
        assertEquals(5, told.path("lines").size());
        assertEquals("analyst worked out a summary of your income. The result was not kept here.", told.path("lines").get(2).path("text").asText());
    }

    @Test void afterRevocationTheNextActionIsRefusedAndTheDataIsGone() {
        ObjectNode m = manifest("analyst", x -> {});
        String hash = ready(m), h = granted(consent(k -> {}, m)), run = run(h, hash);
        ok(process(run, "affordability_band"));
        revoke(h);
        assertEquals(List.of("Delivery", "Read", "System", "Termination", "Deletion", "Deletion"), types(h), "the running agent is stopped, the data and what was kept are deleted");
        refused("consent_revoked", process(run, "income_summary"));
        refused("consent_revoked", start(h, hash));
        assertEquals(403, deliver(h, data()).statusCode());
        assertEquals(0, ok(post("the-lender", at(h, "retained"), obj())).path("outputs").size());
        revoke(h); // once more changes nothing
        assertEquals(List.of("Refusal", "Refusal"), types(h).subList(6, 8));
    }

    @Test void revocationDuringAToolCallThrowsTheAnswerAwayAndSaysSo() {
        ObjectNode m = manifest("analyst", x -> {});
        String h = granted(consent(k -> {}, m)), run = run(h, ready(m));
        ok(process(run, "income_summary"));
        Fakes.meanwhile = () -> revoke(h);
        Response r = tool(run, "review.open", obj().put("note", "check"));
        JsonNode t = refused("consent_revoked", r);
        assertFalse(r.asString().contains("9.5"));
        assertEquals("TerminationReceipt", t.path("type").asText());
        assertEquals("review.open", t.path("tool").path("name").asText(), "the call was made, so it is on the record");
        assertEquals(List.of("Delivery", "Read", "System", "Termination", "Deletion", "Termination"), types(h));
    }

    @Test void aClassTheConsentDoesNotNameIsRefusedBeforeAnythingRuns() {
        ObjectNode m = manifest("analyst", x -> {}), other = manifest("stranger", x -> {}), changed = manifest("analyst", x -> x.put("version", "1.0.1"));
        ready(m);
        String h = granted(consent(k -> {}, m));
        JsonNode p = refused("class_not_in_consent", start(h, ready(other)));
        assertEquals("RefusalReceipt", p.path("type").asText());
        refused("class_not_in_consent", start(h, ready(changed)));
        assertTrue(Fakes.TOOL_CALLS.isEmpty());
        String none = granted(consent(k -> k.remove("processing")));
        refused("no_processing_allowed", start(none, hash(m)));
    }

    @Test void aChildNeedsItsParentsPermissionAndNeverHasMore() {
        ObjectNode helper = manifest("helper", x -> x.put("operator", "helper-co").put("shape", "service_provider")), stranger = manifest("stranger", x -> {});
        ObjectNode parent = manifest("analyst", x -> { x.withArray("permitted_children").add("helper"); x.putArray("kinds").add("income_summary"); x.put("side_effects", "derive_only").putArray("tools"); });
        ready(helper); ready(stranger);
        String hash = ready(parent), h = granted(consent(k -> {}, parent, helper, stranger)), run = run(h, hash);
        ok(process(run, "income_summary"));
        refused("child_not_permitted", post("the-lender", at(h, "runs"), obj().put("manifest_hash", hash(stranger)).put("parent_run", run)));

        JsonNode s = ok(post("the-lender", at(h, "runs"), obj().put("manifest_hash", hash(helper)).put("parent_run", run)));
        assertEquals("[\"income_summary\"]", s.path("scope").path("kinds").toString());
        assertEquals("derive_only", s.path("scope").path("side_effects").asText());
        String child = "/aa/v1/runs/" + s.path("run").asText() + "/actions";
        refused("kind_not_allowed", post("helper-co", child, obj().put("processing", "affordability_band")));
        ObjectNode act = obj();
        act.putObject("tool").put("server", "rates").put("name", "review.open").putObject("arguments");
        refused("side_effect_not_allowed", post("helper-co", child, act));
        assertEquals(404, process(s.path("run").asText(), "income_summary").statusCode(), "a child is driven by its own operator");
        ok(post("helper-co", child, obj().put("processing", "income_summary")));

        List<JsonNode> c = chain(h);
        JsonNode spawn = c.stream().filter(n -> n.path("action").asText().equals("spawn") && n.path("type").asText().equals("SystemReceipt")).findFirst().orElseThrow();
        String id = B64.sha256b64(texts(ok(post("aggregator", at(h, "receipts"), obj())).path("chain")).get(spawn.path("seq").asInt() - 1));
        assertEquals(id, c.get(c.size() - 1).path("spawned_by").asText());

        ok(post("the-lender", "/aa/v1/runs/" + run + "/end", obj()));
        refused("run_closed", post("helper-co", child, obj().put("processing", "income_summary")));
    }

    @Test void aClassIsCertifiedOnTheVerifiersReceiptForItsTrials() {
        Fakes.verifier = Fakes.es256("verifier-receipt");
        party("other-lab", "certifier");
        ObjectNode m = manifest("newcomer", x -> x.put("side_effects", "derive_only").putArray("tools"));
        String hash = register(m), path = "/aa/v1/agent-classes/" + hash + "/certificate", h = granted(consent(k -> {}, m)), real = granted(consent(k -> {}, m));
        countersign(hash, true);
        refused("not_certified", start(h, hash));
        ObjectNode trial = obj().put("manifest_hash", hash);
        trial.putArray("trial").add(h);
        assertEquals("uncertified", ok(post("lab", path, trial)).path("certification").path("status").asText());
        assertEquals(409, post("other-lab", path, trial).statusCode());
        trial.putArray("trial").add(Ids.uuid7());
        assertEquals(422, post("lab", path, trial).statusCode());
        ok(process(run(h, hash), "income_summary"));
        refused("not_certified", start(real, hash));
        assertEquals(4, ok(post("lab", at(h, "receipts"), obj())).path("chain").size());
        for (var no : List.of(List.of("lab", real), List.of("other-lab", h))) assertEquals(404, post(no.get(0), at(no.get(1), "receipts"), obj()).statusCode());

        ObjectNode problem = obj().put("suite", "aa-conformance/1").put("issuer", AUD).put("manifest_hash", hash);
        problem.set("key", Fakes.RECEIPTS.jwk());
        problem.putObject("scenarios").put("work", h);
        ObjectNode good = evidence(problem, "affirmed"), body = obj().put("manifest_hash", hash).put("suite", "aa-conformance/1").put("level", "derive_only").put("live", true);
        assertEquals(422, post("lab", path, body).statusCode(), "the certifier's word is not enough");
        record Wrong(String why, JsonNode evidence) {}
        ObjectNode otherClass = problem.deepCopy().put("manifest_hash", "x"), otherEnclave = problem.deepCopy(), otherTrial = problem.deepCopy(), swapped = good.deepCopy();
        otherEnclave.set("key", Fakes.es256("x").jwk());
        otherTrial.putObject("scenarios").put("work", real);
        swapped.set("problem", problem.deepCopy().put("read_after", 1));
        Fakes.Key node = Fakes.verifier;
        Fakes.verifier = Fakes.es256("someone");
        ObjectNode forged = evidence(problem, "affirmed");
        Fakes.verifier = node;
        for (Wrong w : List.of(new Wrong("did not affirm", evidence(problem, "counterexample")), new Wrong("another class", evidence(otherClass, "affirmed")), new Wrong("another enclave", evidence(otherEnclave, "affirmed")),
                new Wrong("not a trial of yours", evidence(otherTrial, "affirmed")), new Wrong("not the one the spec pins", swapped), new Wrong("not signed by the verifier", forged))) {
            Response r = post("lab", path, (ObjectNode) body.deepCopy().set("evidence", w.evidence()));
            assertEquals(422, r.statusCode(), w.why());
            assertTrue(r.asString().contains(w.why()), r.asString());
        }
        ObjectNode proven = (ObjectNode) body.deepCopy().set("evidence", good);
        assertEquals(422, post("lab", path, proven.deepCopy().put("level", "internal_action")).statusCode());
        assertEquals("certified", ok(post("lab", path, proven)).path("certification").path("status").asText());
        run(real, hash);
        ok(post("lab", path, body.deepCopy().put("live", false)));
        refused("not_certified", start(h, hash));
        assertEquals(422, post("lab", path, proven).statusCode(), "withdrawn: tried again, not certified again");
    }

    /** What the verifier node signs (services/verifier, service.rs). */
    static ObjectNode evidence(JsonNode problem, String verdict) {
        ObjectNode e = obj(), spec = e.putObject("spec"), bundle = e.putObject("bundle").put("verdict", verdict);
        spec.putObject("verification").put("tier", 3).put("problem_digest", hash(problem));
        bundle.putObject("kernel").put("kernel", "conformance-aa").put("suite", "aa-conformance/1");
        e.set("problem", problem);
        return e.put("receipt", Jws.sign(obj().put("typ", "difme.verification.receipt.v1+jws"), obj().put("verdict", verdict).put("spec_digest", hash(spec)).put("evidence_bundle_digest", hash(bundle)), Fakes.verifier.signer()));
    }

    @Test void whatTheConsentRulesOutIsRefused() {
        ObjectNode m = manifest("analyst", x -> {});
        String h = granted(consent(k -> ((ObjectNode) k.path("processing")).put("side_effects", "derive_only"), m)), run = run(h, ready(m));
        refused("nothing_read_yet", tool(run, "rates.lookup", obj()));
        refused("transform_forbidden", process(run, "spending_categories"));
        refused("kind_not_allowed", process(run, "cashflow_summary"));
        refused("kind_not_allowed", process(run, "export_raw"));
        ok(process(run, "income_summary"));
        refused("side_effect_not_allowed", tool(run, "review.open", obj()));
        refused("tool_not_in_manifest", tool(run, "review.delete", obj()));
        refused("identity_number", tool(run, "rates.lookup", obj().put("note", "id " + "2345" + " 6789 0123")));
        assertTrue(Fakes.TOOL_CALLS.isEmpty());
        assertFalse(ok(post("aggregator", at(h, "receipts"), obj())).toString().contains("6789"));
    }

    @Test void aClassActsOnlyWhileItsInstitutionAndItsCertificateStand() {
        ObjectNode m = manifest("standing", x -> {});
        String hash = register(m), h = granted(consent(k -> {}, m));
        refused("not_countersigned", start(h, hash));
        countersign(hash, true);
        refused("not_certified", start(h, hash));
        certify(hash, "derive_only", true);
        refused("not_certified", start(h, hash)); // it acts, so the easier suite is not enough
        certify(hash, "internal_action", true);
        String run = run(h, hash);
        ok(process(run, "income_summary"));
        certify(hash, "internal_action", false);
        refused("not_certified", process(run, "income_summary"));
        certify(hash, "internal_action", true);
        countersign(hash, false);
        refused("not_countersigned", process(run, "income_summary"));
        JsonNode shown = read(given().get("/aa/v1/agent-classes/" + hash).asString());
        assertEquals(0, shown.path("countersigned_by").size());
        String vc = shown.path("credential").asText();
        assertTrue(vc.endsWith("~"));
        assertEquals("certified", Jws.verify(vc.substring(0, vc.length() - 1), Fakes.RECEIPTS.pair().getPublic()).payload().path("certification").path("status").asText());
    }

    @Test void aManifestMustBeTrueToTheRegister() {
        assertEquals(422, post("the-lender", "/aa/v1/agent-classes", (ObjectNode) obj().set("manifest", manifest("a-class", x -> x.put("side_effects", "derive_only")))).statusCode(), "names a tool that acts");
        assertEquals(422, post("the-lender", "/aa/v1/agent-classes", (ObjectNode) obj().set("manifest", manifest("a-class", x -> ((ObjectNode) x.path("tools").get(0)).put("image_digest", "sha256:" + "0b".repeat(32))))).statusCode());
        assertEquals(422, post("the-lender", "/aa/v1/agent-classes", (ObjectNode) obj().set("manifest", manifest("a-class", x -> x.put("shape", "model_in_enclave")))).statusCode());
        assertEquals(403, post("helper-co", "/aa/v1/agent-classes", (ObjectNode) obj().set("manifest", manifest("a-class", x -> {}))).statusCode());
    }

    @Test void aToolThatGivesNoAnswerIsStillOnTheRecord() {
        ObjectNode m = manifest("analyst", x -> {});
        String h = granted(consent(k -> {}, m)), run = run(h, ready(m));
        ok(process(run, "income_summary"));
        Fakes.toolDown = true;
        assertEquals(502, tool(run, "rates.lookup", obj()).statusCode());
        assertEquals("no_answer", chain(h).get(3).path("tool").path("outcome").asText());

        // a crash between the call and its receipt: the sweep writes it down
        db.tx(c -> {
            try (var s = c.createStatement()) { s.executeUpdate("INSERT INTO aa_call (id, run, handle, tool, done, at) SELECT '" + Ids.uuid7() + "', run, handle, tool, FALSE, 0 FROM aa_call WHERE handle = '" + h + "'"); }
            return null;
        });
        runs.sweep();
        assertEquals(5, chain(h).size());
        runs.sweep();
        assertEquals(5, chain(h).size(), "once");
    }

    @Test void aConsentThatRunsOutEndsTheWorkAndTheDataGoesWhenItsTimeIsUp() {
        ObjectNode m = manifest("analyst", x -> {});
        String h = granted(consent(k -> {}, m)), run = run(h, ready(m));
        ok(process(run, "affordability_band"));
        set("UPDATE aa_consent SET exp = 1 WHERE handle = '" + h + "'");
        refused("consent_expired", process(run, "income_summary"));
        assertEquals(List.of("Delivery", "Read", "System", "Expiry", "Termination", "Deletion", "Refusal"), types(h));
        assertEquals(1, ok(post("the-lender", at(h, "retained"), obj())).path("outputs").size(), "what may be kept has its own time");
        set("UPDATE aa_retained SET delete_at = 1 WHERE handle = '" + h + "'");
        consents.sweep();
        assertEquals("retention_over", chain(h).get(7).path("reason").asText());

        String again = granted(consent(k -> {}, m));
        set("UPDATE aa_delivery SET delete_at = 1 WHERE handle = '" + again + "'");
        refused("no_data", process(run(again, hash(m)), "income_summary"));
        consents.sweep();
        assertEquals("data_life_over", chain(again).get(2).path("reason").asText());
    }

    private void set(String sql) {
        db.tx(c -> { try (var s = c.createStatement()) { return s.executeUpdate(sql); } });
    }

    @Test void aConsentIsWhatTheCustomerConfirmed() {
        ObjectNode m = manifest("analyst", x -> {});
        ObjectNode k = consent(x -> {}, m), b = confirmed(k);
        ((ObjectNode) b.path("consent")).put("data_life_seconds", 7200);
        assertEquals(403, post("aggregator", "/aa/v1/consents", b).statusCode(), "changed after the customer signed");
        assertEquals(403, post("other-aggregator", "/aa/v1/consents", confirmed(consent(x -> {}, m))).statusCode());
        assertEquals(422, post("aggregator", "/aa/v1/consents", confirmed(consent(x -> ((ObjectNode) x.path("processing").path("retained_outputs").get(0)).put("ttl_seconds", 3601), m))).statusCode(), "kept longer than the data");
        assertEquals(422, post("aggregator", "/aa/v1/consents", confirmed(consent(x -> ((ObjectNode) x.path("purpose")).put("text", "for " + "2345" + " 6789 0123"), m))).statusCode());
        ObjectNode fine = consent(x -> {}, m);
        ok(post("aggregator", "/aa/v1/consents", confirmed(fine)));
        assertEquals(409, post("aggregator", "/aa/v1/consents", confirmed(fine)).statusCode());
        assertEquals(404, post("other-aggregator", at(fine.path("consent_handle").asText(), "receipts"), obj()).statusCode(), "only the aggregator that issued it");
    }

    @Test void deliveredDataStaysWithinTheConsent() {
        ObjectNode k = consent(x -> x.putArray("data_scopes").add("deposit.transactions"));
        k.remove("processing");
        ok(post("aggregator", "/aa/v1/consents", confirmed(k)));
        String h = k.path("consent_handle").asText();
        assertEquals(422, deliver(h, data()).statusCode(), "a balance nobody agreed to");
        ObjectNode d = data();
        d.remove("balance");
        ObjectNode early = d.deepCopy();
        ((ObjectNode) early.path("transactions").get(0)).put("date", "2026-08-31");
        assertEquals(422, deliver(h, early).statusCode());
        ObjectNode text = d.deepCopy();
        ((ObjectNode) text.path("transactions").get(0)).put("narration", "secret");
        Response r = deliver(h, text);
        assertEquals(422, r.statusCode());
        assertFalse(r.asString().contains("narration"));
        ok(deliver(h, d));
        ok(deliver(h, d));
        assertEquals(429, deliver(h, d).statusCode());
        assertEquals(422, post("the-bank", at(h, "data"), obj().put("dataset", "a.b.c.d.e").put("dataset_digest", "A".repeat(43))).statusCode());
    }

    @Test void aChainWithAGapIsRejected() {
        ObjectNode m = manifest("analyst", x -> {});
        String h = granted(consent(k -> {}, m)), run = run(h, ready(m));
        ok(process(run, "income_summary"));
        JsonNode r = ok(post("aggregator", at(h, "receipts"), obj()));
        List<String> whole = texts(r.path("chain"));
        String head = r.path("head").asText();
        var key = Fakes.RECEIPTS.pair().getPublic();
        List<String> gap = new ArrayList<>(whole), swapped = new ArrayList<>(whole);
        gap.remove(1);
        java.util.Collections.swap(swapped, 0, 1);
        assertThrows(IllegalArgumentException.class, () -> Receipts.verify(gap, head, key));
        assertThrows(IllegalArgumentException.class, () -> Receipts.verify(swapped, head, key));
        assertThrows(IllegalArgumentException.class, () -> Receipts.verify(whole.subList(0, 2), head, key), "the end cut off");
        assertThrows(IllegalArgumentException.class, () -> Receipts.verify(whole, head, Fakes.es256("x").pair().getPublic()));
        set("DELETE FROM aa_receipt WHERE handle = '" + h + "' AND seq = 2");
        assertEquals(503, post("aggregator", at(h, "receipts"), obj()).statusCode(), "a table someone changed is not released");
    }

    @Test void aRequestCountsOnceForItsPathFromTheRightParty() {
        ObjectNode k = consent(x -> {}, manifest("analyst", x -> {}));
        String h = granted(k), path = at(h, "receipts"), good = signed("aggregator", path, obj());
        ok(send(path, good));
        assertEquals(409, send(path, good).statusCode(), "used");
        assertEquals(401, send(at(h, "revoke"), signed("aggregator", path, obj())).statusCode(), "signed for another path");
        assertEquals(401, send(path, signed("aggregator", path, obj().put("iat", now() - 600))).statusCode());
        assertEquals(401, send(path, signed("aggregator", path, obj().put("aud", "https://other"))).statusCode());
        assertEquals(403, post("the-lender", path, obj()).statusCode());
        KEYS.put("nobody", Fakes.es256("nobody"));
        assertEquals(401, post("nobody", path, obj()).statusCode());
        assertEquals(400, send(path, "x").statusCode());
    }
}
