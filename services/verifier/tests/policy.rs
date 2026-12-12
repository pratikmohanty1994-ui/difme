//! Tier 3: the fulfilment policies compiled to Wasm (`VERIFIER_POLICY`, the `opa build -t wasm` bundle directory).
//! First the shared rule vectors, which the exchange's in-process rules must also pass (`FulfilVectorsTest`); then the
//! kernel end to end with signed attestations, where the node's own checks (auction, date, pinned issuer, signature)
//! run before any rule.

use base64::Engine;
use base64::engine::general_purpose::STANDARD;
use difme_verifier::jcs;
use difme_verifier::kernels::{self, Job, Kernel, Kind, Toolbox, Verdict, policy};
use ed25519_dalek::{Signer, SigningKey};
use serde_json::{Value, json};

fn bundle() -> Option<(Toolbox, Vec<Kernel>)> {
    let tb = Toolbox::from_env();
    let ks: Vec<Kernel> = kernels::kernels(&tb).unwrap().into_iter().filter(|k| k.kind == Kind::Fulfil).collect();
    if ks.is_empty() {
        assert!(std::env::var_os("VERIFIER_REQUIRE_ALL").is_none(), "VERIFIER_POLICY is not configured");
        eprintln!("skipped: VERIFIER_POLICY is not configured");
        return None;
    }
    Some((tb, ks))
}

#[tokio::test]
async fn the_rule_vectors_hold_in_the_wasm_policies() {
    let Some((_, ks)) = bundle() else { return };
    let doc: Value = serde_json::from_str(&std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/policies/vectors.json")).unwrap()).unwrap();
    let mut disagree = Vec::new();
    for v in doc["vectors"].as_array().unwrap() {
        let k = ks.iter().find(|k| k.name() == format!("fulfil-{}", v["pack"].as_str().unwrap())).expect("a kernel for every pack");
        let input = json!({"context": v["context"], "proof": v["proof"]});
        let problems = policy::evaluate(&k.program, k.entrypoint.as_deref().unwrap(), &input).await.unwrap();
        if problems.is_empty() != v["ok"].as_bool().unwrap() {
            disagree.push(format!("{}: {problems:?}", v["name"]));
        }
    }
    assert!(disagree.is_empty(), "{disagree:#?}");
    assert_eq!(ks.len(), 8, "one kernel per pack");
}

const NOW_MS: i64 = 1_765_500_000_000;

fn key(seed: u8) -> SigningKey {
    SigningKey::from_bytes(&[seed; 32])
}

fn signed(k: &SigningKey, kind: &str, issuer: &str, auction: i64, at: i64, claims: Value) -> Value {
    let body = json!({"type": kind, "issuer": issuer, "auctionId": auction, "issuedAtMs": at, "claims": claims});
    let sig = k.sign(jcs::canonical(&body).unwrap().as_bytes());
    let mut a = body;
    a["signature"] = json!(STANDARD.encode(sig.to_bytes()));
    a
}

fn spki(k: &SigningKey) -> String {
    let mut der = vec![0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00];
    der.extend_from_slice(k.verifying_key().as_bytes());
    STANDARD.encode(der)
}

fn problem() -> Value {
    json!({"auction_id": 7, "provider": "provider:3", "principal_minor": 5000,
           "spec": {"passengerRef": "p-1"},
           "keys": {"carrier:6E": spki(&key(1)), "carrier:XX": STANDARD.encode(key(2).verifying_key().as_bytes())}})
}

fn pnr(k: &SigningKey, issuer: &str, auction: i64, at: i64, fare: i64) -> Value {
    signed(k, "PNR", issuer, auction, at, json!({"pnr": "X7K2QP", "status": "TICKETED", "fareMinor": fare, "passengerRef": "p-1", "bookedBy": "provider:3"}))
}

async fn verdict(tb: &Toolbox, k: &Kernel, problem: Option<&Value>, artifact: Value) -> (Verdict, String) {
    let dir = tempfile::tempdir().unwrap();
    let o = kernels::check(k, tb, &Job { constraints: &[], problem, artifact: &artifact, sealed: None }, dir.path()).await;
    (o.verdict, o.reason)
}

#[tokio::test]
async fn signed_attestations_are_checked_before_the_rules() {
    let Some((tb, ks)) = bundle() else { return };
    let k = ks.iter().find(|k| k.name() == "fulfil-fr02-book").unwrap();
    assert_eq!(k.kind.tier(), 3);
    let p = problem();
    let at = NOW_MS;
    let art = |a: Value| json!({"kind": "fulfil-fr02-book", "proof": [a]});

    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(1), "carrier:6E", 7, at, 5000))).await;
    assert_eq!(v, Verdict::Affirmed, "{why}");
    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(2), "carrier:XX", 7, at, 5000))).await;
    assert_eq!(v, Verdict::Affirmed, "a raw 32-byte key: {why}");

    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(1), "carrier:6E", 7, at, 4000))).await;
    assert_eq!((v, why.contains("fare")), (Verdict::Counterexample, true), "a rule fails: {why}");
    let mut forged = pnr(&key(1), "carrier:6E", 7, at, 5000);
    forged["claims"]["fareMinor"] = json!(6000);
    let (v, why) = verdict(&tb, k, Some(&p), art(forged)).await;
    assert_eq!((v, why.contains("signature")), (Verdict::Counterexample, true), "{why}");
    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(1), "carrier:ZZ", 7, at, 5000))).await;
    assert_eq!((v, why.contains("pinned no key")), (Verdict::Counterexample, true), "{why}");
    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(1), "carrier:6E", 8, at, 5000))).await;
    assert_eq!((v, why.contains("another auction")), (Verdict::Counterexample, true), "{why}");
    let future = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64 + 3_600_000;
    let (v, why) = verdict(&tb, k, Some(&p), art(pnr(&key(1), "carrier:6E", 7, future, 5000))).await;
    assert_eq!((v, why.contains("future")), (Verdict::Counterexample, true), "{why}");
    let (v, _) = verdict(&tb, k, Some(&p), json!({"kind": "fulfil-fr02-book", "proof": []})).await;
    assert_eq!(v, Verdict::Counterexample, "an empty proof");
    let (v, _) = verdict(&tb, k, Some(&p), json!({"kind": "fulfil-fr05-grow", "proof": [pnr(&key(1), "carrier:6E", 7, at, 5000)]})).await;
    assert_eq!(v, Verdict::Counterexample, "the artifact names another kernel");

    let mut no_keys = problem();
    no_keys["keys"]["carrier:6E"] = json!("AAAA");
    let (v, why) = verdict(&tb, k, Some(&no_keys), art(pnr(&key(1), "carrier:6E", 7, at, 5000))).await;
    assert_eq!((v, why.contains("problem")), (Verdict::Inconclusive, true), "the buyer's problem is at fault: {why}");
    let (v, _) = verdict(&tb, k, None, art(pnr(&key(1), "carrier:6E", 7, at, 5000))).await;
    assert_eq!(v, Verdict::Inconclusive, "no pinned problem");
}

#[test]
fn a_bundle_without_pack_entrypoints_is_refused() {
    let dir = tempfile::tempdir().unwrap();
    std::fs::write(dir.path().join(".manifest"), r#"{"wasm": [{"entrypoint": "difme/other/allow", "module": "/policy.wasm"}]}"#).unwrap();
    assert!(policy::entrypoints(dir.path()).unwrap_err().to_string().contains("difme/fulfil/<pack>/problems"));
    std::fs::write(dir.path().join(".manifest"), r#"{"wasm": [{"entrypoint": "difme/fulfil/fr02_book/problems", "module": "/policy.wasm"}]}"#).unwrap();
    assert_eq!(policy::entrypoints(dir.path()).unwrap(), vec![("fr02-book".to_string(), "difme/fulfil/fr02_book/problems".to_string())]);
}
