//! A receipt and its EAT, issued with a fixed key, nonce and time, pinned as `fixtures/receipt.golden.json`. ECDSA
//! here is deterministic (RFC 6979), so the bytes are stable: the exchange's appraiser (Java) checks the same file, which
//! keeps the two sides of the wire format in step. `VERIFIER_BLESS=1` rewrites the file after an intended change.

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use difme_verifier::receipt::{self, Keys, Node};
use difme_verifier::sign::Signer;
use p256::ecdsa::signature::Signer as _;
use p256::ecdsa::{Signature, SigningKey};
use serde_json::{Value, json};

struct TestSigner(SigningKey);

impl Signer for TestSigner {
    async fn sign_es256(&self, _key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
        let s: Signature = self.0.sign(data);
        Ok(s.to_bytes().to_vec())
    }
    async fn certificate(&self, _key: &str) -> Result<String, String> {
        Ok(STANDARD.encode(b"test certificate"))
    }
    async fn decrypt_rsa_oaep(&self, _key: &str, _data: &[u8]) -> Result<Vec<u8>, String> {
        Err("no encryption key here".into())
    }
}

const FIXTURE: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/receipt.golden.json");

#[tokio::test]
async fn receipt_and_eat_match_the_pinned_bytes() {
    let key = SigningKey::from_slice(&[7u8; 32]).unwrap();
    let point = key.verifying_key().to_encoded_point(false);
    let signer = TestSigner(key);
    let keys = Keys { receipt: "verifier-receipt".into(), eat: "verifier-eat".into() };
    let certificate = STANDARD.encode(b"test certificate");
    let node = Node::new(&certificate, Some(format!("sha256:{}", "ab".repeat(32)))).unwrap();
    let nonce = [0x5au8; 32];
    let iat = 1_765_500_000;
    let fields = json!({
        "type": "difme.verification.receipt.v1",
        "receipt_id": "019b1a2c-3d4e-7f00-8a00-00000000a001",
        "task_id": "019b1a2c-3d4e-7f00-8a00-0123456789ab",
        "spec_digest": "A".repeat(43),
        "kernel_digest": format!("sha256:{}", "cd".repeat(32)),
        "artifact_digest": format!("sha256:{}", "ef".repeat(32)),
        "verdict": "affirmed",
        "evidence_bundle_digest": "B".repeat(43),
        "metered_minor": 70000,
        "iat": iat
    });
    let Value::Object(fields) = fields else { unreachable!() };
    let issued = receipt::issue(&signer, &keys, &node, fields, &nonce, iat).await.unwrap();
    let golden = json!({
        "comment": "tests/golden.rs; checked by exchange-svc ReceiptAppraiserTest",
        "public_key_sec1": STANDARD.encode(point.as_bytes()),
        "certificate": certificate,
        "receipt_key": keys.receipt,
        "eat_key": keys.eat,
        "image_digest": node.image_digest,
        "nonce": URL_SAFE_NO_PAD.encode(nonce),
        "now_s": iat + 5,
        "receipt": issued.receipt,
        "receipt_jws": issued.jws,
        "eat": URL_SAFE_NO_PAD.encode(&issued.eat)
    });
    let text = serde_json::to_string_pretty(&golden).unwrap() + "\n";
    if std::env::var_os("VERIFIER_BLESS").is_some() {
        std::fs::write(FIXTURE, &text).unwrap();
    }
    let pinned = std::fs::read_to_string(FIXTURE).expect("fixtures/receipt.golden.json (VERIFIER_BLESS=1 writes it)");
    assert_eq!(pinned, text, "the receipt or EAT bytes changed; if intended, rerun with VERIFIER_BLESS=1 and update the appraiser");
}
