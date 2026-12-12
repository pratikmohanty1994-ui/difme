//! The gRPC service end to end, with an in-memory test signer standing in for the security module (test only; the
//! node itself signs only through the module). The full path needs Z3 (`VERIFIER_Z3`); the refusals do not. The
//! test signer "unwraps" a Tier 2 holdout key by stripping a `wrapped:` prefix, standing in for RSA-OAEP in the module.

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use coset::{CoseSign1, TaggedCborSerializable};
use difme_verifier::kernels::{self, Kernel, Kind, Toolbox};
use difme_verifier::receipt::{CLAIM_KERNEL, CLAIM_NONCE, CLAIM_RECEIPT, Keys};
use difme_verifier::service::proto::verifier_service_client::VerifierServiceClient;
use difme_verifier::service::proto::verifier_service_server::VerifierServiceServer;
use difme_verifier::service::proto::*;
use difme_verifier::service::{Config, Verifier};
use difme_verifier::sign::Signer;
use difme_verifier::{jcs, spec};
use p256::ecdsa::signature::{Signer as _, Verifier as _};
use p256::ecdsa::{Signature, SigningKey, VerifyingKey};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tonic::transport::Channel;

struct TestSigner(SigningKey);

impl Signer for TestSigner {
    async fn sign_es256(&self, _key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
        let s: Signature = self.0.sign(data);
        Ok(s.to_bytes().to_vec())
    }
    async fn certificate(&self, _key: &str) -> Result<String, String> {
        Ok(STANDARD.encode(b"test certificate"))
    }
    async fn decrypt_rsa_oaep(&self, key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
        match (key, data.strip_prefix(b"wrapped:")) {
            ("verifier-holdout", Some(k)) => Ok(k.to_vec()),
            _ => Err("security module: 500 Internal Server Error".into()),
        }
    }
}

const TASK: &str = "019b1a2c-3d4e-7f00-8a00-0123456789ab";

fn key() -> SigningKey {
    SigningKey::from_slice(&[7u8; 32]).unwrap()
}

async fn start(kernels: Vec<Kernel>, tb: Toolbox) -> VerifierServiceClient<Channel> {
    let cfg = Config {
        spiffe_id: "spiffe://difme.local/ns/verifier/sa/verifier".into(),
        keys: Keys { receipt: "verifier-receipt".into(), eat: "verifier-eat".into() },
        holdout_key: "verifier-holdout".into(),
        image_digest: None,
        exchange: None,
        artifact_hosts: vec![],
        work_dir: std::env::temp_dir(),
        concurrency: 1,
    };
    let svc = Verifier::new(cfg, tb, kernels, TestSigner(key())).unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(
        tonic::transport::Server::builder()
            .add_service(VerifierServiceServer::new(svc))
            .serve_with_incoming(tokio_stream::wrappers::TcpListenerStream::new(listener)),
    );
    VerifierServiceClient::connect(format!("http://{addr}")).await.unwrap()
}

fn spec_bytes(kernel: &str) -> Vec<u8> {
    let v = json!({
        "type": "difme.task.spec.v1", "task_id": TASK,
        "verification": {"tier": 1, "kernel_digest": kernel,
            "formal_constraints": ["(set-logic QF_LIA)", "(declare-const x Int)", "(assert (> x 3))"]}
    });
    jcs::canonical(&v).unwrap().into_bytes()
}

fn artifact(x: &str) -> (String, String) {
    let bytes = json!({"kind": "smt-model", "assignments": {"x": x}}).to_string().into_bytes();
    (format!("sha256:{}", kernels::hex(&Sha256::digest(&bytes))), format!("data:application/json;base64,{}", STANDARD.encode(&bytes)))
}

async fn submit(c: &mut VerifierServiceClient<Channel>, kernel: &str, x: &str, nonce: Vec<u8>) -> Result<String, tonic::Status> {
    let (digest, uri) = artifact(x);
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_bytes(kernel), artifact_digest: digest, artifact_uri: uri, nonce, holdout_key_wrapped: vec![] };
    c.submit(r).await.map(|r| r.into_inner().verification_id)
}

async fn nonce(c: &mut VerifierServiceClient<Channel>) -> Vec<u8> {
    c.challenge(ChallengeRequest { task_id: TASK.into() }).await.unwrap().into_inner().nonce
}

async fn finished(c: &mut VerifierServiceClient<Channel>, id: &str) -> GetVerificationResponse {
    for _ in 0..200 {
        let r = c.get_verification(GetVerificationRequest { verification_id: id.into() }).await.unwrap().into_inner();
        if r.state == State::Done as i32 || r.state == State::Failed as i32 {
            return r;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    panic!("verification {id} did not finish");
}

/// Verifies the JWS and the EAT with the node's key and returns the receipt.
fn open(r: &GetVerificationResponse, nonce: &[u8]) -> Value {
    let vk = VerifyingKey::from(&key());
    let jws = String::from_utf8(r.receipt_jws.clone()).unwrap();
    let parts: Vec<&str> = jws.split('.').collect();
    let sig = Signature::from_slice(&URL_SAFE_NO_PAD.decode(parts[2]).unwrap()).unwrap();
    vk.verify(format!("{}.{}", parts[0], parts[1]).as_bytes(), &sig).expect("receipt signature");
    let header: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[0]).unwrap()).unwrap();
    assert_eq!((header["alg"].as_str(), header["x5c"].as_array().map(Vec::len)), (Some("ES256"), Some(1)));
    let receipt: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[1]).unwrap()).unwrap();

    let eat = CoseSign1::from_tagged_slice(&r.eat).unwrap();
    eat.verify_signature(b"", |s, d| vk.verify(d, &Signature::from_slice(s).map_err(|_| ())?).map_err(|_| ())).expect("EAT signature");
    assert_eq!(URL_SAFE_NO_PAD.decode(receipt["eat"].as_str().unwrap()).unwrap(), r.eat, "the receipt carries its EAT");
    let claims: coset::cbor::Value = coset::cbor::from_reader(eat.payload.as_deref().unwrap()).unwrap();
    let claim = |k: i64| claims.as_map().unwrap().iter().find(|(c, _)| c.as_integer() == Some(k.into())).map(|(_, v)| v.clone()).unwrap();
    assert_eq!(claim(CLAIM_NONCE).as_bytes().unwrap(), &nonce.to_vec(), "EAT nonce is the challenge");
    assert_eq!(claim(CLAIM_KERNEL).as_text().unwrap(), receipt["kernel_digest"].as_str().unwrap());
    let mut without = receipt.as_object().unwrap().clone();
    without.remove("eat");
    let binding = Sha256::digest(jcs::canonical(&Value::Object(without)).unwrap().as_bytes()).to_vec();
    assert_eq!(claim(CLAIM_RECEIPT).as_bytes().unwrap(), &binding, "EAT binds the receipt");

    let evidence = STANDARD.decode(r.evidence_bundle_uri.strip_prefix("data:application/json;base64,").unwrap()).unwrap();
    assert_eq!(spec::b64_sha256(&evidence), receipt["evidence_bundle_digest"].as_str().unwrap());
    receipt
}

#[tokio::test]
async fn a_model_is_judged_and_the_receipt_is_signed_and_bound_to_its_eat() {
    let tb = Toolbox::from_env();
    let Some(k) = kernels::kernels(&tb).unwrap().into_iter().find(|k| k.kind == Kind::SmtModel) else {
        assert!(std::env::var_os("VERIFIER_REQUIRE_ALL").is_none(), "VERIFIER_Z3 is not configured");
        return eprintln!("skipped: VERIFIER_Z3 is not configured");
    };
    let digest = k.digest.clone();
    let mut c = start(vec![k], tb).await;

    let n = nonce(&mut c).await;
    let id = submit(&mut c, &digest, "4", n.clone()).await.unwrap();
    let r = finished(&mut c, &id).await;
    assert_eq!((r.state, r.verdict, r.tier), (State::Done as i32, Verdict::Affirmed as i32, Tier::Formal as i32));
    let receipt = open(&r, &n);
    assert_eq!(receipt["type"], "difme.verification.receipt.v1");
    assert_eq!((receipt["task_id"].as_str(), receipt["verdict"].as_str()), (Some(TASK), Some("affirmed")));
    assert_eq!(receipt["spec_digest"].as_str().unwrap(), spec::b64_sha256(&spec_bytes(&digest)));
    assert_eq!(receipt["artifact_digest"].as_str().unwrap(), artifact("4").0);
    assert!(spec::is_uuid7(receipt["receipt_id"].as_str().unwrap()));
    assert!(receipt.get("counterexample_witness_digest").is_none());

    // a model that violates the constraints: a counterexample, with its witness digest
    let n = nonce(&mut c).await;
    let id = submit(&mut c, &digest, "1", n.clone()).await.unwrap();
    let r = finished(&mut c, &id).await;
    let receipt = open(&r, &n);
    assert_eq!(receipt["verdict"], "counterexample");
    assert!(spec::is_b64_sha256(receipt["counterexample_witness_digest"].as_str().unwrap()));

    // the node describes itself with the kernel it serves
    let d = c.describe(DescribeRequest {}).await.unwrap().into_inner();
    assert_eq!((d.kernels.len(), d.kernels[0].digest.as_str(), d.kernels[0].name.as_str()), (1, digest.as_str(), "smt-model"));
    assert!(CoseSign1::from_tagged_slice(&d.eat).is_ok());
}

#[tokio::test]
async fn submissions_need_a_fresh_nonce_a_canonical_spec_and_a_served_kernel() {
    let fake = Kernel { kind: Kind::SmtModel, name: "smt-model".into(), entrypoint: None, digest: format!("sha256:{}", "b".repeat(64)), program: "/nonexistent".into(), description: json!({}) };
    let digest = fake.digest.clone();
    let mut c = start(vec![fake], Toolbox::default()).await;

    // a nonce never issued, and one used twice
    assert_eq!(submit(&mut c, &digest, "4", vec![1; 32]).await.unwrap_err().code(), tonic::Code::FailedPrecondition);
    let n = nonce(&mut c).await;
    submit(&mut c, &digest, "4", n.clone()).await.unwrap();
    assert_eq!(submit(&mut c, &digest, "4", n).await.unwrap_err().code(), tonic::Code::FailedPrecondition);

    // a nonce issued for another task
    let other = c.challenge(ChallengeRequest { task_id: "019b1a2c-3d4e-7f00-8a00-0123456789ac".into() }).await.unwrap().into_inner().nonce;
    assert_eq!(submit(&mut c, &digest, "4", other).await.unwrap_err().code(), tonic::Code::FailedPrecondition);

    // a kernel this node does not serve
    let n = nonce(&mut c).await;
    let unknown = format!("sha256:{}", "c".repeat(64));
    assert_eq!(submit(&mut c, &unknown, "4", n).await.unwrap_err().code(), tonic::Code::FailedPrecondition);

    // spec bytes that are not the JCS form
    let n = nonce(&mut c).await;
    let (d, uri) = artifact("4");
    let mut bytes = spec_bytes(&digest);
    bytes.push(b' ');
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: bytes, artifact_digest: d.clone(), artifact_uri: uri, nonce: n, holdout_key_wrapped: vec![] };
    assert_eq!(c.submit(r).await.unwrap_err().code(), tonic::Code::InvalidArgument);

    // an artifact host nobody allowed
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_bytes(&digest), artifact_digest: d, artifact_uri: "https://example.org/a.json".into(), nonce: n, holdout_key_wrapped: vec![] };
    assert_eq!(c.submit(r).await.unwrap_err().code(), tonic::Code::InvalidArgument);
}

#[tokio::test]
async fn an_artifact_that_is_not_the_committed_one_gets_no_receipt() {
    let fake = Kernel { kind: Kind::SmtModel, name: "smt-model".into(), entrypoint: None, digest: format!("sha256:{}", "b".repeat(64)), program: "/nonexistent".into(), description: json!({}) };
    let digest = fake.digest.clone();
    let mut c = start(vec![fake], Toolbox::default()).await;
    let n = nonce(&mut c).await;
    let (_, uri) = artifact("4");
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_bytes(&digest), artifact_digest: artifact("5").0, artifact_uri: uri, nonce: n, holdout_key_wrapped: vec![] };
    let id = c.submit(r).await.unwrap().into_inner().verification_id;
    let r = finished(&mut c, &id).await;
    assert_eq!(r.state, State::Failed as i32);
    assert!(r.failure.contains("not sha256:") && r.receipt_jws.is_empty(), "{}", r.failure);
}

#[tokio::test]
async fn a_tier_3_run_needs_the_policy_module_the_spec_pins() {
    let wasm = "c".repeat(64);
    let fake = Kernel {
        kind: Kind::Fulfil,
        name: "fulfil-fr02-book".into(),
        entrypoint: Some("difme/fulfil/fr02_book/problems".into()),
        digest: format!("sha256:{}", "d".repeat(64)),
        program: "/nonexistent/policy.wasm".into(),
        description: json!({"files": {"policy.wasm": wasm}}),
    };
    let digest = fake.digest.clone();
    let mut c = start(vec![fake], Toolbox::default()).await;
    let (d, uri) = artifact("4");
    let spec = |pinned: &str| {
        let v = json!({"type": "difme.task.spec.v1", "task_id": TASK,
            "verification": {"tier": 3, "kernel_digest": digest, "policy_wasm_digest": pinned, "problem_digest": "A".repeat(43)}});
        jcs::canonical(&v).unwrap().into_bytes()
    };
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec(&format!("sha256:{}", "e".repeat(64))), artifact_digest: d.clone(), artifact_uri: uri.clone(), nonce: n, holdout_key_wrapped: vec![] };
    let e = c.submit(r).await.unwrap_err();
    assert_eq!(e.code(), tonic::Code::InvalidArgument);
    assert!(e.message().contains("policy module"), "{}", e.message());
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec(&format!("sha256:{wasm}")), artifact_digest: d, artifact_uri: uri, nonce: n, holdout_key_wrapped: vec![] };
    assert!(c.submit(r).await.is_ok(), "the pinned module is the one the kernel runs");
}

/// A Tier 2 job end to end: the holdout key unwrapped by the (test) security module, the tests run, and the evidence
/// carrying the summary and the SBOM but no holdout case.
#[tokio::test]
async fn a_tier_2_run_unwraps_the_holdout_key_and_signs_the_result() {
    use aes_gcm::aead::{Aead, KeyInit, Payload};
    let tb = Toolbox::default();
    let k = kernels::kernels(&tb).unwrap().into_iter().find(|k| k.kind == Kind::SandboxWasi).unwrap();
    let kernel_digest = k.digest.clone();
    let mut c = start(vec![k], tb).await;
    let cat = wat::parse_str(
        r#"(module
          (import "wasi_snapshot_preview1" "fd_read" (func $read (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "fd_write" (func $write (param i32 i32 i32 i32) (result i32)))
          (memory (export "memory") 1)
          (func (export "_start") (local $n i32)
            (block $done (loop $more
              (i32.store (i32.const 0) (i32.const 64)) (i32.store (i32.const 4) (i32.const 4096))
              (br_if $done (call $read (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 16)))
              (local.set $n (i32.load (i32.const 16))) (br_if $done (i32.eqz (local.get $n)))
              (i32.store (i32.const 4) (local.get $n))
              (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 20))) (br $more)))))"#,
    )
    .unwrap();
    let key = [5u8; 32];
    let cases = [json!({"input": "the hidden case", "output": "the hidden case"})];
    let ct = aes_gcm::Aes256Gcm::new((&key).into()).encrypt(&aes_gcm::Nonce::from([1u8; 12]), Payload { msg: json!(cases).to_string().as_bytes(), aad: TASK.as_bytes() }).unwrap();
    let sealed = [&[1u8; 12][..], &ct].concat();
    let public = json!([{"input": "hi", "output": "hi"}]);
    let job = |wrapped: &[u8]| {
        let problem = json!({"public_tests": public, "holdout": {"ciphertext": STANDARD.encode(&sealed), "wrapped_key": STANDARD.encode(wrapped)}});
        let spec = json!({"type": "difme.task.spec.v1", "task_id": TASK, "verification": {
            "tier": 2, "kernel_digest": kernel_digest, "problem_digest": spec::json_digest(&problem).unwrap(),
            "public_tests_digest": format!("sha256:{}", kernels::hex(&Sha256::digest(jcs::canonical(&public).unwrap().as_bytes()))),
            "holdout": {"ciphertext_digest": format!("sha256:{}", kernels::hex(&Sha256::digest(&sealed))),
                        "plaintext_merkle_root": kernels::sandbox::merkle_root(&cases).unwrap()}}});
        let bytes = json!({"kind": "sandbox-wasi", "module": STANDARD.encode(&cat), "problem": problem}).to_string().into_bytes();
        let digest = format!("sha256:{}", kernels::hex(&Sha256::digest(&bytes)));
        (jcs::canonical(&spec).unwrap().into_bytes(), digest, format!("data:application/json;base64,{}", STANDARD.encode(&bytes)))
    };

    let (spec_jcs, digest, uri) = job(&[b"wrapped:".as_slice(), &key].concat());
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_jcs.clone(), artifact_digest: digest.clone(), artifact_uri: uri.clone(), nonce: n.clone(), holdout_key_wrapped: vec![] };
    let id = c.submit(r).await.unwrap().into_inner().verification_id;
    let r = finished(&mut c, &id).await;
    assert_eq!((r.state, r.verdict, r.tier), (State::Done as i32, Verdict::Affirmed as i32, Tier::Sandbox as i32), "{}", r.failure);
    let receipt = open(&r, &n);
    assert_eq!(receipt["kernel_digest"].as_str(), Some(kernel_digest.as_str()));
    let evidence = String::from_utf8(STANDARD.decode(r.evidence_bundle_uri.strip_prefix("data:application/json;base64,").unwrap()).unwrap()).unwrap();
    let e: Value = serde_json::from_str(&evidence).unwrap();
    assert_eq!((e["details"]["tests"]["passed"].as_u64(), e["details"]["sbom"]["bomFormat"].as_str()), (Some(2), Some("CycloneDX")));
    assert!(!evidence.contains("the hidden case"), "no holdout case in the evidence");

    // the wrapped key travels in the pinned problem, never on the side
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_jcs, artifact_digest: digest, artifact_uri: uri, nonce: n, holdout_key_wrapped: vec![1] };
    assert_eq!(c.submit(r).await.unwrap_err().code(), tonic::Code::InvalidArgument);

    // a key the module cannot unwrap: no verdict at all (nothing to settle or slash), and no receipt
    let (spec_jcs, digest, uri) = job(b"garbage");
    let n = nonce(&mut c).await;
    let r = SubmitRequest { task_id: TASK.into(), task_spec_jcs: spec_jcs, artifact_digest: digest, artifact_uri: uri, nonce: n, holdout_key_wrapped: vec![] };
    let id = c.submit(r).await.unwrap().into_inner().verification_id;
    let r = finished(&mut c, &id).await;
    assert_eq!(r.state, State::Failed as i32);
    assert!(r.failure.contains("holdout key not unwrapped") && r.receipt_jws.is_empty(), "{}", r.failure);
}
