//! Tauri commands over the wallet core (edge/core). The UI (edge/app/src/api.ts) calls them by name; errors reach it
//! as their message. The core's state lives in the app's data directory (automerge document, sealed key store).
//!
//! The DiscountAI role apps ShopBot (buyer) and Buying Partner (investor) are embedded (ADR-020): `open_app` opens one
//! in its own window from the bundled files (dist/shopbot, dist/investor; scripts/embed-pwas.sh), and those windows may
//! call only `exchange_call` (capabilities/role-apps.json), which forwards exchange API requests to the gateway named
//! by DIFME_GATEWAY. The webviews' CSP stays IPC-only, so no page reaches the network itself.
//!
//! The bank app (ADR-039) signs in with `bank_sign_in` (PKCE in the system browser, signin.rs) and calls the bank's
//! APIs through `bank_call` (an allow-list: the accounts facade, mandates,
//! OVSE, OpenID4VCI, tasks) and holds credentials through the wallet commands: the core makes the holder keys in the
//! TEE, seals the store, takes OpenID4VCI offers and builds presentations; the human's confirmations (register,
//! revoke, esign) are signed there too, never in the page.

use difme_edge_core::vc::oid4vci::{self, Http};
use difme_edge_core::{AttestationStatus, EdgeConfig, EdgeCore, Holder, Received, WalletStatus, wallet::PaymentRecord};
use serde::Serialize;
use std::time::Duration;
use tauri::{Manager, State, WebviewUrl, WebviewWindowBuilder};
use tokio::sync::Mutex;
use session::Session;

mod background;
mod page;
mod push;
mod session;
mod signin;
mod voice;

struct Core(Mutex<EdgeCore>);

/// The exchange gateway (https, or http on loopback for development) and the client that reaches it.
struct Gateway(Option<(reqwest::Url, reqwest::Client)>);

#[derive(Serialize)]
struct Reply {
    status: u16,
    body: String,
}

/// The role apps the wallet embeds: window label = bundle directory under dist/, and its title.
const ROLE_APPS: [(&str, &str); 2] = [("shopbot", "ShopBot AI"), ("investor", "Buying Partner")];

/// The gateway base URL, refused unless it is https or plain http to a loopback address.
fn gateway_url(raw: &str) -> Result<reqwest::Url, String> {
    let u = reqwest::Url::parse(raw.trim()).map_err(|e| format!("DIFME_GATEWAY: {e}"))?;
    let loopback = matches!(u.host_str(), Some("localhost" | "127.0.0.1" | "[::1]"));
    match u.scheme() {
        "https" => Ok(u),
        "http" if loopback => Ok(u),
        _ => Err("DIFME_GATEWAY must be https (http only to localhost)".into()),
    }
}

/// An exchange API path the role apps may call: under /v1/exchange/, no traversal, no other host.
fn exchange_path(path: &str) -> Result<&str, String> {
    let ok = path.starts_with("/v1/exchange/")
        && !path.contains("..")
        && !path.contains("//")
        && !path.contains('#')
        && path.bytes().all(|b| b.is_ascii_graphic());
    if ok { Ok(path) } else { Err(format!("not an exchange API path: {path}")) }
}

#[tauri::command]
async fn exchange_call(gw: State<'_, Gateway>, method: String, path: String, body: Option<String>) -> Result<Reply, String> {
    let (base, client) = gw.0.as_ref().ok_or("no exchange gateway configured (DIFME_GATEWAY)")?;
    forward(base, client, &method, &path, body).await
}

/// One exchange API request to the gateway; the reply's status and body go back to the page unchanged.
async fn forward(base: &reqwest::Url, client: &reqwest::Client, method: &str, path: &str, body: Option<String>) -> Result<Reply, String> {
    if method == "DELETE" {
        return Err("method DELETE not allowed".into());
    }
    send(base, client, method, exchange_path(path)?, body, None).await
}

/// The bank APIs the wallet window may reach through the gateway (ADR-039).
const BANK_PREFIXES: [&str; 12] = [
    "/bank/v1/", "/v1/mandates/", "/v1/ovse/", "/v1/tasks/", "/oid4vci/", "/.well-known/", "/status/", "/uidai-sandbox/",
    "/mf/v1/", "/rta/v1/", "/of/v1/customer/", "/aa/v1/customer/",
];

/// No traversal, no fragment, printable ASCII only.
fn clean_path(path: &str) -> bool {
    !path.contains("..") && !path.contains("//") && !path.contains('#') && path.bytes().all(|b| b.is_ascii_graphic())
}

/// A bank API path: one of the prefixes above (or exactly /v1/tasks), no traversal, no other host.
fn bank_path(path: &str) -> Result<&str, String> {
    let clean = clean_path(path);
    let allowed = path == "/v1/tasks" || BANK_PREFIXES.iter().any(|p| path.starts_with(p));
    if clean && allowed { Ok(path) } else { Err(format!("not a bank API path: {path}")) }
}

/// The customer's bank session: the tokens from Keycloak (client difme-bank-app), held here and never given to
/// the page. bank_call sends the access token to the gateway; the edge checks it and passes the customer's identity on.
struct BankSession(Session);

/// The bank's identity provider realm (DIFME_IDP, default https://id.difme.local/realms/difme): https, or http to loopback.
fn idp_url() -> Result<reqwest::Url, String> {
    idp_url_from("DIFME_IDP", Some(setting("DIFME_IDP", option_env!("DIFME_IDP"), "https://id.difme.local/realms/difme/")), "")
}

/// A realm URL (ending in '/') from setting `name`, or `default`.
fn idp_url_from(name: &str, raw: Option<String>, default: &str) -> Result<reqwest::Url, String> {
    let raw = raw.unwrap_or_else(|| default.into());
    let raw = if raw.ends_with('/') { raw } else { raw + "/" };
    gateway_url(&raw).map_err(|_| format!("{name} must be https (http only to localhost)"))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SignedIn {
    signed_in: bool,
    expires_in: u64,
}

/// The system browser opens the identity provider's page; the app never sees the password (RFC 8252).
/// Opens `url` in the system browser (desktop: the default browser; Android: an intent the browser answers). Only the
/// shell calls this, with URLs it built or checked; no page can (the opener plugin's commands are in no capability).
fn open_browser(app: &tauri::AppHandle, url: &str) -> Result<(), String> {
    use tauri_plugin_opener::OpenerExt;
    app.opener().open_url(url, None::<&str>).map_err(|e| format!("could not open the browser: {e}"))
}

/// How long the app waits for the browser to come back before the attempt is dropped.
const SIGN_IN_WAIT: Duration = Duration::from_secs(300);

/// Reads one request from the loopback listener and answers it; requests that are not the callback (a favicon, a
/// probe) are answered and skipped. Returns the authorization code or why there is none.
async fn await_callback(listener: tokio::net::TcpListener, pending: &signin::Pending) -> Result<String, String> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    loop {
        let (mut sock, peer) = listener.accept().await.map_err(err)?;
        if !peer.ip().is_loopback() {
            continue;
        }
        let mut buf = vec![0u8; 8192];
        let mut n = 0;
        while n < buf.len() && !buf[..n].windows(4).any(|w| w == b"\r\n\r\n") {
            match tokio::time::timeout(Duration::from_secs(10), sock.read(&mut buf[n..])).await {
                Ok(Ok(0)) | Err(_) => break,
                Ok(Ok(k)) => n += k,
                Ok(Err(_)) => break,
            }
        }
        let head = String::from_utf8_lossy(&buf[..n]);
        let Some(target) = signin::request_target(&head) else {
            let _ = sock.write_all(b"HTTP/1.1 400 Bad Request\r\ncontent-length: 0\r\nconnection: close\r\n\r\n").await;
            continue;
        };
        if !target.starts_with("/callback") {
            let _ = sock.write_all(b"HTTP/1.1 404 Not Found\r\ncontent-length: 0\r\nconnection: close\r\n\r\n").await;
            continue;
        }
        let got = pending.code_from(target);
        let _ = sock.write_all(signin::browser_reply(got.is_ok()).as_bytes()).await;
        let _ = sock.shutdown().await;
        return got;
    }
}

/// Signs the customer in: authorization code + PKCE (S256) in the system browser, redirect to a loopback port this
/// process listens on for one answer (RFC 8252 §7.3), or on a phone to the app's own scheme. Keycloak's public client difme-bank-app requires S256 and has
/// the password grant off. The token stays here; the page only learns that it is signed in.
#[tauri::command]
async fn bank_sign_in(app: tauri::AppHandle, gw: State<'_, Gateway>, session: State<'_, BankSession>) -> Result<SignedIn, String> {
    let (_, client) = gw.0.as_ref().ok_or("no gateway configured (DIFME_GATEWAY)")?;
    sign_in(&app, client, &idp_url()?, &session.0, signin::BANK_CLIENT, Some(signin::BANK_REDIRECT)).await
}

/// The sign-in waiting for its redirect link on mobile (the deep-link handler completes it).
#[derive(Default)]
struct SignInLink(std::sync::Mutex<Option<tokio::sync::oneshot::Sender<String>>>);

/// One PKCE sign-in for `client_id` at realm `idp`; the tokens go into `session` and nowhere else. Desktop: a
/// loopback redirect. Mobile: `app_redirect`, the app's own scheme, which the OS hands back to this app only; a client
/// without one cannot sign in on mobile.
async fn sign_in(app: &tauri::AppHandle, client: &reqwest::Client, idp: &reqwest::Url, session: &Session, client_id: &'static str,
                 app_redirect: Option<&'static str>) -> Result<SignedIn, String> {
    #[cfg(desktop)]
    let (pending, code) = {
        let _ = app_redirect;
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0)).await.map_err(err)?;
        let port = listener.local_addr().map_err(err)?.port();
        let pending = signin::Pending::new(client_id, format!("http://127.0.0.1:{port}/callback"))?;
        open_browser(app, pending.authorize_url(idp)?.as_str())?;
        let code = tokio::time::timeout(SIGN_IN_WAIT, await_callback(listener, &pending))
            .await
            .map_err(|_| "sign-in timed out".to_string())??;
        (pending, code)
    };
    #[cfg(mobile)]
    let (pending, code) = {
        let redirect = app_redirect.ok_or("this sign-in is not available on mobile")?;
        let pending = signin::Pending::new(client_id, redirect.into())?;
        let (tx, rx) = tokio::sync::oneshot::channel();
        // a newer attempt replaces an older one: its sender is dropped, so the older attempt ends at once
        *app.state::<SignInLink>().0.lock().map_err(err)? = Some(tx);
        open_browser(app, pending.authorize_url(idp)?.as_str())?;
        let link = tokio::time::timeout(SIGN_IN_WAIT, rx)
            .await
            .map_err(|_| "sign-in timed out".to_string())?
            .map_err(|_| "sign-in replaced by a newer attempt".to_string())?;
        let code = pending.code_from_link(&link)?;
        (pending, code)
    };
    Ok(SignedIn { signed_in: true, expires_in: session.start(client, idp, pending.token_form(&code)).await? })
}

#[tauri::command]
async fn bank_logout(app: tauri::AppHandle, gw: State<'_, Gateway>, session: State<'_, BankSession>) -> Result<(), String> {
    let _ = hear_cards(app.clone(), app.state(), vec![]); // whoever signs in next has other cards
    if let Some((_, client)) = gw.0.as_ref() {
        session.0.end(client, &idp_url()?, signin::BANK_CLIENT).await;
    }
    Ok(())
}

#[tauri::command]
async fn bank_call(gw: State<'_, Gateway>, session: State<'_, BankSession>, method: String, path: String, body: Option<String>, idempotency_key: Option<String>) -> Result<Reply, String> {
    let (base, client) = gw.0.as_ref().ok_or("no gateway configured (DIFME_GATEWAY)")?;
    let token = session.0.token(client, &idp_url()?, signin::BANK_CLIENT).await?;
    send_as(base, client, &method, bank_path(&path)?, body, idempotency_key.as_deref(), token.as_deref()).await
}

/// OfferMate (tauri.offermate.conf.json, window "offermate", ADR-042): its own realm, client and session, and only its
/// own API (offermate-svc behind offermate-api.difme.local). The token never reaches the page.
///
/// Each setting is read from the environment at start, else from the value given to the build (an Android app has no
/// environment: the APK workflow passes them to `cargo` as build-time variables), else the default:
///   DIFME_OFFERMATE_API      https://offermate-api.difme.local
///   DIFME_OFFERMATE_IDP      https://id.difme.local/realms/offermate
///   DIFME_CONSENT_ORIGIN     https://agent-psp.difme.local
///   DIFME_OPENFINANCE_ORIGIN https://openfinance.difme.local
///   DIFME_OFFERMATE_CA_PEM   trust only this CA (PEM; public), e.g. a development cluster's own CA
struct OfferMate {
    api: reqwest::Url,
    idp: reqwest::Url,
    consent: reqwest::Url,
    bank: reqwest::Url,
    client: reqwest::Client,
    session: Session,
}

/// OfferMate's configuration, or why it is unusable (the other windows work either way).
struct OfferMateState(Result<OfferMate, String>);

impl OfferMateState {
    fn get(&self) -> Result<&OfferMate, String> {
        self.0.as_ref().map_err(Clone::clone)
    }
}

/// The environment's value, else the build's, else `default` (an empty value counts as unset).
fn setting(name: &str, built: Option<&'static str>, default: &str) -> String {
    fn set(v: &str) -> bool {
        !v.trim().is_empty()
    }
    std::env::var(name).ok().filter(|v| set(v)).or_else(|| built.filter(|v| set(v)).map(str::to_string)).unwrap_or_else(|| default.to_string())
}

/// An HTTP client: trusts only the certificates (PEM) of setting `name` when it has any. Without them, desktop uses the
/// platform's verifier; Android needs them, because the platform verifier there must be wired to the app's Java side,
/// which this app does not do.
fn http_client(name: &str, ca_pem: &str) -> Result<reqwest::ClientBuilder, String> {
    let builder = reqwest::Client::builder();
    if ca_pem.trim().is_empty() {
        if cfg!(target_os = "android") {
            return Err(format!("no trust anchor: build the app with {name}"));
        }
        return Ok(builder);
    }
    let roots = reqwest::Certificate::from_pem_bundle(ca_pem.as_bytes()).map_err(|e| format!("{name}: {e}"))?;
    if roots.is_empty() {
        return Err(format!("{name} holds no certificate"));
    }
    Ok(builder.tls_certs_only(roots))
}

/// OfferMate's own client.
fn offermate_client(ca_pem: &str) -> Result<reqwest::Client, String> {
    http_client("DIFME_OFFERMATE_CA_PEM", ca_pem)?.timeout(Duration::from_secs(8)).build().map_err(err)
}

/// The client for the bank's hosts (gateway, sign-in, push): DIFME_CA_PEM, e.g. a development cluster's own CA.
fn bank_client() -> Result<reqwest::ClientBuilder, String> {
    http_client("DIFME_CA_PEM", &setting("DIFME_CA_PEM", option_env!("DIFME_CA_PEM"), ""))
}

/// The bank's push server (DIFME_PUSH): https, or http on loopback for development; none set, nothing listens.
fn push_server() -> Result<Option<reqwest::Url>, String> {
    Some(setting("DIFME_PUSH", option_env!("DIFME_PUSH"), "")).filter(|p| !p.is_empty()).map(|p| gateway_url(&p)).transpose()
}

/// The core over the app's own folder, with the bank's hub when the app has one.
fn core_config(dir: std::path::PathBuf) -> Result<EdgeConfig, String> {
    let hub = difme_edge_core::sync::HubEndpoint::from_settings(
        &setting("DIFME_HUB_ADDR", option_env!("DIFME_HUB_ADDR"), ""),
        &setting("DIFME_HUB_CERT", option_env!("DIFME_HUB_CERT"), ""),
    )
    .map_err(err)?;
    Ok(EdgeConfig { data_dir: Some(dir), hub, ..EdgeConfig::default() })
}

impl OfferMate {
    fn from_settings() -> Result<Self, String> {
        let api = gateway_url(&setting("DIFME_OFFERMATE_API", option_env!("DIFME_OFFERMATE_API"), "https://offermate-api.difme.local"))
            .map_err(|_| "DIFME_OFFERMATE_API must be https (http only to localhost)".to_string())?;
        let idp = idp_url_from("DIFME_OFFERMATE_IDP", Some(setting("DIFME_OFFERMATE_IDP", option_env!("DIFME_OFFERMATE_IDP"), "https://id.difme.local/realms/offermate/")), "")?;
        let consent = page_origin("DIFME_CONSENT_ORIGIN", &setting("DIFME_CONSENT_ORIGIN", option_env!("DIFME_CONSENT_ORIGIN"), "https://agent-psp.difme.local"))?;
        let bank = page_origin("DIFME_OPENFINANCE_ORIGIN", &setting("DIFME_OPENFINANCE_ORIGIN", option_env!("DIFME_OPENFINANCE_ORIGIN"), "https://openfinance.difme.local"))?;
        let client = offermate_client(&setting("DIFME_OFFERMATE_CA_PEM", option_env!("DIFME_OFFERMATE_CA_PEM"), ""))?;
        Ok(OfferMate { api, idp, consent, bank, client, session: Session::default() })
    }
}

/// The OfferMate API the offermate window may reach: offermate-svc only (it talks to the exchange itself).
fn offermate_path(path: &str) -> Result<&str, String> {
    if clean_path(path) && path.starts_with("/v1/offermate/") { Ok(path) } else { Err(format!("not an OfferMate API path: {path}")) }
}

/// The two public origins with pages the shopper approves on. The agent PSP's: the edge publishes only its /consent/ pages
/// there (HTTPRoute agent-psp-consent); its own origin, not the app's API host, because the PSP serves every agent and
/// wallet; the passkey's relying party is difme.local, so any difme.local origin can use it. And the open-finance gateway's,
/// whose authorization page hands over to the bank's own app (ADR-040, ADR-043).
fn page_origin(name: &str, raw: &str) -> Result<reqwest::Url, String> {
    let u = reqwest::Url::parse(raw.trim()).map_err(|e| format!("{name}: {e}"))?;
    if u.scheme() == "https" { Ok(u) } else { Err(format!("{name} must be https")) }
}

/// The only pages the OfferMate window may open in the system browser: the agent PSP's consent pages (card entry and
/// passkey happen there, never in the app), on the PSP's https origin, and the gateway's one authorization page.
fn approval_url(consent: &reqwest::Url, bank: &reqwest::Url, url: &str) -> Result<reqwest::Url, String> {
    let u = reqwest::Url::parse(url).map_err(|_| "not a link".to_string())?;
    let on = |base: &reqwest::Url| u.scheme() == "https" && u.origin() == base.origin() && u.username().is_empty() && u.password().is_none();
    let ok = (on(consent) && clean_path(u.path()) && u.path().starts_with("/consent/")) || (on(bank) && u.path() == "/of/oauth/authorize");
    if ok { Ok(u) } else { Err("not an approval page of this platform".into()) }
}

#[tauri::command]
async fn offermate_open(app: tauri::AppHandle, om: State<'_, OfferMateState>, url: String) -> Result<(), String> {
    let om = om.get()?;
    open_browser(&app, approval_url(&om.consent, &om.bank, &url)?.as_str())
}

#[tauri::command]
async fn offermate_sign_in(app: tauri::AppHandle, om: State<'_, OfferMateState>) -> Result<SignedIn, String> {
    let om = om.get()?;
    sign_in(&app, &om.client, &om.idp, &om.session, signin::OFFERMATE_CLIENT, Some(signin::OFFERMATE_REDIRECT)).await
}

#[tauri::command]
async fn offermate_logout(om: State<'_, OfferMateState>) -> Result<(), String> {
    let om = om.get()?;
    om.session.end(&om.client, &om.idp, signin::OFFERMATE_CLIENT).await;
    Ok(())
}

/// Whether this app holds an OfferMate session (the page never learns the token itself).
#[tauri::command]
async fn offermate_session(om: State<'_, OfferMateState>) -> Result<bool, String> {
    Ok(om.get()?.session.signed_in().await)
}

/// One OfferMate API request; every write carries an idempotency key (a UUID), so a retried tap cannot pay twice.
#[tauri::command]
async fn offermate_call(om: State<'_, OfferMateState>, method: String, path: String, body: Option<String>, idempotency_key: Option<String>) -> Result<Reply, String> {
    let om = om.get()?;
    if method != "GET" && idempotency_key.is_none() {
        return Err("Idempotency-Key: required on writes".into());
    }
    let token = om.session.token(&om.client, &om.idp, signin::OFFERMATE_CLIENT).await?.ok_or("not signed in")?;
    send_as(&om.api, &om.client, &method, offermate_path(&path)?, body, idempotency_key.as_deref(), Some(&token)).await
}

async fn send(base: &reqwest::Url, client: &reqwest::Client, method: &str, path: &str, body: Option<String>, idem: Option<&str>) -> Result<Reply, String> {
    send_as(base, client, method, path, body, idem, None).await
}

async fn send_as(base: &reqwest::Url, client: &reqwest::Client, method: &str, path: &str, body: Option<String>, idem: Option<&str>, bearer: Option<&str>) -> Result<Reply, String> {
    let url = base.join(path).map_err(err)?;
    let req = match method {
        "GET" => client.get(url),
        "POST" => client.post(url),
        "PUT" => client.put(url),
        "DELETE" => client.delete(url),
        m => return Err(format!("method {m} not allowed")),
    };
    let mut req = req.header("accept", "application/json");
    if let Some(t) = bearer {
        req = req.bearer_auth(t);
    }
    if let Some(k) = idem {
        if !k.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') || k.len() > 64 {
            return Err("Idempotency-Key: a UUID is expected".into());
        }
        req = req.header("idempotency-key", k);
    }
    let req = match body {
        Some(b) => req.header("content-type", "application/json").body(b),
        None => req,
    };
    let r = req.send().await.map_err(err)?;
    let status = r.status().as_u16();
    Ok(Reply { status, body: r.text().await.map_err(err)? })
}

/// Where the bank's verifier serves its signed OpenID4VP requests and takes the answers (ADR-039); reached only by the
/// wallet core, never by the page.
const OID4VP: [&str; 2] = ["/oid4vp/request/", "/oid4vp/response/"];

/// The wallet core's OpenID4VCI / OpenID4VP transport: only the issuer's own host (DIFME_VC_ISSUER, default
/// https://vc.difme.local, served by the edge gateway) under the same allow-list as `bank_call`, plus the verifier's
/// requests and answers there; any other host is refused.
struct GatewayHttp {
    base: reqwest::Url,
    client: reqwest::Client,
    issuer: String,
}

impl GatewayHttp {
    fn path<'a>(&self, url: &'a str) -> Result<&'a str, difme_edge_core::Error> {
        let rest = url.strip_prefix(self.issuer.as_str()).filter(|r| r.starts_with('/'));
        // the bank's verifier serves its request_uri and takes the answer at its response_uri, on the same host
        let verifier = |p: &&str| OID4VP.iter().any(|o| p.starts_with(o)) && clean_path(p);
        rest.and_then(|p| bank_path(p).ok().or(Some(p).filter(verifier))).ok_or_else(|| difme_edge_core::Error::Vc(format!("the wallet reaches only the bank's issuer, not {url}")))
    }
}

impl Http for GatewayHttp {
    async fn send(&self, r: oid4vci::Request) -> Result<oid4vci::Response, difme_edge_core::Error> {
        let e = |x: reqwest::Error| difme_edge_core::Error::Vc(x.to_string());
        let url = self.base.join(self.path(&r.url)?).map_err(|x| difme_edge_core::Error::Vc(x.to_string()))?;
        let mut req = match r.method {
            "GET" => self.client.get(url),
            _ => self.client.post(url),
        }
        .header("accept", "application/json, application/oauth-authz-req+jwt");
        if let Some(t) = r.bearer {
            req = req.bearer_auth(t);
        }
        if let Some((ct, b)) = r.body {
            req = req.header("content-type", ct).body(b);
        }
        let resp = req.send().await.map_err(e)?;
        let status = resp.status().as_u16();
        Ok(oid4vci::Response { status, body: resp.text().await.map_err(e)? })
    }
}

fn issuer_http(gw: &Gateway) -> Result<GatewayHttp, String> {
    let (_, client) = gw.0.as_ref().ok_or("no gateway configured (DIFME_GATEWAY)")?;
    let issuer = setting("DIFME_VC_ISSUER", option_env!("DIFME_VC_ISSUER"), "https://vc.difme.local");
    issuer_on(&issuer, client.clone())
}

/// The issuer's own origin is the base: the edge routes vc.difme.local by hostname (HTTPRoute vc-wallet), so its
/// requests must carry that host and TLS name, not the bank's.
fn issuer_on(issuer: &str, client: reqwest::Client) -> Result<GatewayHttp, String> {
    let issuer = issuer.trim_end_matches('/');
    let base = gateway_url(&format!("{issuer}/")).map_err(|_| "DIFME_VC_ISSUER must be https (http only to localhost)".to_string())?;
    if base.path() != "/" || base.query().is_some() {
        return Err("DIFME_VC_ISSUER must be an origin (no path)".into());
    }
    Ok(GatewayHttp { base, client, issuer: issuer.into() })
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Credentials {
    credentials: Vec<difme_edge_core::vc::store::CredentialView>,
    pending: usize,
}

/// The link the standalone wallet was opened with, not yet shown (ADR-039): an offer, or a verifier's request.
struct LaunchLink(std::sync::Mutex<Option<String>>);

/// Only credential offers and presentation requests are accepted from the OS; anything else is dropped. Neither does
/// anything by itself: the page shows it, and the holder decides.
fn wallet_link(url: &str) -> Option<String> {
    let offer = url.starts_with("openid-credential-offer://") && url.len() <= 4096;
    let request = url.starts_with("openid4vp://") && url.len() <= 8192;
    (offer || request).then(|| url.to_string())
}

/// An agent's request the bank app was opened with, not yet shown (ADR-040): the open-finance gateway sends the
/// customer's browser here, and only the signed-in customer's own answer gives anything.
struct ApprovalLink(std::sync::Mutex<Option<String>>);

const APPROVAL_LINK: &str = "dev.difme.bank:/permissions/approve?";

fn approval_link(url: &str) -> Option<String> {
    (url.starts_with(APPROVAL_LINK) && url.len() <= 1024 && url.bytes().all(|b| b.is_ascii_graphic())).then(|| url.to_string())
}

/// Hands the pending request to the bank page once (the page also listens for "approval-link").
#[tauri::command]
fn approval_launch_link(link: State<'_, ApprovalLink>) -> Option<String> {
    link.0.lock().ok().and_then(|mut l| l.take())
}

/// After the answer the customer's browser goes back to the agent (its registered address, given by the gateway:
/// https, or an assistant that listens on this same computer).
#[tauri::command]
fn agent_return(app: tauri::AppHandle, url: String) -> Result<(), String> {
    let u = agent_address(&url)?;
    open_browser(&app, u.as_str())
}

fn agent_address(url: &str) -> Result<reqwest::Url, String> {
    let u = reqwest::Url::parse(url).map_err(err)?;
    let here = u.scheme() == "http" && matches!(u.host_str(), Some("127.0.0.1" | "[::1]" | "localhost"));
    let plain = (u.scheme() == "https" || here) && u.has_host() && u.username().is_empty() && u.password().is_none() && url.len() <= 2048;
    if plain { Ok(u) } else { Err("the agent's address is neither https nor on this computer".into()) }
}

/// Hands the pending deep link to the wallet page once (the page also listens for "wallet-link").
#[tauri::command]
fn wallet_launch_link(link: State<'_, LaunchLink>) -> Option<String> {
    link.0.lock().ok().and_then(|mut l| l.take())
}

#[tauri::command]
async fn holder_identity(core: State<'_, Core>) -> Result<Holder, String> {
    core.0.lock().await.holder().map_err(err)
}

#[tauri::command]
async fn credentials_list(core: State<'_, Core>) -> Result<Credentials, String> {
    let c = core.0.lock().await;
    Ok(Credentials { credentials: c.credentials(), pending: c.pending_issuances() })
}

#[tauri::command]
async fn credential_offer(core: State<'_, Core>, gw: State<'_, Gateway>, link: String) -> Result<oid4vci::Offer, String> {
    let http = issuer_http(&gw)?;
    core.0.lock().await.resolve_offer(&http, &link).await.map_err(err)
}

#[tauri::command]
async fn credential_accept(core: State<'_, Core>, gw: State<'_, Gateway>, tx_code: Option<String>) -> Result<Vec<Received>, String> {
    let http = issuer_http(&gw)?;
    core.0.lock().await.accept_offer(&http, tx_code.as_deref().map(str::trim).filter(|t| !t.is_empty())).await.map_err(err)
}

#[tauri::command]
async fn credentials_poll(core: State<'_, Core>, gw: State<'_, Gateway>) -> Result<Vec<Received>, String> {
    let http = issuer_http(&gw)?;
    core.0.lock().await.poll_deferred(&http).await.map_err(err)
}

#[tauri::command]
async fn credential_delete(core: State<'_, Core>, id: String) -> Result<bool, String> {
    core.0.lock().await.delete_credential(&id).map_err(err)
}

/// What the page learns after answering or declining: where the verifier sends the customer next, and the
/// `response_code` from that redirect (the bank app hands it to its own backend, which redeems it with the verifier).
#[derive(Serialize, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
struct PresentationDone {
    redirect: Option<String>,
    response_code: Option<String>,
}

/// The `response_code` of a verifier redirect, from the fragment or the query; URL-safe characters only.
fn response_code(redirect: &str) -> Option<String> {
    let u = reqwest::Url::parse(redirect).ok()?;
    let from = |s: &str| s.split('&').find_map(|kv| kv.strip_prefix("response_code=")).map(str::to_string);
    let code = u.fragment().and_then(from).or_else(|| u.query().and_then(from))?;
    (!code.is_empty() && code.len() <= 512 && code.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_.~".contains(&b))).then_some(code)
}

fn done(redirect: Option<String>) -> PresentationDone {
    PresentationDone { response_code: redirect.as_deref().and_then(response_code), redirect }
}

/// Opens an `openid4vp://` request for the consent screen: who signed it, and which credential and claims would answer.
/// The signed request is fetched and checked; nothing about the holder is sent until the human answers or declines.
#[tauri::command]
async fn presentation_open(core: State<'_, Core>, gw: State<'_, Gateway>, link: String) -> Result<difme_edge_core::PresentationView, String> {
    if link.len() > 8192 {
        return Err("request link too long".into());
    }
    let http = issuer_http(&gw)?;
    core.0.lock().await.open_presentation(&http, &link).await.map_err(err)
}

/// A page a browser may be sent to after sharing: https, with a host and no credentials in the address.
fn verifier_page(url: &str) -> bool {
    url.len() <= 2048 && reqwest::Url::parse(url).is_ok_and(|u| u.scheme() == "https" && u.has_host() && u.username().is_empty() && u.password().is_none())
}

/// The human approved: exactly the claims shown are disclosed, bound to the request's nonce by a key-binding JWT
/// signed in the TEE.
#[tauri::command]
async fn presentation_answer(window: tauri::WebviewWindow, core: State<'_, Core>, gw: State<'_, Gateway>) -> Result<PresentationDone, String> {
    let http = issuer_http(&gw)?;
    let answered = core.0.lock().await.answer_presentation(&http).await.map(done).map_err(err)?;
    // OpenID4VP 8.2: the holder goes on at the verifier's page. The bank app asked for itself and goes on by the code.
    if window.label() == "wallet"
        && let Some(url) = answered.redirect.as_deref().filter(|u| verifier_page(u))
    {
        let _ = open_browser(window.app_handle(), url); // the details are shared either way
    }
    Ok(answered)
}

#[tauri::command]
async fn presentation_decline(core: State<'_, Core>, gw: State<'_, Gateway>) -> Result<PresentationDone, String> {
    let http = issuer_http(&gw)?;
    core.0.lock().await.decline_presentation(&http).await.map(done).map_err(err)
}

/// The human's confirmation of `action` on a mandate, made only from the app's own windows (capabilities/default.json,
/// offermate.json). Each window's challenge comes through the platform it is signed in to: OfferMate has its own API host.
#[tauri::command]
async fn surface_confirm(
    window: tauri::WebviewWindow, core: State<'_, Core>, gw: State<'_, Gateway>, om: State<'_, OfferMateState>, action: String, mandate_id: String, digest: Option<String>,
) -> Result<difme_edge_core::vc::surface::SurfaceEvent, String> {
    let challenge = if window.label() == "offermate" { offermate_challenge(&core, om.get()?).await? } else { challenge(&core, &gw).await? };
    core.0.lock().await.surface_event(&action, &mandate_id, digest.as_deref(), challenge.as_deref()).map_err(err)
}

/// The customer's yes to an agent's request, or to a payment or service request that waits for them (ADR-040). The core
/// takes the action and the digest from the statement the page shows; only the bank window has this command.
#[tauri::command]
async fn permission_confirm(core: State<'_, Core>, gw: State<'_, Gateway>, statement: serde_json::Value) -> Result<difme_edge_core::vc::surface::SurfaceEvent, String> {
    let challenge = challenge(&core, &gw).await?;
    core.0.lock().await.confirm_statement(&statement, challenge.as_deref()).map_err(err)
}

/// With a platform to talk to, the EAT carries the attestation verifier's challenge for this device (fresh, single
/// use); without one (development) the core uses a local nonce, which the platform would refuse.
async fn challenge(core: &Core, gw: &Gateway) -> Result<Option<Vec<u8>>, String> {
    let Some((base, client)) = gw.0.as_ref() else { return Ok(None) };
    let device = core.0.lock().await.device_id().to_string();
    challenge_for(base, client, &device).await.map(Some)
}

/// The same for OfferMate, once signed in; the demo runs on the device alone and has no platform to ask.
async fn offermate_challenge(core: &Core, om: &OfferMate) -> Result<Option<Vec<u8>>, String> {
    if !om.session.signed_in().await {
        return Ok(None);
    }
    let device = core.0.lock().await.device_id().to_string();
    challenge_for(&om.api, &om.client, &device).await.map(Some)
}

/// The attestation verifier's nonce for `device`, through vc-mandate-svc's relay (POST /v1/surface/challenges).
async fn challenge_for(base: &reqwest::Url, client: &reqwest::Client, device: &str) -> Result<Vec<u8>, String> {
    let body = serde_json::json!({ "device_id": device }).to_string();
    let r = send(base, client, "POST", "/v1/surface/challenges", Some(body), None).await?;
    if r.status != 200 {
        return Err(format!("attestation challenge: HTTP {}", r.status));
    }
    challenge_nonce(&r.body)
}

fn challenge_nonce(body: &str) -> Result<Vec<u8>, String> {
    let v: serde_json::Value = serde_json::from_str(body).map_err(err)?;
    let n = v.get("nonce").and_then(|n| n.as_str()).ok_or("attestation challenge: no nonce")?;
    difme_edge_core::vc::jose::b64d(n).map_err(err)
}

#[derive(Serialize)]
struct SignedMandate {
    jws: String,
    digest: String,
}

#[tauri::command]
async fn mandate_sign(core: State<'_, Core>, mandate: serde_json::Value) -> Result<SignedMandate, String> {
    let (jws, digest) = core.0.lock().await.sign_mandate(&mandate).map_err(err)?;
    Ok(SignedMandate { jws, digest })
}

/// Every mandate this device's owner gave, also to agents outside the app, from the registry on the issuer's host
/// (ADR-039). The core's proof goes there and nowhere else, so neither the page nor the bank's servers see it.
#[tauri::command]
async fn mandates_held(core: State<'_, Core>, gw: State<'_, Gateway>) -> Result<Reply, String> {
    let http = issuer_http(&gw)?;
    let proof = core.0.lock().await.mandate_list_proof(&http.issuer).map_err(err)?;
    send(&http.base, &http.client, "POST", "/v1/mandates/held", Some(serde_json::json!({ "proof": proof }).to_string()), None).await
}

/// Stops one of them, with the human's confirmation from `surface_confirm`.
#[tauri::command]
async fn mandate_stop(gw: State<'_, Gateway>, mandate_id: String, event_jws: String, device_eat: String, idempotency_key: String) -> Result<Reply, String> {
    let http = issuer_http(&gw)?;
    let body = serde_json::json!({ "event_jws": event_jws, "device_eat": device_eat }).to_string();
    send(&http.base, &http.client, "POST", &stop_path(&mandate_id)?, Some(body), Some(&idempotency_key)).await
}

fn stop_path(mandate_id: &str) -> Result<String, String> {
    let id = mandate_id.len() == 36 && mandate_id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-');
    if id { Ok(format!("/v1/mandates/{mandate_id}/revoke")) } else { Err("mandate id: a UUID is expected".into()) }
}

#[derive(Serialize)]
struct SignedTask {
    jws: String,
    kid: String,
}

/// Signs a TaskSpec the customer reviewed and chose to fund (ADR-038 B7): the front door's audited JCS bytes, base64url,
/// and their digest. The core refuses bytes that are not that digest, not canonical, or not a TaskSpec.
#[tauri::command]
async fn task_sign(core: State<'_, Core>, spec_jcs: String, digest: String) -> Result<SignedTask, String> {
    if spec_jcs.len() > 65_536 {
        return Err("task spec too long".into());
    }
    let (jws, kid) = core.0.lock().await.sign_task_spec(&spec_jcs, &digest).map_err(err)?;
    Ok(SignedTask { jws, kid })
}

/// Opens (or focuses) an embedded role app in its own window.
#[tauri::command]
async fn open_app(app: tauri::AppHandle, name: String) -> Result<(), String> {
    let (label, title) = ROLE_APPS.iter().find(|(l, _)| *l == name).ok_or_else(|| format!("unknown app {name}"))?;
    if let Some(w) = app.get_webview_window(label) {
        return w.set_focus().map_err(err);
    }
    WebviewWindowBuilder::new(&app, *label, WebviewUrl::App(format!("{label}/index.html").into()))
        .title(*title)
        .inner_size(420.0, 760.0)
        .build()
        .map(|_| ())
        .map_err(err)
}

fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}

#[tauri::command]
async fn wallet_status(core: State<'_, Core>) -> Result<WalletStatus, String> {
    Ok(core.0.lock().await.status())
}

#[tauri::command]
async fn pay_offline(core: State<'_, Core>, payee: String, amount_minor: i64) -> Result<PaymentRecord, String> {
    if payee.trim().is_empty() || amount_minor <= 0 {
        return Err("payee and a positive amount are required".into());
    }
    core.0.lock().await.pay_offline(payee.trim(), amount_minor).map_err(err)
}

#[tauri::command]
async fn sync(core: State<'_, Core>) -> Result<WalletStatus, String> {
    let mut c = core.0.lock().await;
    c.sync().await.map_err(err)?;
    Ok(c.status())
}

/// What became of asking the bank to link this phone.
#[derive(Serialize)]
#[serde(tag = "state", rename_all = "UPPERCASE", rename_all_fields = "camelCase")]
enum Linking {
    Linked { status: Box<WalletStatus> },
    /// A phone that is linked already has to approve it; both show this code. `free_at`: from then on it needs no phone's word.
    Waiting { code: String, free_at: Option<String> },
}

/// Notices about these cards are shown on this phone (ADR-024); the bank named their topics to the signed-in customer.
#[tauri::command]
fn hear_cards(app: tauri::AppHandle, push: State<'_, push::Push>, topics: Vec<String>) -> Result<(), String> {
    if !topics.is_empty() {
        push::ask_to_show(&app);
    }
    push::hear_cards(&push, &app.path().app_data_dir().map_err(err)?, topics).map_err(err)
}

const DEVICES: &str = "/bank/v1/wallet/devices";

/// Registers this phone at the bank for the signed-in customer, and opens the wallet of the account the bank names. Asked
/// again while it waits, it says whether another phone has approved it meanwhile. All of it here: the page can neither name
/// an account nor a key.
#[tauri::command]
async fn link_phone(app: tauri::AppHandle, gw: State<'_, Gateway>, session: State<'_, BankSession>, core: State<'_, Core>) -> Result<Linking, String> {
    push::ask_to_show(&app); // the bank tells every phone of each new one
    let (base, client) = gw.0.as_ref().ok_or("no gateway configured (DIFME_GATEWAY)")?;
    let token = session.0.token(client, &idp_url()?, signin::BANK_CLIENT).await?;
    let (device, key, proof) = {
        let mut c = core.0.lock().await;
        let (device, key) = c.registration().map_err(err)?;
        (device, key, c.key_proof())
    };
    let mut body = serde_json::json!({ "device_id": device, "public_key": key });
    if !proof.is_empty() {
        body["key_proof"] = proof.into();
    }
    if app.state::<push::Push>().0.is_some() {
        body["push_topic"] = push::topic(&app.path().app_data_dir().map_err(err)?).map_err(err)?.into();
    }
    let r = send_as(base, client, "POST", DEVICES, Some(body.to_string()), None, token.as_deref()).await?;
    let answer: serde_json::Value = serde_json::from_str(&r.body).unwrap_or_default();
    match r.status {
        201 => {}
        202 => {
            let key = difme_edge_core::integrity::unhex(&key).map_err(err)?;
            // made here from this phone's own key, so what it shows is about this phone whatever the answer says
            let code = difme_edge_core::tee::link_code(answer["request_id"].as_str().unwrap_or_default(), &key);
            return Ok(Linking::Waiting { code, free_at: answer["free_at"].as_str().map(String::from) });
        }
        401 => return Err("sign in to your bank first".into()),
        s => return Err(answer["message"].as_str().map_or_else(|| format!("the bank did not link this phone (HTTP {s})"), String::from)),
    }
    let mut c = core.0.lock().await;
    c.link(answer["account_id"].as_str().unwrap_or_default()).map_err(err)?;
    let _ = c.sync().await; // what the phone may spend; without a network the status says that it has not synced
    Ok(Linking::Linked { status: Box::new(c.status()) })
}

/// This phone's yes or no to another one that asks to be linked, signed by its key over the phone and key the bank names
/// now. The code is the one the human compared: a request that is no longer that one is not answered.
#[tauri::command]
async fn answer_phone(gw: State<'_, Gateway>, session: State<'_, BankSession>, core: State<'_, Core>, request: String, code: String, approve: bool) -> Result<(), String> {
    let (base, client) = gw.0.as_ref().ok_or("no gateway configured (DIFME_GATEWAY)")?;
    let token = session.0.token(client, &idp_url()?, signin::BANK_CLIENT).await?;
    let r = send_as(base, client, "GET", DEVICES, None, None, token.as_deref()).await?;
    let list: serde_json::Value = serde_json::from_str(&r.body).unwrap_or_default();
    let asked = list["waiting"].as_array().and_then(|l| l.iter().find(|w| w["request_id"] == request.as_str())).ok_or("that request has ended")?;
    let (device, key) = (asked["device_id"].as_str().unwrap_or_default(), asked["public_key"].as_str().and_then(|k| difme_edge_core::integrity::unhex(k).ok()).ok_or("the bank named no key")?);
    if difme_edge_core::tee::link_code(&request, &key) != code {
        return Err("the code has changed: compare it again".into());
    }
    let (by, signature) = core.0.lock().await.answer_phone(&request, device, &key, approve).map_err(err)?;
    let body = serde_json::json!({ "by": by, "approve": approve, "signature": signature }).to_string();
    let r = send_as(base, client, "POST", &format!("{DEVICES}/requests/{request}"), Some(body), None, token.as_deref()).await?;
    match r.status {
        204 => Ok(()),
        404 => Err("that request has ended".into()),
        403 => Err("this phone is not linked, so it can't answer".into()),
        s => Err(format!("the bank did not take the answer (HTTP {s})")),
    }
}

/// Gives up rights to spend offline, then tells the bank, which puts the money back into the account. Without a network the
/// rights are gone here already and the bank hears of it at the next sync.
#[tauri::command]
async fn give_back(amount_minor: i64, core: State<'_, Core>) -> Result<WalletStatus, String> {
    let mut c = core.0.lock().await;
    c.give_back(amount_minor).map_err(err)?;
    c.sync().await.map_err(err)?;
    Ok(c.status())
}

#[tauri::command]
async fn attestation(core: State<'_, Core>) -> Result<AttestationStatus, String> {
    core.0.lock().await.attestation().map_err(err)
}

/// Android calls this when it loads the app's library: the core's key store (Android Keystore) needs the virtual machine.
#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: *mut std::ffi::c_void, _: *mut std::ffi::c_void) -> i32 {
    // SAFETY: the pointer is the one Android hands to this function
    unsafe { difme_edge_core::hardware::android::on_load(vm) };
    0x0001_0006 // JNI 1.6
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default();
    // the page's side of the iPhone shell (ios/offermate/OfferMateShell.swift), there before the page's own script
    #[cfg(target_os = "ios")]
    let builder = builder.plugin(tauri::plugin::Builder::<tauri::Wry>::new("offermate-shell").js_init_script(include_str!("../../ios/offermate/shim.js").to_string()).build());
    builder
        .plugin(tauri_plugin_deep_link::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_notification::init())
        // before the window opens: its page asks for these at once, on Android before the setup below has run
        .manage(voice::Voice::default())
        .manage(OfferMateState(OfferMate::from_settings()))
        .setup(|app| {
            // Standalone wallet (tauri.wallet.conf.json): offer links from the OS go to the "wallet" window
            use tauri::Emitter;
            use tauri_plugin_deep_link::DeepLinkExt;
            let first = app.deep_link().get_current().ok().flatten().unwrap_or_default();
            app.manage(LaunchLink(std::sync::Mutex::new(first.iter().find_map(|u| wallet_link(u.as_str())))));
            app.manage(ApprovalLink(std::sync::Mutex::new(first.iter().find_map(|u| approval_link(u.as_str())))));
            #[cfg(any(target_os = "linux", all(debug_assertions, windows)))]
            let _ = app.deep_link().register_all(); // the scheme is registered by the installer elsewhere; best effort here
            let handle = app.handle().clone();
            app.manage(SignInLink::default());
            app.deep_link().on_open_url(move |event| {
                let urls = event.urls();
                // a sign-in redirect (mobile): to the attempt waiting for it, which checks it is its own
                for url in urls.iter().filter(|u| signin::is_redirect(u.as_str())) {
                    if let Some(w) = handle.try_state::<SignInLink>()
                        && let Ok(mut w) = w.0.lock()
                        && let Some(tx) = w.take()
                    {
                        let _ = tx.send(url.to_string());
                    }
                }
                for link in urls.iter().filter_map(|u| wallet_link(u.as_str())) {
                    if let Some(l) = handle.try_state::<LaunchLink>()
                        && let Ok(mut l) = l.0.lock()
                    {
                        *l = Some(link.clone());
                    }
                    let _ = handle.emit_to("wallet", "wallet-link", link);
                }
                for link in urls.iter().filter_map(|u| approval_link(u.as_str())) {
                    if let Some(l) = handle.try_state::<ApprovalLink>()
                        && let Ok(mut l) = l.0.lock()
                    {
                        *l = Some(link.clone());
                    }
                    let _ = handle.emit_to("main", "approval-link", link);
                }
            });
            background::open(app.handle(), core_config(app.path().app_data_dir()?)?)?;
            let gateway = match setting("DIFME_GATEWAY", option_env!("DIFME_GATEWAY"), "") {
                raw if raw.is_empty() => None,
                raw => Some((gateway_url(&raw)?, bank_client()?.timeout(Duration::from_secs(8)).build().map_err(err)?)),
            };
            app.manage(Gateway(gateway));
            let push = push_server()?;
            let listens = push.is_some();
            app.manage(push::Push(push, Default::default()));
            if listens {
                push::listen(app.handle(), app.path().app_data_dir()?);
            }
            app.manage(BankSession(Session::default()));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            wallet_status, hear_cards, link_phone, answer_phone, pay_offline, give_back, sync, attestation, open_app, exchange_call, bank_call, holder_identity, credentials_list,
            credential_offer, credential_accept, credentials_poll, credential_delete, surface_confirm, mandate_sign, mandates_held, mandate_stop, task_sign, permission_confirm, approval_launch_link, agent_return, wallet_launch_link, bank_sign_in, bank_logout,
            presentation_open, presentation_answer, presentation_decline, offermate_sign_in, offermate_logout, offermate_session,
            offermate_call, offermate_open, page::open_store, page::read_offers, page::read_page,
            voice::voice_status, voice::voice_fetch, voice::voice_forget, voice::voice_ready, voice::voice_hear
        ])
        .build(tauri::generate_context!())
        .expect("DIFME wallet failed to start")
        .run(
            #[cfg(target_os = "android")]
            nudge(),
            #[cfg(not(target_os = "android"))]
            |_, _| {},
        );
}

/// Android's event loop (tao 0.35) loses a wake-up that comes together with one of the phone's own events, such as a resize
/// while the app starts: what was sent then, a command's answer to the page, waits until something else is sent. So after
/// every turn of the loop that did not take in our own message, one is sent; the turn that takes it in takes in all others.
#[cfg(target_os = "android")]
fn nudge() -> impl FnMut(&tauri::AppHandle, tauri::RunEvent) + 'static {
    use std::sync::{Arc, atomic::{AtomicBool, Ordering}, mpsc};
    let arrived = Arc::new(AtomicBool::new(false));
    let (ask, asked) = mpsc::sync_channel::<tauri::AppHandle>(1);
    let mark = arrived.clone();
    // from another thread: on the loop's own, the message would run at once and wake nothing
    std::thread::spawn(move || {
        for app in asked {
            let mark = mark.clone();
            let _ = app.run_on_main_thread(move || mark.store(true, Ordering::Release));
        }
    });
    move |app, event| {
        if matches!(event, tauri::RunEvent::MainEventsCleared) && !arrived.swap(false, Ordering::AcqRel) {
            let _ = ask.try_send(app.clone()); // full: one is already on its way
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The loopback listener skips stray requests, answers the browser, and takes the code only with this state.
    #[tokio::test]
    async fn loopback_callback_takes_one_answer() {
        use std::io::{Read, Write};
        for (path, want) in [("/callback?state=st&code=c0de", Ok("c0de".to_string())), ("/callback?state=no&code=c0de", Err(()))] {
            let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
            let port = listener.local_addr().unwrap().port();
            let pending = signin::Pending::fixed("v", "st", &format!("http://127.0.0.1:{port}/callback"));
            let path = path.to_string();
            let browser = std::thread::spawn(move || {
                let mut pages = Vec::new();
                for p in ["/favicon.ico", path.as_str()] {
                    let mut c = std::net::TcpStream::connect(("127.0.0.1", port)).unwrap();
                    write!(c, "GET {p} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").unwrap();
                    let mut page = String::new();
                    c.read_to_string(&mut page).unwrap();
                    pages.push(page);
                }
                pages
            });
            let got = await_callback(listener, &pending).await;
            let pages = browser.join().unwrap();
            assert!(pages[0].starts_with("HTTP/1.1 404"));
            assert_eq!(got.is_ok(), want.is_ok());
            if let Ok(code) = want {
                assert_eq!(got.unwrap(), code);
                assert!(pages[1].contains("Signed in."));
            } else {
                assert!(pages[1].contains("did not complete"));
            }
        }
    }

    #[test]
    fn the_response_code_comes_from_the_verifier_redirect() {
        assert_eq!(response_code("https://bank.difme.local/kyc/presented#response_code=abc-DEF_1"), Some("abc-DEF_1".into()));
        assert_eq!(response_code("https://bank.difme.local/kyc/presented?x=1&response_code=q1"), Some("q1".into()));
        assert_eq!(response_code("https://bank.difme.local/kyc/presented#response_code=<script>"), None);
        assert_eq!(response_code("https://bank.difme.local/kyc/presented"), None);
        assert_eq!(done(None), PresentationDone { redirect: None, response_code: None });
    }

    #[test]
    fn the_wallet_core_reaches_the_verifier_only_on_the_issuer() {
        let h = issuer_on("https://vc.difme.local/", reqwest::Client::new()).unwrap();
        assert_eq!(h.base.as_str(), "https://vc.difme.local/");
        assert!(issuer_on("http://vc.difme.local", reqwest::Client::new()).is_err());
        assert!(issuer_on("https://vc.difme.local/x", reqwest::Client::new()).is_err());
        assert!(issuer_on("http://127.0.0.1:8095", reqwest::Client::new()).is_ok());
        assert_eq!(h.path("https://vc.difme.local/oid4vp/response/0190a5e4-0000-7000-8000-000000000001").unwrap(), "/oid4vp/response/0190a5e4-0000-7000-8000-000000000001");
        assert_eq!(h.path("https://vc.difme.local/oid4vp/request/0190a5e4-0000-7000-8000-000000000001").unwrap(), "/oid4vp/request/0190a5e4-0000-7000-8000-000000000001");
        assert_eq!(h.path("https://vc.difme.local/.well-known/did.json").unwrap(), "/.well-known/did.json");
        assert_eq!(h.path("https://vc.difme.local/oid4vci/credential").unwrap(), "/oid4vci/credential");
        for bad in ["https://evil.example/oid4vp/response/1", "https://vc.difme.local/oid4vp/response/../admin", "https://vc.difme.local/oid4vp/requests/1", "https://vc.difme.local/v1/admin"] {
            assert!(h.path(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn a_mandate_is_stopped_by_its_id_only() {
        assert_eq!(stop_path("0190a5e4-0000-7000-8000-000000000001").unwrap(), "/v1/mandates/0190a5e4-0000-7000-8000-000000000001/revoke");
        assert!(stop_path("../open").is_err() && stop_path("0190a5e4-0000-7000-8000-00000000000?").is_err() && stop_path("").is_err());
    }

    #[test]
    fn only_offers_and_requests_come_in() {
        assert!(wallet_link("openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Fx").is_some());
        assert!(wallet_link("openid4vp://?client_id=x").is_some());
        assert!(wallet_link("https://evil.example/").is_none() && wallet_link("").is_none());
        assert!(wallet_link(&format!("openid-credential-offer://?{}", "a".repeat(5000))).is_none());
        assert!(wallet_link(&format!("openid4vp://?{}", "a".repeat(9000))).is_none());
        assert!(verifier_page("https://shop.example/back#response_code=x"));
        assert!(["http://shop.example/", "file:///etc/passwd", "javascript:alert(1)", "https://a:b@shop.example/", "intent://x"].iter().all(|u| !verifier_page(u)));
    }

    #[test]
    fn gateway_must_be_https_or_loopback() {
        assert!(gateway_url("https://gateway.difme.example").is_ok());
        assert!(gateway_url("http://localhost:8089").is_ok());
        assert!(gateway_url("http://127.0.0.1:8089").is_ok());
        assert!(gateway_url("http://gateway.difme.example").is_err());
        assert!(gateway_url("file:///etc/passwd").is_err());
        assert!(gateway_url("not a url").is_err());
    }

    #[test]
    fn only_exchange_paths_are_forwarded() {
        assert!(exchange_path("/v1/exchange/packs/fr01-buy/intents").is_ok());
        assert!(exchange_path("/v1/exchange/auctions/7?view=full").is_ok());
        for bad in ["/v1/cards/1", "/v1/exchange/../cards", "//evil.example/v1/exchange/x", "/v1/exchange/a b", "http://evil/v1/exchange/", "/v1/exchange/x#y"] {
            assert!(exchange_path(bad).is_err(), "{bad}");
        }
        // a forwarded path never leaves the gateway's host
        let base = gateway_url("https://gateway.difme.example/").unwrap();
        assert_eq!(base.join(exchange_path("/v1/exchange/x").unwrap()).unwrap().host_str(), Some("gateway.difme.example"));
    }

    #[test]
    fn only_offermate_paths_are_forwarded() {
        assert!(offermate_path("/v1/offermate/orders").is_ok());
        assert!(offermate_path("/v1/offermate/orders/o-1/confirm-delivery").is_ok());
        for bad in ["/v1/exchange/fr01-buy/intents", "/bank/v1/accounts", "/v1/offermate/../exchange/keys", "/v1/offermate//x",
                    "/v1/offermate/a#b", "/v1/offermate/a b", "https://evil.example/v1/offermate/x", "/v1/offermatex"] {
            assert!(offermate_path(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn only_approval_pages_are_opened() {
        let (consent, bank) = (reqwest::Url::parse("https://agent-psp.difme.local").unwrap(), reqwest::Url::parse("https://openfinance.difme.local").unwrap());
        for ok in ["https://agent-psp.difme.local/consent/mandate/mdt_1", "https://openfinance.difme.local/of/oauth/authorize?client_id=offermate&request_uri=urn%3Ax"] {
            assert!(approval_url(&consent, &bank, ok).is_ok(), "{ok}");
        }
        for bad in ["http://agent-psp.difme.local/consent/m", "https://evil.example/consent/m", "https://agent-psp.difme.local:8443/consent/m",
                    "https://u:p@agent-psp.difme.local/consent/m", "https://agent-psp.difme.local/admin/v1/x", "https://agent-psp.difme.local/consent/../v1/x",
                    "https://offermate-api.difme.local/consent/mandate/mdt_1", "https://openfinance.difme.local/consent/mandate/mdt_1",
                    "https://openfinance.difme.local/of/v1/payments", "https://agent-psp.difme.local/of/oauth/authorize", "http://openfinance.difme.local/of/oauth/authorize",
                    "javascript:alert(1)", "file:///etc/passwd"] {
            assert!(approval_url(&consent, &bank, bad).is_err(), "{bad}");
        }
    }

    /// OfferMate's own realm, API host and consent origin by default; the build's values only where the environment has
    /// none; never plain http to another host; a CA, when given, must hold a certificate.
    #[test]
    fn offermate_settings_are_its_own() {
        let om = OfferMate::from_settings().unwrap();
        assert_eq!(om.idp.as_str(), "https://id.difme.local/realms/offermate/");
        assert_eq!(om.api.as_str(), "https://offermate-api.difme.local/");
        assert_eq!(om.consent.as_str(), "https://agent-psp.difme.local/");
        assert_eq!(om.bank.as_str(), "https://openfinance.difme.local/");
        assert_eq!(setting("DIFME_TEST_UNSET_SETTING", Some("https://built.example"), "https://default.example"), "https://built.example");
        assert_eq!(setting("DIFME_TEST_UNSET_SETTING", Some(" "), "https://default.example"), "https://default.example");
        assert_eq!(setting("DIFME_TEST_UNSET_SETTING", None, "https://default.example"), "https://default.example");
        assert!(page_origin("DIFME_CONSENT_ORIGIN", "http://agent-psp.difme.local").is_err());
        assert!(offermate_client("not a certificate").is_err());
        let ca = "-----BEGIN CERTIFICATE-----\nMIIBfDCCASGgAwIBAgIUBHGVVHbcDpHm6t7ElTTjrX8z5pAwCgYIKoZIzj0EAwIw\n-----END CERTIFICATE-----\n";
        assert!(offermate_client(ca).is_err(), "a truncated certificate is refused");
    }

    #[test]
    fn only_bank_paths_are_forwarded() {
        for ok in ["/bank/v1/accounts", "/bank/v1/accounts/11/transactions", "/v1/mandates/open", "/v1/ovse/presentations", "/v1/tasks", "/v1/tasks/1",
                   "/oid4vci/token", "/.well-known/openid-credential-issuer", "/status/2", "/uidai-sandbox/v1/credentials",
                   "/mf/v1/schemes", "/mf/v1/orders", "/rta/v1/folios/F1", "/of/v1/customer/permissions", "/aa/v1/customer/consents"] {
            assert!(bank_path(ok).is_ok(), "{ok}");
        }
        for bad in ["/v1/mandatesX", "/v1/exchange/x", "/v1/issuer/offers", "/v1/esign/response", "/v1/mandates/../issuer/offers",
                    "/fineract-provider/api/v1/self/clients", "/bank/v1/../../q/health", "/bankX/v1/me", "//evil/v1/mandates/", "/of/v1/payments", "/of/oauth/token", "/aa/v1/consents", "/v1/tasks?x#y", "/q/health/ready"] {
            assert!(bank_path(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn approval_links_and_return_addresses() {
        assert!(approval_link("dev.difme.bank:/permissions/approve?client_id=a&request_uri=urn%3Ax").is_some());
        for bad in ["dev.difme.bank:/other?client_id=a", "https://bank.difme.local/permissions/approve?client_id=a", "dev.difme.bank:/permissions/approve?a b"] {
            assert!(approval_link(bad).is_none(), "{bad}");
        }
        assert!(agent_address("https://agent.example/cb?code=c&iss=https%3A%2F%2Fo").is_ok());
        for here in ["http://127.0.0.1:49152/cb?code=c", "http://[::1]:8/", "http://localhost:3000/cb"] {
            assert!(agent_address(here).is_ok(), "{here}");
        }
        for bad in ["http://agent.example/cb", "http://127.0.0.1@agent.example/", "http://localhost.agent.example/", "file:///etc/passwd", "javascript:alert(1)", "https://u:p@agent.example/", "intent://x"] {
            assert!(agent_address(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn the_challenge_nonce_is_read_from_the_relay() {
        assert_eq!(challenge_nonce(r#"{"device_id":"d","nonce":"bm9uY2U","expires_at_ms":1}"#).unwrap(), b"nonce".to_vec());
        assert!(challenge_nonce(r#"{"device_id":"d"}"#).is_err());
    }

    #[test]
    fn the_identity_provider_must_be_https_or_loopback() {
        let d = "https://id.difme.local/realms/difme/";
        assert!(idp_url_from("DIFME_IDP", Some("http://evil.example/realms/difme".into()), d).is_err());
        let u = idp_url_from("DIFME_IDP", Some("http://localhost:8180/realms/difme".into()), d).unwrap();
        assert_eq!(u.join("protocol/openid-connect/token").unwrap().path(), "/realms/difme/protocol/openid-connect/token");
        assert_eq!(idp_url_from("DIFME_IDP", None, d).unwrap().host_str(), Some("id.difme.local"));
        assert_eq!(idp_url().unwrap().as_str(), d);
    }

    #[test]
    fn the_wallet_reaches_only_the_bank_issuer() {
        let h = GatewayHttp { base: gateway_url("https://gw.difme.example").unwrap(), client: reqwest::Client::new(), issuer: "https://vc.difme.local".into() };
        assert_eq!(h.path("https://vc.difme.local/oid4vci/token").unwrap(), "/oid4vci/token");
        for bad in ["https://evil.example/oid4vci/token", "https://vc.difme.local.evil/oid4vci/token", "https://vc.difme.local/v1/issuer/offers"] {
            assert!(h.path(bad).is_err(), "{bad}");
        }
    }

    /// A gateway on loopback: the request line, headers and body arrive as sent; the status and body come back.
    #[tokio::test]
    async fn forwards_to_the_gateway() {
        use std::io::{BufRead, BufReader, Read, Write};
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut c, _) = l.accept().unwrap();
            let mut r = BufReader::new(c.try_clone().unwrap());
            let (mut head, mut line, mut len) = (String::new(), String::new(), 0usize);
            while r.read_line(&mut line).unwrap() > 2 {
                if let Some(v) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                    len = v.trim().parse().unwrap();
                }
                head.push_str(&line);
                line.clear();
            }
            let mut body = vec![0; len];
            r.read_exact(&mut body).unwrap();
            let reply = r#"{"auctionId":7}"#;
            write!(c, "HTTP/1.1 201 Created\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{reply}", reply.len()).unwrap();
            (head, String::from_utf8(body).unwrap())
        });
        let base = gateway_url(&format!("http://127.0.0.1:{port}")).unwrap();
        let client = reqwest::Client::new();
        let r = forward(&base, &client, "POST", "/v1/exchange/packs/fr01-buy/intents", Some(r#"{"maxMinor":100}"#.into())).await.unwrap();
        assert_eq!((r.status, r.body.as_str()), (201, r#"{"auctionId":7}"#));
        let (head, body) = server.join().unwrap();
        assert!(head.starts_with("POST /v1/exchange/packs/fr01-buy/intents HTTP/1.1"), "{head}");
        assert!(head.to_ascii_lowercase().contains("content-type: application/json"), "{head}");
        assert_eq!(body, r#"{"maxMinor":100}"#);
        // refused before anything is sent
        assert!(forward(&base, &client, "DELETE", "/v1/exchange/x", None).await.is_err());
        assert!(forward(&base, &client, "GET", "/v1/cards/1", None).await.is_err());
    }
}
