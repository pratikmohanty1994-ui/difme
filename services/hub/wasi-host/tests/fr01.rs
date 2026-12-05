//! The FR-01 component (plugins/fr01-buy, ADR-016/020) under the hub's WASI host, with no capability granted: every
//! vector the Java kernel wrote (exchange-rails PluginVectorsTest) must come back identical (scores within 1e-9).
use difme_wasi_host::{Capabilities, Error, Limits, Plugin, Sandbox};
use serde_json::Value;

const WASM: &[u8] = include_bytes!("../../plugins/fr01_buy.wasm");
const PIN: &str = include_str!("../../plugins/fr01_buy.wasm.b3");
const VECTORS: &str = include_str!("../../plugins/fr01-buy/vectors.json");

fn same(path: &str, got: &Value, want: &Value) -> Result<(), String> {
    match (got, want) {
        (Value::Number(g), Value::Number(w)) if g.is_f64() || w.is_f64() => {
            let (g, w) = (g.as_f64().unwrap(), w.as_f64().unwrap());
            if (g - w).abs() <= 1e-9 { Ok(()) } else { Err(format!("{path}: {g} != {w}")) }
        }
        (Value::Array(g), Value::Array(w)) if g.len() == w.len() => {
            g.iter().zip(w).enumerate().try_for_each(|(i, (g, w))| same(&format!("{path}[{i}]"), g, w))
        }
        (Value::Object(g), Value::Object(w)) if g.len() == w.len() => {
            w.iter().try_for_each(|(k, wv)| same(&format!("{path}.{k}"), g.get(k).unwrap_or(&Value::Null), wv))
        }
        _ if got == want => Ok(()),
        _ => Err(format!("{path}: {got} != {want}")),
    }
}

#[test]
fn equals_the_kernel_on_every_vector() {
    let p = Plugin::load(Sandbox::new().unwrap(), WASM, PIN.trim(), Capabilities::default(), Limits::default()).expect("load");
    assert!(p.describe().starts_with("fr01-buy/"));
    for op in ["rank", "collateral", "slash", "reputation", "split"] {
        assert!(p.serves(op), "{op}");
    }
    let vectors: Vec<Value> = serde_json::from_str(VECTORS).unwrap();
    assert!(vectors.len() >= 150);
    let mut failures = Vec::new();
    for (i, v) in vectors.iter().enumerate() {
        let op = v["op"].as_str().unwrap();
        let got = p.call(op, &v["input"].to_string());
        let outcome = match (&got, v.get("output")) {
            (Ok(s), Some(want)) => same("", &serde_json::from_str(s).unwrap(), want),
            (Err(Error::Plugin(_)), None) => Ok(()), // the kernel refused it too
            _ => Err(format!("{got:?} vs {v}")),
        };
        if let Err(e) = outcome {
            failures.push(format!("#{i} {op}: {e}"));
        }
    }
    assert!(failures.is_empty(), "{} of {} differ:\n{}", failures.len(), vectors.len(), failures.join("\n"));
}

#[test]
fn refuses_bad_input() {
    let p = Plugin::load(Sandbox::new().unwrap(), WASM, PIN.trim(), Capabilities::default(), Limits::default()).unwrap();
    for (op, input) in [
        ("rank", r#"{"maxAcceptableMinor":0,"bids":[]}"#),
        ("rank", r#"{"maxAcceptableMinor":10,"flow":"Z","bids":[]}"#),
        ("rank", r#"{"maxAcceptableMinor":10,"bids":[{"node":1,"askMinor":5,"reputation":101,"latencyMicros":1}]}"#),
        ("collateral", r#"{"valueMinor":10,"tier":"GOLD"}"#),
        ("split", r#"{"listMinor":100,"discountBps":100,"yieldMinor":50,"feeMinor":50}"#),
        ("reputation", r#"{"previous":50,"taskScore":120,"valueMinor":1}"#),
        ("nope", "{}"),
    ] {
        assert!(matches!(p.call(op, input), Err(Error::Plugin(_))), "{op} {input}");
    }
    // a tampered component is refused before it compiles
    let mut bad = WASM.to_vec();
    *bad.last_mut().unwrap() ^= 1;
    assert!(Plugin::load(Sandbox::new().unwrap(), &bad, PIN.trim(), Capabilities::default(), Limits::default()).is_err());
}
