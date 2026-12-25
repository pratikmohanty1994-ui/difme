//! The wallet against the real issuer and verifier (services/core/vc-mandate-svc). Runs when DIFME_VC_URL points at a
//! running service (CI starts one on PostgreSQL with the security module in dev mode); skipped otherwise.
//!
//!   DIFME_VC_URL=http://127.0.0.1:8095 cargo test -p difme-edge-core --test vc_wallet

use difme_edge_core::tee::{SoftwareTee, Tee};
use difme_edge_core::vc::oid4vci::{self, Http, Outcome, Request, Response};
use difme_edge_core::vc::{self, jose, store::Store, surface};
use difme_edge_core::Error;
use serde_json::{Value, json};
use std::io::{Read, Write};

const ISSUER: &str = "https://vc.difme.local";

/// Plain HTTP/1.1 over a TCP stream; the issuer's identifier is routed to the local service.
struct Loopback(String);

impl Loopback {
    fn call(&self, method: &str, url: &str, headers: &[(&str, String)], body: Option<(&str, String)>) -> Result<Response, Error> {
        let url = url.replacen(ISSUER, &self.0, 1);
        let rest = url.strip_prefix("http://").ok_or_else(|| Error::Vc(format!("test transport is http only: {url}")))?;
        let (host, path) = rest.split_once('/').map(|(h, p)| (h, format!("/{p}"))).unwrap_or((rest, "/".into()));
        let mut s = std::net::TcpStream::connect(host)?;
        let mut req = format!("{method} {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\nAccept: application/json, application/oauth-authz-req+jwt\r\n");
        for (k, v) in headers {
            req.push_str(&format!("{k}: {v}\r\n"));
        }
        let body = body.map(|(ct, b)| {
            req.push_str(&format!("Content-Type: {ct}\r\n"));
            b
        });
        req.push_str(&format!("Content-Length: {}\r\n\r\n", body.as_ref().map_or(0, String::len)));
        s.write_all(req.as_bytes())?;
        if let Some(b) = body {
            s.write_all(b.as_bytes())?;
        }
        let mut raw = Vec::new();
        s.read_to_end(&mut raw)?;
        let text = String::from_utf8_lossy(&raw).to_string();
        let (head, body) = text.split_once("\r\n\r\n").unwrap_or((&text, ""));
        let status = head.split(' ').nth(1).and_then(|c| c.parse().ok()).unwrap_or(0);
        let chunked = head.to_ascii_lowercase().contains("transfer-encoding: chunked");
        Ok(Response { status, body: if chunked { dechunk(body) } else { body.to_string() } })
    }
}

fn dechunk(mut b: &str) -> String {
    let mut out = String::new();
    while let Some((size, rest)) = b.split_once("\r\n") {
        let n = usize::from_str_radix(size.trim(), 16).unwrap_or(0);
        if n == 0 || rest.len() < n {
            break;
        }
        out.push_str(&rest[..n]);
        b = rest[n..].trim_start_matches("\r\n");
    }
    out
}

impl Http for Loopback {
    async fn send(&self, r: Request) -> Result<Response, Error> {
        let auth: Vec<(&str, String)> = r.bearer.map(|t| ("Authorization", format!("Bearer {t}"))).into_iter().collect();
        self.call(r.method, &r.url, &auth, r.body)
    }
}

fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64
}

fn idem() -> (&'static str, String) {
    ("Idempotency-Key", uuid::Uuid::now_v7().to_string())
}

fn base() -> Option<Loopback> {
    match std::env::var("DIFME_VC_URL") {
        Ok(u) if !u.is_empty() => Some(Loopback(u.trim_end_matches('/').to_string())),
        _ => {
            eprintln!("DIFME_VC_URL not set: skipping the wallet-against-issuer test");
            None
        }
    }
}

#[tokio::test]
async fn wallet_against_the_platform() {
    let Some(http) = base() else { return };
    let tee = SoftwareTee::generate("dev-wallet-it").unwrap();
    let mut store = Store::default();

    // 1. OpenID4VCI: an account-opening flow makes the offer; the wallet takes it with the tx_code the human typed.
    let claims = json!({"account_ref": "XXXXXX4821", "ifsc": "DIFM0000001", "account_type": "savings", "holder_name": "Asha Rao",
                        "opened_on": "2026-12-06", "kyc_path": "CAPPED_OTP_EKYC"});
    let r = http.call("POST", &format!("{}/v1/issuer/offers", http.0), &[idem()],
                      Some(("application/json", json!({"credential_configuration_id": "BankAccountVC", "claims": claims, "tx_code": true}).to_string()))).unwrap();
    assert_eq!(r.status, 201, "{}", r.body);
    let offer: Value = serde_json::from_str(&r.body).unwrap();
    let resolved = oid4vci::resolve(&http, offer["offer_link"].as_str().unwrap()).await.unwrap();
    assert_eq!(resolved.configuration_ids, ["BankAccountVC"]);
    assert!(resolved.tx_code.is_some());
    assert!(oid4vci::accept(&http, &tee, &mut store, &resolved, None, now()).await.is_err(), "the tx_code is required");
    let out = oid4vci::accept(&http, &tee, &mut store, &resolved, offer["tx_code"].as_str(), now()).await.unwrap();
    let Outcome::Issued { credential } = &out[0] else { panic!("deferred: {out:?}") };
    assert_eq!(credential.kind, "BankAccountVC");
    let names: std::collections::BTreeSet<_> = credential.claims.iter().map(|c| c.name.as_str()).collect();
    assert_eq!(names, claims.as_object().unwrap().keys().map(String::as_str).collect());
    assert!(credential.status.is_some());
    // the code is spent: the same offer cannot be taken twice
    assert!(oid4vci::accept(&http, &tee, &mut store, &resolved, offer["tx_code"].as_str(), now()).await.is_err());

    // 2. Deferred: the offer is made while KYC is still open; the credential arrives once the flow marks it ready
    //    (which may update the claims).
    let r = http.call("POST", &format!("{}/v1/issuer/offers", http.0), &[idem()],
                      Some(("application/json", json!({"credential_configuration_id": "BankAccountVC", "claims": claims, "deferred": true, "tx_code": false}).to_string()))).unwrap();
    assert_eq!(r.status, 201, "{}", r.body);
    let deferred: Value = serde_json::from_str(&r.body).unwrap();
    let resolved = oid4vci::resolve(&http, deferred["offer_link"].as_str().unwrap()).await.unwrap();
    let out = oid4vci::accept(&http, &tee, &mut store, &resolved, None, now()).await.unwrap();
    assert!(matches!(out[0], Outcome::Deferred { .. }), "{out:?}");
    assert_eq!(oid4vci::poll_deferred(&http, &tee, &mut store, now()).await.unwrap().len(), 1);
    assert_eq!(store.pending.len(), 1, "still pending before ready");
    let mut updated = claims.clone();
    updated["kyc_path"] = json!("FULL_KYC_VCIP");
    let r = http.call("POST", &format!("{}/v1/issuer/offers/{}/ready", http.0, deferred["offer_id"].as_str().unwrap()), &[idem()],
                      Some(("application/json", json!({"claims": updated}).to_string()))).unwrap();
    assert_eq!(r.status, 204, "{}", r.body);
    let out = oid4vci::poll_deferred(&http, &tee, &mut store, now()).await.unwrap();
    let Outcome::Issued { credential: late } = &out[0] else { panic!("{out:?}") };
    assert!(late.claims.iter().any(|c| c.name == "kyc_path" && c.value == "FULL_KYC_VCIP"));
    assert!(store.pending.is_empty());
    assert_eq!(store.credentials.len(), 2);

    // 3. UIDAI sandbox → OVSE: issued to a holder key of this wallet, presented with only AgeAbove18.
    let alias = "uidai-1";
    let r = http.call("POST", &format!("{}/uidai-sandbox/v1/credentials", http.0), &[idem()],
                      Some(("application/json", json!({"resident": "sbx-asha", "format": "dc+sd-jwt",
                                                        "holder_jwk": jose::ec_jwk(&tee.holder_key(alias).unwrap()).unwrap()}).to_string()))).unwrap();
    assert_eq!(r.status, 201, "{}", r.body);
    let issued: Value = serde_json::from_str(&r.body).unwrap();
    let sd = issued["credential"].as_str().unwrap();
    let iss = jose::parse_unverified(sd.split('~').next().unwrap()).unwrap().1["iss"].as_str().unwrap().to_string();
    let jwks: Value = serde_json::from_str(&http.call("GET", &format!("{}/uidai-sandbox/.well-known/jwks.json", http.0), &[], None).unwrap().body).unwrap();
    let aadhaar = vc::import(&tee, &mut store, sd, &iss, jwks["keys"].as_array().unwrap(), alias, true, now()).unwrap();
    assert!(aadhaar.simulated);
    let nonce = format!("n-{}", uuid::Uuid::now_v7().simple());
    let p = vc::present(&tee, &store, &aadhaar.id, &["AgeAbove18"], "https://vc.difme.local/ovse", &nonce, now()).unwrap();
    let r = http.call("POST", &format!("{}/v1/ovse/presentations", http.0), &[idem()],
                      Some(("application/json", json!({"format": "dc+sd-jwt", "presentation": p, "purpose": "age_check", "nonce": nonce}).to_string()))).unwrap();
    assert_eq!(r.status, 200, "{}", r.body);
    let v: Value = serde_json::from_str(&r.body).unwrap();
    assert_eq!(v["verified"], true);
    assert_eq!(v["claims"].as_object().unwrap().keys().collect::<Vec<_>>(), ["AgeAbove18"]);

    // 3b. The same check through OpenID4VP 1.0 (ADR-039): the relying party's signed request (fetched
    //     by its link and checked under the platform's DID document), the wallet's DCQL match
    //     (the required claims only for age_check), direct_post to the Response URI, the result collected once.
    let r = http.call("POST", &format!("{}/v1/oid4vp/requests", http.0), &[idem()], Some(("application/json", json!({"purpose": "age_check"}).to_string()))).unwrap();
    assert_eq!(r.status, 201, "{}", r.body);
    let created: Value = serde_json::from_str(&r.body).unwrap();
    let req = vc::oid4vp::resolve(&http, created["authorization_request"].as_str().unwrap(), now()).await.unwrap();
    assert_eq!(req.client_id, created["client_id"]);
    let picked = vc::oid4vp::select(&req, &store, now()).unwrap();
    assert_eq!(picked.len(), 1);
    assert_eq!(picked[0].credential_id, aadhaar.id);
    assert_eq!(picked[0].claims, ["AgeAbove18"]);
    let body = vc::oid4vp::answer(&tee, &store, &req, &picked, now()).unwrap();
    assert_eq!(vc::oid4vp::post(&http, &req, body.clone()).await.unwrap(), None, "cross-device: no redirect");
    assert!(vc::oid4vp::post(&http, &req, body).await.unwrap_err().to_string().contains("already been answered"));
    assert!(vc::oid4vp::resolve(&http, created["authorization_request"].as_str().unwrap(), now()).await.is_err(), "an answered request is gone");
    let rid = created["request_id"].as_str().unwrap();
    let res: Value = serde_json::from_str(&http.call("GET", &format!("{}/v1/oid4vp/requests/{rid}", http.0), &[], None).unwrap().body).unwrap();
    assert_eq!(res["status"], "verified", "{res}");
    assert_eq!(res["result"]["claims"].as_object().unwrap().keys().collect::<Vec<_>>(), ["AgeAbove18"]);

    // 4. The store seals and reopens only under this key store.
    let blob = store.seal(&tee).unwrap();
    assert_eq!(Store::open(&tee, Some(&blob)).unwrap().credentials.len(), 3);

    // 5. Mandate registration with a trusted-surface event: the service checks the holder signature, typ, jti,
    //    digest and the EAT binding, then asks the attestation verifier. This device is not registered there, so the
    //    answer must be a refusal at the EAT step and nothing earlier.
    let agent = SoftwareTee::generate("agent").unwrap();
    let agent_jwk = jose::ec_jwk(&agent.holder_key("agent").unwrap()).unwrap();
    let id = uuid::Uuid::now_v7().to_string();
    let t = now();
    let m = json!({
        "type": "difme.mandate.open.v1", "mandate_id": id, "iss": surface::human_iss(&tee).unwrap(),
        "principals": {"human": {"holder_jwk": surface::human_jwk(&tee).unwrap(), "foundational_vc_digest": jose::b64e(&jose::sha256(sd.as_bytes()))},
                       "agent": {"workload": "spiffe://difme.local/ns/agents/sa/shop-agent", "agent_jwk": agent_jwk},
                       "platform": "did:web:vc.difme.local"},
        "cnf": {"jwk": agent_jwk}, "max_delegation_depth": 1, "action_schema": "https://schemas.difme.local/difme.action.purchase.v1.json",
        "policy_constraints": {"currency": "INR", "max_order_minor": 100_000, "cap_minor": 500_000, "allowed_counterparties": ["m-smoke"]},
        "disclosure_hashes": {"tnc": jose::b64e(&jose::sha256(b"tnc"))}, "step_up_triggers": ["esign"],
        "iat": t, "exp": t + 86_400, "status": {"status_list": {"idx": 9_000 + (t % 1_000), "uri": "https://vc.difme.local/status/1"}},
    });
    let (jws, digest) = surface::sign_open_mandate(&tee, &m).unwrap();
    let ev = surface::event(&tee, "0".repeat(64).as_str(), "register", &id, Some(&digest), t, None).unwrap();
    let r = http.call("POST", &format!("{}/v1/mandates/open", http.0), &[idem()],
                      Some(("application/json", json!({"jws": jws, "surface_event": {"event_jws": ev.event_jws, "device_eat": ev.device_eat}}).to_string()))).unwrap();
    assert_eq!(r.status, 403, "{}", r.body);
    assert!(r.body.contains("device EAT not affirming"), "refused before the EAT step: {}", r.body);

    // 6. The registry lists this device's mandates by the core's own proof (none here: the one above was refused).
    let held = |proof: String| http.call("POST", &format!("{}/v1/mandates/held", http.0), &[], Some(("application/json", json!({"proof": proof}).to_string()))).unwrap();
    let r = held(surface::mandate_list_proof(&tee, ISSUER, now()).unwrap());
    assert_eq!((r.status, r.body.as_str()), (200, r#"{"mandates":[],"more":false}"#));
    assert_eq!(held(surface::mandate_list_proof(&tee, "https://elsewhere.example", now()).unwrap()).status, 403);
    assert_eq!(held(surface::mandate_list_proof(&tee, ISSUER, now() - 120).unwrap()).status, 403);
}
