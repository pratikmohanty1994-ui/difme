//! Tier 3 (ADR-037): a vertical's fulfilment rules as an OPA policy compiled to Wasm (`opa build -t wasm`), run in
//! Wasmtime. The provider's artifact is the set of signed attestations that prove the task was done (the exchange's
//! ADR-020 attestation format); the buyer's pinned problem names the request's terms and the issuer keys it trusts.
//!
//! The node checks every attestation before any rule runs: it is about this auction, it is not dated in the future,
//! its issuer is one the buyer pinned, and its Ed25519 signature verifies (over the JCS of everything but the
//! signature). Then the pack's rule set lists what is still unproven. Verdicts: **affirmed** when nothing is;
//! **counterexample** when the attestations fail a check or a rule (the provider's proof is at fault);
//! **inconclusive** when the buyer's problem is malformed or the policy could not finish (fuel, memory, time).
//!
//! The problem (`verification.problem_digest`):
//! `{"auction_id": n, "provider": "provider:<n>", "principal_minor": n, "spec": {...}, "keys": {"<issuer>": "<base64 Ed25519 key>"}}`
//! (a key is the raw 32 bytes or its X.509 SubjectPublicKeyInfo). The artifact: `{"kind": "fulfil-<pack>", "proof": [attestation…]}`
//! with each attestation `{"type", "issuer", "auctionId", "issuedAtMs", "claims", "signature"}`.

use super::{Job, Kernel, Outcome, Toolbox, Verdict};
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use ed25519_dalek::{Signature, VerifyingKey};
use opa_wasm::{Runtime, wasmtime};
use serde_json::{Map, Value, json};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};

/// At most this many attestations in one proof.
const MAX_PROOF: usize = 64;
/// An attestation may be dated this far ahead of the node's clock (the exchange allows the same).
const FUTURE_SKEW_MS: i64 = 300_000;
/// Wasm budget per evaluation: a fulfilment rule set uses well under 1% of this.
const FUEL: u64 = 500_000_000;
const WASM_MEMORY: usize = 256 << 20;
/// The X.509 SubjectPublicKeyInfo prefix of an Ed25519 key (RFC 8410).
const ED25519_SPKI: [u8; 12] = [0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00];

/// The packs the bundle's `.manifest` names, as (`fr02-book`, `difme/fulfil/fr02_book/problems`), sorted.
pub fn entrypoints(bundle: &Path) -> std::io::Result<Vec<(String, String)>> {
    let bad = |m: String| std::io::Error::new(std::io::ErrorKind::InvalidData, format!("{}: {m}", bundle.join(".manifest").display()));
    let manifest: Value = serde_json::from_slice(&std::fs::read(bundle.join(".manifest"))?).map_err(|e| bad(e.to_string()))?;
    let mut out = Vec::new();
    for w in manifest.get("wasm").and_then(Value::as_array).ok_or_else(|| bad("no wasm entrypoints".into()))? {
        let (Some(e), Some("/policy.wasm")) = (w.get("entrypoint").and_then(Value::as_str), w.get("module").and_then(Value::as_str)) else {
            return Err(bad(format!("unexpected entry {w}")));
        };
        let pack = e.strip_prefix("difme/fulfil/").and_then(|r| r.strip_suffix("/problems")).filter(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_'));
        let Some(pack) = pack else { return Err(bad(format!("entrypoint {e} is not difme/fulfil/<pack>/problems"))) };
        out.push((pack.replace('_', "-"), e.to_string()));
    }
    out.sort();
    Ok(out)
}

pub async fn check(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>) -> Outcome {
    let problem = match Problem::parse(job.problem) {
        Ok(p) => p,
        Err(e) => return Outcome::new(Verdict::Inconclusive, format!("problem: {e}")),
    };
    let now_ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64);
    let proof = match attestations(job.artifact, &problem, now_ms) {
        Ok(p) => p,
        Err(e) => return Outcome::new(Verdict::Counterexample, e),
    };
    let input = json!({
        "context": {"provider": problem.provider, "principalMinor": problem.principal_minor, "spec": problem.spec, "nowMs": now_ms},
        "proof": proof,
    });
    let entrypoint = kernel.entrypoint.as_deref().expect("a Tier 3 kernel has an entrypoint");
    match tokio::time::timeout(tb.limits.wall, evaluate(&kernel.program, entrypoint, &input)).await {
        Err(_) => Outcome::new(Verdict::Inconclusive, "the policy did not finish in time"),
        Ok(Err(e)) => Outcome::new(Verdict::Inconclusive, format!("the policy could not finish: {e:#}")),
        Ok(Ok(problems)) if problems.is_empty() => Outcome::new(Verdict::Affirmed, format!("{}: every rule holds", kernel.name())),
        Ok(Ok(problems)) => Outcome::new(Verdict::Counterexample, format!("{}: {}", kernel.name(), problems.join("; "))),
    }
}

struct Problem {
    auction_id: i64,
    provider: String,
    principal_minor: i64,
    spec: Map<String, Value>,
    keys: HashMap<String, VerifyingKey>,
}

impl Problem {
    fn parse(v: Option<&Value>) -> Result<Self, String> {
        let o = v.and_then(Value::as_object).ok_or("an object pinned by verification.problem_digest")?;
        let int = |k: &str| o.get(k).and_then(Value::as_i64).ok_or(format!("{k}: an integer"));
        let mut keys = HashMap::new();
        for (issuer, k) in o.get("keys").and_then(Value::as_object).ok_or("keys: issuer to Ed25519 key")? {
            let b = k.as_str().and_then(|s| STANDARD.decode(s).ok()).ok_or(format!("keys.{issuer}: base64"))?;
            let raw: [u8; 32] = match b.len() {
                32 => b[..].try_into().expect("32 bytes"),
                44 if b[..12] == ED25519_SPKI => b[12..].try_into().expect("32 bytes"),
                _ => return Err(format!("keys.{issuer}: an Ed25519 key (32 bytes, or its SubjectPublicKeyInfo)")),
            };
            keys.insert(issuer.clone(), VerifyingKey::from_bytes(&raw).map_err(|_| format!("keys.{issuer}: not a valid Ed25519 point"))?);
        }
        Ok(Problem {
            auction_id: int("auction_id")?,
            provider: o.get("provider").and_then(Value::as_str).ok_or("provider: the awarded party")?.to_string(),
            principal_minor: int("principal_minor")?,
            spec: o.get("spec").and_then(Value::as_object).cloned().ok_or("spec: the request's terms")?,
            keys,
        })
    }
}

/// The proof's attestations, each checked against the problem; what the policy sees (signatures dropped).
fn attestations(artifact: &Value, problem: &Problem, now_ms: i64) -> Result<Vec<Value>, String> {
    let proof = artifact.get("proof").and_then(Value::as_array).ok_or("artifact.proof: a list of attestations")?;
    if proof.is_empty() || proof.len() > MAX_PROOF {
        return Err(format!("artifact.proof: 1 to {MAX_PROOF} attestations"));
    }
    let mut out = Vec::with_capacity(proof.len());
    for (i, a) in proof.iter().enumerate() {
        let text = |k: &str| a.get(k).and_then(Value::as_str).ok_or(format!("attestation {i}: {k} missing"));
        let (kind, issuer, sig) = (text("type")?, text("issuer")?, text("signature")?);
        let auction = a.get("auctionId").and_then(Value::as_i64).ok_or(format!("attestation {i}: auctionId missing"))?;
        let at = a.get("issuedAtMs").and_then(Value::as_i64).ok_or(format!("attestation {i}: issuedAtMs missing"))?;
        let claims = match a.get("claims") {
            None | Some(Value::Null) => Value::Object(Map::new()),
            Some(c @ Value::Object(_)) => c.clone(),
            Some(_) => return Err(format!("attestation {i}: claims is not an object")),
        };
        if auction != problem.auction_id {
            return Err(format!("{kind} by {issuer} is for another auction"));
        }
        if at > now_ms + FUTURE_SKEW_MS {
            return Err(format!("{kind} by {issuer} is dated in the future"));
        }
        let key = problem.keys.get(issuer).ok_or(format!("{kind} by {issuer}: the buyer pinned no key for this issuer"))?;
        let signed = json!({"type": kind, "issuer": issuer, "auctionId": auction, "issuedAtMs": at, "claims": claims});
        let message = crate::jcs::canonical(&signed).map_err(|e| format!("{kind} by {issuer}: {e}"))?;
        let sig = STANDARD.decode(sig).ok().and_then(|b| Signature::from_slice(&b).ok());
        if !sig.is_some_and(|s| key.verify_strict(message.as_bytes(), &s).is_ok()) {
            return Err(format!("{kind} signature does not verify against {issuer}"));
        }
        out.push(signed);
    }
    Ok(out)
}

/// A compiled policy module and the engine it was compiled for.
type Compiled = Arc<(wasmtime::Engine, wasmtime::Module)>;

/// The compiled module for each bundle, built once (compiling takes far longer than evaluating).
fn module(wasm: &Path) -> anyhow::Result<Compiled> {
    static MODULES: OnceLock<Mutex<HashMap<PathBuf, Compiled>>> = OnceLock::new();
    let mut cache = MODULES.get_or_init(Default::default).lock().expect("module cache");
    if let Some(m) = cache.get(wasm) {
        return Ok(m.clone());
    }
    let mut config = wasmtime::Config::new();
    config.consume_fuel(true);
    let engine = wasmtime::Engine::new(&config)?;
    let module = wasmtime::Module::new(&engine, std::fs::read(wasm)?)?;
    let m = Arc::new((engine, module));
    cache.insert(wasm.to_path_buf(), m.clone());
    Ok(m)
}

/// One evaluation in a fresh store (no state shared between jobs), with a fuel and memory budget.
pub async fn evaluate(wasm: &Path, entrypoint: &str, input: &Value) -> anyhow::Result<Vec<String>> {
    let m = module(wasm)?;
    let (engine, module) = (&m.0, &m.1);
    let mut store = wasmtime::Store::new(engine, wasmtime::StoreLimitsBuilder::new().memory_size(WASM_MEMORY).build());
    store.limiter(|l| l);
    store.set_fuel(FUEL)?;
    let runtime = Runtime::new(&mut store, module).await?;
    let policy = runtime.with_data(&mut store, &json!({})).await?;
    let result: Value = policy.evaluate(&mut store, entrypoint, input).await?;
    // OPA's result set: [{"result": <the rule's value>}]; an undefined rule is an empty set
    let set = result.as_array().and_then(|r| r.first()).and_then(|r| r.get("result")).and_then(Value::as_array);
    let set = set.ok_or_else(|| anyhow::anyhow!("{entrypoint} gave no set of problems"))?;
    set.iter().map(|p| p.as_str().map(str::to_string).ok_or_else(|| anyhow::anyhow!("{entrypoint}: a problem is not text"))).collect()
}
