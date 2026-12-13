//! Compact JWS (RFC 7515) for the wallet: ES256 signing with a TEE holder key, ES256 and PS256 verification
//! (RFC 7518), JWK thumbprints (RFC 7638) and JCS (RFC 8785) for the digests the platform checks.
//!
//! `rsa` is used for public-key verification only (issuer PS256 signatures); the wallet never holds an RSA private key.

use crate::Error;
use crate::tee::Tee;
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};

pub fn b64e(b: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(b)
}

pub fn b64d(s: &str) -> Result<Vec<u8>, Error> {
    URL_SAFE_NO_PAD.decode(s.trim_end_matches('=')).map_err(|_| vc("not base64url"))
}

pub fn sha256(b: &[u8]) -> [u8; 32] {
    Sha256::digest(b).into()
}

pub(crate) fn vc(m: impl Into<String>) -> Error {
    Error::Vc(m.into())
}

/// The public JWK of a SEC1 uncompressed P-256 key.
pub fn ec_jwk(sec1: &[u8]) -> Result<Value, Error> {
    if sec1.len() != 65 || sec1[0] != 4 {
        return Err(vc("not an uncompressed P-256 key"));
    }
    Ok(json!({"kty": "EC", "crv": "P-256", "x": b64e(&sec1[1..33]), "y": b64e(&sec1[33..65])}))
}

/// RFC 7638 thumbprint (SHA-256, base64url) of an EC or RSA public JWK.
pub fn thumbprint(jwk: &Value) -> Result<String, Error> {
    let s = |k: &str| jwk.get(k).and_then(Value::as_str).ok_or_else(|| vc(format!("jwk: {k} missing")));
    let canon = match s("kty")? {
        "EC" => format!(r#"{{"crv":"{}","kty":"EC","x":"{}","y":"{}"}}"#, s("crv")?, s("x")?, s("y")?),
        "RSA" => format!(r#"{{"e":"{}","kty":"RSA","n":"{}"}}"#, s("e")?, s("n")?),
        k => return Err(vc(format!("jwk: kty {k} not supported"))),
    };
    Ok(b64e(&sha256(canon.as_bytes())))
}

/// RFC 8785 canonical JSON. DIFME payloads carry integers only; a fractional number is refused rather than
/// serialized in a form that could differ from the platform's.
pub fn jcs(v: &Value) -> Result<String, Error> {
    let mut out = String::new();
    write_jcs(v, &mut out)?;
    Ok(out)
}

fn write_jcs(v: &Value, out: &mut String) -> Result<(), Error> {
    match v {
        Value::Null | Value::Bool(_) | Value::String(_) => out.push_str(&v.to_string()),
        Value::Number(n) => {
            if n.is_i64() || n.is_u64() {
                out.push_str(&n.to_string())
            } else {
                return Err(vc("jcs: fractional numbers are not used in DIFME payloads"));
            }
        }
        Value::Array(a) => {
            out.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_jcs(x, out)?;
            }
            out.push(']');
        }
        Value::Object(o) => {
            let mut keys: Vec<&String> = o.keys().collect();
            keys.sort_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
            out.push('{');
            for (i, k) in keys.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str(&Value::String((*k).clone()).to_string());
                out.push(':');
                write_jcs(&o[*k], out)?;
            }
            out.push('}');
        }
    }
    Ok(())
}

/// Signs `payload` with holder key `alias`; `header` gets `alg: ES256`.
pub fn sign_es256(tee: &dyn Tee, alias: &str, header: Map<String, Value>, payload: &Value) -> Result<String, Error> {
    sign_es256_bytes(tee, alias, header, payload.to_string().as_bytes())
}

/// As [`sign_es256`], over payload bytes exactly as given (a TaskSpec's JCS bytes, whose digest the platform pins).
pub fn sign_es256_bytes(tee: &dyn Tee, alias: &str, mut header: Map<String, Value>, payload: &[u8]) -> Result<String, Error> {
    header.insert("alg".into(), "ES256".into());
    let input = format!("{}.{}", b64e(Value::Object(header).to_string().as_bytes()), b64e(payload));
    let sig = tee.holder_sign(alias, input.as_bytes())?;
    Ok(format!("{input}.{}", b64e(&sig)))
}

/// Header and payload without checking the signature (to pick the key, or for display).
pub fn parse_unverified(jws: &str) -> Result<(Value, Value), Error> {
    let mut p = jws.split('.');
    let (h, b, s) = (p.next(), p.next(), p.next());
    if p.next().is_some() || s.is_none() {
        return Err(vc("jws: not three parts"));
    }
    let h: Value = serde_json::from_slice(&b64d(h.unwrap_or(""))?).map_err(|_| vc("jws: header is not JSON"))?;
    let b: Value = serde_json::from_slice(&b64d(b.unwrap_or(""))?).map_err(|_| vc("jws: payload is not JSON"))?;
    if !h.is_object() || !b.is_object() {
        return Err(vc("jws: header and payload must be objects"));
    }
    Ok((h, b))
}

/// Verifies a compact JWS under `jwk` (ES256 with an EC P-256 key, PS256 with an RSA key; nothing else).
pub fn verify(jws: &str, jwk: &Value) -> Result<(Value, Value), Error> {
    let (h, b) = parse_unverified(jws)?;
    let (input, sig) = jws.rsplit_once('.').ok_or_else(|| vc("jws"))?;
    let sig = b64d(sig)?;
    let kty = jwk.get("kty").and_then(Value::as_str).unwrap_or("");
    let ok = match (h.get("alg").and_then(Value::as_str), kty) {
        (Some("ES256"), "EC") => {
            use p256::ecdsa::signature::Verifier as _;
            let s = |k: &str| jwk.get(k).and_then(Value::as_str).map(b64d).transpose();
            let (x, y) = (s("x")?.unwrap_or_default(), s("y")?.unwrap_or_default());
            if jwk.get("crv").and_then(Value::as_str) != Some("P-256") || x.len() != 32 || y.len() != 32 {
                return Err(vc("jwk: not a P-256 key"));
            }
            let mut sec1 = vec![4u8];
            sec1.extend_from_slice(&x);
            sec1.extend_from_slice(&y);
            let key = p256::ecdsa::VerifyingKey::from_sec1_bytes(&sec1).map_err(|_| vc("jwk: not on the curve"))?;
            let sig = p256::ecdsa::Signature::from_slice(&sig).map_err(|_| vc("jws: ES256 signature is not r||s"))?;
            key.verify(input.as_bytes(), &sig).is_ok()
        }
        (Some("PS256"), "RSA") => {
            use rsa::signature::Verifier as _;
            use rsa::traits::PublicKeyParts as _;
            let n = rsa::BigUint::from_bytes_be(&b64d(jwk.get("n").and_then(Value::as_str).unwrap_or(""))?);
            let e = rsa::BigUint::from_bytes_be(&b64d(jwk.get("e").and_then(Value::as_str).unwrap_or(""))?);
            let key = rsa::RsaPublicKey::new(n, e).map_err(|_| vc("jwk: not an RSA key"))?;
            if key.size() < 256 {
                return Err(vc("jwk: RSA key under 2048 bits"));
            }
            let vk = rsa::pss::VerifyingKey::<Sha256>::new(key);
            let sig = rsa::pss::Signature::try_from(sig.as_slice()).map_err(|_| vc("jws: PS256 signature"))?;
            vk.verify(input.as_bytes(), &sig).is_ok()
        }
        (alg, _) => return Err(vc(format!("jws: alg {} with a {kty} key refused", alg.unwrap_or("(none)")))),
    };
    if ok { Ok((h, b)) } else { Err(vc("jws: signature does not verify")) }
}

/// The key in `jwks` a JWS names by `kid`, or the only key when there is one and the JWS names none.
pub fn pick_key<'a>(jwks: &'a [Value], header: &Value) -> Result<&'a Value, Error> {
    match header.get("kid").and_then(Value::as_str) {
        Some(kid) => jwks.iter().find(|k| k.get("kid").and_then(Value::as_str) == Some(kid)).ok_or_else(|| vc(format!("no issuer key {kid}"))),
        None if jwks.len() == 1 => Ok(&jwks[0]),
        None => Err(vc("the JWS names no kid and the issuer has several keys")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tee::SoftwareTee;

    #[test]
    fn jcs_sorts_by_utf16_and_keeps_integers() {
        let v = json!({"b": [1, {"z": true, "a": null}], "a": "x\u{1}", "é": 2, "\u{10000}": 3});
        // UTF-16 order: é is 00E9, U+10000 is the surrogate pair D800 DC00, so é comes first.
        assert_eq!(jcs(&v).unwrap(), "{\"a\":\"x\\u0001\",\"b\":[1,{\"a\":null,\"z\":true}],\"é\":2,\"\u{10000}\":3}");
        assert!(jcs(&json!({"x": 1.5})).is_err());
    }

    #[test]
    fn es256_round_trip_and_tamper() {
        let tee = SoftwareTee::from_seed("d", [7; 32]).unwrap();
        let jwk = ec_jwk(&tee.holder_key("human").unwrap()).unwrap();
        let mut h = Map::new();
        h.insert("typ".into(), "x".into());
        let t = sign_es256(&tee, "human", h, &json!({"a": 1})).unwrap();
        assert_eq!(verify(&t, &jwk).unwrap().1["a"], 1);
        let other = ec_jwk(&tee.holder_key("cred-1").unwrap()).unwrap();
        assert!(verify(&t, &other).is_err());
        let (head, rest) = t.split_once('.').unwrap();
        let forged = format!("{head}.{}{}", b64e(br#"{"a":2}"#), &rest[rest.find('.').unwrap()..]);
        assert!(verify(&forged, &jwk).is_err());
        // RFC 7638 §3.1 example
        let rfc = json!({"kty":"RSA","n":"0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3oknjhMstn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHzu6qMQvRL5hajrn1n91CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8awapJzKnqDKgw","e":"AQAB","alg":"RS256","kid":"2011-04-29"});
        assert_eq!(thumbprint(&rfc).unwrap(), "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs");
    }
}
