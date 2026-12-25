//! OpenID for Verifiable Presentations 1.0 (final, 9 July 2025): the wallet's side of a verifier's request.
//!
//! `openid4vp://` link → [`resolve`] (fetch the signed request and check it) → [`select`] (which stored credential and
//! which claims answer the DCQL query; shown to the human) → [`answer`] after the human approves (or [`decline`]) →
//! `direct_post` to the Response URI. As the specification has it: the Client Identifier Prefix is
//! `decentralized_identifier` (5.9.3), whose requests are always signed; the link names `request_uri` (RFC 9101), which gives
//! a JWT of `typ` `oauth-authz-req+jwt` (5) signed by the key its `kid` names in the verifier's DID document;
//! `response_type=vp_token`, `response_mode=direct_post`, `response_uri`, `nonce`, `state` (5.2, 8.2); a DCQL query (6)
//! whose `dc+sd-jwt` credential queries name `meta.vct_values` and claims by `path`, with `claim_sets` tried in order;
//! `vp_token` is a JSON object keyed by credential query id with one presentation each (8.1), and each Key Binding JWT's
//! `aud` is the full Client Identifier and its `nonce` the request's (B.3.6).
//!
//! This wallet's rules, stricter than the specification: a request nobody signed is refused (the `redirect_uri` prefix),
//! as are the other prefixes; the DID is a `did:web` for a whole host, and the request and its answer stay on that host,
//! so the name on the consent screen is the one that signed.
//!
//! DIFME's mapping, not the specification's: UIDAI's published Aadhaar SD-JWT has no `vct`; such a credential
//! (header `typ` `vc+sd-jwt`, carrying `MaskedUID`) answers a query for `in.gov.uidai.aadhaar.1`, the docType UIDAI
//! publishes for the mdoc form.

use crate::Error;
use crate::tee::Tee;
use crate::vc::jose::{self, vc};
use crate::vc::oid4vci::{Http, Request, form, percent_decode, url_ok};
use crate::vc::store::{Credential, Store};
use serde_json::{Map, Value};

pub const SCHEME: &str = "openid4vp://";
pub const AADHAAR_VCT: &str = "in.gov.uidai.aadhaar.1";

/// The Client Identifier Prefix this wallet takes (5.9.3).
const PREFIX: &str = "decentralized_identifier:";
const REQUEST_TYP: &str = "oauth-authz-req+jwt";
/// `aud` of a request to a wallet reached by its link (5.8).
const WALLET_AUD: &str = "https://self-issued.me/v2";
/// Clock difference allowed between the verifier and this device.
const SKEW: i64 = 60;

/// What an `openid4vp://` link says before anything is fetched: who claims to ask, and where the signed request is.
#[derive(Clone, Debug, PartialEq)]
struct RequestRef {
    client_id: String,
    did: String,
    /// The verifier's own origin, from its did:web.
    origin: String,
    request_uri: String,
}

/// A verifier's authorization request, its signature checked.
#[derive(Clone, Debug, PartialEq)]
pub struct AuthRequest {
    pub client_id: String,
    pub response_uri: String,
    pub nonce: String,
    pub state: String,
    pub dcql: Value,
}

impl AuthRequest {
    /// Who is asking, for the consent screen: the host whose DID signed the request (the Response URI is on it).
    pub fn verifier_host(&self) -> &str {
        let r = self.response_uri.split_once("://").map_or("", |(_, r)| r);
        r.split(['/', '?', '#']).next().unwrap_or("")
    }
}

fn url_safe(v: &str) -> bool {
    !v.is_empty() && v.len() <= 256 && v.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b'.' | b'~'))
}

/// The https origin a `did:web` stands for. Only a DID of a whole host (with an optional port), not of a path on it.
fn did_web_origin(did: &str) -> Result<String, Error> {
    let id = did.strip_prefix("did:web:").ok_or_else(|| vc("the verifier's DID must be a did:web"))?;
    if id.contains(':') {
        return Err(vc("a did:web with a path is not supported by this wallet"));
    }
    let authority = percent_decode(id)?;
    let (host, port) = authority.split_once(':').map_or((authority.as_str(), None), |(h, p)| (h, Some(p)));
    let host_ok = !host.is_empty() && host.len() <= 253 && host.bytes().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'.' | b'-'));
    if !host_ok || port.is_some_and(|p| p.parse::<u16>().is_err()) {
        return Err(vc("the verifier's did:web does not name a host"));
    }
    Ok(format!("https://{authority}"))
}

/// Whether `url` is a path on `origin` itself (`origin/…`).
fn on_origin(url: &str, origin: &str) -> bool {
    url.strip_prefix(origin).is_some_and(|r| r.starts_with('/'))
}

fn parse_link(link: &str) -> Result<RequestRef, Error> {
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
    let client_id = get("client_id").ok_or_else(|| vc("client_id is required"))?;
    if client_id.starts_with("redirect_uri:") {
        return Err(vc("this request is not signed, so nobody can say who is asking"));
    }
    let did = client_id
        .strip_prefix(PREFIX)
        .ok_or_else(|| vc(format!("unsupported client_id prefix: {}", client_id.split(':').next().unwrap_or(""))))?
        .to_string();
    let origin = did_web_origin(&did)?;
    let request_uri = get("request_uri").ok_or_else(|| vc("request_uri is required (the signed request)"))?;
    if p.contains_key("request") {
        return Err(vc("request must not be present with request_uri"));
    }
    if get("request_uri_method").is_some_and(|m| m != "get" && m != "post") {
        return Err(vc("request_uri_method must be get or post"));
    }
    if !on_origin(&request_uri, &origin) {
        return Err(vc("the request is not on the verifier's own host"));
    }
    // anything else in the link is not signed, so it is not used (RFC 9101 section 5)
    Ok(RequestRef { client_id, did, origin, request_uri })
}

/// Fetches the request a link points at and checks it: signed by the key its DID names, for this wallet, still open.
pub async fn resolve(http: &impl Http, link: &str, now: i64) -> Result<AuthRequest, Error> {
    let r = parse_link(link)?;
    let get = |url: String| http.send(Request { method: "GET", url, bearer: None, body: None });
    let jwt = get(r.request_uri.clone()).await?;
    if jwt.status != 200 {
        return Err(vc(format!("the verifier has no such request (HTTP {}): it may have expired or been answered", jwt.status)));
    }
    let doc = get(format!("{}/.well-known/did.json", r.origin)).await?;
    if doc.status != 200 {
        return Err(vc(format!("the verifier's DID document: HTTP {}", doc.status)));
    }
    let doc: Value = serde_json::from_str(&doc.body).map_err(|_| vc("the verifier's DID document is not JSON"))?;
    check(&r, jwt.body.trim(), &doc, now)
}

/// The public key `kid` names in the DID document, if the DID lists it for authentication.
fn request_key<'a>(doc: &'a Value, did: &str, kid: &str) -> Result<&'a Value, Error> {
    if doc.get("id").and_then(Value::as_str) != Some(did) {
        return Err(vc("the DID document is another verifier's"));
    }
    let list = |k: &str| doc.get(k).and_then(Value::as_array).into_iter().flatten();
    if !kid.strip_prefix(did).is_some_and(|f| f.starts_with('#')) || !list("authentication").any(|a| a.as_str() == Some(kid)) {
        return Err(vc("the request is signed with a key that is not the verifier's"));
    }
    list("verificationMethod")
        .find(|m| m.get("id").and_then(Value::as_str) == Some(kid) && m.get("controller").and_then(Value::as_str) == Some(did))
        .and_then(|m| m.get("publicKeyJwk"))
        .ok_or_else(|| vc("the verifier's DID document lacks the request's key"))
}

fn check(r: &RequestRef, jwt: &str, doc: &Value, now: i64) -> Result<AuthRequest, Error> {
    let (header, _) = jose::parse_unverified(jwt)?;
    if header.get("typ").and_then(Value::as_str) != Some(REQUEST_TYP) {
        return Err(vc(format!("a signed request has typ {REQUEST_TYP}")));
    }
    if header.get("crit").is_some() {
        return Err(vc("the request needs a header extension this wallet does not know"));
    }
    let kid = header.get("kid").and_then(Value::as_str).ok_or_else(|| vc("the request does not name its key"))?;
    let (_, p) = jose::verify(jwt, request_key(doc, &r.did, kid)?)?;

    let get = |k: &str| p.get(k).and_then(Value::as_str);
    if get("client_id") != Some(r.client_id.as_str()) {
        return Err(vc("the signed request names another client_id than the link"));
    }
    if get("aud") != Some(WALLET_AUD) {
        return Err(vc("the request is not meant for a wallet (aud)"));
    }
    let time = |k: &str| p.get(k).and_then(Value::as_i64).ok_or_else(|| vc(format!("the request has no {k}")));
    if time("exp")? <= now - SKEW {
        return Err(vc("the request expired"));
    }
    if time("iat")? > now + SKEW {
        return Err(vc("the request is dated in the future"));
    }
    if get("response_type") != Some("vp_token") {
        return Err(vc("response_type must be vp_token"));
    }
    if get("response_mode") != Some("direct_post") {
        return Err(vc("response_mode must be direct_post"));
    }
    for (k, why) in [
        ("redirect_uri", "redirect_uri must not be present with response_uri"),
        ("scope", "scope-based queries are not supported: send dcql_query"),
        ("transaction_data", "transaction_data is not supported by this wallet"),
    ] {
        if p.get(k).is_some() {
            return Err(vc(why));
        }
    }
    let response_uri = get("response_uri").ok_or_else(|| vc("response_uri is required with direct_post"))?;
    if !on_origin(response_uri, &r.origin) {
        return Err(vc("the answer would not go to the verifier that signed the request"));
    }
    let nonce = get("nonce").filter(|n| url_safe(n)).ok_or_else(|| vc("nonce is required (URL-safe characters)"))?;
    let state = get("state").filter(|s| url_safe(s)).ok_or_else(|| vc("state is required (URL-safe characters)"))?;
    let dcql = p.get("dcql_query").filter(|q| q.is_object()).ok_or_else(|| vc("dcql_query is required (a JSON object)"))?;
    if !dcql.get("credentials").and_then(Value::as_array).is_some_and(|a| !a.is_empty()) {
        return Err(vc("dcql_query.credentials must be a non-empty array"));
    }
    Ok(AuthRequest { client_id: r.client_id.clone(), response_uri: response_uri.into(), nonce: nonce.into(), state: state.into(), dcql: dcql.clone() })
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

/// A verifier for tests: its DID document and signed requests, made with a software key.
#[cfg(test)]
pub(crate) mod testing {
    use super::*;
    use crate::tee::SoftwareTee;
    use serde_json::json;

    pub const DID: &str = "did:web:vc.difme.local";
    pub const LINK: &str = "openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F1";
    const KEY: &str = "verifier-request";

    pub struct Signer(SoftwareTee);

    impl Signer {
        pub fn new() -> Self {
            Self(SoftwareTee::from_seed("verifier", [9; 32]).unwrap())
        }

        pub fn did_document(&self) -> Value {
            let kid = format!("{DID}#vp-request");
            json!({"id": DID, "authentication": [kid], "verificationMethod": [
                {"id": kid, "type": "JsonWebKey2020", "controller": DID, "publicKeyJwk": jose::ec_jwk(&self.0.holder_key(KEY).unwrap()).unwrap()}]})
        }

        pub fn claims(now: i64, query: Value) -> Value {
            json!({"client_id": format!("{PREFIX}{DID}"), "aud": WALLET_AUD, "iat": now, "exp": now + 300, "response_type": "vp_token",
                   "response_mode": "direct_post", "response_uri": "https://vc.difme.local/oid4vp/response/1", "nonce": "n0nce-n0nce-n0nce",
                   "state": "st4te-st4te", "dcql_query": query})
        }

        pub fn sign(&self, header: Value, claims: &Value) -> String {
            jose::sign_es256(&self.0, KEY, header.as_object().unwrap().clone(), claims).unwrap()
        }

        pub fn request(&self, claims: &Value) -> String {
            self.sign(json!({"typ": REQUEST_TYP, "kid": format!("{DID}#vp-request")}), claims)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::testing::{DID, LINK, Signer};
    use super::*;
    use serde_json::json;

    const NOW: i64 = 1_800_000_000;

    fn query() -> Value {
        json!({"credentials": [{"id": "aadhaar", "format": "dc+sd-jwt", "meta": {"vct_values": [AADHAAR_VCT]}, "claims": [{"path": ["AgeAbove18"]}]}]})
    }

    fn err<T: std::fmt::Debug>(r: Result<T, Error>, why: &str) {
        let e = r.unwrap_err().to_string();
        assert!(e.contains(why), "want {why:?}, got {e}");
    }

    #[test]
    fn a_request_signed_by_the_named_verifier_opens() {
        let (v, r) = (Signer::new(), parse_link(LINK).unwrap());
        let a = check(&r, &v.request(&Signer::claims(NOW, query())), &v.did_document(), NOW).unwrap();
        assert_eq!(a.client_id, format!("decentralized_identifier:{DID}"));
        assert_eq!(a.response_uri, "https://vc.difme.local/oid4vp/response/1");
        assert_eq!(a.verifier_host(), "vc.difme.local");
        assert_eq!(a.dcql["credentials"][0]["id"], "aadhaar");
    }

    #[test]
    fn links_that_name_no_signer_or_another_host_are_refused() {
        err(parse_link("openid4vp://?client_id=redirect_uri%3Ahttps%3A%2F%2Fvc.difme.local%2Fr&response_type=vp_token"), "not signed");
        err(parse_link(&LINK.replace("decentralized_identifier", "x509_san_dns")), "unsupported client_id prefix: x509_san_dns");
        err(parse_link(&LINK.replace("&request_uri=https%3A%2F%2Fvc.difme", "&request_uri=https%3A%2F%2Fevil")), "own host");
        err(parse_link(&LINK.replace("vc.difme.local%2Foid4vp", "vc.difme.local.evil.example%2Foid4vp")), "own host");
        err(parse_link(&LINK.replace("vc.difme.local%2Foid4vp", "vc.difme.local%40evil.example%2Foid4vp")), "own host");
        err(parse_link(&LINK.replace("https%3A%2F%2Fvc", "http%3A%2F%2Fvc")), "own host");
        err(parse_link(&LINK.replace("did%3Aweb%3A", "did%3Akey%3A")), "did:web");
        err(parse_link(&LINK.replace("vc.difme.local&", "vc.difme.local%3Ausers&")), "path");
        err(parse_link(&LINK.replace("vc.difme.local&", "vc.difme.local%2540evil.example&")), "name a host");
        err(parse_link(&format!("{LINK}&request=x")), "must not be present");
        err(parse_link(&format!("{LINK}&client_id=x")), "more than once");
        err(parse_link("openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local"), "request_uri is required");
        assert!(parse_link("https://wallet.example/?x=1").is_err());
        assert_eq!(did_web_origin("did:web:localhost%3A8095").unwrap(), "https://localhost:8095");
    }

    #[test]
    fn a_request_someone_else_signed_or_changed_is_refused() {
        let (v, r, good) = (Signer::new(), parse_link(LINK).unwrap(), Signer::claims(NOW, query()));
        let (doc, jwt) = (v.did_document(), v.request(&good));
        // changed after signing
        let mut parts: Vec<&str> = jwt.split('.').collect();
        let mut other = good.clone();
        other["nonce"] = json!("an-0ther-nonce");
        let forged = jose::b64e(other.to_string().as_bytes());
        parts[1] = &forged;
        err(check(&r, &parts.join("."), &doc, NOW), "does not verify");
        // no signature at all
        let none = format!("{}.{}.", jose::b64e(json!({"typ": REQUEST_TYP, "kid": format!("{DID}#vp-request"), "alg": "none"}).to_string().as_bytes()), jose::b64e(good.to_string().as_bytes()));
        err(check(&r, &none, &doc, NOW), "refused");
        // a key that is not the DID's own, or not for authentication; another DID's document
        err(check(&r, &v.sign(json!({"typ": REQUEST_TYP, "kid": "did:web:evil.example#k"}), &good), &doc, NOW), "not the verifier's");
        let mut d = doc.clone();
        d["authentication"] = json!([]);
        err(check(&r, &jwt, &d, NOW), "not the verifier's");
        d = doc.clone();
        d["id"] = json!("did:web:evil.example");
        err(check(&r, &jwt, &d, NOW), "another verifier");
        // another kind of token by the same key is not a request
        err(check(&r, &v.sign(json!({"typ": "statuslist+jwt", "kid": format!("{DID}#vp-request")}), &good), &doc, NOW), "typ");
        err(check(&r, &v.sign(json!({"typ": REQUEST_TYP}), &good), &doc, NOW), "name its key");
        err(check(&r, &v.sign(json!({"typ": REQUEST_TYP, "crit": ["x"], "kid": format!("{DID}#vp-request")}), &good), &doc, NOW), "extension");
    }

    #[test]
    fn the_signed_request_itself_is_checked() {
        let (v, r) = (Signer::new(), parse_link(LINK).unwrap());
        for (k, x, why) in [
            ("client_id", json!("decentralized_identifier:did:web:evil.example"), "another client_id"),
            ("aud", json!("https://other.example"), "aud"),
            ("exp", json!(NOW - SKEW), "expired"),
            ("exp", Value::Null, "no exp"),
            ("iat", json!(NOW + SKEW + 1), "future"),
            ("response_type", json!("code"), "response_type"),
            ("response_mode", json!("fragment"), "response_mode"),
            ("response_uri", json!("https://evil.example/r"), "would not go to the verifier"),
            ("redirect_uri", json!("https://vc.difme.local/x"), "redirect_uri must not"),
            ("scope", json!("x"), "scope"),
            ("transaction_data", json!(["x"]), "transaction_data"),
            ("nonce", json!("a b"), "nonce"),
            ("state", Value::Null, "state"),
            ("dcql_query", json!("{}"), "dcql_query"),
            ("dcql_query", json!({"credentials": []}), "non-empty"),
        ] {
            let mut c = Signer::claims(NOW, query());
            c[k] = x;
            err(check(&r, &v.request(&c), &v.did_document(), NOW), why);
        }
    }

    #[test]
    fn only_https_or_this_machine() {
        assert!(url_ok("https://bank.example/x") && url_ok("http://127.0.0.1:8095/x") && url_ok("http://localhost/x"));
        assert!(!url_ok("https://") && !url_ok("https://bank.example@evil.example/") && !url_ok("ftp://bank.example/"));
        assert!(!url_ok("http://localhost.evil.example/x") && !url_ok("http://127.0.0.1.evil.example/") && !url_ok("http://localhost:80@evil.example/"));
    }
}
