//! The wallet's OpenID4VP consent flow on EdgeCore (ADR-039): a request is opened (parsed and matched, nothing sent),
//! then answered or declined exactly once. The full answer against the real verifier is in vc_wallet.rs.

use difme_edge_core::vc::oid4vci::{Http, Request, Response};
use difme_edge_core::{EdgeConfig, EdgeCore, Error};
use std::sync::Mutex;

/// Records what the wallet posts and answers like the verifier with a redirect.
struct Verifier(Mutex<Vec<(String, String)>>);

impl Http for Verifier {
    async fn send(&self, r: Request) -> Result<Response, Error> {
        self.0.lock().unwrap().push((r.url.clone(), r.body.map(|(_, b)| b).unwrap_or_default()));
        Ok(Response { status: 200, body: r#"{"redirect_uri":"https://bank.difme.local/kyc/presented#response_code=abcdefghijklmnop"}"#.into() })
    }
}

fn link(dcql: &str) -> String {
    let enc = |s: &str| s.bytes().map(|b| if b.is_ascii_alphanumeric() { (b as char).to_string() } else { format!("%{b:02X}") }).collect::<String>();
    format!(
        "openid4vp://?client_id={}&response_type=vp_token&response_mode=direct_post&response_uri={}&nonce=n0nce-n0nce-n0nce&state=st4te-st4te&dcql_query={}",
        enc("redirect_uri:https://vc.difme.local/oid4vp/response/1"),
        enc("https://vc.difme.local/oid4vp/response/1"),
        enc(dcql)
    )
}

#[tokio::test]
async fn a_request_the_store_cannot_answer_fails_before_anything_is_sent() {
    let mut edge = EdgeCore::open(EdgeConfig::default()).unwrap();
    let aadhaar = r#"{"credentials":[{"id":"aadhaar","format":"dc+sd-jwt","meta":{"vct_values":["in.gov.uidai.aadhaar.1"]},"claims":[{"path":["ResidentName"]}]}]}"#;
    let e = edge.open_presentation(&link(aadhaar)).unwrap_err().to_string();
    assert!(e.contains("no stored credential"), "{e}");
    assert!(edge.open_presentation("https://evil.example/").is_err());
    let v = Verifier(Mutex::new(vec![]));
    assert!(edge.answer_presentation(&v).await.unwrap_err().to_string().contains("no presentation request open"));
    assert!(v.0.lock().unwrap().is_empty());
}
