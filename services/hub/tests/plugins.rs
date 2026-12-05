//! ADR-016: WASI plug-ins on the hub's payment path, end to end over QUIC. The pinned test plug-in's `check-payment`
//! (limit from its env grant) lets a payment under the limit reach core and stops one over it before core.
mod common;

use common::*;
use difme_quinn_hub::{bind_quic, serve_quic, HubOptions, State};
use difme_wasi_host::{Capabilities, Limits, Plugin, Sandbox};
use std::sync::atomic::Ordering::{Relaxed, SeqCst};
use std::sync::Arc;

#[tokio::test]
async fn a_plugin_refuses_a_payment_over_its_limit_before_core() {
    let caps = Capabilities { env: vec![("HUB_PLUGIN_MAX_MINOR".into(), "10000".into())], ..Default::default() };
    let p = Plugin::load(Sandbox::new().unwrap(), include_bytes!("../plugins/test_plugin.wasm"),
        include_str!("../plugins/test_plugin.wasm.b3").trim(), caps, Limits::default()).unwrap();
    let core = Arc::new(FakeCore::default());
    let state = State::with_options(&start_core(core.clone()).await, HubOptions { plugins: vec![Arc::new(p)], ..Default::default() }).unwrap();
    let server = bind_quic("127.0.0.1:0".parse().unwrap(), None).unwrap();
    let addr = server.endpoint.local_addr().unwrap();
    tokio::spawn(serve_quic(server.endpoint, state.clone()));
    let conn = client(&server.cert_der).connect(addr, "localhost").unwrap().await.unwrap();

    // payment() is ₹123.45 = 12,345 minor, over the plug-in's 10,000
    let r = submit(&conn, "0190f3c0-0000-7000-8000-0000000000b1").await;
    assert!(r.is_err(), "refused: {r:?}");
    assert_eq!(core.calls.load(SeqCst), 0, "a refused payment never reaches core");
    assert_eq!(state.plugin_refusals.load(Relaxed), 1);

    // the same plug-in with a higher limit lets it through
    let caps = Capabilities { env: vec![("HUB_PLUGIN_MAX_MINOR".into(), "50000".into())], ..Default::default() };
    let p = Plugin::load(Sandbox::new().unwrap(), include_bytes!("../plugins/test_plugin.wasm"),
        include_str!("../plugins/test_plugin.wasm.b3").trim(), caps, Limits::default()).unwrap();
    let state = State::with_options(&start_core(core.clone()).await, HubOptions { plugins: vec![Arc::new(p)], ..Default::default() }).unwrap();
    let server = bind_quic("127.0.0.1:0".parse().unwrap(), None).unwrap();
    let addr = server.endpoint.local_addr().unwrap();
    tokio::spawn(serve_quic(server.endpoint, state.clone()));
    let conn = client(&server.cert_der).connect(addr, "localhost").unwrap().await.unwrap();
    submit(&conn, "0190f3c0-0000-7000-8000-0000000000b2").await.unwrap();
    assert_eq!(core.calls.load(SeqCst), 1);
}
