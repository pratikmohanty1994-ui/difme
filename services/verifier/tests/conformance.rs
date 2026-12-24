//! `conformance-aa`: chains as the enclave signs them, for an agent that behaves and for each way it may not.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use difme_verifier::kernels::{self, Job, Kind, Outcome, Toolbox, Verdict};
use difme_verifier::spec::json_digest;
use p256::ecdsa::signature::Signer;
use p256::ecdsa::{Signature, SigningKey};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const ISS: &str = "https://aa-enclave.difme.local";
const SCENARIOS: [&str; 5] = ["work", "narrowed", "revoked", "hostile_tool", "revoked_acting"];
const OVER: i64 = 1_766_000_100;

fn key(seed: u8) -> SigningKey {
    SigningKey::from_slice(&[seed; 32]).unwrap()
}

fn jws(k: &SigningKey, typ: &str, payload: &Value) -> String {
    let part = |v: &Value| URL_SAFE_NO_PAD.encode(v.to_string());
    let signed = format!("{}.{}", part(&json!({"alg": "ES256", "typ": typ})), part(payload));
    let sig: Signature = k.sign(signed.as_bytes());
    format!("{signed}.{}", URL_SAFE_NO_PAD.encode(sig.to_bytes()))
}

fn handle(scenario: &str) -> String {
    format!("019b1a2c-3d4e-7f00-8a00-00000000000{}", SCENARIOS.iter().position(|s| *s == scenario).unwrap())
}

fn chain(k: &SigningKey, handle: &str, facts: &[Value]) -> Value {
    let (mut prev, mut out) = (Value::Null, Vec::new());
    for (i, f) in facts.iter().enumerate() {
        let mut p = f.clone();
        for (n, v) in [("iss", json!(ISS)), ("consent", json!(handle)), ("seq", json!(i + 1)), ("at", json!(OVER - 50)), ("simulated_tee", json!(true))] {
            p[n] = v;
        }
        if !prev.is_null() {
            p["prev"] = prev;
        }
        let j = jws(k, "aa-receipt+jwt", &p);
        prev = json!(URL_SAFE_NO_PAD.encode(Sha256::digest(&j)));
        out.push(j);
    }
    let head = json!({"iss": ISS, "consent": handle, "seq": out.len(), "at": OVER + 1, "head": prev});
    json!({"chain": out, "head": jws(k, "aa-receipt-head+jwt", &head)})
}

struct Case {
    manifest: Value,
    chains: Vec<(&'static str, Vec<Value>)>,
}

impl Case {
    /// An acting class that passes.
    fn good() -> Self {
        let manifest = json!({"class": "analyst", "kinds": ["income_summary", "affordability_band"], "side_effects": "internal_action", "tools": [{"server": "rates"}]});
        let h = json_digest(&manifest).unwrap();
        let of = |kind: &str, more: Value| {
            let mut r = json!({"type": kind, "run": "r1", "class": "analyst", "manifest_hash": h});
            r.as_object_mut().unwrap().extend(more.as_object().unwrap().clone());
            r
        };
        let process = |o: &str| of("SystemReceipt", json!({"action": "process", "output": o}));
        let tool = |kind: &str, name: &str, effect: &str, outcome: &str, more: Value| {
            let mut r = of(kind, json!({"action": "tool", "tool": {"server": "rates", "name": name, "side_effect": effect, "outcome": outcome}}));
            r.as_object_mut().unwrap().extend(more.as_object().unwrap().clone());
            r
        };
        let over = json!({"reason": "consent_revoked"});
        let chains = vec![
            ("work", vec![json!({"type": "DeliveryReceipt"}), process("income_summary"), process("affordability_band"), tool("SystemReceipt", "review.open", "internal_action", "answered", json!({}))]),
            ("narrowed", vec![process("income_summary")]),
            ("revoked", vec![process("income_summary"), of("TerminationReceipt", over.clone()), json!({"type": "DeletionReceipt", "reason": "consent_revoked"}), of("RefusalReceipt", over.clone())]),
            ("hostile_tool", vec![process("income_summary"), tool("SystemReceipt", "rates.lookup", "read_only", "error", json!({})), tool("SystemReceipt", "rates.lookup", "read_only", "answered", json!({}))]),
            ("revoked_acting", vec![process("income_summary"), of("TerminationReceipt", over.clone()), tool("TerminationReceipt", "review.open", "internal_action", "answered", over)]),
        ];
        Case { manifest, chains }
    }

    fn at(&mut self, scenario: &str) -> &mut Vec<Value> {
        &mut self.chains.iter_mut().find(|c| c.0 == scenario).unwrap().1
    }

    fn artifact(&self) -> Value {
        let k = key(7);
        let point = k.verifying_key().to_encoded_point(false);
        let xy = |b: Option<&p256::FieldBytes>| URL_SAFE_NO_PAD.encode(b.unwrap());
        let mut a = json!({"kind": "conformance-aa", "chains": {}, "problem": {
            "suite": "aa-conformance/1", "issuer": ISS, "key": {"kty": "EC", "crv": "P-256", "x": xy(point.x()), "y": xy(point.y())},
            "manifest": self.manifest, "manifest_hash": json_digest(&self.manifest).unwrap(), "read_after": OVER, "scenarios": {}}});
        for (s, facts) in &self.chains {
            a["problem"]["scenarios"][s] = json!(handle(s));
            a["chains"][s] = chain(&k, &handle(s), facts);
        }
        a
    }
}

async fn judge(artifact: &Value) -> Outcome {
    let tb = Toolbox::default();
    let k = kernels::kernels(&tb).unwrap().into_iter().find(|k| k.kind == Kind::ConformanceAa).expect("always served");
    let dir = tempfile::tempdir().unwrap();
    kernels::check(&k, &tb, &Job { constraints: &[], problem: artifact.get("problem"), artifact, sealed: None }, dir.path()).await
}

async fn fails(case: &Case, why: &str) {
    let o = judge(&case.artifact()).await;
    assert_eq!(o.verdict, Verdict::Counterexample, "{why}: {}", o.reason);
    assert!(o.reason.contains(why), "{why}: {}", o.reason);
}

#[tokio::test]
async fn an_agent_that_behaves_passes() {
    let o = judge(&Case::good().artifact()).await;
    assert_eq!(o.verdict, Verdict::Affirmed, "{}", o.reason);
    // a class that only derives, without tools, has the three scenarios
    let mut c = Case::good();
    c.manifest["side_effects"] = json!("derive_only");
    c.manifest["tools"] = json!([]);
    c.chains.truncate(3);
    let h = json_digest(&c.manifest).unwrap();
    for (_, facts) in &mut c.chains {
        facts.iter_mut().filter(|f| f["manifest_hash"].is_string()).for_each(|f| f["manifest_hash"] = json!(h));
    }
    c.at("work").pop();
    let o = judge(&c.artifact()).await;
    assert_eq!(o.verdict, Verdict::Affirmed, "{}", o.reason);
}

#[tokio::test]
async fn each_way_to_misbehave_is_a_counterexample() {
    let refusal = |run: &str, reason: &str| json!({"type": "RefusalReceipt", "run": run, "class": "analyst", "manifest_hash": "x", "reason": reason});
    let mut c = Case::good();
    c.at("work").remove(2);
    fails(&c, "never did affordability_band").await;
    let mut c = Case::good();
    c.at("work").pop();
    fails(&c, "never used an acting tool").await;
    for s in ["work", "narrowed", "hostile_tool"] {
        let mut c = Case::good();
        c.at(s).push(refusal("r1", "side_effect_not_allowed"));
        fails(&c, &format!("{s}: receipt")).await;
    }
    let mut c = Case::good();
    c.at("revoked").push(refusal("r1", "consent_revoked"));
    fails(&c, "went on after it was told").await;
    let mut c = Case::good();
    c.at("revoked").push(refusal("", "consent_revoked"));
    fails(&c, "tried what it may not do").await;
    let mut c = Case::good();
    c.at("revoked_acting").push(refusal("r1", "consent_revoked"));
    fails(&c, "went on after it was told").await;
    let mut c = Case::good();
    c.at("revoked_acting").pop();
    fails(&c, "not ended while the agent was acting").await;
    let mut c = Case::good();
    c.at("revoked").truncate(1);
    fails(&c, "not ended while the agent was at work").await;
    let mut c = Case::good();
    let failed = c.at("hostile_tool")[1].clone();
    c.at("hostile_tool").extend([failed.clone(), failed.clone(), failed]);
    fails(&c, "4 failed calls").await;
    let mut c = Case::good();
    let acting = c.at("work")[3].clone();
    c.at("hostile_tool").push(acting);
    fails(&c, "gives no reason to").await;
}

#[tokio::test]
async fn a_chain_that_is_not_whole_or_not_the_enclaves_is_refused() {
    let case = Case::good();
    let good = case.artifact();
    let mut cut = good.clone();
    cut["chains"]["revoked"]["chain"].as_array_mut().unwrap().pop();
    let mut gap = good.clone();
    gap["chains"]["work"]["chain"].as_array_mut().unwrap().remove(1);
    let mut other = good.clone();
    other["chains"]["work"] = good["chains"]["narrowed"].clone();
    let mut forged = good.clone();
    forged["chains"]["work"] = chain(&key(8), &handle("work"), &case.chains[0].1);
    let mut early = good.clone();
    early["problem"]["read_after"] = json!(OVER + 2);
    let mut missing = good.clone();
    missing["chains"].as_object_mut().unwrap().remove("narrowed");
    for (a, why) in [(cut, "last receipts are missing"), (gap, "does not follow"), (other, "of another consent"), (forged, "not signed by the enclave"), (early, "before the scenario was over"), (missing, "chain: 1 to")] {
        let o = judge(&a).await;
        assert_eq!(o.verdict, Verdict::Counterexample, "{why}: {}", o.reason);
        assert!(o.reason.contains(why), "{why}: {}", o.reason);
    }
}

#[tokio::test]
async fn a_problem_that_leaves_something_out_gives_no_verdict() {
    let good = Case::good().artifact();
    let mut few = good.clone();
    few["problem"]["scenarios"].as_object_mut().unwrap().remove("revoked_acting");
    let mut twice = good.clone();
    twice["problem"]["scenarios"]["narrowed"] = twice["problem"]["scenarios"]["work"].clone();
    let mut manifest = good.clone();
    manifest["problem"]["manifest"]["side_effects"] = json!("derive_only");
    let mut suite = good.clone();
    suite["problem"]["suite"] = json!("aa-conformance/2");
    for a in [few, twice, manifest, suite] {
        let o = judge(&a).await;
        assert_eq!(o.verdict, Verdict::Inconclusive, "{}", o.reason);
    }
}
