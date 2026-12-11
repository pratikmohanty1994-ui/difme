//! OpenID for Verifiable Presentations 1.0 (final, 9 July 2025): the wallet's side of a verifier's request.
//!
//! `openid4vp://` link → [`parse_request`] → [`select`] (which stored credential and which claims answer the DCQL
//! query; shown to the human) → [`answer`] after the human approves (or [`decline`]) → `direct_post` to the Response
//! URI. As the specification has it: only the Client Identifier Prefix `redirect_uri` is accepted here, whose requests
//! are never signed and whose identifier is the Response URI (5.9.3); `response_type=vp_token`,
//! `response_mode=direct_post`, `response_uri`, `nonce`, `state` (5.2, 8.2); a DCQL query (6) whose `dc+sd-jwt`
//! credential queries name `meta.vct_values` and claims by `path`, with `claim_sets` tried in order; `vp_token` is a
//! JSON object keyed by credential query id with one presentation each (8.1), and each Key Binding JWT's `aud` is the
//! full Client Identifier and its `nonce` the request's (B.3.6). Signed requests (`request`, `request_uri`) and the
//! other prefixes are refused with an explanation rather than half-supported.
//!
//! DIFME's mapping, not the specification's: UIDAI's published Aadhaar SD-JWT has no `vct`; such a credential
//! (header `typ` `vc+sd-jwt`, carrying `MaskedUID`) answers a query for `in.gov.uidai.aadhaar.1`, the docType UIDAI
//! publishes for the mdoc form.

use crate::Error;
use crate::tee::Tee;
use crate::vc::jose::{self, vc};
use crate::vc::oid4vci::{Http, Request, form, percent_decode};
use crate::vc::store::{Credential, Store};
use serde_json::{Map, Value};

pub const SCHEME: &str = "openid4vp://";
pub const AADHAAR_VCT: &str = "in.gov.uidai.aadhaar.1";

/// A verifier's authorization request, checked.
#[derive(Clone, Debug, PartialEq)]
pub struct AuthRequest {
    pub client_id: String,
    pub response_uri: String,
    pub nonce: String,
    pub state: String,
    pub dcql: Value,
}

impl AuthRequest {
    /// Who is asking, for the consent screen: the Response URI's host.
    pub fn verifier_host(&self) -> &str {
        let r = self.response_uri.split_once("://").map_or("", |(_, r)| r);
        r.split(['/', '?', '#']).next().unwrap_or("")
    }
}

fn url_ok(u: &str) -> bool {
    u.starts_with("https://") || u.starts_with("http://127.0.0.1") || u.starts_with("http://localhost")
}

fn url_safe(v: &str) -> bool {
    !v.is_empty() && v.len() <= 256 && v.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b'.' | b'~'))
}

/// Parses and checks an `openid4vp://` link.
pub fn parse_request(link: &str) -> Result<AuthRequest, Error> {
    let link = link.trim();
    let query = link
        .strip_prefix(SCHEME)
        .or_else(|| link.strip_prefix("openid4vp:"))
        .and_then(|r| r.split_once('?').map(|(_, q)| q))
        .ok_or_else(|| vc("not an openid4vp:// link"))?;
    let mut p: Map<String, Value> = Map::new();
    for pair in query.split('&').filter(|s| !s.is_empty()) {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        if p.insert(k.to_string(), Value::String(percent_decode(v)?)).is_some() {
            return Err(vc(format!("{k} appears more than once")));
        }
    }
    let get = |k: &str| p.get(k).and_then(Value::as_str).map(str::to_string);
    if p.contains_key("request") || p.contains_key("request_uri") {
        return Err(vc("signed requests (request / request_uri) are not supported by this wallet: only the redirect_uri client prefix"));
    }
    let client_id = get("client_id").ok_or_else(|| vc("client_id is required"))?;
    let rest = client_id
        .strip_prefix("redirect_uri:")
        .ok_or_else(|| vc(format!("unsupported client_id prefix: {}", client_id.split(':').next().unwrap_or(""))))?;
    if get("response_type").as_deref() != Some("vp_token") {
        return Err(vc("response_type must be vp_token"));
    }
    if get("response_mode").as_deref() != Some("direct_post") {
        return Err(vc("response_mode must be direct_post"));
    }
    if p.contains_key("redirect_uri") {
        return Err(vc("redirect_uri must not be present with response_uri"));
    }
    let response_uri = get("response_uri").ok_or_else(|| vc("response_uri is required with direct_post"))?;
    if response_uri != rest {
        return Err(vc("with the redirect_uri prefix the client_id must be the response_uri"));
    }
    if !url_ok(&response_uri) {
        return Err(vc("response_uri must be https"));
    }
    let nonce = get("nonce").filter(|n| url_safe(n)).ok_or_else(|| vc("nonce is required (URL-safe characters)"))?;
    let state = get("state").filter(|s| url_safe(s)).ok_or_else(|| vc("state is required (URL-safe characters)"))?;
    if p.contains_key("scope") {
        return Err(vc("scope-based queries are not supported: send dcql_query"));
    }
    let dcql: Value = serde_json::from_str(&get("dcql_query").ok_or_else(|| vc("dcql_query is required"))?).map_err(|_| vc("dcql_query is not JSON"))?;
    if !dcql.get("credentials").and_then(Value::as_array).is_some_and(|a| !a.is_empty()) {
        return Err(vc("dcql_query.credentials must be a non-empty array"));
    }
    if p.contains_key("transaction_data") {
        return Err(vc("transaction_data is not supported by this wallet"));
    }
    Ok(AuthRequest { client_id, response_uri, nonce, state, dcql })
}

/// The type a stored credential answers to (its `vct`, or the Aadhaar mapping above).
pub fn effective_vct(c: &Credential) -> String {
    if !c.vct.is_empty() {
        return c.vct.clone();
    }
    let typ = c.sd_jwt.split('.').next().and_then(|h| jose::b64d(h).ok()).and_then(|b| serde_json::from_slice::<Value>(&b).ok());
    let aadhaar = typ.as_ref().and_then(|h| h.get("typ")).and_then(Value::as_str) == Some("vc+sd-jwt") && c.claims.iter().any(|k| k.name == "MaskedUID");
    if aadhaar { AADHAAR_VCT.into() } else { String::new() }
}

/// One credential query answered: which credential, and the claims to disclose.
#[derive(Clone, Debug, PartialEq)]
pub struct Selection {
    pub query_id: String,
    pub credential_id: String,
    pub claims: Vec<String>,
}

fn claim_name(q: &Value) -> Result<String, Error> {
    let path = q.get("path").and_then(Value::as_array).ok_or_else(|| vc("a claims query needs a path"))?;
    match path.as_slice() {
        [Value::String(n)] => Ok(n.clone()),
        _ => Err(vc("only top-level claim paths are supported by this wallet")),
    }
}

/// Matches the DCQL query against the store. Every credential query must be answered (credential_sets are not
/// supported); for each, the first stored, unexpired credential of a listed type that can satisfy the first
/// satisfiable claim set.
pub fn select(req: &AuthRequest, st: &Store, now: i64) -> Result<Vec<Selection>, Error> {
    if req.dcql.get("credential_sets").is_some() {
        return Err(vc("credential_sets are not supported by this wallet"));
    }
    let mut out = Vec::new();
    for q in req.dcql["credentials"].as_array().into_iter().flatten() {
        let id = q.get("id").and_then(Value::as_str).filter(|i| !i.is_empty() && i.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-'));
        let id = id.ok_or_else(|| vc("a credential query needs an id of letters, digits, _ or -"))?;
        if out.iter().any(|s: &Selection| s.query_id == id) {
            return Err(vc(format!("credential query id {id} appears twice")));
        }
        if q.get("format").and_then(Value::as_str) != Some("dc+sd-jwt") {
            return Err(vc(format!("{id}: only dc+sd-jwt credentials are supported")));
        }
        if q.get("multiple").and_then(Value::as_bool) == Some(true) {
            return Err(vc(format!("{id}: multiple credentials per query are not supported")));
        }
        let types: Vec<&str> = q.pointer("/meta/vct_values").and_then(Value::as_array).map(|a| a.iter().filter_map(Value::as_str).collect()).unwrap_or_default();
        if types.is_empty() {
            return Err(vc(format!("{id}: meta.vct_values is required")));
        }
        // claims by id (for claim_sets) and in order
        let mut named: Vec<(Option<String>, String)> = Vec::new();
        for c in q.get("claims").and_then(Value::as_array).into_iter().flatten() {
            named.push((c.get("id").and_then(Value::as_str).map(String::from), claim_name(c)?));
        }
        let sets: Vec<Vec<String>> = match q.get("claim_sets").and_then(Value::as_array) {
            Some(sets) => sets
                .iter()
                .map(|s| {
                    s.as_array()
                        .ok_or_else(|| vc("claim_sets entries are arrays of claim ids"))?
                        .iter()
                        .map(|i| {
                            let i = i.as_str().unwrap_or("");
                            named.iter().find(|(cid, _)| cid.as_deref() == Some(i)).map(|(_, n)| n.clone()).ok_or_else(|| vc(format!("claim set names an unknown claim id {i}")))
                        })
                        .collect::<Result<Vec<_>, _>>()
                })
                .collect::<Result<_, _>>()?,
            None => vec![named.iter().map(|(_, n)| n.clone()).collect()],
        };
        let found = st.credentials.iter().filter(|c| c.expires_at.is_none_or(|e| e > now) && types.contains(&effective_vct(c).as_str())).find_map(|c| {
            sets.iter().find(|set| set.iter().all(|n| c.claims.iter().any(|k| &k.name == n))).map(|set| Selection { query_id: id.into(), credential_id: c.id.clone(), claims: set.clone() })
        });
        out.push(found.ok_or_else(|| vc(format!("{id}: no stored credential of type {} holds the requested claims", types.join(" or "))))?);
    }
    Ok(out)
}

/// The `direct_post` body for the approved selections: `vp_token` and `state`, form-encoded.
pub fn answer(tee: &dyn Tee, st: &Store, req: &AuthRequest, approved: &[Selection], now: i64) -> Result<String, Error> {
    let mut vp = Map::new();
    for s in approved {
        let names: Vec<&str> = s.claims.iter().map(String::as_str).collect();
        let p = crate::vc::present(tee, st, &s.credential_id, &names, &req.client_id, &req.nonce, now)?;
        vp.insert(s.query_id.clone(), Value::Array(vec![Value::String(p)]));
    }
    Ok(form(&[("vp_token", &Value::Object(vp).to_string()), ("state", &req.state)]))
}

/// The body of a refusal (OpenID4VP 8.5, `access_denied`).
pub fn decline_body(req: &AuthRequest) -> String {
    form(&[("error", "access_denied"), ("error_description", "the holder declined"), ("state", &req.state)])
}

/// Sends a body to the Response URI; returns the `redirect_uri` the verifier gave, if any.
pub async fn post(http: &impl Http, req: &AuthRequest, body: String) -> Result<Option<String>, Error> {
    let r = http.send(Request { method: "POST", url: req.response_uri.clone(), bearer: None, body: Some(("application/x-www-form-urlencoded", body)) }).await?;
    let j: Value = serde_json::from_str(&r.body).unwrap_or(Value::Null);
    if r.status != 200 {
        let e = j.get("error").and_then(Value::as_str).unwrap_or("");
        let d = j.get("error_description").and_then(Value::as_str).unwrap_or("");
        return Err(vc(format!("verifier refused: HTTP {} {e} {d}", r.status).trim_end().to_string()));
    }
    let redirect = j.get("redirect_uri").and_then(Value::as_str).map(String::from);
    if let Some(u) = &redirect {
        if !url_ok(u) {
            return Err(vc("the verifier's redirect_uri is not https"));
        }
    }
    Ok(redirect)
}

pub async fn decline(http: &impl Http, req: &AuthRequest) -> Result<Option<String>, Error> {
    post(http, req, decline_body(req)).await
}

#[cfg(test)]
mod tests {
    use super::*;

    fn link(extra: &str) -> String {
        let q = r#"{"credentials":[{"id":"aadhaar","format":"dc+sd-jwt","meta":{"vct_values":["in.gov.uidai.aadhaar.1"]},"claims":[{"path":["AgeAbove18"]}]}]}"#;
        format!(
            "openid4vp://?client_id=redirect_uri%3Ahttps%3A%2F%2Fvc.difme.local%2Foid4vp%2Fresponse%2F1&response_type=vp_token&response_mode=direct_post&response_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Fresponse%2F1&nonce=n0nce-n0nce-n0nce&state=st4te{extra}&dcql_query={}",
            form(&[("x", q)]).trim_start_matches("x=")
        )
    }

    #[test]
    fn parses_a_redirect_uri_request() {
        let r = parse_request(&link("")).unwrap();
        assert_eq!(r.client_id, "redirect_uri:https://vc.difme.local/oid4vp/response/1");
        assert_eq!(r.response_uri, "https://vc.difme.local/oid4vp/response/1");
        assert_eq!(r.verifier_host(), "vc.difme.local");
        assert_eq!(r.dcql["credentials"][0]["id"], "aadhaar");
    }

    #[test]
    fn refuses_what_it_does_not_support() {
        for (extra, why) in [
            ("&request_uri=https%3A%2F%2Fv%2Fr", "signed"),
            ("&redirect_uri=https%3A%2F%2Fv", "redirect_uri must not"),
            ("&transaction_data=x", "transaction_data"),
            ("&state=again", "more than once"),
        ] {
            let e = parse_request(&link(extra)).unwrap_err().to_string();
            assert!(e.contains(why), "{extra}: {e}");
        }
        let other = link("").replace("client_id=redirect_uri%3A", "client_id=x509_san_dns%3A");
        assert!(parse_request(&other).unwrap_err().to_string().contains("unsupported client_id prefix: x509_san_dns"));
        let mismatch = link("").replace("response_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Fresponse%2F1", "response_uri=https%3A%2F%2Fevil.example%2Fr");
        assert!(parse_request(&mismatch).unwrap_err().to_string().contains("must be the response_uri"));
        let plain = link("").replace("https%3A%2F%2Fvc", "http%3A%2F%2Fvc");
        assert!(parse_request(&plain).unwrap_err().to_string().contains("https"));
        assert!(parse_request("https://wallet.example/?x=1").is_err());
    }
}
