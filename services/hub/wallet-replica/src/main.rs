//! The bank's side of the offline wallet document (ADR-016), a container next to cmd-svc on the pod's loopback: core has
//! no automerge of its own. It keeps nothing; core holds the documents and says what each phone has in reserve.

use axum::{Json, Router, extract::DefaultBodyLimit, http::StatusCode, routing::post};
use base64::{Engine, engine::general_purpose::STANDARD};
use difme_wallet::replica::{Request, replicate};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Changes per answer: with the rest of it, well under a hub frame (64 KiB).
const MAX_CHANGES: usize = 32 * 1024;
/// About two thousand payments. Core refuses a document of 8 MiB, and phones read it whole at every start.
const RENEW_OVER: usize = 1 << 20;

#[derive(Deserialize)]
struct In {
    wallet_id: String,
    currency: String,
    doc: Option<String>,
    device: String,
    changes: String,
    heads: Vec<String>,
    grants: BTreeMap<String, i64>,
    balance: i64,
}

#[derive(Serialize)]
struct Out {
    doc: String,
    changes: String,
    complete: bool,
    heads: Vec<String>,
    given_back: BTreeMap<String, i64>,
}

/// 400: not base64. 422: the phone changed what is not its own, or sent no wallet changes.
async fn handle(Json(r): Json<In>) -> Result<Json<Out>, (StatusCode, String)> {
    let bytes = |s: &str| STANDARD.decode(s).map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()));
    let doc = r.doc.as_deref().map(bytes).transpose()?;
    let changes = bytes(&r.changes)?;
    let a = replicate(&Request {
        wallet_id: &r.wallet_id, currency: &r.currency, doc: doc.as_deref(), device: &r.device, changes: &changes,
        heads: &r.heads, grants: &r.grants, balance: r.balance, max: MAX_CHANGES, renew_over: RENEW_OVER,
    })
    .map_err(|e| (StatusCode::UNPROCESSABLE_ENTITY, e.to_string()))?;
    Ok(Json(Out { doc: STANDARD.encode(a.doc), changes: STANDARD.encode(a.changes), complete: a.complete, heads: a.heads, given_back: a.given_back }))
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> std::io::Result<()> {
    let addr = std::env::var("WALLET_REPLICA_ADDR").unwrap_or_else(|_| "127.0.0.1:8099".into());
    let app = Router::new().route("/v1/replicate", post(handle)).layer(DefaultBodyLimit::max(16 << 20));
    let listener = tokio::net::TcpListener::bind(&addr).await?;
    println!("wallet-replica: listening on {addr}");
    axum::serve(listener, app).with_graceful_shutdown(async {
        let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).expect("signal handler");
        term.recv().await;
    }).await
}
