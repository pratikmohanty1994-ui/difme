//! The hub's WASI host (ADR-016) running the pinned test plug-in: a real call, each limit enforced, each capability
//! denied unless granted, and the integrity pin checked before anything compiles.
use difme_wasi_host::{Capabilities, DirGrant, Error, Limits, Plugin, Sandbox};
use std::time::Duration;

const WASM: &[u8] = include_bytes!("../../plugins/test_plugin.wasm");
const PIN: &str = include_str!("../../plugins/test_plugin.wasm.b3");

fn load(caps: Capabilities, limits: Limits) -> Plugin {
    Plugin::load(Sandbox::new().unwrap(), WASM, PIN.trim(), caps, limits).expect("load")
}

#[test]
fn runs_a_limit_check() {
    let p = load(Capabilities::default(), Limits::default());
    assert!(p.describe().starts_with("hub-test-plugin/"));
    assert!(p.serves("check-payment"));
    assert_eq!(p.call("check-payment", r#"{"amountMinor": 500}"#).unwrap(), r#"{"allow":true}"#);
    assert!(p.call("check-payment", r#"{"amountMinor": 20000000}"#).unwrap().contains("exceeds the hub limit 10000000"));
    assert_eq!(p.call("check-payment", "not json"), Err(Error::Plugin("input is not JSON: expected ident at line 1 column 2".into())));
}

#[test]
fn environment_is_granted_never_inherited() {
    unsafe { std::env::set_var("HUB_PLUGIN_MAX_MINOR", "1") }; // the host's own environment
    let p = load(Capabilities::default(), Limits::default());
    assert_eq!(p.call("check-payment", r#"{"amountMinor": 500}"#).unwrap(), r#"{"allow":true}"#);
    assert!(matches!(p.call("env", r#"{"name": "PATH"}"#), Err(Error::Plugin(_))));
    let caps = Capabilities { env: vec![("HUB_PLUGIN_MAX_MINOR".into(), "100".into())], ..Default::default() };
    let p = load(caps, Limits::default());
    assert!(p.call("check-payment", r#"{"amountMinor": 500}"#).unwrap().contains("exceeds the hub limit 100"));
}

#[test]
fn fuel_deadline_and_memory_are_enforced() {
    let p = load(Capabilities::default(), Limits { fuel: 5_000_000, deadline: Duration::from_secs(30), ..Default::default() });
    assert_eq!(p.call("spin", "{}"), Err(Error::OutOfFuel));
    let p = load(Capabilities::default(), Limits { fuel: u64::MAX / 2, deadline: Duration::from_millis(50), ..Default::default() });
    let t = std::time::Instant::now();
    assert_eq!(p.call("spin", "{}"), Err(Error::Deadline));
    assert!(t.elapsed() < Duration::from_secs(5), "stopped in {:?}", t.elapsed());
    let p = load(Capabilities::default(), Limits { memory_bytes: 8 << 20, ..Default::default() });
    assert!(p.call("alloc", r#"{"mib": 1}"#).unwrap().contains("allocated"));
    let r = p.call("alloc", r#"{"mib": 64}"#);
    assert!(matches!(r, Err(Error::Memory) | Err(Error::Plugin(_))), "{r:?}");
    // the plug-in still answers after a refused call: each call gets a fresh instance
    assert!(p.call("echo", r#"{"a":1}"#).is_ok());
}

#[test]
fn files_only_through_a_granted_directory() {
    let dir = std::env::temp_dir().join(format!("hub-plugin-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("rules.json"), "{\"ok\":true}").unwrap();
    let host_path = dir.join("rules.json").display().to_string();
    let p = load(Capabilities::default(), Limits::default());
    assert!(matches!(p.call("read-file", &format!(r#"{{"path": "{host_path}"}}"#)), Err(Error::Plugin(_))));
    let ro = Capabilities { dirs: vec![DirGrant { host: dir.clone(), guest: "/data".into(), writable: false }], ..Default::default() };
    let p = load(ro, Limits::default());
    assert!(p.call("read-file", r#"{"path": "/data/rules.json"}"#).unwrap().contains("ok"));
    assert!(matches!(p.call("read-file", r#"{"path": "/etc/passwd"}"#), Err(Error::Plugin(_))));
    assert!(matches!(p.call("write-file", r#"{"path": "/data/x"}"#), Err(Error::Plugin(_))), "read-only grant");
    assert!(!dir.join("x").exists());
    std::fs::remove_dir_all(&dir).ok();
}

#[test]
fn network_only_to_granted_addresses() {
    let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    let other = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
    let input = format!(r#"{{"addr": "{addr}"}}"#);
    let p = load(Capabilities::default(), Limits::default());
    assert!(matches!(p.call("connect", &input), Err(Error::Plugin(_))), "no network by default");
    let p = load(Capabilities { tcp_connect: vec![addr], ..Default::default() }, Limits { deadline: Duration::from_secs(5), ..Default::default() });
    std::thread::spawn(move || { let _ = l.accept(); });
    assert!(p.call("connect", &input).unwrap().contains("connected"));
    assert!(matches!(p.call("connect", &format!(r#"{{"addr": "{other}"}}"#)), Err(Error::Plugin(_))), "only the granted address");
}

#[test]
fn integrity_pin_is_checked_before_compiling() {
    let mut bad = WASM.to_vec();
    let n = bad.len() - 1;
    bad[n] ^= 1;
    assert!(matches!(Plugin::load(Sandbox::new().unwrap(), &bad, PIN.trim(), Capabilities::default(), Limits::default()), Err(Error::Integrity(_))));
}
