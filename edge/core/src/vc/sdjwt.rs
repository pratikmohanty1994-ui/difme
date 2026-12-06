//! SD-JWT (RFC 9901) on the holder side: check an issued credential (issuer signature, every disclosure digest in
//! `_sd`, `cnf` bound to this wallet's holder key, not expired) and present a chosen subset of claims with a KB-JWT
//! signed by the holder key in the TEE.

use super::jose::{self, b64d, b64e, sha256, vc};
use crate::Error;
use crate::tee::Tee;
use serde_json::{Map, Value, json};

/// One disclosure `[salt, name, value]` as issued (object properties only; DIFME credentials use no array elements).
#[derive(Clone, Debug)]
pub struct Disclosure {
    pub encoded: String,
    pub name: String,
    pub value: Value,
}

impl Disclosure {
    pub fn parse(encoded: &str) -> Result<Self, Error> {
        let v: Value = serde_json::from_slice(&b64d(encoded)?).map_err(|_| vc("disclosure is not JSON"))?;
        match v.as_array().map(Vec::as_slice) {
            Some([Value::String(_), Value::String(name), value]) => Ok(Disclosure { encoded: encoded.into(), name: name.clone(), value: value.clone() }),
            _ => Err(vc("disclosure is not [salt, name, value]")),
        }
    }

    pub fn digest(&self) -> String {
        b64e(&sha256(self.encoded.as_bytes()))
    }
}

/// An issued SD-JWT that checked out.
#[derive(Clone, Debug)]
pub struct Verified {
    pub header: Value,
    pub payload: Value,
    pub disclosures: Vec<Disclosure>,
}

/// Splits `<jwt>~<d1>~…~<dn>~` (an issued SD-JWT carries no KB-JWT).
pub fn split(sd_jwt: &str) -> Result<(&str, Vec<&str>), Error> {
    let mut parts: Vec<&str> = sd_jwt.split('~').collect();
    if parts.len() < 2 || !parts.last().is_some_and(|l| l.is_empty()) {
        return Err(vc("sd-jwt: an issued SD-JWT ends with '~' and has no key-binding JWT"));
    }
    parts.pop();
    let jwt = parts.remove(0);
    Ok((jwt, parts))
}

/// Checks an issued SD-JWT against the issuer's keys and this wallet's holder key.
pub fn verify_issued(sd_jwt: &str, issuer_jwks: &[Value], holder_jwk: &Value, now: i64) -> Result<Verified, Error> {
    let (jwt, encoded) = split(sd_jwt)?;
    let (header, _) = jose::parse_unverified(jwt)?;
    let key = jose::pick_key(issuer_jwks, &header)?;
    let (header, payload) = jose::verify(jwt, key)?;
    let alg = payload.get("_sd_alg").and_then(Value::as_str).unwrap_or("sha-256");
    // IANA names it "sha-256"; the UIDAI Aadhaar SD-JWT profile writes "SHA-256"
    if !alg.eq_ignore_ascii_case("sha-256") {
        return Err(vc(format!("sd-jwt: _sd_alg {alg} not supported")));
    }
    let sd: Vec<&str> = payload.get("_sd").and_then(Value::as_array).map(|a| a.iter().filter_map(Value::as_str).collect()).unwrap_or_default();
    let mut disclosures = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for e in encoded {
        let d = Disclosure::parse(e)?;
        let dg = d.digest();
        if !sd.contains(&dg.as_str()) {
            return Err(vc(format!("sd-jwt: disclosure for {} is not in _sd", d.name)));
        }
        if !seen.insert(dg) || payload.get(&d.name).is_some() {
            return Err(vc(format!("sd-jwt: claim {} disclosed twice", d.name)));
        }
        disclosures.push(d);
    }
    let cnf = payload.pointer("/cnf/jwk").ok_or_else(|| vc("sd-jwt: no cnf.jwk (not key-bound)"))?;
    if jose::thumbprint(cnf)? != jose::thumbprint(holder_jwk)? {
        return Err(vc("sd-jwt: bound to another key than the one this wallet proved"));
    }
    if let Some(exp) = payload.get("exp").and_then(Value::as_i64)
        && exp <= now
    {
        return Err(vc("sd-jwt: expired"));
    }
    Ok(Verified { header, payload, disclosures })
}

/// A presentation of the named claims only, with a KB-JWT over `aud`, `nonce`, `iat` and `sd_hash`.
pub fn present(tee: &dyn Tee, alias: &str, sd_jwt: &str, names: &[&str], aud: &str, nonce: &str, iat: i64) -> Result<String, Error> {
    let (jwt, encoded) = split(sd_jwt)?;
    let all: Vec<Disclosure> = encoded.iter().map(|e| Disclosure::parse(e)).collect::<Result<_, _>>()?;
    let mut base = format!("{jwt}~");
    for n in names {
        let d = all.iter().find(|d| d.name == *n).ok_or_else(|| vc(format!("the credential has no claim {n}")))?;
        base.push_str(&d.encoded);
        base.push('~');
    }
    let mut h = Map::new();
    h.insert("typ".into(), "kb+jwt".into());
    let kb = jose::sign_es256(tee, alias, h, &json!({"iat": iat, "aud": aud, "nonce": nonce, "sd_hash": b64e(&sha256(base.as_bytes()))}))?;
    Ok(base + &kb)
}
