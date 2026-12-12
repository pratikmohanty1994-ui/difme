//! The part of a `difme.task.spec.v1` the verifier acts on. The bytes it is handed must already be the JCS form
//! (RFC 8785): the spec digest in the receipt is the hash of exactly those bytes, so it matches the digest the
//! exchange pinned at funding without either side re-serialising anything.

use crate::jcs;
use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde_json::Value;
use sha2::{Digest, Sha256};

#[derive(Debug)]
pub struct Spec {
    pub task_id: String,
    /// base64url(sha256(JCS bytes)), the receipt's `spec_digest`
    pub digest: String,
    pub tier: u8,
    pub kernel_digest: String,
    pub formal_constraints: Vec<String>,
    pub problem_digest: Option<String>,
    /// Tier 3: the policy module the buyer pinned (`sha256:<hex>` of `policy.wasm`), when it pins one.
    pub policy_wasm_digest: Option<String>,
    /// Tier 2: `sha256:<hex>` of the JCS of the problem's public tests.
    pub public_tests_digest: Option<String>,
    /// Tier 2: what the sealed holdout must be.
    pub holdout: Option<Holdout>,
}

/// `verification.holdout`: the sealed bytes' digest and the Merkle root of the cases inside.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Holdout {
    /// `sha256:<hex>` of the sealed bytes (nonce, ciphertext, tag).
    pub ciphertext_digest: String,
    /// base64url RFC 6962 root over the cases.
    pub plaintext_merkle_root: String,
}

pub fn parse(bytes: &[u8]) -> Result<Spec, String> {
    let v: Value = serde_json::from_slice(bytes).map_err(|e| format!("task_spec_jcs: not JSON: {e}"))?;
    let canonical = jcs::canonical(&v).map_err(|e| format!("task_spec_jcs: {e}"))?;
    if canonical.as_bytes() != bytes {
        return Err("task_spec_jcs: not in JCS form (RFC 8785)".into());
    }
    if v.get("type").and_then(Value::as_str) != Some("difme.task.spec.v1") {
        return Err("task_spec_jcs: not a difme.task.spec.v1".into());
    }
    let task_id = v.get("task_id").and_then(Value::as_str).filter(|t| is_uuid7(t)).ok_or("task_id: a UUIDv7")?.to_string();
    let ver = v.get("verification").and_then(Value::as_object).ok_or("verification: required")?;
    let tier = ver.get("tier").and_then(Value::as_u64).filter(|t| (1..=4).contains(t)).ok_or("verification.tier: 1..4")? as u8;
    let kernel_digest = ver.get("kernel_digest").and_then(Value::as_str).filter(|d| is_digest(d)).ok_or("verification.kernel_digest: sha256:<hex>")?.to_string();
    let formal_constraints = match ver.get("formal_constraints") {
        None => Vec::new(),
        Some(Value::Array(a)) => a.iter().map(|c| c.as_str().map(str::to_string)).collect::<Option<_>>().ok_or("verification.formal_constraints: strings")?,
        Some(_) => return Err("verification.formal_constraints: an array".into()),
    };
    let problem_digest = match ver.get("problem_digest") {
        None => None,
        Some(d) => Some(d.as_str().filter(|d| is_b64_sha256(d)).ok_or("verification.problem_digest: base64url sha256")?.to_string()),
    };
    let policy_wasm_digest = match ver.get("policy_wasm_digest") {
        None => None,
        Some(d) => Some(d.as_str().filter(|d| is_digest(d)).ok_or("verification.policy_wasm_digest: sha256:<hex>")?.to_string()),
    };
    let public_tests_digest = match ver.get("public_tests_digest") {
        None => None,
        Some(d) => Some(d.as_str().filter(|d| is_digest(d)).ok_or("verification.public_tests_digest: sha256:<hex>")?.to_string()),
    };
    let holdout = match ver.get("holdout") {
        None => None,
        Some(h) => {
            let o = h.as_object().filter(|o| o.len() == 2).ok_or("verification.holdout: exactly {ciphertext_digest, plaintext_merkle_root}")?;
            let ciphertext_digest = o.get("ciphertext_digest").and_then(Value::as_str).filter(|d| is_digest(d)).ok_or("verification.holdout.ciphertext_digest: sha256:<hex>")?;
            let root = o.get("plaintext_merkle_root").and_then(Value::as_str).filter(|d| is_b64_sha256(d)).ok_or("verification.holdout.plaintext_merkle_root: base64url sha256")?;
            Some(Holdout { ciphertext_digest: ciphertext_digest.to_string(), plaintext_merkle_root: root.to_string() })
        }
    };
    Ok(Spec { task_id, digest: b64_sha256(bytes), tier, kernel_digest, formal_constraints, problem_digest, policy_wasm_digest, public_tests_digest, holdout })
}

pub fn b64_sha256(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(bytes))
}

/// base64url(sha256(JCS(v))), the digest DIFME contracts use for JSON values (problems, evidence, witnesses).
pub fn json_digest(v: &Value) -> Result<String, String> {
    Ok(b64_sha256(jcs::canonical(v).map_err(|e| e.to_string())?.as_bytes()))
}

pub fn is_uuid7(s: &str) -> bool {
    let b = s.as_bytes();
    let hex = |r: std::ops::Range<usize>| b[r].iter().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'));
    b.len() == 36
        && [8, 13, 18, 23].iter().all(|&i| b[i] == b'-')
        && hex(0..8)
        && hex(9..13)
        && b[14] == b'7'
        && hex(15..18)
        && matches!(b[19], b'8' | b'9' | b'a' | b'b')
        && hex(20..23)
        && hex(24..36)
}

/// `sha256:` and 64 lowercase hex digits.
pub fn is_digest(s: &str) -> bool {
    s.strip_prefix("sha256:").is_some_and(|h| h.len() == 64 && h.bytes().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f')))
}

pub fn is_b64_sha256(s: &str) -> bool {
    s.len() == 43 && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn spec(ver: Value) -> Vec<u8> {
        let v = json!({"type": "difme.task.spec.v1", "task_id": "019b1a2c-3d4e-7f00-8a00-0123456789ab", "verification": ver});
        jcs::canonical(&v).unwrap().into_bytes()
    }

    #[test]
    fn reads_the_verification_block_of_a_canonical_spec() {
        let k = format!("sha256:{}", "a".repeat(64));
        let bytes = spec(json!({"tier": 1, "kernel_digest": k, "formal_constraints": ["(assert true)"], "problem_digest": "A".repeat(43)}));
        let s = parse(&bytes).unwrap();
        assert_eq!((s.tier, s.kernel_digest.as_str(), s.formal_constraints.len()), (1, k.as_str(), 1));
        assert_eq!(s.digest, b64_sha256(&bytes));
        assert_eq!(s.problem_digest.as_deref(), Some("A".repeat(43).as_str()));
        assert_eq!(s.policy_wasm_digest, None);
        let w = format!("sha256:{}", "c".repeat(64));
        assert_eq!(parse(&spec(json!({"tier": 3, "kernel_digest": k, "policy_wasm_digest": w}))).unwrap().policy_wasm_digest.as_deref(), Some(w.as_str()));
        assert!(parse(&spec(json!({"tier": 3, "kernel_digest": k, "policy_wasm_digest": "A".repeat(43)}))).is_err());
        let h = json!({"ciphertext_digest": w, "plaintext_merkle_root": "B".repeat(43)});
        let s = parse(&spec(json!({"tier": 2, "kernel_digest": k, "public_tests_digest": w, "holdout": h}))).unwrap();
        assert_eq!(s.public_tests_digest.as_deref(), Some(w.as_str()));
        assert_eq!(s.holdout, Some(Holdout { ciphertext_digest: w.clone(), plaintext_merkle_root: "B".repeat(43) }));
        assert!(parse(&spec(json!({"tier": 2, "kernel_digest": k, "holdout": {"ciphertext_digest": w}}))).is_err());
        assert!(parse(&spec(json!({"tier": 2, "kernel_digest": k, "holdout": {"ciphertext_digest": w, "plaintext_merkle_root": w}}))).is_err());
    }

    #[test]
    fn refuses_bytes_that_are_not_the_canonical_form() {
        let k = format!("sha256:{}", "a".repeat(64));
        let mut bytes = spec(json!({"tier": 1, "kernel_digest": k}));
        bytes.insert(1, b' ');
        assert!(parse(&bytes).unwrap_err().contains("JCS"));
    }

    #[test]
    fn checks_identifiers_and_digests() {
        assert!(parse(&spec(json!({"tier": 1, "kernel_digest": "sha256:xyz"}))).is_err());
        assert!(parse(&spec(json!({"tier": 5, "kernel_digest": format!("sha256:{}", "a".repeat(64))}))).is_err());
        assert!(is_uuid7("019b1a2c-3d4e-7f00-8a00-0123456789ab"));
        assert!(!is_uuid7("019b1a2c-3d4e-4f00-8a00-0123456789ab"));
        assert!(!is_uuid7("019b1a2c-3d4e-7f00-ca00-0123456789ab"));
    }
}
