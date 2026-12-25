//! The wallet's OpenID4VP consent flow on EdgeCore (ADR-039): a request is opened (fetched, its
//! signature checked, matched; nothing of the holder sent),
//! then answered or declined exactly once. The full answer against the real verifier is in vc_wallet.rs.

use difme_edge_core::tee::{SoftwareTee, Tee};
use difme_edge_core::vc::jose;
use difme_edge_core::vc::oid4vci::{Http, Request, Response};
use difme_edge_core::{EdgeConfig, EdgeCore, Error};
use serde_json::{Value, json};
use std::sync::Mutex;

const DID: &str = "did:web:vc.difme.local";
const LINK: &str = "openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F1";

/// Serves its DID document and a request signed for `query`, records what the wallet posts and answers with a redirect.
struct Verifier {
    key: SoftwareTee,
    query: Value,
    posted: Mutex<Vec<(String, String)>>,
}

impl Verifier {
    fn new(query: Value) -> Self {
        Self { key: SoftwareTee::generate("verifier").unwrap(), query, posted: Mutex::new(vec![]) }
    }

    fn request(&self) -> String {
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs();
        let header = json!({"typ": "oauth-authz-req+jwt", "kid": format!("{DID}#vp-request")});
        let claims = json!({"client_id": format!("decentralized_identifier:{DID}"), "aud": "https://self-issued.me/v2", "iat": now, "exp": now + 300,
                            "response_type": "vp_token", "response_mode": "direct_post", "response_uri": "https://vc.difme.local/oid4vp/response/1",
                            "nonce": "n0nce-n0nce-n0nce", "state": "st4te-st4te", "dcql_query": self.query});
        jose::sign_es256(&self.key, "request", header.as_object().unwrap().clone(), &claims).unwrap()
    }

    fn did_document(&self) -> String {
        let kid = format!("{DID}#vp-request");
        json!({"id": DID, "authentication": [kid], "verificationMethod": [{"id": kid, "type": "JsonWebKey2020", "controller": DID,
               "publicKeyJwk": jose::ec_jwk(&self.key.holder_key("request").unwrap()).unwrap()}]}).to_string()
    }
}

impl Http for Verifier {
    async fn send(&self, r: Request) -> Result<Response, Error> {
        let body = match (r.method, r.url.as_str()) {
            ("GET", "https://vc.difme.local/oid4vp/request/1") => self.request(),
            ("GET", "https://vc.difme.local/.well-known/did.json") => self.did_document(),
            _ => {
                self.posted.lock().unwrap().push((r.url.clone(), r.body.map(|(_, b)| b).unwrap_or_default()));
                r#"{"redirect_uri":"https://bank.difme.local/kyc/presented#response_code=abcdefghijklmnop"}"#.into()
            }
        };
        Ok(Response { status: 200, body })
    }
}

#[tokio::test]
async fn a_request_the_store_cannot_answer_fails_before_anything_is_sent() {
    let mut edge = EdgeCore::open(EdgeConfig::default()).unwrap();
    let v = Verifier::new(json!({"credentials": [{"id": "aadhaar", "format": "dc+sd-jwt", "meta": {"vct_values": ["in.gov.uidai.aadhaar.1"]},
                                                  "claims": [{"path": ["ResidentName"]}]}]}));
    let e = edge.open_presentation(&v, LINK).await.unwrap_err().to_string();
    assert!(e.contains("no stored credential"), "{e}");
    assert!(edge.open_presentation(&v, "https://evil.example/").await.is_err());
    assert!(edge.answer_presentation(&v).await.unwrap_err().to_string().contains("no presentation request open"));
    assert!(v.posted.lock().unwrap().is_empty());
}
