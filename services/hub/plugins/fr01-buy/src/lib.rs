//! FR-01 Buy It For Me as a WASI Preview 2 component (ADR-016, ADR-020). A third-party host (or the hub) runs the
//! pack's kernel arithmetic here instead of re-implementing it: the FR-17 universal score and ranking, FR-14
//! collateral, FR-15 slashing, FR-16 reputation and the purchase's conservation identity. Every parameter comes from
//! `verticals/fr01-buy/vertical.yaml` (embedded as pack.json), and the results equal the Java kernel's
//! (`services/core/exchange-kernel`): `vectors.json` is produced and checked by the kernel's tests and replayed
//! through this component by the hub's WASI host tests. Pure computation: the component needs no capability.

wit_bindgen::generate!({ world: "plugin", path: "../../wit" });

use exports::difme::plugin::handler::Guest;
use serde_json::{Value, json};

const PACK: &str = include_str!("../pack.json");

struct Fr01;

fn pack() -> Value {
    serde_json::from_str(PACK).expect("embedded pack.json")
}

fn num(v: &Value, k: &str) -> Result<f64, String> {
    v.get(k).and_then(Value::as_f64).ok_or_else(|| format!("{k} must be a number"))
}

fn int(v: &Value, k: &str) -> Result<i64, String> {
    v.get(k).and_then(Value::as_i64).ok_or_else(|| format!("{k} must be an integer"))
}

/// Java's Math.round for the non-negative values used here (half up).
fn round(x: f64) -> i64 {
    x.round() as i64
}

/// FR-17: w_p · max(0, (max − ask) / max) + w_r · R/100 − w_l · min(1, latency / L_max) (BidBook.score).
fn score(ask: i64, max: i64, reputation: f64, latency: i64, latency_max: i64, w: &Value) -> Result<f64, String> {
    let utility = f64::max(0.0, (max - ask) as f64 / max as f64);
    let lat = f64::min(1.0, latency as f64 / latency_max as f64);
    Ok(num(w, "price")? * utility + num(w, "reputation")? * (reputation / 100.0) - num(w, "latency")? * lat)
}

fn rank(p: &Value, v: &Value) -> Result<Value, String> {
    let max = int(v, "maxAcceptableMinor")?;
    if max <= 0 {
        return Err("maxAcceptableMinor must be positive".into());
    }
    let w = match v.get("flow").and_then(Value::as_str) {
        None => &p["weights"],
        Some(f) => p["flowWeights"].get(f).ok_or_else(|| format!("unknown settlement flow {f}"))?,
    };
    let lmax = int(p, "latencyMaxMicros")?;
    let bids = v.get("bids").and_then(Value::as_array).ok_or("bids must be a list")?;
    let mut ranked = Vec::new();
    for (i, b) in bids.iter().enumerate() {
        let ask = int(b, "askMinor")?;
        if ask > max {
            continue; // above the most the buyer accepts: not ranked (BidBook)
        }
        let (rep, lat) = (num(b, "reputation")?, int(b, "latencyMicros")?);
        if ask < 0 || lat < 0 || !(0.0..=100.0).contains(&rep) {
            return Err(format!("bad bid: ask={ask} R={rep} L={lat}"));
        }
        let s = score(ask, max, rep, lat, lmax, w)?;
        ranked.push((i, int(b, "node")?, ask, s));
    }
    // best score first; ties: lower ask, then arrival order (BidBook.better)
    ranked.sort_by(|a, b| b.3.partial_cmp(&a.3).unwrap().then(a.2.cmp(&b.2)).then(a.0.cmp(&b.0)));
    let backups = int(p, "backups")? as usize;
    let out: Vec<Value> = ranked.iter().map(|r| json!({"node": r.1, "askMinor": r.2, "score": r.3})).collect();
    let chosen: Vec<i64> = ranked.iter().take(1 + backups).map(|r| r.1).collect();
    Ok(json!({"ranked": out, "winner": chosen.first(), "backups": chosen.iter().skip(1).collect::<Vec<_>>()}))
}

/// FR-14: D_req = max(D_min, round(V · α · γ · φ)) (Risk.requiredCollateral).
fn collateral(p: &Value, v: &Value) -> Result<Value, String> {
    let value = int(v, "valueMinor")?;
    if value < 0 {
        return Err("valueMinor must not be negative".into());
    }
    let phi = match v.get("tier").and_then(Value::as_str).unwrap_or("COLD_START") {
        "COLD_START" => 2.00,
        "ESTABLISHED" => 1.00,
        "ENTERPRISE" => 0.60,
        t => return Err(format!("unknown tier {t}")),
    };
    let c = &p["collateral"];
    let d = i64::max(int(c, "minMinor")?, round(value as f64 * num(c, "alpha")? * num(c, "gammaRev")? * phi));
    Ok(json!({"collateralMinor": d}))
}

/// FR-15 for a decline after the award: Λ = min(D_locked, round(V · β · μ)), β from the pack by response code,
/// μ 1.2 when a backup takes over, 1.5 when nobody is left (Failover.run).
fn slash(p: &Value, v: &Value) -> Result<Value, String> {
    let s = &p["slashing"];
    let bps = match v.get("responseCode").and_then(Value::as_str).ok_or("responseCode must be a string")? {
        "00" => 0,
        "51" | "61" => int(s, "iso51Bps")?, // funds and limit declines (Iso8583.classify DECLINE_FUNDS)
        "91" | "96" => 0,                   // issuer unavailable, system malfunction: retryable, not the partner's
        _ => int(s, "otherDeclineBps")?,
    };
    let mu = if v.get("backupTakesOver").and_then(Value::as_bool).unwrap_or(true) { 1.2 } else { 1.5 };
    let locked = int(v, "lockedMinor")?;
    let slash = if bps == 0 { 0 } else { i64::min(locked, round(int(v, "valueMinor")? as f64 * (bps as f64 / 10_000.0) * mu)) };
    Ok(json!({"slashMinor": slash}))
}

/// FR-16: value-weighted asymmetric EWMA (Reputation.update).
fn reputation(p: &Value, v: &Value) -> Result<Value, String> {
    let (prev, task, value) = (num(v, "previous")?, num(v, "taskScore")?, int(v, "valueMinor")?);
    let r = &p["reputation"];
    let reference = int(r, "referenceMinor")?;
    if !(0.0..=100.0).contains(&task) || !(0.0..=100.0).contains(&prev) || value < 0 {
        return Err("previous and taskScore must be 0..100, valueMinor not negative".into());
    }
    let weight = (value as f64 / reference as f64).ln_1p();
    let delta = if task >= prev { 1.0 } else { 2.5 };
    let alpha = f64::min(1.0, num(r, "alphaBase")? * weight * delta);
    Ok(json!({"reputation": (1.0 - alpha) * prev + alpha * task}))
}

/// The conservation identity (CommerceSplit.of): A = P − round(P·d), B = A + Y + F < P, S = P − B, payout = A + Y.
fn split(p: &Value, v: &Value) -> Result<Value, String> {
    let (list, bps, y, f) = (int(v, "listMinor")?, int(v, "discountBps")?, int(v, "yieldMinor")?, int(v, "feeMinor")?);
    if list <= 0 || !(0..10_000).contains(&bps) || y < 0 || f < 0 {
        return Err(format!("P={list} d={bps} Y={y} F={f}"));
    }
    let discount = round(list as f64 * (bps as f64 / 10_000.0));
    let a = list - discount;
    let b = a + y + f;
    if b >= list {
        return Err(format!("no buyer saving: B={b} >= P={list}"));
    }
    let gf = round(f as f64 * (int(p, "guaranteeFundBps")? as f64 / 10_000.0));
    Ok(json!({"list": list, "discount": discount, "a": a, "yield": y, "fee": f, "b": b, "buyerSaves": list - b, "payout": a + y, "guaranteeFund": gf}))
}

impl Guest for Fr01 {
    fn describe() -> String {
        format!("fr01-buy/{}", env!("CARGO_PKG_VERSION"))
    }

    fn operations() -> Vec<String> {
        ["rank", "collateral", "slash", "reputation", "split"].map(String::from).to_vec()
    }

    fn call(op: String, input: String) -> Result<String, String> {
        let v: Value = serde_json::from_str(&input).map_err(|e| format!("input is not JSON: {e}"))?;
        let p = pack();
        let out = match op.as_str() {
            "rank" => rank(&p, &v),
            "collateral" => collateral(&p, &v),
            "slash" => slash(&p, &v),
            "reputation" => reputation(&p, &v),
            "split" => split(&p, &v),
            _ => Err(format!("unknown operation {op}")),
        }?;
        Ok(out.to_string())
    }
}

export!(Fr01);
