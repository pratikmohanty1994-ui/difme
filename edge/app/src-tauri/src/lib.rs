//! Tauri commands over the wallet core (edge/core). The UI (edge/app/src/api.ts) calls them by name; errors reach it
//! as their message. The core's state lives in the app's data directory (automerge document, sealed key store).
//!
//! The DiscountAI role apps ShopBot (buyer) and Buying Partner (investor) are embedded (ADR-020): `open_app` opens one
//! in its own window from the bundled files (dist/shopbot, dist/investor; scripts/embed-pwas.sh), and those windows may
//! call only `exchange_call` (capabilities/role-apps.json), which forwards exchange API requests to the gateway named
//! by DIFME_GATEWAY. The webviews' CSP stays IPC-only, so no page reaches the network itself.

use difme_edge_core::{AttestationStatus, EdgeConfig, EdgeCore, WalletStatus, wallet::PaymentRecord};
use serde::Serialize;
use std::time::Duration;
use tauri::{Manager, State, WebviewUrl, WebviewWindowBuilder};
use tokio::sync::Mutex;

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
    let url = base.join(exchange_path(path)?).map_err(err)?;
    let req = match method {
        "GET" => client.get(url),
        "POST" => client.post(url),
        "PUT" => client.put(url),
        m => return Err(format!("method {m} not allowed")),
    };
    let req = req.header("accept", "application/json");
    let req = match body {
        Some(b) => req.header("content-type", "application/json").body(b),
        None => req,
    };
    let r = req.send().await.map_err(err)?;
    let status = r.status().as_u16();
    Ok(Reply { status, body: r.text().await.map_err(err)? })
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

#[tauri::command]
async fn attestation(core: State<'_, Core>) -> Result<AttestationStatus, String> {
    core.0.lock().await.attestation().map_err(err)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let cfg = EdgeConfig { data_dir: Some(app.path().app_data_dir()?), ..EdgeConfig::default() };
            app.manage(Core(Mutex::new(EdgeCore::open(cfg).map_err(|e| e.to_string())?)));
            let gateway = match std::env::var("DIFME_GATEWAY") {
                Ok(raw) => {
                    let client = reqwest::Client::builder().timeout(Duration::from_secs(8)).build().map_err(err)?;
                    Some((gateway_url(&raw)?, client))
                }
                Err(_) => None,
            };
            app.manage(Gateway(gateway));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![wallet_status, pay_offline, sync, attestation, open_app, exchange_call])
        .run(tauri::generate_context!())
        .expect("DIFME wallet failed to start");
}

#[cfg(test)]
mod tests {
    use super::*;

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
