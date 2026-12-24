//! A customer's sign-in as the shell holds it: the access token (five minutes) and the refresh token that renews it, in
//! memory only, so closing the app ends it here. The identity provider replaces the refresh token at every use and takes
//! each once (RFC 9700 §4.14.2), so one renewal runs at a time. Signing out ends the session there too.

use std::time::{Duration, SystemTime};

use tokio::sync::Mutex;

/// A token is renewed this long before it ends, so that it does not end on the way to the server.
const EARLY: Duration = Duration::from_secs(30);

struct Tokens {
    access: String,
    refresh: Option<String>,
    issued: SystemTime,
    lasts: Duration,
}

impl Tokens {
    fn from(answer: &serde_json::Value) -> Option<Self> {
        let text = |k: &str| answer.get(k).and_then(|t| t.as_str()).filter(|t| !t.is_empty()).map(str::to_string);
        Some(Tokens {
            access: text("access_token")?,
            refresh: text("refresh_token"),
            issued: SystemTime::now(),
            lasts: Duration::from_secs(answer.get("expires_in").and_then(|e| e.as_u64()).unwrap_or(0)),
        })
    }

    /// Still good for `spare` more. The wall clock counts while a phone sleeps; one set back makes the token old.
    fn good_for(&self, spare: Duration) -> bool {
        self.issued.elapsed().is_ok_and(|age| age + spare < self.lasts)
    }
}

/// One client's sign-in at one realm.
#[derive(Default)]
pub struct Session(Mutex<Option<Tokens>>);

fn form(fields: &[(&str, &str)]) -> String {
    let mut u = reqwest::Url::parse("http://form.invalid/").expect("static url");
    u.query_pairs_mut().extend_pairs(fields);
    u.query().unwrap_or_default().to_string()
}

async fn post(client: &reqwest::Client, idp: &reqwest::Url, path: &str, body: String) -> Result<(u16, serde_json::Value), String> {
    let url = idp.join(&format!("protocol/openid-connect/{path}")).map_err(|e| e.to_string())?;
    let r = client.post(url).header("content-type", "application/x-www-form-urlencoded").body(body).send().await.map_err(|e| e.to_string())?;
    let status = r.status().as_u16();
    Ok((status, serde_json::from_slice(&r.bytes().await.map_err(|e| e.to_string())?).unwrap_or_default()))
}

impl Session {
    /// Redeems a sign-in's code (`body`, signin.rs) and holds what comes back; the seconds the access token lasts.
    pub async fn start(&self, client: &reqwest::Client, idp: &reqwest::Url, body: String) -> Result<u64, String> {
        let (status, answer) = post(client, idp, "token", body).await?;
        let t = Tokens::from(&answer).ok_or_else(|| format!("sign-in refused (HTTP {status})"))?;
        let lasts = t.lasts.as_secs();
        *self.0.lock().await = Some(t);
        Ok(lasts)
    }

    /// The access token, renewed when it is about to end; none when nobody is signed in or the session has ended. An
    /// identity provider that does not answer leaves the session as it is: the next call tries again.
    pub async fn token(&self, client: &reqwest::Client, idp: &reqwest::Url, client_id: &str) -> Result<Option<String>, String> {
        let mut held = self.0.lock().await;
        let Some(t) = held.as_ref() else { return Ok(None) };
        if t.good_for(EARLY) {
            return Ok(Some(t.access.clone()));
        }
        let Some(refresh) = t.refresh.as_deref() else {
            let last = t.good_for(Duration::ZERO).then(|| t.access.clone());
            if last.is_none() {
                *held = None;
            }
            return Ok(last);
        };
        let answer = post(client, idp, "token", form(&[("grant_type", "refresh_token"), ("client_id", client_id), ("refresh_token", refresh)])).await;
        match answer {
            Ok((200, v)) => {
                let mut new = Tokens::from(&v).ok_or("the sign-in could not be renewed; try again")?;
                new.refresh = new.refresh.or_else(|| t.refresh.clone());
                let access = new.access.clone();
                *held = Some(new);
                Ok(Some(access))
            }
            // RFC 6749 §5.2: the refresh token is used, ended or revoked
            Ok((400 | 401, _)) => {
                *held = None;
                Ok(None)
            }
            _ if t.good_for(Duration::ZERO) => Ok(Some(t.access.clone())),
            _ => Err("the sign-in could not be renewed; try again".into()),
        }
    }

    pub async fn signed_in(&self) -> bool {
        self.0.lock().await.is_some()
    }

    /// Forgets the tokens, then ends the session at the identity provider (best effort: it ends by itself when unused).
    pub async fn end(&self, client: &reqwest::Client, idp: &reqwest::Url, client_id: &str) {
        let refresh = self.0.lock().await.take().and_then(|t| t.refresh);
        if let Some(r) = refresh {
            let _ = post(client, idp, "logout", form(&[("client_id", client_id), ("refresh_token", &r)])).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex as Std};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    /// A stand-in identity provider: answers each request with the next of `answers` and keeps what was sent.
    async fn idp(answers: Vec<(u16, &'static str)>) -> (reqwest::Url, Arc<Std<Vec<String>>>) {
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = reqwest::Url::parse(&format!("http://{}/realms/x/", l.local_addr().unwrap())).unwrap();
        let seen = Arc::new(Std::new(Vec::new()));
        let log = seen.clone();
        tokio::spawn(async move {
            for (status, body) in answers {
                let (mut s, _) = l.accept().await.unwrap();
                let mut got = String::new();
                let mut buf = [0u8; 4096];
                loop {
                    let n = s.read(&mut buf).await.unwrap();
                    got.push_str(&String::from_utf8_lossy(&buf[..n]));
                    let Some((head, sent)) = got.split_once("\r\n\r\n") else { continue };
                    let length: usize = head.lines().find_map(|h| h.to_ascii_lowercase().strip_prefix("content-length: ").and_then(|n| n.parse().ok())).unwrap_or(0);
                    if n == 0 || sent.len() >= length {
                        break;
                    }
                }
                let line = got.lines().next().unwrap_or_default().to_string();
                log.lock().unwrap().push(format!("{line} | {}", got.split_once("\r\n\r\n").map_or("", |x| x.1)));
                s.write_all(format!("HTTP/1.1 {status} X\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}", body.len()).as_bytes()).await.unwrap();
            }
        });
        (url, seen)
    }

    fn http() -> reqwest::Client {
        reqwest::Client::builder().no_proxy().build().unwrap()
    }

    #[tokio::test]
    async fn a_sign_in_lasts_past_its_first_token() {
        let (url, seen) = idp(vec![
            (200, r#"{"access_token":"a1","refresh_token":"r1","expires_in":20}"#), // shorter than EARLY: due at once
            (200, r#"{"access_token":"a2","refresh_token":"r2","expires_in":300}"#),
            (204, ""),
        ])
        .await;
        let (s, c) = (Session::default(), http());
        assert_eq!(s.token(&c, &url, "app").await.unwrap(), None, "nobody signed in");
        assert_eq!(s.start(&c, &url, "code=x".into()).await.unwrap(), 20);
        let (a, b) = tokio::join!(s.token(&c, &url, "app"), s.token(&c, &url, "app"));
        assert_eq!((a.unwrap().as_deref(), b.unwrap().as_deref()), (Some("a2"), Some("a2")), "two calls, one renewal");
        s.end(&c, &url, "app").await;
        assert!(!s.signed_in().await);
        let seen = seen.lock().unwrap().clone();
        assert_eq!(seen[1], "POST /realms/x/protocol/openid-connect/token HTTP/1.1 | grant_type=refresh_token&client_id=app&refresh_token=r1");
        assert_eq!(seen[2], "POST /realms/x/protocol/openid-connect/logout HTTP/1.1 | client_id=app&refresh_token=r2");
    }

    #[tokio::test]
    async fn an_ended_session_signs_out_and_a_silent_provider_does_not() {
        let start = (200, r#"{"access_token":"a1","refresh_token":"r1","expires_in":20}"#);
        let (url, _) = idp(vec![start, (503, ""), (400, r#"{"error":"invalid_grant"}"#)]).await;
        let (s, c) = (Session::default(), http());
        s.start(&c, &url, String::new()).await.unwrap();
        assert_eq!(s.token(&c, &url, "app").await.unwrap().as_deref(), Some("a1"), "still good for a few seconds");
        assert_eq!(s.token(&c, &url, "app").await.unwrap(), None);
        assert!(!s.signed_in().await);
    }

    #[tokio::test]
    async fn an_old_token_is_never_sent() {
        let (url, _) = idp(vec![(200, r#"{"access_token":"a1","refresh_token":"r1"}"#), (503, ""), (200, r#"{"access_token":"a1"}"#), (400, "{}")]).await;
        let (s, c) = (Session::default(), http());
        s.start(&c, &url, String::new()).await.unwrap();
        assert!(s.token(&c, &url, "app").await.is_err(), "ended, and not renewed: neither sent nor forgotten");
        assert!(s.signed_in().await);
        s.start(&c, &url, String::new()).await.unwrap();
        assert_eq!(s.token(&c, &url, "app").await.unwrap(), None, "no refresh token");
        assert!(s.start(&c, &url, String::new()).await.is_err());
    }
}
