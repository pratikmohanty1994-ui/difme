//! Tier 2 (ADR-037): the provider's program, a WebAssembly module for WASI preview 1 (a "command": it exports
//! `_start`), run in Wasmtime against the buyer's tests. Each test case is `{"input": "<text>", "output": "<text>"}`:
//! the input is the program's whole stdin, and its stdout must be exactly the output, with exit status 0.
//!
//! The sandbox gives the program nothing but stdin and stdout: no arguments, no environment, no files, no sockets,
//! stderr discarded. Clocks are fixed at the epoch and "random" bytes are a fixed sequence, and the engine runs with
//! threads off, NaNs canonicalised and relaxed SIMD deterministic, so a run gives the same result on every node. Each
//! case runs in a fresh instance with the fuel, memory and output limits in the kernel's description (and so in its
//! digest). Running out of fuel is the program's fault (fuel is deterministic); running out of wall time is not.
//!
//! The buyer's pinned problem (`verification.problem_digest`):
//! `{"public_tests": [case…], "holdout": {"ciphertext": "<base64>", "wrapped_key": "<base64>"}}`, either part optional
//! but at least one case in all. The holdout is the cases as a JSON array, sealed with AES-256-GCM (`ciphertext` is the
//! 12-byte nonce, the ciphertext and the 16-byte tag; the additional data is the task id), under a key wrapped with
//! RSA-OAEP-256 to the node's `verifier-holdout` key, which exists only in the security module. The provider sees the
//! problem (it travels in the artifact) but cannot open the holdout; the TaskSpec pins what the node must find inside:
//! `verification.holdout.ciphertext_digest` (SHA-256 of the sealed bytes) and `plaintext_merkle_root` (RFC 6962 tree
//! over the cases: leaf `SHA-256(0x00 ‖ JCS(case))`, node `SHA-256(0x01 ‖ left ‖ right)`, base64url).
//! `verification.public_tests_digest`, when set, is `sha256:<hex>` of the JCS of `public_tests`.
//!
//! Verdicts: a pin that does not match, a holdout that does not open, or a malformed problem is the buyer's defect
//! (**inconclusive**). A module that is not valid WebAssembly, imports what the sandbox does not provide, has no
//! `_start`, traps, exits non-zero, runs out of fuel or memory, writes too much, or prints the wrong output is the
//! provider's (**counterexample**). Reasons and evidence never contain a holdout case: a failing one is named by its
//! position and leaf hash, which the buyer can match against its own cases.
//!
//! The artifact: `{"kind": "sandbox-wasi", "module": "<base64 Wasm binary>", "problem": {...}}`.

use super::{Job, Outcome, Toolbox, Verdict};
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::Engine as _;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::sync::OnceLock;
use std::time::Duration;
use wasmtime::{Engine, InstancePre, Linker, Module, Store, StoreLimits, StoreLimitsBuilder, Trap};
use wasmtime_wasi::p1::WasiP1Ctx;
use wasmtime_wasi::p2::pipe::{MemoryInputPipe, MemoryOutputPipe};
use wasmtime_wasi::{HostMonotonicClock, HostWallClock, I32Exit, WasiCtxBuilder};

/// Fuel per test case (roughly one unit per Wasm instruction): a few seconds of work.
pub const FUEL: u64 = 2_000_000_000;
/// Linear memory per instance.
pub const MEMORY: usize = 256 << 20;
/// Calls into WASI per test case. Fuel counts only Wasm instructions, and a host call costs far more than its few
/// instructions, so a program looping on cheap-to-it host calls (a full stdout, stdin at its end) is stopped here
/// rather than by the wall clock.
pub const HOST_CALLS: u64 = 1_000_000;
/// What a case may write to stdout.
pub const STDOUT: usize = 1 << 20;
/// Cases in one problem, public and holdout together, and the size of one case's input or output.
pub const MAX_CASES: usize = 256;
pub const MAX_CASE_TEXT: usize = 1 << 20;
/// How often a running case yields to the scheduler (in fuel), so the wall timeout can stop it.
const YIELD: u64 = 10_000_000;
/// The runtime, named in the kernel's description: the digest changes when it does.
pub const RUNTIME: &str = "wasmtime 50.0.4, wasmtime-wasi 50.0.4 (WASI preview 1)";

/// What the kernel's description adds to its name and version: everything that decides a run.
pub fn description() -> Value {
    json!({
        "runtime": RUNTIME,
        "limits": {"fuel_per_case": FUEL, "host_calls_per_case": HOST_CALLS, "memory_bytes": MEMORY, "stdout_bytes": STDOUT, "max_cases": MAX_CASES, "max_case_text_bytes": MAX_CASE_TEXT},
        "determinism": {"clocks": "fixed at the epoch", "random": "sha256(\"difme.verifier.sandbox-wasi.v1\") repeated", "threads": false, "nan_canonicalization": true, "relaxed_simd_deterministic": true},
    })
}

/// What the TaskSpec and the security module add to a Tier 2 job.
#[derive(Clone, Copy, Debug, Default)]
pub struct Sealed<'a> {
    /// The task id, the additional data of the sealed holdout.
    pub task_id: &'a str,
    /// `verification.public_tests_digest`.
    pub public_tests_digest: Option<&'a str>,
    /// `verification.holdout`.
    pub holdout: Option<&'a crate::spec::Holdout>,
    /// The holdout key, unwrapped inside the security module.
    pub key: Option<&'a [u8; 32]>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Case {
    input: String,
    output: String,
}

fn cases(v: &Value, what: &str) -> Result<Vec<Case>, String> {
    let a = v.as_array().ok_or(format!("{what}: a list of test cases"))?;
    a.iter()
        .enumerate()
        .map(|(i, c)| {
            let o = c.as_object().filter(|o| o.len() == 2).ok_or(format!("{what}[{i}]: exactly {{input, output}}"))?;
            let text = |k: &str| o.get(k).and_then(Value::as_str).filter(|s| s.len() <= MAX_CASE_TEXT).map(str::to_string).ok_or(format!("{what}[{i}].{k}: text of at most {MAX_CASE_TEXT} bytes"));
            Ok(Case { input: text("input")?, output: text("output")? })
        })
        .collect()
}

/// The RFC 6962 Merkle tree hash over `leaves` (already leaf hashes); at least one leaf.
fn merkle(leaves: &[[u8; 32]]) -> [u8; 32] {
    if leaves.len() == 1 {
        return leaves[0];
    }
    // the largest power of two below the count
    let k = 1usize << (usize::BITS - 1 - (leaves.len() - 1).leading_zeros());
    let mut h = Sha256::new();
    h.update([0x01]);
    h.update(merkle(&leaves[..k]));
    h.update(merkle(&leaves[k..]));
    h.finalize().into()
}

fn leaf(case: &Value) -> Result<[u8; 32], String> {
    let jcs = crate::jcs::canonical(case).map_err(|e| e.to_string())?;
    let mut h = Sha256::new();
    h.update([0x00]);
    h.update(jcs.as_bytes());
    Ok(h.finalize().into())
}

/// The base64url RFC 6962 root over test cases, as a buyer computes it for `verification.holdout.plaintext_merkle_root`.
pub fn merkle_root(cases: &[Value]) -> Result<String, String> {
    if cases.is_empty() {
        return Err("no cases".into());
    }
    let leaves = cases.iter().map(leaf).collect::<Result<Vec<_>, _>>()?;
    Ok(URL_SAFE_NO_PAD.encode(merkle(&leaves)))
}

/// The buyer's tests, every pin checked: (public cases, holdout cases with their leaf hashes).
type Tests = (Vec<Case>, Vec<(Case, [u8; 32])>);

fn tests(problem: &Value, sealed: &Sealed<'_>) -> Result<Tests, String> {
    let o = problem.as_object().ok_or("an object pinned by verification.problem_digest")?;
    if let Some(k) = o.keys().find(|k| !matches!(k.as_str(), "public_tests" | "holdout")) {
        return Err(format!("{k}: not part of a sandbox problem"));
    }
    let public_json = o.get("public_tests").cloned().unwrap_or(Value::Array(Vec::new()));
    let public = cases(&public_json, "public_tests")?;
    if let Some(pinned) = sealed.public_tests_digest {
        let jcs = crate::jcs::canonical(&public_json).map_err(|e| e.to_string())?;
        if format!("sha256:{}", super::hex(&Sha256::digest(jcs.as_bytes()))) != pinned {
            return Err("public_tests are not the tests verification.public_tests_digest pins".into());
        }
    }
    let holdout = match (o.get("holdout"), sealed.holdout) {
        (None, None) => Vec::new(),
        (Some(_), None) => return Err("a holdout the TaskSpec does not pin (verification.holdout)".into()),
        (None, Some(_)) => return Err("the TaskSpec pins a holdout the problem does not carry".into()),
        (Some(h), Some(pin)) => open(h, pin, sealed)?,
    };
    if public.is_empty() && holdout.is_empty() {
        return Err("no test cases".into());
    }
    if public.len() + holdout.len() > MAX_CASES {
        return Err(format!("more than {MAX_CASES} test cases"));
    }
    Ok((public, holdout))
}

/// Opens the sealed holdout and checks it against both pins.
fn open(h: &Value, pin: &crate::spec::Holdout, sealed: &Sealed<'_>) -> Result<Vec<(Case, [u8; 32])>, String> {
    let sealed_bytes = h.get("ciphertext").and_then(Value::as_str).and_then(|c| STANDARD.decode(c).ok()).ok_or("holdout.ciphertext: base64")?;
    if format!("sha256:{}", super::hex(&Sha256::digest(&sealed_bytes))) != pin.ciphertext_digest {
        return Err("holdout.ciphertext is not the one verification.holdout.ciphertext_digest pins".into());
    }
    if sealed_bytes.len() < 12 + 16 {
        return Err("holdout.ciphertext: shorter than a nonce and a tag".into());
    }
    let key = sealed.key.ok_or("no holdout key (holdout.wrapped_key did not unwrap)")?;
    let (nonce, ct) = sealed_bytes.split_at(12);
    let nonce = Nonce::from(<[u8; 12]>::try_from(nonce).expect("12 bytes"));
    let plain = Aes256Gcm::new(key.into())
        .decrypt(&nonce, Payload { msg: ct, aad: sealed.task_id.as_bytes() })
        .map_err(|_| "the holdout does not open with its key for this task")?;
    let v: Value = serde_json::from_slice(&plain).map_err(|_| "the holdout is not JSON")?;
    let list = v.as_array().filter(|a| !a.is_empty()).ok_or("the holdout is not a list of test cases")?;
    let root = merkle_root(list)?;
    if root != pin.plaintext_merkle_root {
        return Err("the holdout cases do not hash to verification.holdout.plaintext_merkle_root".into());
    }
    let parsed = cases(&v, "holdout").map_err(|_| "a holdout case is not {input, output} text")?;
    parsed.into_iter().zip(list).map(|(c, j)| Ok((c, leaf(j)?))).collect()
}

/// A clock that never moves.
struct Epoch;
impl HostWallClock for Epoch {
    fn resolution(&self) -> Duration {
        Duration::from_secs(1)
    }
    fn now(&self) -> Duration {
        Duration::ZERO
    }
}
impl HostMonotonicClock for Epoch {
    fn resolution(&self) -> u64 {
        1_000_000_000
    }
    fn now(&self) -> u64 {
        0
    }
}

fn random() -> wasmtime_wasi::Deterministic {
    wasmtime_wasi::Deterministic::new(Sha256::digest(b"difme.verifier.sandbox-wasi.v1").to_vec())
}

struct Host {
    wasi: WasiP1Ctx,
    limits: StoreLimits,
    calls: u64,
}

/// The trap when a case uses up [`HOST_CALLS`].
#[derive(Debug)]
struct HostCallsSpent;
impl std::fmt::Display for HostCallsSpent {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "made more than {HOST_CALLS} WASI calls")
    }
}
impl std::error::Error for HostCallsSpent {}

fn engine() -> &'static Engine {
    static ENGINE: OnceLock<Engine> = OnceLock::new();
    ENGINE.get_or_init(|| {
        let mut c = wasmtime::Config::new();
        // threads: off by construction (the crate is built without the `threads` feature)
        c.consume_fuel(true).cranelift_nan_canonicalization(true).relaxed_simd_deterministic(true);
        Engine::new(&c).expect("a fixed, valid engine configuration")
    })
}

/// The module compiled and linked against WASI preview 1, or why it is not a program the sandbox can run.
fn prepare(wasm: &[u8]) -> Result<(Module, InstancePre<Host>), String> {
    let module = Module::from_binary(engine(), wasm).map_err(|e| format!("not a valid WebAssembly module: {}", first_line(&e)))?;
    match module.get_export("_start") {
        Some(wasmtime::ExternType::Func(f)) if f.params().len() == 0 && f.results().len() == 0 => {}
        _ => return Err("the module is not a WASI command (no `_start: [] -> []` export)".into()),
    }
    let mut linker: Linker<Host> = Linker::new(engine());
    wasmtime_wasi::p1::add_to_linker_async(&mut linker, |h: &mut Host| &mut h.wasi).map_err(|e| format!("sandbox: {e}"))?;
    let pre = linker.instantiate_pre(&module).map_err(|e| format!("the module imports what the sandbox does not provide: {}", first_line(&e)))?;
    Ok((module, pre))
}

fn first_line(e: &wasmtime::Error) -> String {
    format!("{e:#}").lines().next().unwrap_or_default().chars().take(300).collect()
}

/// One case in a fresh instance: the program's stdout, or how it failed.
async fn run(pre: &InstancePre<Host>, input: &str) -> Result<Vec<u8>, String> {
    // one byte over the limit, so a program that ignores a full pipe is still caught writing too much
    let stdout = MemoryOutputPipe::new(STDOUT + 1);
    let wasi = WasiCtxBuilder::new()
        .stdin(MemoryInputPipe::new(input.as_bytes().to_vec()))
        .stdout(stdout.clone())
        .wall_clock(Epoch)
        .monotonic_clock(Epoch)
        .secure_random(random())
        .insecure_random(random())
        .insecure_random_seed(0)
        .allow_tcp(false)
        .allow_udp(false)
        .build_p1();
    let limits = StoreLimitsBuilder::new().memory_size(MEMORY).instances(1).memories(1).build();
    let mut store = Store::new(engine(), Host { wasi, limits, calls: 0 });
    store.limiter(|h| &mut h.limits);
    store.call_hook(|mut s, hook| {
        if matches!(hook, wasmtime::CallHook::CallingHost) {
            let h = s.data_mut();
            h.calls += 1;
            if h.calls > HOST_CALLS {
                return Err(wasmtime::Error::new(HostCallsSpent));
            }
        }
        Ok(())
    });
    store.set_fuel(FUEL).map_err(|e| format!("sandbox: {e}"))?;
    store.fuel_async_yield_interval(Some(YIELD)).map_err(|e| format!("sandbox: {e}"))?;
    let ran = match pre.instantiate_async(&mut store).await {
        Ok(instance) => match instance.get_typed_func::<(), ()>(&mut store, "_start") {
            Ok(start) => start.call_async(&mut store, ()).await,
            Err(e) => Err(e),
        },
        Err(e) => Err(e),
    };
    if stdout.contents().len() > STDOUT {
        return Err(format!("wrote more than {STDOUT} bytes"));
    }
    match ran {
        Ok(()) => {}
        Err(e) if e.downcast_ref::<HostCallsSpent>().is_some() => return Err(HostCallsSpent.to_string()),
        Err(e) => match (e.downcast_ref::<I32Exit>(), e.downcast_ref::<Trap>()) {
            (Some(I32Exit(0)), _) => {}
            (Some(I32Exit(code)), _) => return Err(format!("exited with status {code}")),
            (None, Some(Trap::OutOfFuel)) => return Err(format!("ran out of fuel ({FUEL})")),
            (None, Some(t)) => return Err(format!("trapped: {t}")),
            (None, None) => return Err(format!("failed: {}", first_line(&e))),
        },
    }
    drop(store);
    Ok(stdout.contents().to_vec())
}

/// A CycloneDX 1.6 description of the artifact: its hash and the WASI functions it imports.
fn sbom(wasm: &[u8], module: &Module) -> Value {
    let imports: Vec<Value> = module.imports().map(|i| json!({"name": "difme:wasm:import", "value": format!("{}.{}", i.module(), i.name())})).collect();
    json!({
        "bomFormat": "CycloneDX",
        "specVersion": "1.6",
        "version": 1,
        "metadata": {
            "tools": {"components": [{"type": "application", "name": "difme-verifier", "version": env!("CARGO_PKG_VERSION")}]},
            "component": {
                "type": "application",
                "bom-ref": "artifact",
                "name": "artifact.wasm",
                "hashes": [{"alg": "SHA-256", "content": super::hex(&Sha256::digest(wasm))}],
                "properties": imports,
            },
        },
    })
}

pub async fn check(tb: &Toolbox, job: &Job<'_>) -> Outcome {
    let sealed = job.sealed.unwrap_or_default();
    let (public, holdout) = match tests(job.problem.expect("checked by kernels::check"), &sealed) {
        Ok(t) => t,
        Err(e) => return Outcome::new(Verdict::Inconclusive, format!("problem: {e}")),
    };
    let Some(wasm) = job.artifact.get("module").and_then(Value::as_str).and_then(|m| STANDARD.decode(m).ok()) else {
        return Outcome::new(Verdict::Counterexample, "artifact.module: a base64 WebAssembly binary");
    };
    let prepared = {
        let wasm = wasm.clone();
        tokio::task::spawn_blocking(move || prepare(&wasm)).await
    };
    let (module, pre) = match prepared {
        Ok(Ok(p)) => p,
        Ok(Err(e)) => return Outcome::new(Verdict::Counterexample, e),
        Err(e) => return Outcome::new(Verdict::Inconclusive, format!("sandbox: {e}")),
    };
    let sbom = sbom(&wasm, &module);
    let total = public.len() + holdout.len();
    let mut passed = 0usize;
    let suite = async {
        let all = public.iter().enumerate().map(|(i, c)| (format!("public test {i}"), c)).chain(holdout.iter().enumerate().map(|(i, (c, l))| (format!("holdout case {i} (leaf {})", URL_SAFE_NO_PAD.encode(l)), c)));
        for (name, case) in all {
            match run(&pre, &case.input).await {
                Ok(out) if out == case.output.as_bytes() => passed += 1,
                // lengths only: a holdout case's text never leaves the node
                Ok(out) => return Err(format!("{name}: wrong output ({} bytes, expected {})", out.len(), case.output.len())),
                Err(e) => return Err(format!("{name}: {e}")),
            }
        }
        Ok(())
    };
    let result = tokio::time::timeout(tb.limits.wall, suite).await;
    let details = |failed: Option<&str>| {
        json!({
            "tests": {"public": public.len(), "holdout": holdout.len(), "passed": passed, "total": total, "failed": failed},
            "sbom": sbom,
        })
    };
    let outcome = match &result {
        Err(_) => Outcome::new(Verdict::Inconclusive, format!("the tests did not finish in {:?}", tb.limits.wall)),
        Ok(Ok(())) => Outcome::new(Verdict::Affirmed, format!("sandbox-wasi: all {total} tests pass ({} public, {} holdout)", public.len(), holdout.len())),
        Ok(Err(e)) => Outcome::new(Verdict::Counterexample, format!("sandbox-wasi: {e}")),
    };
    let failed = match &result {
        Ok(Err(e)) => Some(e.as_str()),
        _ => None,
    };
    Outcome { details: Some(details(failed)), ..outcome }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn h(parts: &[&[u8]]) -> [u8; 32] {
        let mut d = Sha256::new();
        parts.iter().for_each(|p| d.update(p));
        d.finalize().into()
    }

    #[test]
    fn the_merkle_tree_is_rfc_6962() {
        let l: Vec<[u8; 32]> = (0..5u8).map(|i| h(&[&[0], &[i]])).collect();
        assert_eq!(merkle(&l[..1]), l[0]);
        assert_eq!(merkle(&l[..2]), h(&[&[1], &l[0], &l[1]]));
        // five leaves: the left subtree holds the first four (the largest power of two below five)
        let left = h(&[&[1], &h(&[&[1], &l[0], &l[1]]), &h(&[&[1], &l[2], &l[3]])]);
        assert_eq!(merkle(&l), h(&[&[1], &left, &l[4]]));
        let three = h(&[&[1], &h(&[&[1], &l[0], &l[1]]), &l[2]]);
        assert_eq!(merkle(&l[..3]), three);
    }

    #[test]
    fn a_case_is_exactly_input_and_output_text() {
        assert!(cases(&json!([{"input": "1", "output": "2"}]), "t").is_ok());
        assert!(cases(&json!([{"input": "1"}]), "t").is_err());
        assert!(cases(&json!([{"input": "1", "output": "2", "x": 1}]), "t").is_err());
        assert!(cases(&json!([{"input": 1, "output": "2"}]), "t").is_err());
    }
}
