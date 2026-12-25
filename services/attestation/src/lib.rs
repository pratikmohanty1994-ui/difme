//! DIFME attestation verifier (PDF §11.1, RATS RFC 9334). The hub asks for a nonce per device (`Challenge`), the device
//! answers with an EAT (RFC 8392 CWT in a COSE_Sign1, ES256) that carries that nonce, and `Verify` appraises it:
//!
//! * `freshness`         the nonce was issued to this device, is unexpired, and is used once;
//! * `signature`         the COSE_Sign1 verifies with the device's P-256 key (the one on file, else the one that came with
//!                       the evidence, which core compares with the phone's linked key) and its EAT nonce claim matches;
//! * `binary_hash`       the Wasm module hash signed in the EAT is the reported one and on the approved list (from SLSA
//!                       provenance);
//! * `revoked_platform`  the device is not on the revocation list.
//!
//! Anything but a clean pass sets `fallback_server_check`: the payment goes through the full server-side fraud check.

pub mod proto {
    tonic::include_proto!("difme.attestation.v1");
}

use coset::{CborSerializable, CoseSign1, TaggedCborSerializable};
use p256::ecdsa::signature::Verifier as _;
use p256::ecdsa::{Signature, VerifyingKey};
use proto::attestation_verifier_service_server::AttestationVerifierService;
use proto::{ChallengeRequest, ChallengeResponse, VerifyRequest, VerifyResponse};
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

/// EAT nonce claim key (RFC 9711, CWT claim 10).
pub const EAT_NONCE: i64 = 10;
/// Private-use claim: SHA-256 (hex text) of the sandboxed rule component the device ran (edge/core `claims::RULE_SHA256`).
pub const EAT_RULE_SHA256: i64 = -70_002;
pub const NONCE_TTL_MS: i64 = 60_000;
/// Fraud scores at or above this send the payment to the server-side check even when attestation passes.
pub const FRAUD_FALLBACK: f64 = 0.8;
/// Outstanding nonces kept at most; the oldest expire first (bounded memory under a challenge flood).
const MAX_NONCES: usize = 65_536;

pub struct Policy {
    pub device_keys: HashMap<String, VerifyingKey>,
    pub approved_wasm: HashSet<String>,
    pub revoked: HashSet<String>,
}

pub struct Verifier {
    policy: RwLock<Policy>,
    nonces: Mutex<HashMap<Vec<u8>, (String, i64)>>,   // nonce → (device, expires_at_ms)
}

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

impl Verifier {
    pub fn new(policy: Policy) -> Self {
        Verifier { policy: RwLock::new(policy), nonces: Mutex::new(HashMap::new()) }
    }

    /// Replaces the registered device keys (the files changed); issued nonces and the rest of the policy stay.
    pub fn set_device_keys(&self, keys: HashMap<String, VerifyingKey>) {
        self.policy.write().unwrap().device_keys = keys;
    }

    pub fn device_count(&self) -> usize {
        self.policy.read().unwrap().device_keys.len()
    }

    pub fn challenge(&self, device_id: &str, now: i64) -> (Vec<u8>, i64) {
        let mut nonce = vec![0u8; 32];
        getrandom::fill(&mut nonce).expect("OS randomness");
        let expires = now + NONCE_TTL_MS;
        let mut n = self.nonces.lock().unwrap();
        if n.len() >= MAX_NONCES {
            n.retain(|_, (_, exp)| *exp > now);
            if n.len() >= MAX_NONCES {
                if let Some(oldest) = n.iter().min_by_key(|(_, (_, e))| *e).map(|(k, _)| k.clone()) { n.remove(&oldest); }
            }
        }
        n.insert(nonce.clone(), (device_id.to_string(), expires));
        (nonce, expires)
    }

    pub fn verify(&self, r: &VerifyRequest, now: i64) -> VerifyResponse {
        let mut failed = Vec::new();
        // freshness: issued to this device, not expired, single use (removed whatever the outcome).
        let issued = self.nonces.lock().unwrap().remove(&r.nonce);
        match issued {
            Some((device, exp)) if device == r.device_id && exp >= now => {}
            _ => failed.push("freshness"),
        }
        let sign1 = CoseSign1::from_tagged_slice(&r.eat_token).or_else(|_| CoseSign1::from_slice(&r.eat_token)).ok();
        if !sign1.as_ref().is_some_and(|s| self.signature_ok(s, r)) { failed.push("signature"); }
        let signed_rule = sign1.as_ref().and_then(|s| claim(s, EAT_RULE_SHA256)).and_then(|v| v.into_text().ok());
        {
            let policy = self.policy.read().unwrap();
            let reported = r.wasm_module_sha256.to_ascii_lowercase();
            // An unreadable token has already failed `signature`; it signs no hash to compare.
            let other_rule = sign1.is_some() && signed_rule.map(|h| h.to_ascii_lowercase()).as_ref() != Some(&reported);
            if other_rule || !policy.approved_wasm.contains(&reported) {
                failed.push("binary_hash");
            }
            if policy.revoked.contains(&r.device_id) { failed.push("revoked_platform"); }
        }
        let trusted = failed.is_empty();
        VerifyResponse {
            trusted,
            failed_checks: failed.into_iter().map(String::from).collect(),
            fallback_server_check: !trusted || r.fraud_score >= FRAUD_FALLBACK,
        }
    }

    fn signature_ok(&self, sign1: &CoseSign1, r: &VerifyRequest) -> bool {
        let on_file = self.policy.read().unwrap().device_keys.get(&r.device_id).copied();
        let Some(key) = on_file.or_else(|| VerifyingKey::from_sec1_bytes(&r.device_key).ok()) else { return false };
        let sig_ok = sign1
            .verify_signature(b"", |sig, data| {
                let s = Signature::from_slice(sig).map_err(|_| ())?;
                key.verify(data, &s).map_err(|_| ())
            })
            .is_ok();
        sig_ok && claim(sign1, EAT_NONCE).and_then(|v| v.into_bytes().ok()).is_some_and(|n| n == r.nonce)
    }
}

/// One claim from the CWT payload (a CBOR map keyed by integers).
fn claim(sign1: &CoseSign1, key: i64) -> Option<coset::cbor::Value> {
    let payload = sign1.payload.as_ref()?;
    let value: coset::cbor::Value = coset::cbor::from_reader(payload.as_slice()).ok()?;
    value.as_map()?.iter().find_map(|(k, v)| {
        (k.as_integer().map(i128::from) == Some(key as i128)).then(|| v.clone())
    })
}

#[tonic::async_trait]
impl AttestationVerifierService for Verifier {
    async fn challenge(&self, req: tonic::Request<ChallengeRequest>) -> Result<tonic::Response<ChallengeResponse>, tonic::Status> {
        let device = req.into_inner().device_id;
        if device.is_empty() { return Err(tonic::Status::invalid_argument("device_id is required")); }
        let (nonce, expires_at_ms) = Verifier::challenge(self, &device, now_ms());
        Ok(tonic::Response::new(ChallengeResponse { nonce, expires_at_ms }))
    }

    async fn verify(&self, req: tonic::Request<VerifyRequest>) -> Result<tonic::Response<VerifyResponse>, tonic::Status> {
        Ok(tonic::Response::new(Verifier::verify(self, &req.into_inner(), now_ms())))
    }
}

/// Policy from the environment: `VERIFIER_DEVICE_KEYS_FILE` (comma-separated paths; each file has lines
/// "device-id <SEC1 public key, hex>"; a path that does not exist is skipped, so an optional ConfigMap can add devices),
/// `VERIFIER_APPROVED_WASM` and `VERIFIER_REVOKED` (comma-separated). Missing entries mean "none".
pub fn policy_from_env() -> Result<Policy, Box<dyn std::error::Error + Send + Sync>> {
    let list = |name: &str| -> HashSet<String> {
        std::env::var(name).unwrap_or_default().split(',').map(|s| s.trim().to_ascii_lowercase()).filter(|s| !s.is_empty()).collect()
    };
    Ok(Policy { device_keys: device_keys_from_env()?, approved_wasm: list("VERIFIER_APPROVED_WASM"), revoked: list("VERIFIER_REVOKED") })
}

/// The device keys from every file in `VERIFIER_DEVICE_KEYS_FILE` that exists (read again when the files change).
pub fn device_keys_from_env() -> Result<HashMap<String, VerifyingKey>, Box<dyn std::error::Error + Send + Sync>> {
    let mut device_keys = HashMap::new();
    for path in std::env::var("VERIFIER_DEVICE_KEYS_FILE").unwrap_or_default().split(',').map(str::trim).filter(|p| !p.is_empty()) {
        match std::fs::read_to_string(path) {
            Ok(text) => device_keys.extend(device_keys_from(&text)?),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
    }
    Ok(device_keys)
}

/// Device keys from one file's text: "device-id <SEC1 hex>" per line; blank lines and `#` comments ignored.
pub fn device_keys_from(text: &str) -> Result<HashMap<String, VerifyingKey>, Box<dyn std::error::Error + Send + Sync>> {
    let mut keys = HashMap::new();
    for line in text.lines().map(str::trim).filter(|l| !l.is_empty() && !l.starts_with('#')) {
        let (device, hex) = line.split_once(char::is_whitespace).ok_or("device key line needs '<device> <hex>'")?;
        keys.insert(device.to_string(), VerifyingKey::from_sec1_bytes(&decode_hex(hex.trim())?)?);
    }
    Ok(keys)
}

fn decode_hex(s: &str) -> Result<Vec<u8>, Box<dyn std::error::Error + Send + Sync>> {
    if s.len() % 2 != 0 { return Err("odd-length hex".into()); }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).map_err(|e| e.into())).collect()
}
