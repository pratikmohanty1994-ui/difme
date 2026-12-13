//! The trusted surface (ADR-034 §5): what the human confirms on this device, signed by the human's holder key in the
//! TEE, with a fresh device EAT bound in by its digest. vc-mandate-svc accepts a mandate registration, revocation or
//! eSign only with such an event (`SurfaceEvents.verify`), and no agent workload holds this key (NoAutonomousESign).

use super::jose::{self, b64e, sha256, vc};
use crate::Error;
use crate::tee::{self, Tee};
use serde_json::{Map, Value, json};

/// The holder key alias for the human's own confirmations and mandate signatures.
pub const HUMAN: &str = "human";
pub const TYP: &str = "surface-event+jwt";
/// approve: one purchase under an open mandate with the passkey step-up (the closed mandate's digest), OfferMate.
pub const ACTIONS: [&str; 4] = ["register", "revoke", "esign", "approve"];
const THUMB: &str = "urn:ietf:params:oauth:jwk-thumbprint:sha-256:";

#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SurfaceEvent {
    pub event_jws: String,
    /// The device EAT (COSE_Sign1), base64url.
    pub device_eat: String,
    pub jti: String,
}

pub fn human_jwk(t: &dyn Tee) -> Result<Value, Error> {
    jose::ec_jwk(&t.holder_key(HUMAN)?)
}

/// `iss` of a mandate the human signs: the thumbprint URN of the human key.
pub fn human_iss(t: &dyn Tee) -> Result<String, Error> {
    Ok(format!("{THUMB}{}", jose::thumbprint(&human_jwk(t)?)?))
}

/// The digest the platform checks: SHA-256 of the mandate's JCS form, base64url (also the eSign InputHash, in hex).
pub fn mandate_digest(mandate: &Value) -> Result<String, Error> {
    Ok(b64e(&sha256(jose::jcs(mandate)?.as_bytes())))
}

/// Signs an open mandate the human reviewed. It must name this device's human key as its holder and issuer.
pub fn sign_open_mandate(t: &dyn Tee, mandate: &Value) -> Result<(String, String), Error> {
    let jwk = human_jwk(t)?;
    let holder = mandate.pointer("/principals/human/holder_jwk").ok_or_else(|| vc("mandate: principals.human.holder_jwk missing"))?;
    if jose::thumbprint(holder)? != jose::thumbprint(&jwk)? {
        return Err(vc("mandate: the holder key is not this device's"));
    }
    if mandate.get("iss").and_then(Value::as_str) != Some(human_iss(t)?.as_str()) {
        return Err(vc("mandate: iss is not this device's holder key thumbprint"));
    }
    let mut h = Map::new();
    h.insert("typ".into(), "mandate+jwt".into());
    Ok((jose::sign_es256(t, HUMAN, h, mandate)?, mandate_digest(mandate)?))
}

/// Signs a drafted TaskSpec (ADR-038 B7) with the human's key, `kid` = that key's RFC 7638 thumbprint: the bank's
/// facade is the TaskSpec's buyer and submits it, but only this device signs, and the exchange verifies it under
/// `<buyer>#<kid>`. `spec_jcs` (base64url) must be canonical JCS of a `difme.task.spec.v1` whose SHA-256 is `digest`,
/// the digest the front door audited and the exchange pins at funding; the bytes are signed exactly as given.
pub fn sign_task_spec(t: &dyn Tee, spec_jcs: &str, digest: &str) -> Result<(String, String), Error> {
    let bytes = jose::b64d(spec_jcs)?;
    if b64e(&sha256(&bytes)) != digest {
        return Err(vc("task spec: the bytes are not the audited digest"));
    }
    let spec: Value = serde_json::from_slice(&bytes).map_err(|e| vc(format!("task spec: {e}")))?;
    if jose::jcs(&spec)?.as_bytes() != bytes.as_slice() {
        return Err(vc("task spec: not canonical JCS"));
    }
    if spec.get("type").and_then(Value::as_str) != Some(TASK_TYPE) {
        return Err(vc("task spec: not a difme.task.spec.v1"));
    }
    for f in ["buyer", "open_mandate_id", "task_id"] {
        if !spec.get(f).is_some_and(Value::is_string) {
            return Err(vc(format!("task spec: {f} missing")));
        }
    }
    let kid = jose::thumbprint(&human_jwk(t)?)?;
    let mut h = Map::new();
    h.insert("typ".into(), "task-spec+jwt".into());
    h.insert("kid".into(), Value::String(kid.clone()));
    Ok((jose::sign_es256_bytes(t, HUMAN, h, &bytes)?, kid))
}

pub const TASK_TYPE: &str = "difme.task.spec.v1";

/// A confirmation of `action` on `mandate_id` over `digest` (what was shown), with a fresh EAT. `challenge` is the
/// attestation verifier's nonce for this device (the platform checks it was issued to the device and is used once);
/// without one (no platform reachable, development) the EAT carries a local random nonce, which the platform refuses.
pub fn event(t: &dyn Tee, rule_sha256: &str, action: &str, mandate_id: &str, digest: Option<&str>, now: i64, challenge: Option<&[u8]>) -> Result<SurfaceEvent, Error> {
    if !ACTIONS.contains(&action) {
        return Err(vc(format!("no trusted-surface action {action}")));
    }
    if challenge.is_some_and(|c| c.is_empty() || c.len() > 64) {
        return Err(vc("attestation challenge: 1 to 64 bytes"));
    }
    let mut r = [0u8; 48];
    getrandom::fill(&mut r).map_err(|e| Error::Tee(e.to_string()))?;
    let (jti, nonce) = (b64e(&r[..18]), challenge.unwrap_or(&r[18..]));
    let eat = tee::attest(t, &tee::Evidence { nonce, rule_sha256, intent_b3: None })?;
    let mut p = json!({
        "jti": jti, "action": action, "mandate_id": mandate_id, "iat": now, "device_id": t.device_id(),
        "eat_nonce": b64e(nonce), "eat_digest": b64e(&sha256(&eat)), "binary_sha256": rule_sha256,
    });
    if let Some(d) = digest {
        p["digest"] = Value::String(d.into());
    }
    let mut h = Map::new();
    h.insert("typ".into(), TYP.into());
    Ok(SurfaceEvent { event_jws: jose::sign_es256(t, HUMAN, h, &p)?, device_eat: b64e(&eat), jti })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tee::SoftwareTee;

    #[test]
    fn a_task_spec_is_signed_as_audited_under_the_human_key() {
        let t = SoftwareTee::from_seed("dev-1", [9; 32]).unwrap();
        let spec = json!({"type": TASK_TYPE, "task_id": "t-1", "buyer": "spiffe://difme.local/ns/rails/sa/rails-worker",
            "open_mandate_id": "m-1", "max_fee_minor": 5000, "objective": "café"});
        let bytes = jose::jcs(&spec).unwrap();
        let (jcs, digest) = (b64e(bytes.as_bytes()), b64e(&sha256(bytes.as_bytes())));
        let (jws, kid) = sign_task_spec(&t, &jcs, &digest).unwrap();
        assert_eq!(kid, jose::thumbprint(&human_jwk(&t).unwrap()).unwrap());
        let (h, p) = jose::verify(&jws, &human_jwk(&t).unwrap()).unwrap();
        assert_eq!((h["kid"].as_str(), h["alg"].as_str()), (Some(kid.as_str()), Some("ES256")));
        assert_eq!(p, spec);
        // the payload is the audited bytes themselves
        assert_eq!(jws.split('.').nth(1), Some(jcs.as_str()));
        // another digest, bytes that are not JCS, or not a TaskSpec: nothing is signed
        assert!(sign_task_spec(&t, &jcs, &b64e(&sha256(b"other"))).is_err());
        let loose = br#"{ "type": "difme.task.spec.v1" }"#;
        assert!(sign_task_spec(&t, &b64e(loose), &b64e(&sha256(loose))).is_err());
        let mandate = jose::jcs(&json!({"type": "difme.mandate.open.v1", "task_id": "t", "buyer": "b", "open_mandate_id": "m"})).unwrap();
        assert!(sign_task_spec(&t, &b64e(mandate.as_bytes()), &b64e(&sha256(mandate.as_bytes()))).is_err());
    }

    #[test]
    fn event_binds_the_eat_and_verifies_under_the_human_key() {
        let t = SoftwareTee::from_seed("dev-1", [9; 32]).unwrap();
        let e = event(&t, "ab", "esign", "m-1", Some("dg"), 1_000, None).unwrap();
        let (h, p) = jose::verify(&e.event_jws, &human_jwk(&t).unwrap()).unwrap();
        assert_eq!(h["typ"], TYP);
        assert_eq!((p["action"].as_str(), p["mandate_id"].as_str(), p["digest"].as_str()), (Some("esign"), Some("m-1"), Some("dg")));
        let eat = jose::b64d(&e.device_eat).unwrap();
        assert_eq!(p["eat_digest"], b64e(&sha256(&eat)));
        // the EAT is the device's, over the nonce the event names
        let payload = tee::verify_sign1(&eat, &t.public_key_sec1()).unwrap();
        let n = tee::claim(&payload, tee::claims::NONCE).and_then(|v| v.as_bytes().cloned()).unwrap();
        assert_eq!(b64e(&n), p["eat_nonce"]);
        assert!(event(&t, "ab", "transfer", "m-1", None, 1, None).is_err());
        // with the verifier's challenge, the EAT and the event carry exactly that nonce
        let c = event(&t, "ab", "register", "m-2", None, 1_000, Some(b"verifier-nonce-1")).unwrap();
        let (_, cp) = jose::verify(&c.event_jws, &human_jwk(&t).unwrap()).unwrap();
        assert_eq!(cp["eat_nonce"], b64e(b"verifier-nonce-1"));
        let ceat = tee::verify_sign1(&jose::b64d(&c.device_eat).unwrap(), &t.public_key_sec1()).unwrap();
        assert_eq!(tee::claim(&ceat, tee::claims::NONCE).and_then(|v| v.as_bytes().cloned()).unwrap(), b"verifier-nonce-1".to_vec());
        assert!(event(&t, "ab", "register", "m-2", None, 1_000, Some(b"")).is_err());
        // device key and human key differ
        assert_ne!(t.public_key_sec1(), t.holder_key(HUMAN).unwrap());
    }

    #[test]
    fn signs_only_its_own_mandates() {
        let t = SoftwareTee::from_seed("dev-1", [9; 32]).unwrap();
        let mut m = json!({"iss": human_iss(&t).unwrap(), "mandate_id": "m-1", "principals": {"human": {"holder_jwk": human_jwk(&t).unwrap()}}});
        let (jws, dg) = sign_open_mandate(&t, &m).unwrap();
        assert_eq!(jose::verify(&jws, &human_jwk(&t).unwrap()).unwrap().1, m);
        assert_eq!(dg, mandate_digest(&m).unwrap());
        m["principals"]["human"]["holder_jwk"] = jose::ec_jwk(&t.holder_key("other").unwrap()).unwrap();
        assert!(sign_open_mandate(&t, &m).is_err());
    }
}
