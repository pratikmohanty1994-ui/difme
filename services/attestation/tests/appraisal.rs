//! Appraisal of COSE-signed EATs: one clean pass, then each named check failing on its own.

use coset::{CborSerializable, CoseSign1Builder, HeaderBuilder, iana};
use difme_attestation_verifier::proto::VerifyRequest;
use difme_attestation_verifier::{Policy, Verifier, EAT_NONCE, EAT_RULE_SHA256};
use p256::ecdsa::{signature::Signer, Signature, SigningKey};
use std::collections::{HashMap, HashSet};

const WASM: &str = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
const NOW: i64 = 1_800_000_000_000;

fn key(seed: u8) -> SigningKey {
    SigningKey::from_slice(&[seed; 32]).unwrap()
}

fn eat(signer: &SigningKey, nonce: &[u8]) -> Vec<u8> {
    eat_for(signer, nonce, Some(WASM))
}

fn eat_for(signer: &SigningKey, nonce: &[u8], rule: Option<&str>) -> Vec<u8> {
    use coset::cbor::Value;
    let mut claims = vec![(Value::Integer(EAT_NONCE.into()), Value::Bytes(nonce.to_vec()))];
    if let Some(r) = rule {
        claims.push((Value::Integer(EAT_RULE_SHA256.into()), Value::Text(r.into())));
    }
    let claims = Value::Map(claims);
    let mut payload = Vec::new();
    coset::cbor::into_writer(&claims, &mut payload).unwrap();
    CoseSign1Builder::new()
        .protected(HeaderBuilder::new().algorithm(iana::Algorithm::ES256).build())
        .payload(payload)
        .create_signature(b"", |data| { let s: Signature = signer.sign(data); s.to_vec() })
        .build()
        .to_vec()
        .unwrap()
}

fn verifier() -> Verifier {
    let mut device_keys = HashMap::new();
    device_keys.insert("dev-1".to_string(), *key(1).verifying_key());
    device_keys.insert("dev-2".to_string(), *key(2).verifying_key());
    Verifier::new(Policy {
        device_keys,
        approved_wasm: HashSet::from([WASM.to_string()]),
        revoked: HashSet::from(["dev-2".to_string()]),
    })
}

fn req(device: &str, token: Vec<u8>, nonce: &[u8], wasm: &str, fraud: f64) -> VerifyRequest {
    VerifyRequest { device_id: device.into(), eat_token: token, nonce: nonce.to_vec(), fraud_score: fraud, wasm_module_sha256: wasm.into(), device_key: Vec::new() }
}

#[test]
fn a_phone_not_on_file_brings_its_key() {
    let v = verifier();
    let ask = |device: &str, signer: u8, shown: u8| {
        let (n, _) = v.challenge(device, NOW);
        let mut r = req(device, eat(&key(signer), &n), &n, WASM, 0.0);
        r.device_key = key(shown).verifying_key().to_encoded_point(false).as_bytes().to_vec();
        v.verify(&r, NOW).failed_checks
    };
    assert!(ask("phone-9", 9, 9).is_empty());
    assert_eq!(ask("phone-9", 9, 8), ["signature"]);
    assert_eq!(ask("dev-1", 9, 9), ["signature"], "the key on file goes first");
}

#[test]
fn clean_evidence_is_trusted_once() {
    let v = verifier();
    let (nonce, exp) = v.challenge("dev-1", NOW);
    assert_eq!(exp, NOW + 60_000);
    let r = v.verify(&req("dev-1", eat(&key(1), &nonce), &nonce, WASM, 0.1), NOW + 1_000);
    assert!(r.trusted, "{:?}", r.failed_checks);
    assert!(!r.fallback_server_check);
    let replay = v.verify(&req("dev-1", eat(&key(1), &nonce), &nonce, WASM, 0.1), NOW + 2_000);
    assert_eq!(replay.failed_checks, vec!["freshness"], "a nonce is single use");
    assert!(replay.fallback_server_check);
}

#[test]
fn the_approved_rule_must_be_the_one_the_device_signed() {
    let v = verifier();
    for rule in [None, Some("0".repeat(64))] {
        let (n, _) = v.challenge("dev-1", NOW);
        let r = v.verify(&req("dev-1", eat_for(&key(1), &n, rule.as_deref()), &n, WASM, 0.1), NOW);
        assert_eq!(r.failed_checks, vec!["binary_hash"], "reported an approved hash, signed {rule:?}");
    }
}

#[test]
fn each_check_fails_on_its_own() {
    let v = verifier();
    // expired nonce
    let (n, _) = v.challenge("dev-1", NOW);
    assert_eq!(v.verify(&req("dev-1", eat(&key(1), &n), &n, WASM, 0.0), NOW + 61_000).failed_checks, vec!["freshness"]);
    // nonce issued to another device
    let (n, _) = v.challenge("dev-9", NOW);
    assert_eq!(v.verify(&req("dev-1", eat(&key(1), &n), &n, WASM, 0.0), NOW).failed_checks, vec!["freshness"]);
    // signed by the wrong key
    let (n, _) = v.challenge("dev-1", NOW);
    assert_eq!(v.verify(&req("dev-1", eat(&key(7), &n), &n, WASM, 0.0), NOW).failed_checks, vec!["signature"]);
    // EAT carries a different nonce than the one presented
    let (n, _) = v.challenge("dev-1", NOW);
    assert_eq!(v.verify(&req("dev-1", eat(&key(1), b"other"), &n, WASM, 0.0), NOW).failed_checks, vec!["signature"]);
    // garbage token
    let (n, _) = v.challenge("dev-1", NOW);
    assert_eq!(v.verify(&req("dev-1", vec![1, 2, 3], &n, WASM, 0.0), NOW).failed_checks, vec!["signature"]);
    // unapproved Wasm build
    let (n, _) = v.challenge("dev-1", NOW);
    assert_eq!(v.verify(&req("dev-1", eat(&key(1), &n), &n, &"0".repeat(64), 0.0), NOW).failed_checks, vec!["binary_hash"]);
    // revoked platform (valid evidence otherwise)
    let (n, _) = v.challenge("dev-2", NOW);
    assert_eq!(v.verify(&req("dev-2", eat(&key(2), &n), &n, WASM, 0.0), NOW).failed_checks, vec!["revoked_platform"]);
}

#[test]
fn high_fraud_score_falls_back_even_when_trusted() {
    let v = verifier();
    let (n, _) = v.challenge("dev-1", NOW);
    let r = v.verify(&req("dev-1", eat(&key(1), &n), &n, WASM, 0.85), NOW);
    assert!(r.trusted);
    assert!(r.fallback_server_check);
}

#[test]
fn device_key_files_skip_comments_and_refuse_bad_lines() {
    let k = key(7);
    let hex: String = k.verifying_key().to_encoded_point(false).as_bytes().iter().map(|b| format!("{b:02x}")).collect();
    let keys = difme_attestation_verifier::device_keys_from(&format!("# CI device\n\nci-device-1 {hex}\n")).unwrap();
    assert_eq!(keys.len(), 1);
    assert!(keys.contains_key("ci-device-1"));
    assert!(difme_attestation_verifier::device_keys_from("ci-device-1").is_err());
    assert!(difme_attestation_verifier::device_keys_from("ci-device-1 zz").is_err());
}

/// ci/vc-check.py builds its test device's EAT by hand (Python CBOR + COSE_Sign1). This vector, made by that code,
/// must pass every check here except freshness (its nonce was not issued by this verifier instance).
#[test]
fn the_cluster_checks_test_device_eat_verifies() {
    let pub_hex = "042ceb4dcb9effb5458772998eaad117e3aac9ac30987407c62ad1c15a127470f9e1448fabb1d25d787eedc4fd093c54f2a1bf2f8490e0b359afe5e01aa9a4043b";
    let token_hex = "d28443a10126a05891a30a5820000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f19010058210195e53cae8c0ad74585d1d8ed0fc2f8dac872185b3dbe2b85d8602abdaa3811863a00011171784063313766633261386262656438633338636433613332306666313536343062363132633561303736396436383436383931656666303563646364323238373866584028399512d2c0730248ff968be6792a8fe6dd99c3b873176b2a9eb53d83346147f5b89af42430986f9e844fc0697675b18df7aef8bb89e6b320f2a00a0d4c56ed";
    let unhex = |s: &str| (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect::<Vec<u8>>();
    let keys = difme_attestation_verifier::device_keys_from(&format!("ci-device-a74a82f730b6 {pub_hex}")).unwrap();
    let v = Verifier::new(Policy {
        device_keys: keys,
        approved_wasm: HashSet::from(["c17fc2a8bbed8c38cd3a320ff15640b612c5a0769d6846891eff05cdcd22878f".to_string()]),
        revoked: HashSet::new(),
    });
    let nonce: Vec<u8> = (0u8..32).collect();
    let r = v.verify(&req("ci-device-a74a82f730b6", unhex(token_hex), &nonce, "c17fc2a8bbed8c38cd3a320ff15640b612c5a0769d6846891eff05cdcd22878f", 0.0), NOW);
    assert_eq!(r.failed_checks, vec!["freshness".to_string()]);
}

#[test]
fn a_device_registered_after_start_verifies_without_a_restart() {
    let (pub_hex, token_hex) = ("042ceb4dcb9effb5458772998eaad117e3aac9ac30987407c62ad1c15a127470f9e1448fabb1d25d787eedc4fd093c54f2a1bf2f8490e0b359afe5e01aa9a4043b", "d28443a10126a05891a30a5820000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f19010058210195e53cae8c0ad74585d1d8ed0fc2f8dac872185b3dbe2b85d8602abdaa3811863a00011171784063313766633261386262656438633338636433613332306666313536343062363132633561303736396436383436383931656666303563646364323238373866584028399512d2c0730248ff968be6792a8fe6dd99c3b873176b2a9eb53d83346147f5b89af42430986f9e844fc0697675b18df7aef8bb89e6b320f2a00a0d4c56ed");
    let unhex = |s: &str| (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect::<Vec<u8>>();
    let rule = "c17fc2a8bbed8c38cd3a320ff15640b612c5a0769d6846891eff05cdcd22878f";
    let v = Verifier::new(Policy { device_keys: Default::default(), approved_wasm: HashSet::from([rule.to_string()]), revoked: HashSet::new() });
    let nonce: Vec<u8> = (0u8..32).collect();
    let before = v.verify(&req("ci-device-a74a82f730b6", unhex(token_hex), &nonce, rule, 0.0), NOW);
    assert!(before.failed_checks.contains(&"signature".to_string()), "{:?}", before.failed_checks);
    v.set_device_keys(difme_attestation_verifier::device_keys_from(&format!("ci-device-a74a82f730b6 {pub_hex}")).unwrap());
    assert_eq!(v.device_count(), 1);
    let after = v.verify(&req("ci-device-a74a82f730b6", unhex(token_hex), &nonce, rule, 0.0), NOW);
    assert_eq!(after.failed_checks, vec!["freshness".to_string()]);
    v.set_device_keys(Default::default());
    assert!(v.verify(&req("ci-device-a74a82f730b6", unhex(token_hex), &nonce, rule, 0.0), NOW).failed_checks.contains(&"signature".to_string()));
}
