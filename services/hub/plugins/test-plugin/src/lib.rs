//! Test plug-in for the hub's WASI host (ADR-016). `check-payment` is a real limit check (the shape of a hub fraud
//! or limit plug-in); the other operations probe the sandbox so the host's tests can show each limit and each
//! denied capability from inside a component.

wit_bindgen::generate!({ world: "plugin", path: "../../wit" });

use exports::difme::plugin::handler::Guest;
use serde_json::{Value, json};

/// Default per-payment ceiling in minor units. The operator may change it with the env grant `HUB_PLUGIN_MAX_MINOR`,
/// which the plug-in only sees when it is granted.
const DEFAULT_MAX_MINOR: i64 = 10_000_000;

struct TestPlugin;

fn field<'a>(v: &'a Value, k: &str) -> Result<&'a Value, String> {
    v.get(k).ok_or_else(|| format!("missing field {k}"))
}

fn text<'a>(v: &'a Value, k: &str) -> Result<&'a str, String> {
    field(v, k)?.as_str().ok_or_else(|| format!("{k} must be a string"))
}

impl Guest for TestPlugin {
    fn describe() -> String {
        format!("hub-test-plugin/{}", env!("CARGO_PKG_VERSION"))
    }

    fn operations() -> Vec<String> {
        ["check-payment", "echo", "spin", "alloc", "read-file", "write-file", "env", "connect"].map(String::from).to_vec()
    }

    fn call(op: String, input: String) -> Result<String, String> {
        let v: Value = serde_json::from_str(&input).map_err(|e| format!("input is not JSON: {e}"))?;
        match op.as_str() {
            "check-payment" => {
                let amount = field(&v, "amountMinor")?.as_i64().ok_or("amountMinor must be an integer")?;
                let max = match std::env::var("HUB_PLUGIN_MAX_MINOR") {
                    Ok(s) => s.parse::<i64>().map_err(|_| "HUB_PLUGIN_MAX_MINOR is not a number".to_string())?,
                    Err(_) => DEFAULT_MAX_MINOR,
                };
                let out = if amount <= 0 {
                    json!({"allow": false, "reason": "amount must be positive"})
                } else if amount > max {
                    json!({"allow": false, "reason": format!("amount {amount} exceeds the hub limit {max}")})
                } else {
                    json!({"allow": true})
                };
                Ok(out.to_string())
            }
            "echo" => Ok(v.to_string()),
            // A runaway rule: never returns on its own. Fuel or the epoch deadline has to stop it.
            "spin" => {
                let mut x: u64 = 1;
                loop {
                    x = std::hint::black_box(x.wrapping_mul(6364136223846793005).wrapping_add(1));
                }
            }
            "alloc" => {
                let mib = field(&v, "mib")?.as_u64().ok_or("mib must be an integer")? as usize;
                let mut buf = Vec::<u8>::new();
                buf.try_reserve_exact(mib << 20).map_err(|e| format!("allocation refused: {e}"))?;
                buf.resize(mib << 20, 1);
                Ok(json!({"allocated": buf.len()}).to_string())
            }
            "read-file" => {
                let path = text(&v, "path")?;
                std::fs::read_to_string(path).map(|s| json!({"content": s}).to_string()).map_err(|e| format!("read {path}: {e}"))
            }
            "write-file" => {
                let path = text(&v, "path")?;
                std::fs::write(path, b"written by a plug-in").map(|_| "{}".to_string()).map_err(|e| format!("write {path}: {e}"))
            }
            "env" => {
                let name = text(&v, "name")?;
                std::env::var(name).map(|s| json!({"value": s}).to_string()).map_err(|e| format!("env {name}: {e}"))
            }
            "connect" => {
                use std::io::Write;
                let addr = text(&v, "addr")?;
                let mut s = std::net::TcpStream::connect(addr).map_err(|e| format!("connect {addr}: {e}"))?;
                s.write_all(b"hello from a plug-in").map_err(|e| format!("write {addr}: {e}"))?;
                Ok(json!({"connected": addr}).to_string())
            }
            other => Err(format!("unknown operation {other}")),
        }
    }
}

export!(TestPlugin);
