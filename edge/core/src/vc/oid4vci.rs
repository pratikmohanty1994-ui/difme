//! OpenID4VCI 1.0 (Final, 16 September 2025) wallet client, pre-authorized code flow: offer → issuer metadata →
//! token (with the `tx_code` the human typed) → `c_nonce` → key proof (Appendix F.1) → credential (or a deferred
//! `transaction_id`) → notification. Each credential gets its own holder key in the TEE, so issuers cannot link them.
//!
//! The transport is the caller's: the Tauri app sends through the gateway, tests through a loopback client. URLs are
//! the issuer's own identifiers; a transport may route them (the app maps the issuer origin onto its gateway).

use super::jose::{self, vc};
use super::sdjwt;
use super::store::{Claim, Credential, Pending, StatusRef, Store};
use crate::Error;
use crate::tee::Tee;
use serde_json::{Map, Value, json};
use std::future::Future;

pub const PRE_AUTH: &str = "urn:ietf:params:oauth:grant-type:pre-authorized_code";
pub const OFFER_SCHEME: &str = "openid-credential-offer://";

#[derive(Clone, Debug)]
pub struct Request {
    pub method: &'static str,
    pub url: String,
    /// Bearer access token, if any.
    pub bearer: Option<String>,
    /// (content type, body)
    pub body: Option<(&'static str, String)>,
}

#[derive(Clone, Debug)]
pub struct Response {
    pub status: u16,
    pub body: String,
}

pub trait Http {
    fn send(&self, req: Request) -> impl Future<Output = Result<Response, Error>> + Send;
}

impl Response {
    fn json(&self) -> Value {
        serde_json::from_str(&self.body).unwrap_or(Value::Null)
    }

    /// The OAuth / OID4VCI error of a failed call, as a wallet error.
    fn fail(&self, what: &str) -> Error {
        let j = self.json();
        let e = j.get("error").and_then(Value::as_str).unwrap_or("");
        let d = j.get("error_description").and_then(Value::as_str).unwrap_or("");
        vc(format!("{what}: HTTP {} {e} {d}", self.status).trim_end().to_string())
    }
}

async fn get(http: &impl Http, url: &str) -> Result<Response, Error> {
    http.send(Request { method: "GET", url: url.into(), bearer: None, body: None }).await
}

async fn post_json(http: &impl Http, url: &str, bearer: Option<&str>, body: &Value) -> Result<Response, Error> {
    http.send(Request { method: "POST", url: url.into(), bearer: bearer.map(str::to_string), body: Some(("application/json", body.to_string())) }).await
}

// ---- offer links ----------------------------------------------------------------------------------------------

/// What an `openid-credential-offer://` link carries (§4.1): the offer itself or a URI to fetch it from.
#[derive(Clone, Debug, PartialEq)]
pub enum OfferRef {
    ByReference(String),
    ByValue(Value),
}

pub fn parse_offer_link(link: &str) -> Result<OfferRef, Error> {
    let link = link.trim();
    let query = link
        .strip_prefix(OFFER_SCHEME)
        .or_else(|| link.strip_prefix("openid-credential-offer:"))
        .and_then(|r| r.split_once('?').map(|(_, q)| q))
        .ok_or_else(|| vc("not an openid-credential-offer:// link"))?;
    for pair in query.split('&') {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        let v = percent_decode(v)?;
        match k {
            "credential_offer_uri" => {
                if !url_ok(&v) {
                    return Err(vc("credential_offer_uri must be https"));
                }
                return Ok(OfferRef::ByReference(v));
            }
            "credential_offer" => return Ok(OfferRef::ByValue(serde_json::from_str(&v).map_err(|_| vc("credential_offer is not JSON"))?)),
            _ => {}
        }
    }
    Err(vc("the link has neither credential_offer nor credential_offer_uri"))
}

/// https, or http to this machine only (host compared whole, so `localhost.example` is not local); no user name in it.
pub(crate) fn url_ok(u: &str) -> bool {
    let (tls, rest) = match (u.strip_prefix("https://"), u.strip_prefix("http://")) {
        (Some(r), _) => (true, r),
        (_, Some(r)) => (false, r),
        _ => return false,
    };
    let host = rest.split(['/', '?', '#']).next().unwrap_or("");
    let name = host.rsplit_once(':').map_or(host, |(n, _)| n);
    !name.is_empty() && !host.contains('@') && (tls || matches!(name, "127.0.0.1" | "localhost"))
}

pub(crate) fn percent_decode(s: &str) -> Result<String, Error> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                let h = s.get(i + 1..i + 3).and_then(|h| u8::from_str_radix(h, 16).ok()).ok_or_else(|| vc("bad percent-encoding"))?;
                out.push(h);
                i += 3;
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8(out).map_err(|_| vc("percent-encoded text is not UTF-8"))
}

pub(crate) fn form(pairs: &[(&str, &str)]) -> String {
    let enc = |s: &str| {
        s.bytes()
            .map(|c| match c {
                b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => (c as char).to_string(),
                b' ' => "+".into(),
                _ => format!("%{c:02X}"),
            })
            .collect::<String>()
    };
    pairs.iter().map(|(k, v)| format!("{}={}", enc(k), enc(v))).collect::<Vec<_>>().join("&")
}

// ---- the offer as the human sees it before accepting -----------------------------------------------------------

/// An offer resolved and checked against the issuer's metadata, before anything is requested.
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Offer {
    pub issuer: String,
    pub configuration_ids: Vec<String>,
    /// Display names from the issuer metadata, in the same order.
    pub names: Vec<String>,
    pub tx_code: Option<TxCode>,
    #[serde(skip)]
    pre_authorized_code: String,
    #[serde(skip)]
    meta: Meta,
}

#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TxCode {
    pub input_mode: String,
    pub length: Option<u64>,
    pub description: Option<String>,
}

#[derive(Clone, Debug, Default)]
struct Meta {
    token_endpoint: String,
    credential_endpoint: String,
    nonce_endpoint: Option<String>,
    deferred_endpoint: Option<String>,
    notification_endpoint: Option<String>,
    jwks: Vec<Value>,
    configurations: Map<String, Value>,
}

/// Fetches the offer and the issuer's metadata (credential issuer, authorization server, SD-JWT VC issuer keys).
pub async fn resolve(http: &impl Http, link: &str) -> Result<Offer, Error> {
    let offer = match parse_offer_link(link)? {
        OfferRef::ByValue(v) => v,
        OfferRef::ByReference(u) => {
            let r = get(http, &u).await?;
            if r.status != 200 {
                return Err(r.fail("credential offer"));
            }
            r.json()
        }
    };
    let issuer = offer.get("credential_issuer").and_then(Value::as_str).ok_or_else(|| vc("offer: credential_issuer missing"))?.trim_end_matches('/').to_string();
    let ids: Vec<String> = offer.get("credential_configuration_ids").and_then(Value::as_array).map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect()).unwrap_or_default();
    if ids.is_empty() {
        return Err(vc("offer: no credential_configuration_ids"));
    }
    let grant = offer.pointer("/grants").and_then(|g| g.get(PRE_AUTH)).ok_or_else(|| vc("offer: only the pre-authorized code grant is supported"))?;
    let code = grant.get("pre-authorized_code").and_then(Value::as_str).ok_or_else(|| vc("offer: pre-authorized_code missing"))?.to_string();
    let tx_code = grant.get("tx_code").map(|t| TxCode {
        input_mode: t.get("input_mode").and_then(Value::as_str).unwrap_or("numeric").into(),
        length: t.get("length").and_then(Value::as_u64),
        description: t.get("description").and_then(Value::as_str).map(String::from),
    });

    let m = get(http, &format!("{issuer}/.well-known/openid-credential-issuer")).await?;
    if m.status != 200 {
        return Err(m.fail("credential issuer metadata"));
    }
    let m = m.json();
    if m.get("credential_issuer").and_then(Value::as_str).map(|s| s.trim_end_matches('/')) != Some(issuer.as_str()) {
        return Err(vc("issuer metadata names another credential_issuer than the offer"));
    }
    let s = |k: &str| m.get(k).and_then(Value::as_str).map(String::from);
    let configurations = m.get("credential_configurations_supported").and_then(Value::as_object).cloned().unwrap_or_default();
    let mut names = Vec::new();
    for id in &ids {
        let c = configurations.get(id).ok_or_else(|| vc(format!("the issuer does not offer {id}")))?;
        if c.get("format").and_then(Value::as_str) != Some("dc+sd-jwt") {
            return Err(vc(format!("{id}: only dc+sd-jwt credentials are supported")));
        }
        let name = c.pointer("/credential_metadata/display/0/name").or_else(|| c.pointer("/display/0/name")).and_then(Value::as_str).unwrap_or(id);
        names.push(name.to_string());
    }
    let auth = m.get("authorization_servers").and_then(|a| a.get(0)).and_then(Value::as_str).unwrap_or(&issuer).trim_end_matches('/').to_string();
    let a = get(http, &format!("{auth}/.well-known/oauth-authorization-server")).await?;
    if a.status != 200 {
        return Err(a.fail("authorization server metadata"));
    }
    let token_endpoint = a.json().get("token_endpoint").and_then(Value::as_str).ok_or_else(|| vc("no token_endpoint"))?.to_string();
    let k = get(http, &format!("{issuer}/.well-known/jwt-vc-issuer")).await?;
    if k.status != 200 {
        return Err(k.fail("SD-JWT VC issuer metadata"));
    }
    let k = k.json();
    if k.get("issuer").and_then(Value::as_str).map(|s| s.trim_end_matches('/')) != Some(issuer.as_str()) {
        return Err(vc("SD-JWT VC issuer metadata names another issuer"));
    }
    let jwks = k.pointer("/jwks/keys").and_then(Value::as_array).cloned().unwrap_or_default();
    if jwks.is_empty() {
        return Err(vc("the issuer publishes no keys"));
    }
    Ok(Offer {
        issuer,
        configuration_ids: ids,
        names,
        tx_code,
        pre_authorized_code: code,
        meta: Meta {
            token_endpoint,
            credential_endpoint: s("credential_endpoint").ok_or_else(|| vc("no credential_endpoint"))?,
            nonce_endpoint: s("nonce_endpoint"),
            deferred_endpoint: s("deferred_credential_endpoint"),
            notification_endpoint: s("notification_endpoint"),
            jwks,
            configurations,
        },
    })
}

/// What accepting an offer produced, per credential configuration.
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase", tag = "result")]
pub enum Outcome {
    Issued { credential: Credential },
    Deferred { transaction_id: String, configuration_id: String },
}

/// Accepts a resolved offer: one token, then per configuration a fresh holder key, nonce, proof and credential.
pub async fn accept(http: &impl Http, tee: &dyn Tee, store: &mut Store, offer: &Offer, tx_code: Option<&str>, now: i64) -> Result<Vec<Outcome>, Error> {
    let mut pairs = vec![("grant_type", PRE_AUTH), ("pre-authorized_code", offer.pre_authorized_code.as_str())];
    match (&offer.tx_code, tx_code) {
        (Some(_), None) => return Err(vc("this offer needs the transaction code the issuer sent you")),
        (Some(_), Some(t)) => pairs.push(("tx_code", t)),
        (None, _) => {}
    }
    let t = http.send(Request { method: "POST", url: offer.meta.token_endpoint.clone(), bearer: None, body: Some(("application/x-www-form-urlencoded", form(&pairs))) }).await?;
    if t.status != 200 {
        return Err(t.fail("token"));
    }
    let token = t.json().get("access_token").and_then(Value::as_str).ok_or_else(|| vc("token: no access_token"))?.to_string();
    let mut out = Vec::new();
    for id in &offer.configuration_ids {
        let alias = format!("cred-{}", uuid::Uuid::now_v7());
        let jwk = jose::ec_jwk(&tee.holder_key(&alias)?)?;
        let nonce = match &offer.meta.nonce_endpoint {
            Some(u) => {
                let r = http.send(Request { method: "POST", url: u.clone(), bearer: None, body: None }).await?;
                if r.status != 200 {
                    return Err(r.fail("nonce"));
                }
                r.json().get("c_nonce").and_then(Value::as_str).map(String::from)
            }
            None => None,
        };
        let mut h = Map::new();
        h.insert("typ".into(), "openid4vci-proof+jwt".into());
        h.insert("jwk".into(), jwk.clone());
        let mut claims = json!({"aud": offer.issuer, "iat": now});
        if let Some(n) = &nonce {
            claims["nonce"] = Value::String(n.clone());
        }
        let proof = jose::sign_es256(tee, &alias, h, &claims)?;
        let r = post_json(http, &offer.meta.credential_endpoint, Some(&token), &json!({"credential_configuration_id": id, "proofs": {"jwt": [proof]}})).await?;
        match r.status {
            200 => {
                let body = r.json();
                let sd = body.pointer("/credentials/0/credential").and_then(Value::as_str).ok_or_else(|| vc("credential response: no credential"))?;
                let c = to_credential(sd, &offer.issuer, &offer.meta.jwks, &alias, &jwk, now, false)?;
                check_type(&c, id, &offer.meta.configurations)?;
                store.put(c.clone())?;
                if let (Some(n), Some(u)) = (body.get("notification_id").and_then(Value::as_str), &offer.meta.notification_endpoint) {
                    // best effort (§11): the credential is already ours whatever the notification answers
                    let _ = post_json(http, u, Some(&token), &json!({"notification_id": n, "event": "credential_accepted"})).await;
                }
                out.push(Outcome::Issued { credential: c });
            }
            202 => {
                let tid = r.json().get("transaction_id").and_then(Value::as_str).ok_or_else(|| vc("deferred: no transaction_id"))?.to_string();
                let deferred_endpoint = offer.meta.deferred_endpoint.clone().ok_or_else(|| vc("deferred issuance without a deferred_credential_endpoint"))?;
                store.pending.push(Pending {
                    transaction_id: tid.clone(), issuer: offer.issuer.clone(), configuration_id: id.clone(), deferred_endpoint,
                    access_token: token.clone(), holder_alias: alias, since: now,
                });
                out.push(Outcome::Deferred { transaction_id: tid, configuration_id: id.clone() });
            }
            _ => return Err(r.fail("credential")),
        }
    }
    Ok(out)
}

/// Asks the issuer again for every deferred credential; issued ones move into the store.
pub async fn poll_deferred(http: &impl Http, tee: &dyn Tee, store: &mut Store, now: i64) -> Result<Vec<Outcome>, Error> {
    let mut out = Vec::new();
    for p in std::mem::take(&mut store.pending) {
        let r = post_json(http, &p.deferred_endpoint, Some(&p.access_token), &json!({"transaction_id": p.transaction_id})).await;
        let keep = match r {
            Ok(r) if r.status == 200 => {
                let sd = r.json().pointer("/credentials/0/credential").and_then(Value::as_str).map(String::from);
                let jwks = issuer_keys(http, &p.issuer).await?;
                let jwk = jose::ec_jwk(&tee.holder_key(&p.holder_alias)?)?;
                let sd = sd.ok_or_else(|| vc("deferred: no credential"))?;
                let c = to_credential(&sd, &p.issuer, &jwks, &p.holder_alias, &jwk, now, false)?;
                store.put(c.clone())?;
                out.push(Outcome::Issued { credential: c });
                false
            }
            Ok(r) if r.status == 202 => {
                out.push(Outcome::Deferred { transaction_id: p.transaction_id.clone(), configuration_id: p.configuration_id.clone() });
                true
            }
            // invalid_transaction_id and the like: the issuance is gone; anything else (offline) is retried later
            Ok(r) if r.status == 400 => false,
            _ => true,
        };
        if keep {
            store.pending.push(p);
        }
    }
    Ok(out)
}

async fn issuer_keys(http: &impl Http, issuer: &str) -> Result<Vec<Value>, Error> {
    let k = get(http, &format!("{issuer}/.well-known/jwt-vc-issuer")).await?;
    if k.status != 200 {
        return Err(k.fail("SD-JWT VC issuer metadata"));
    }
    Ok(k.json().pointer("/jwks/keys").and_then(Value::as_array).cloned().unwrap_or_default())
}

fn check_type(c: &Credential, configuration_id: &str, configurations: &Map<String, Value>) -> Result<(), Error> {
    let want = configurations.get(configuration_id).and_then(|x| x.get("vct")).and_then(Value::as_str);
    match want {
        Some(v) if v != c.vct => Err(vc(format!("issued vct {} is not the offered {v}", c.vct))),
        _ => Ok(()),
    }
}

/// Verifies an issued SD-JWT and turns it into a stored credential.
pub fn to_credential(sd_jwt: &str, issuer: &str, jwks: &[Value], alias: &str, holder_jwk: &Value, now: i64, simulated: bool) -> Result<Credential, Error> {
    let v = sdjwt::verify_issued(sd_jwt, jwks, holder_jwk, now)?;
    let p = &v.payload;
    if p.get("iss").and_then(Value::as_str).map(|s| s.trim_end_matches('/')) != Some(issuer.trim_end_matches('/')) {
        return Err(vc("credential iss is not the issuer that offered it"));
    }
    let vct = p.get("vct").and_then(Value::as_str).unwrap_or("").to_string();
    let status = p.pointer("/status/status_list").and_then(|s| Some(StatusRef { uri: s.get("uri")?.as_str()?.into(), idx: s.get("idx")?.as_u64()? }));
    Ok(Credential {
        id: p.get("jti").and_then(Value::as_str).map(String::from).unwrap_or_else(|| uuid::Uuid::now_v7().to_string()),
        format: "dc+sd-jwt".into(),
        kind: vct.rsplit('/').next().unwrap_or("").to_string(),
        vct,
        issuer: issuer.into(),
        holder_alias: alias.into(),
        sd_jwt: sd_jwt.into(),
        claims: v.disclosures.iter().map(|d| Claim { name: d.name.clone(), value: d.value.clone() }).collect(),
        issued_at: p.get("iat").and_then(Value::as_i64).unwrap_or(now),
        expires_at: p.get("exp").and_then(Value::as_i64),
        status,
        simulated: simulated || p.get("simulated").and_then(Value::as_bool).unwrap_or(false),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn offer_links() {
        let r = parse_offer_link("openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2F1").unwrap();
        assert_eq!(r, OfferRef::ByReference("https://vc.difme.local/oid4vci/offers/1".into()));
        let r = parse_offer_link("openid-credential-offer://?credential_offer=%7B%22credential_issuer%22%3A%22https%3A%2F%2Fi%22%7D").unwrap();
        assert_eq!(r, OfferRef::ByValue(json!({"credential_issuer": "https://i"})));
        for bad in ["https://x", "openid-credential-offer://?x=1", "openid-credential-offer://?credential_offer_uri=http%3A%2F%2Fevil", "openid-credential-offer://?credential_offer=%ZZ"] {
            assert!(parse_offer_link(bad).is_err(), "{bad}");
        }
        assert_eq!(form(&[("a b", "x/y+z~")]), "a+b=x%2Fy%2Bz~");
    }
}
