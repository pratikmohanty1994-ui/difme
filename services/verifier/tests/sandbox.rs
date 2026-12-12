//! Tier 2: real WASI preview 1 programs (written in the WebAssembly text format) run by the `sandbox-wasi` kernel
//! against public and sealed holdout tests.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use base64::Engine;
use base64::engine::general_purpose::STANDARD;
use difme_verifier::jcs;
use difme_verifier::kernels::sandbox::{self, Sealed};
use difme_verifier::kernels::{self, Job, Kernel, Kind, Toolbox, Verdict};
use difme_verifier::spec::Holdout;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const TASK: &str = "019b1a2c-3d4e-7f00-8a00-0123456789ab";
const KEY: [u8; 32] = [9; 32];

const PRELUDE: &str = r#"
  (import "wasi_snapshot_preview1" "fd_read" (func $read (param i32 i32 i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "fd_write" (func $write (param i32 i32 i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "proc_exit" (func $exit (param i32)))
"#;

/// stdin to stdout: passes any case whose output is its input.
const CAT: &str = r#"
  (func (export "_start") (local $n i32)
    (block $done
      (loop $more
        (i32.store (i32.const 0) (i32.const 64))
        (i32.store (i32.const 4) (i32.const 4096))
        (br_if $done (call $read (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 16)))
        (local.set $n (i32.load (i32.const 16)))
        (br_if $done (i32.eqz (local.get $n)))
        (i32.store (i32.const 4) (local.get $n))
        (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 20)))
        (br $more))))
"#;

fn module(body: &str) -> String {
    // a body may add imports, so the memory comes after it
    STANDARD.encode(wat::parse_str(format!("(module {PRELUDE} {body} (memory (export \"memory\") 1))")).unwrap())
}

fn kernel() -> (Toolbox, Kernel) {
    let mut tb = Toolbox::default();
    tb.limits.wall = std::time::Duration::from_secs(60);
    let k = kernels::kernels(&tb).unwrap().into_iter().find(|k| k.kind == Kind::SandboxWasi).expect("always served");
    (tb, k)
}

fn case(i: &str, o: &str) -> Value {
    json!({"input": i, "output": o})
}

/// The cases sealed as a buyer seals them, and the TaskSpec's pin for them.
fn seal(cases: &[Value], task: &str) -> (Value, Holdout) {
    let nonce = [3u8; 12];
    let ct = Aes256Gcm::new((&KEY).into()).encrypt(&Nonce::from(nonce), Payload { msg: json!(cases).to_string().as_bytes(), aad: task.as_bytes() }).unwrap();
    let sealed = [&nonce[..], &ct].concat();
    let pin = Holdout { ciphertext_digest: format!("sha256:{}", kernels::hex(&Sha256::digest(&sealed))), plaintext_merkle_root: sandbox::merkle_root(cases).unwrap() };
    (json!({"ciphertext": STANDARD.encode(&sealed), "wrapped_key": STANDARD.encode(b"unused here")}), pin)
}

async fn run(program: &str, problem: &Value, sealed: Sealed<'_>) -> kernels::Outcome {
    let (tb, k) = kernel();
    let artifact = json!({"kind": "sandbox-wasi", "module": program, "problem": problem});
    let dir = tempfile::tempdir().unwrap();
    kernels::check(&k, &tb, &Job { constraints: &[], problem: Some(problem), artifact: &artifact, sealed: Some(sealed) }, dir.path()).await
}

fn public(cases: Vec<Value>) -> Value {
    json!({"public_tests": cases})
}

#[tokio::test]
async fn a_program_that_passes_every_test_is_affirmed_with_its_summary_and_sbom() {
    let (holdout, pin) = seal(&[case("hidden one\n", "hidden one\n"), case("", "")], TASK);
    let problem = json!({"public_tests": [case("abc", "abc"), case("x\ny\n", "x\ny\n")], "holdout": holdout});
    let digest = format!("sha256:{}", kernels::hex(&Sha256::digest(jcs::canonical(&problem["public_tests"]).unwrap().as_bytes())));
    let o = run(&module(CAT), &problem, Sealed { task_id: TASK, public_tests_digest: Some(&digest), holdout: Some(&pin), key: Some(&KEY) }).await;
    assert_eq!(o.verdict, Verdict::Affirmed, "{}", o.reason);
    let d = o.details.unwrap();
    assert_eq!(d["tests"], json!({"public": 2, "holdout": 2, "passed": 4, "total": 4, "failed": null}));
    assert_eq!((d["sbom"]["bomFormat"].as_str(), d["sbom"]["specVersion"].as_str()), (Some("CycloneDX"), Some("1.6")));
    let imports: Vec<&str> = d["sbom"]["metadata"]["component"]["properties"].as_array().unwrap().iter().map(|p| p["value"].as_str().unwrap()).collect();
    assert_eq!(imports, ["wasi_snapshot_preview1.fd_read", "wasi_snapshot_preview1.fd_write", "wasi_snapshot_preview1.proc_exit"]);
}

#[tokio::test]
async fn a_failing_holdout_case_is_a_counterexample_that_does_not_reveal_it() {
    let secret = "the secret expected answer";
    let cases = [case("same", "same"), case("question", secret)];
    let (holdout, pin) = seal(&cases, TASK);
    let o = run(&module(CAT), &json!({"holdout": holdout}), Sealed { task_id: TASK, holdout: Some(&pin), key: Some(&KEY), ..Default::default() }).await;
    assert_eq!(o.verdict, Verdict::Counterexample);
    let leaf = sandbox::merkle_root(&cases[1..]).unwrap();
    assert!(o.reason.contains(&format!("holdout case 1 (leaf {leaf})")), "{}", o.reason);
    let everything = format!("{} {}", o.reason, o.details.unwrap());
    assert!(!everything.contains(secret) && !everything.contains("question"), "{everything}");
}

#[tokio::test]
async fn the_provider_is_at_fault_for_what_its_program_does() {
    let p = public(vec![case("in", "in")]);
    let none = Sealed { task_id: TASK, ..Default::default() };
    let cases = [
        (r#"(data (i32.const 64) "nope") (func (export "_start") (i32.store (i32.const 0) (i32.const 64)) (i32.store (i32.const 4) (i32.const 4)) (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 20))))"#, "wrong output (4 bytes, expected 2)"),
        (r#"(func (export "_start") unreachable)"#, "trapped"),
        (r#"(func (export "_start") (call $exit (i32.const 3)))"#, "exited with status 3"),
        (r#"(func (export "_start") (loop $spin (br $spin)))"#, "ran out of fuel"),
        (r#"(func (export "_start") (i32.store (i32.const 0) (i32.const 64)) (i32.store (i32.const 4) (i32.const 4096)) (loop $flood (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 20))) (br $flood)))"#, "wrote more than"),
        (r#"(func (export "main"))"#, "not a WASI command"),
        // stdin at its end, read forever: cheap in fuel, stopped by the host-call budget
        (r#"(func (export "_start") (loop $again (drop (call $read (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 16))) (br $again)))"#, "WASI calls"),
    ];
    for (body, why) in cases {
        let o = run(&module(body), &p, none).await;
        assert_eq!((o.verdict, o.reason.contains(why)), (Verdict::Counterexample, true), "{why}: {}", o.reason);
    }
    let foreign = STANDARD.encode(wat::parse_str(r#"(module (import "env" "net" (func)) (func (export "_start")))"#).unwrap());
    let o = run(&foreign, &p, none).await;
    assert_eq!((o.verdict, o.reason.contains("does not provide")), (Verdict::Counterexample, true), "{}", o.reason);
    let o = run(&STANDARD.encode(b"(module)"), &p, none).await;
    assert_eq!((o.verdict, o.reason.contains("not a valid WebAssembly module")), (Verdict::Counterexample, true), "text is not a binary: {}", o.reason);
}

#[tokio::test]
async fn a_defect_in_the_buyers_pins_is_inconclusive() {
    let cases = [case("a", "a")];
    let (holdout, pin) = seal(&cases, TASK);
    let cat = module(CAT);
    fn with<'a>(pin: &'a Holdout, key: Option<&'a [u8; 32]>) -> Sealed<'a> {
        Sealed { task_id: TASK, holdout: Some(pin), key, ..Default::default() }
    }
    let wrong_root = Holdout { plaintext_merkle_root: sandbox::merkle_root(&[case("b", "b")]).unwrap(), ..pin.clone() };
    let wrong_ct = Holdout { ciphertext_digest: format!("sha256:{}", "0".repeat(64)), ..pin.clone() };
    let (other_task, other_pin) = seal(&cases, "019b1a2c-3d4e-7f00-8a00-0123456789ac");
    let p = json!({"holdout": holdout});
    for (problem, sealed, why) in [
        (&p, with(&wrong_root, Some(&KEY)), "plaintext_merkle_root"),
        (&p, with(&wrong_ct, Some(&KEY)), "ciphertext_digest"),
        (&p, with(&pin, Some(&[1; 32])), "does not open"),
        (&p, with(&pin, None), "no holdout key"),
        (&json!({"holdout": other_task}), with(&other_pin, Some(&KEY)), "does not open"),
        (&p, Sealed { task_id: TASK, ..Default::default() }, "does not pin"),
        (&public(vec![case("a", "a")]), with(&pin, Some(&KEY)), "does not carry"),
        (&public(vec![]), Sealed { task_id: TASK, ..Default::default() }, "no test cases"),
        (&json!({"public_tests": [case("a", "a")], "extra": 1}), Sealed::default(), "not part of"),
    ] {
        let o = run(&cat, problem, sealed).await;
        assert_eq!((o.verdict, o.reason.contains(why)), (Verdict::Inconclusive, true), "{why}: {}", o.reason);
    }
    let digest = format!("sha256:{}", "a".repeat(64));
    let o = run(&cat, &public(vec![case("a", "a")]), Sealed { task_id: TASK, public_tests_digest: Some(&digest), ..Default::default() }).await;
    assert_eq!((o.verdict, o.reason.contains("public_tests_digest")), (Verdict::Inconclusive, true), "{}", o.reason);
}

#[tokio::test]
async fn the_sandbox_gives_a_program_fixed_clocks_and_no_files() {
    // clock_time_get(realtime) must read 0; path_open on fd 3 must fail (no preopens): the program exits 0 only then
    let body = r#"
      (import "wasi_snapshot_preview1" "clock_time_get" (func $time (param i32 i64 i32) (result i32)))
      (import "wasi_snapshot_preview1" "fd_prestat_get" (func $prestat (param i32 i32) (result i32)))
      (func (export "_start")
        (if (call $time (i32.const 0) (i64.const 1) (i32.const 32)) (then (call $exit (i32.const 10))))
        (if (i64.ne (i64.load (i32.const 32)) (i64.const 0)) (then (call $exit (i32.const 11))))
        (if (i32.eqz (call $prestat (i32.const 3) (i32.const 40))) (then (call $exit (i32.const 12)))))"#;
    let o = run(&module(body), &public(vec![case("", "")]), Sealed { task_id: TASK, ..Default::default() }).await;
    assert_eq!(o.verdict, Verdict::Affirmed, "{}", o.reason);
}
