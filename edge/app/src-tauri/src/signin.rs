//! Bank sign-in with the authorization code flow and PKCE (RFC 7636, S256) in the system browser, the way RFC 8252
//! asks of native apps: the app never sees the password, and the identity provider's page is the browser's, not ours.
//!
//! Desktop: a loopback redirect (RFC 8252 §7.3), `http://127.0.0.1:{port}/callback` on a port the OS picks; Keycloak
//! accepts any port for the registered `http://127.0.0.1/*`. One request is read from the listener, then it closes.
//! Mobile: a private-use URI scheme redirect (RFC 8252 §7.1), the app id reversed: the OS hands the link to
//! this app only (its scheme, tauri.conf.json and tauri.offermate.conf.json), and the deep-link plugin passes it here.
//! The `state` must come back unchanged (CSRF), and the code is exchanged with the verifier only this process holds.
//!
//! Everything here is pure except `random`, so the URL, callback parsing and token form are tested without a browser.

use base64::Engine;
use sha2::{Digest, Sha256};

/// The bank app's public client in the realm.
pub const BANK_CLIENT: &str = "difme-bank-app";
/// The bank app's redirect on mobile, registered for the client in the realm (difme-realm.json).
pub const BANK_REDIRECT: &str = "dev.difme.edge:/oauth/callback";
/// OfferMate's public client in its own realm (same rules: S256 required, password grant off).
pub const OFFERMATE_CLIENT: &str = "offermate";
/// OfferMate's redirect on mobile, registered for the client in the realm (offermate-realm.json).
pub const OFFERMATE_REDIRECT: &str = "com.kaveq.offermate:/oauth/callback";

/// Whether a link the OS handed over is a sign-in redirect (of the bank app or OfferMate): exactly it, then its query.
pub fn is_redirect(link: &str) -> bool {
    link.split_once('?').is_some_and(|(base, _)| base == BANK_REDIRECT || base == OFFERMATE_REDIRECT)
}

/// What one sign-in attempt must remember until the callback: never leaves the shell.
pub struct Pending {
    client: &'static str,
    verifier: String,
    state: String,
    pub redirect: String,
}

fn b64(bytes: &[u8]) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
}

/// 32 random bytes as base64url: 43 characters, the RFC 7636 §4.1 minimum length and entropy.
fn random() -> Result<String, String> {
    let mut b = [0u8; 32];
    getrandom::fill(&mut b).map_err(|e| e.to_string())?;
    Ok(b64(&b))
}

/// The S256 challenge of a verifier (RFC 7636 §4.2).
pub fn challenge(verifier: &str) -> String {
    b64(&Sha256::digest(verifier.as_bytes()))
}

impl Pending {
    pub fn new(client: &'static str, redirect: String) -> Result<Self, String> {
        Ok(Pending { client, verifier: random()?, state: random()?, redirect })
    }

    #[cfg(test)]
    pub(crate) fn fixed(verifier: &str, state: &str, redirect: &str) -> Self {
        Pending { client: BANK_CLIENT, verifier: verifier.into(), state: state.into(), redirect: redirect.into() }
    }

    /// The authorization request to open in the browser (`idp` is the realm URL, ending in '/').
    pub fn authorize_url(&self, idp: &reqwest::Url) -> Result<reqwest::Url, String> {
        let mut u = idp.join("protocol/openid-connect/auth").map_err(|e| e.to_string())?;
        u.query_pairs_mut()
            .append_pair("client_id", self.client)
            .append_pair("response_type", "code")
            .append_pair("scope", "openid")
            .append_pair("redirect_uri", &self.redirect)
            .append_pair("state", &self.state)
            .append_pair("code_challenge", &challenge(&self.verifier))
            .append_pair("code_challenge_method", "S256");
        Ok(u)
    }

    /// The code from the redirect's request target (`/callback?code=…&state=…`), if the state matches.
    pub fn code_from(&self, target: &str) -> Result<String, String> {
        let (path, query) = target.split_once('?').unwrap_or((target, ""));
        if path != "/callback" {
            return Err("not the sign-in callback".into());
        }
        self.code_from_query(query)
    }

    /// The code from a link the OS handed to the app (mobile): exactly this attempt's redirect, then its query.
    #[cfg_attr(desktop, allow(dead_code))]
    pub fn code_from_link(&self, link: &str) -> Result<String, String> {
        match link.split_once('?') {
            Some((base, query)) if base == self.redirect => self.code_from_query(query),
            _ => Err("not the sign-in callback".into()),
        }
    }

    fn code_from_query(&self, query: &str) -> Result<String, String> {
        if query.contains('#') {
            return Err("not the sign-in callback".into());
        }
        let u = reqwest::Url::parse(&format!("http://callback.invalid/?{query}")).map_err(|e| e.to_string())?;
        let mut code = None;
        let mut state = None;
        let mut error = None;
        for (k, v) in u.query_pairs() {
            let slot = match k.as_ref() {
                "code" => &mut code,
                "state" => &mut state,
                "error" => &mut error,
                _ => continue,
            };
            if slot.is_some() {
                return Err("repeated parameter in the callback".into());
            }
            *slot = Some(v.into_owned());
        }
        // RFC 6749 §10.12: the state ties the answer to this attempt; compared before anything else is believed
        let ok_state = state.as_deref().map(|s| s.len() == self.state.len() && s.bytes().zip(self.state.bytes()).fold(0u8, |a, (x, y)| a | (x ^ y)) == 0);
        if ok_state != Some(true) {
            return Err("the sign-in answer was not for this attempt".into());
        }
        if let Some(e) = error {
            return Err(if e == "access_denied" { "sign-in cancelled".into() } else { format!("sign-in refused ({e})") });
        }
        match code {
            Some(c) if !c.is_empty() && c.len() <= 2048 => Ok(c),
            _ => Err("no authorization code in the callback".into()),
        }
    }

    /// The token request body (application/x-www-form-urlencoded) that redeems the code with the verifier.
    pub fn token_form(&self, code: &str) -> String {
        let mut u = reqwest::Url::parse("http://form.invalid/").expect("static url");
        u.query_pairs_mut()
            .append_pair("grant_type", "authorization_code")
            .append_pair("client_id", self.client)
            .append_pair("code", code)
            .append_pair("redirect_uri", &self.redirect)
            .append_pair("code_verifier", &self.verifier);
        u.query().unwrap_or_default().to_string()
    }
}

/// The request target of an HTTP/1.1 request line (`GET /callback?… HTTP/1.1`); only GET is accepted.
pub fn request_target(head: &str) -> Option<&str> {
    let line = head.lines().next()?;
    let mut parts = line.split(' ');
    match (parts.next(), parts.next(), parts.next()) {
        (Some("GET"), Some(t), Some(v)) if v.starts_with("HTTP/1.") => Some(t),
        _ => None,
    }
}

/// What the browser shows after the redirect (no script, nothing from the request echoed back).
pub fn browser_reply(ok: bool) -> String {
    let body = if ok {
        "<!doctype html><meta charset=utf-8><title>DIFME Bank</title><p>Signed in. You can close this tab and return to the app.</p>"
    } else {
        "<!doctype html><meta charset=utf-8><title>DIFME Bank</title><p>Sign-in did not complete. Return to the app and try again.</p>"
    };
    format!("HTTP/1.1 200 OK\r\ncontent-type: text/html; charset=utf-8\r\ncache-control: no-store\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}", body.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn s256_matches_the_rfc_7636_example() {
        // RFC 7636 Appendix B
        assert_eq!(challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"), "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
    }

    #[test]
    fn fresh_attempts_are_unpredictable_and_long_enough() {
        let a = Pending::new(BANK_CLIENT, "http://127.0.0.1:1/callback".into()).unwrap();
        let b = Pending::new(BANK_CLIENT, "http://127.0.0.1:1/callback".into()).unwrap();
        assert_eq!(a.verifier.len(), 43);
        assert_ne!(a.verifier, b.verifier);
        assert_ne!(a.state, b.state);
    }

    #[test]
    fn authorize_url_carries_the_challenge_not_the_verifier() {
        let p = Pending::fixed("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", "st4te", "http://127.0.0.1:5000/callback");
        let u = p.authorize_url(&reqwest::Url::parse("https://id.difme.local/realms/difme/").unwrap()).unwrap();
        assert_eq!(u.path(), "/realms/difme/protocol/openid-connect/auth");
        let q: std::collections::HashMap<_, _> = u.query_pairs().into_owned().collect();
        assert_eq!(q["code_challenge"], "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
        assert_eq!(q["code_challenge_method"], "S256");
        assert_eq!(q["redirect_uri"], "http://127.0.0.1:5000/callback");
        assert_eq!(q["state"], "st4te");
        assert!(!u.as_str().contains("dBjftJeZ4"));
    }

    #[test]
    fn callback_needs_this_attempts_state() {
        let p = Pending::fixed("v", "st4te", "http://127.0.0.1:5000/callback");
        assert_eq!(p.code_from("/callback?state=st4te&code=abc").unwrap(), "abc");
        assert!(p.code_from("/callback?state=other&code=abc").is_err());
        assert!(p.code_from("/callback?code=abc").is_err());
        assert!(p.code_from("/callback?state=st4te&state=st4te&code=abc").is_err());
        assert!(p.code_from("/elsewhere?state=st4te&code=abc").is_err());
        assert_eq!(p.code_from("/callback?state=st4te&error=access_denied").unwrap_err(), "sign-in cancelled");
        // an error answer for another attempt is not believed either
        assert_eq!(p.code_from("/callback?state=x&error=access_denied").unwrap_err(), "the sign-in answer was not for this attempt");
    }

    #[test]
    fn mobile_link_must_be_this_attempts_redirect() {
        let p = Pending::fixed("v", "st4te", OFFERMATE_REDIRECT);
        assert_eq!(p.code_from_link("com.kaveq.offermate:/oauth/callback?state=st4te&code=abc").unwrap(), "abc");
        assert!(p.code_from_link("com.kaveq.offermate:/oauth/callback?state=other&code=abc").is_err());
        assert!(p.code_from_link("com.kaveq.offermate:/oauth/other?state=st4te&code=abc").is_err());
        assert!(p.code_from_link("com.evil.app:/oauth/callback?state=st4te&code=abc").is_err());
        assert!(p.code_from_link("com.kaveq.offermate:/oauth/callback?state=st4te&code=abc#x").is_err());
        assert!(p.code_from_link("com.kaveq.offermate:/oauth/callback").is_err());
    }

    #[test]
    fn only_a_redirect_of_ours_is_taken_as_a_sign_in() {
        assert!(is_redirect("dev.difme.edge:/oauth/callback?state=s&code=c"));
        assert!(is_redirect("com.kaveq.offermate:/oauth/callback?state=s&code=c"));
        for other in ["dev.difme.edge:/oauth/callback", "dev.difme.edge:/oauth/callback2?code=c", "dev.difme.bank:/permissions/approve?client_id=a"] {
            assert!(!is_redirect(other), "{other}");
        }
        // the schemes the OS routes to the app, and the realm's client, name the same redirects
        for (redirect, conf, realm) in [
            (BANK_REDIRECT, include_str!("../tauri.conf.json"), include_str!("../../../../deploy/platform/security/keycloak/difme-realm.json")),
            (OFFERMATE_REDIRECT, include_str!("../tauri.offermate.conf.json"), include_str!("../../../../deploy/platform/security/keycloak/offermate-realm.json")),
        ] {
            let conf: serde_json::Value = serde_json::from_str(conf).unwrap();
            let schemes = conf["plugins"]["deep-link"]["mobile"][0]["scheme"].as_array().unwrap();
            assert!(schemes.iter().any(|s| s == redirect.split(':').next().unwrap()));
            assert!(realm.contains(&format!("\"{redirect}\"")));
        }
    }

    #[test]
    fn token_form_redeems_with_the_verifier() {
        let p = Pending::fixed("my-verifier", "s", "http://127.0.0.1:5000/callback");
        let f = p.token_form("the code");
        assert!(f.contains("grant_type=authorization_code"));
        assert!(f.contains("code=the+code"));
        assert!(f.contains("code_verifier=my-verifier"));
        assert!(f.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A5000%2Fcallback"));
    }

    #[test]
    fn only_a_get_request_line_is_read() {
        assert_eq!(request_target("GET /callback?a=b HTTP/1.1\r\nHost: x\r\n"), Some("/callback?a=b"));
        assert_eq!(request_target("POST /callback HTTP/1.1\r\n"), None);
        assert_eq!(request_target("garbage"), None);
    }
}
