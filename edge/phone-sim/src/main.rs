//! A phone without a screen, for ci/phone-check.py (ADR-016): the app's own core, with a key in the simulated TEE. It reads
//! one command a line and answers each with one line of JSON. Its wallet is gone when it ends.
//!
//! `register` · `link <account>` · `pay <payee> <minor units>` · `sync` · `status`
//! `DEVICE_ID`; `HUB_ADDR` (host:port) and `HUB_CA_PEM`: as the app gets them.

use difme_edge_core::{EdgeConfig, EdgeCore, sync::HubEndpoint};
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, BufReader};

async fn run(core: &mut EdgeCore, line: &str) -> Result<Value, String> {
    let words: Vec<&str> = line.split_whitespace().collect();
    let text = |e: difme_edge_core::Error| e.to_string();
    let value = |v: serde_json::Result<Value>| v.map_err(|e| e.to_string());
    match words[..] {
        ["register"] => core.registration().map(|(device, key)| json!({ "device": device, "key": key })).map_err(text),
        ["link", account] => core.link(account).map(|()| json!({})).map_err(text),
        ["pay", payee, minor] => {
            let minor = minor.parse().map_err(|_| "an amount in minor units")?;
            value(serde_json::to_value(core.pay_offline(payee, minor).map_err(text)?))
        }
        ["sync"] => value(serde_json::to_value(core.sync().await.map_err(text)?)),
        ["status"] => value(serde_json::to_value(core.status())),
        _ => Err("register, link, pay, sync or status".into()),
    }
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let set = |name: &str| std::env::var(name).unwrap_or_default();
    let hub = HubEndpoint::from_settings(&set("HUB_ADDR"), &set("HUB_CA_PEM"))?;
    let mut core = EdgeCore::open(EdgeConfig { hub, device_id: set("DEVICE_ID"), ..Default::default() })?;
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    while let Some(line) = lines.next_line().await? {
        println!("{}", run(&mut core, &line).await.unwrap_or_else(|why| json!({ "error": why })));
    }
    Ok(())
}
