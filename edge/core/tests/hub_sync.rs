//! Sync against the real QUIC hub (services/hub, unchanged) in front of a fake core: pending offline payments are
//! submitted over `difme/1`, carry EAT evidence and the CRDT delta, and the outcomes land in the wallet.

use difme_edge_core::ml::NoModel;
use difme_edge_core::rules::RuleEngine;
use difme_edge_core::sync::{self, HubClient, HubEndpoint};
use difme_edge_core::tee::{self, PaymentIntent, SoftwareTee, Tee};
use difme_edge_core::wallet::replica::{Request, replicate};
use difme_edge_core::wallet::{HUB, PaymentStatus, Wallet};
use difme_edge_core::{EdgeConfig, EdgeCore};
use difme_quinn_hub::proto::payment_command_service_server::{PaymentCommandService, PaymentCommandServiceServer};
use difme_quinn_hub::proto::rehydration_service_server::{RehydrationService, RehydrationServiceServer};
use difme_quinn_hub::proto::{PaymentOutcome, RehydrateRequest, RehydrateResponse, SubmitPaymentRequest, SubmitPaymentResponse, WalletUpdate, submit_payment_response::Status};
use prost::Message;
use std::collections::{BTreeMap, HashSet};
use std::sync::atomic::Ordering::Relaxed;
use std::sync::{Arc, Mutex};

/// Accepts once per idempotency key, answers DUPLICATE after that, rejects amounts ending in 13 as fraud, and
/// fails (UNAVAILABLE) while `down` is set.
#[derive(Default)]
struct FakeCore {
    seen: Mutex<HashSet<String>>,
    requests: Mutex<Vec<SubmitPaymentRequest>>,
    down: std::sync::atomic::AtomicBool,
    stranger: std::sync::atomic::AtomicBool,
}

struct Core(Arc<FakeCore>);

#[tonic::async_trait]
impl PaymentCommandService for Core {
    async fn submit_payment(&self, req: tonic::Request<SubmitPaymentRequest>) -> Result<tonic::Response<SubmitPaymentResponse>, tonic::Status> {
        let this = &self.0;
        if this.down.load(Relaxed) {
            return Err(tonic::Status::unavailable("core down"));
        }
        if this.stranger.load(Relaxed) {
            return Err(tonic::Status::permission_denied("not signed by a device registered for the account"));
        }
        let r = req.into_inner();
        this.requests.lock().unwrap().push(r.clone());
        let status = if r.amount.as_ref().is_some_and(|m| m.amount_minor % 100 == 13) {
            Status::RejectedFraud
        } else if this.seen.lock().unwrap().insert(r.idempotency_key.clone()) {
            Status::Accepted
        } else {
            Status::Duplicate
        };
        Ok(tonic::Response::new(SubmitPaymentResponse { payment_id: r.idempotency_key, workflow_id: "wf".into(), status: status as i32 }))
    }
}

async fn start_hub(core: Arc<FakeCore>) -> (HubEndpoint, Arc<difme_quinn_hub::State>) {
    start_hub_with(core, None).await
}

/// The real attestation verifier (services/attestation) that knows this device; its gRPC address.
async fn start_verifier(tee: &SoftwareTee, rule: &str) -> String {
    use difme_attestation_verifier::proto::attestation_verifier_service_server::AttestationVerifierServiceServer;
    let key = p256::ecdsa::VerifyingKey::from_sec1_bytes(&tee.public_key_sec1()).unwrap();
    let v = difme_attestation_verifier::Verifier::new(difme_attestation_verifier::Policy {
        device_keys: [(tee.device_id().to_string(), key)].into(),
        approved_wasm: [rule.to_string()].into(),
        revoked: Default::default(),
    });
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(tonic::transport::Server::builder()
        .add_service(AttestationVerifierServiceServer::new(v))
        .serve_with_incoming(tokio_stream::wrappers::TcpListenerStream::new(listener)));
    format!("http://{addr}")
}

async fn start_hub_with(core: Arc<FakeCore>, attestation_url: Option<String>) -> (HubEndpoint, Arc<difme_quinn_hub::State>) {
    start_hub_of(core, difme_quinn_hub::HubOptions { attestation_url, ..Default::default() }).await
}

/// rehydration-svc and core's replica as far as a phone can tell, with the merge engine core uses. One outcome a page.
#[derive(Default)]
struct Missed {
    outcomes: Mutex<Vec<(String, &'static str)>>,
    asked: Mutex<Vec<RehydrateRequest>>,
    refuse: Mutex<Option<tonic::Code>>,
    doc: Mutex<Option<Vec<u8>>>,
    grants: Mutex<BTreeMap<String, i64>>,
}

struct Rehydration(Arc<Missed>);

#[tonic::async_trait]
impl RehydrationService for Rehydration {
    type RehydrateStream = std::pin::Pin<Box<dyn tokio_stream::Stream<Item = Result<RehydrateResponse, tonic::Status>> + Send>>;

    async fn rehydrate(&self, r: tonic::Request<tonic::Streaming<RehydrateRequest>>) -> Result<tonic::Response<Self::RehydrateStream>, tonic::Status> {
        let r = r.into_inner().message().await?.unwrap();
        self.0.asked.lock().unwrap().push(r.clone());
        if let Some(code) = *self.0.refuse.lock().unwrap() {
            return Err(tonic::Status::new(code, "refused"));
        }
        let hex = |b: &[u8]| b.chunks_exact(32).map(difme_edge_core::integrity::hex).collect::<Vec<_>>();
        let mut doc = self.0.doc.lock().unwrap();
        let a = replicate(&Request {
            wallet_id: &r.client_id, currency: "INR", doc: doc.as_deref(), device: &r.device_id, changes: &r.automerge_changes,
            heads: &hex(&r.wallet_heads), grants: &self.0.grants.lock().unwrap(), balance: 900_000, max: 32 * 1024, renew_over: 1 << 20,
        }).map_err(|e| tonic::Status::invalid_argument(e.to_string()))?;
        *doc = Some(a.doc);
        let outcomes = self.0.outcomes.lock().unwrap();
        let at = r.position as usize;
        let page: Vec<_> = outcomes.iter().skip(at).take(1).map(|(id, s)| PaymentOutcome { idempotency_key: id.clone(), status: s.to_string() }).collect();
        let position = (at + page.len()) as i64;
        let heads = a.heads.iter().flat_map(|h| difme_edge_core::integrity::unhex(h).unwrap()).collect();
        let answer = RehydrateResponse {
            snapshot_complete: position as usize == outcomes.len(), outcomes: page, position,
            wallet: Some(WalletUpdate { changes: a.changes, heads, complete: a.complete }),
        };
        Ok(tonic::Response::new(Box::pin(tokio_stream::iter([Ok(answer)]))))
    }
}

async fn start_rehydration(missed: Arc<Missed>) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(tonic::transport::Server::builder()
        .add_service(RehydrationServiceServer::new(Rehydration(missed)))
        .serve_with_incoming(tokio_stream::wrappers::TcpListenerStream::new(listener)));
    format!("http://{addr}")
}

async fn start_hub_of(core: Arc<FakeCore>, options: difme_quinn_hub::HubOptions) -> (HubEndpoint, Arc<difme_quinn_hub::State>) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(tonic::transport::Server::builder()
        .add_service(PaymentCommandServiceServer::new(Core(core)))
        .serve_with_incoming(tokio_stream::wrappers::TcpListenerStream::new(listener)));
    let state = difme_quinn_hub::State::with_options(&format!("http://{addr}"), options).unwrap();
    let server = difme_quinn_hub::bind_quic("127.0.0.1:0".parse().unwrap(), None).unwrap();
    let hub = HubEndpoint { addr: server.endpoint.local_addr().unwrap().to_string(), server_name: "localhost".into(), trusted_certs_der: vec![server.cert_der.clone()] };
    tokio::spawn(difme_quinn_hub::serve_quic(server.endpoint, state.clone()));
    (hub, state)
}

fn device(genesis: &[u8], grant: i64) -> (Wallet, SoftwareTee) {
    let mut hub = Wallet::open(genesis, HUB).unwrap();
    hub.grant("dev-1", grant).unwrap();
    let mut w = Wallet::open(genesis, "dev-1").unwrap();
    w.merge(&mut hub).unwrap();
    (w, SoftwareTee::generate("dev-1").unwrap())
}

fn pay(w: &mut Wallet, tee: &SoftwareTee, amount: i64) -> String {
    let intent = PaymentIntent::new("w1", "dev-1", "merchant-7", amount, "INR");
    w.record_payment(&intent, &tee::sign_intent(tee, &intent).unwrap()).unwrap();
    intent.id
}

#[tokio::test]
async fn offline_payments_sync_through_the_hub() {
    let core = Arc::new(FakeCore::default());
    let (hub, hub_state) = start_hub(core.clone()).await;
    let genesis = Wallet::genesis("w1", "INR", 1_000_000);
    let (mut w, tee) = device(&genesis, 200_000);
    let rules = RuleEngine::offline_limit().unwrap();
    let before = Wallet::open(&w.save(), HUB).unwrap().save();

    let ok = pay(&mut w, &tee, 12_000);
    let fraud = pay(&mut w, &tee, 5_013);
    assert_eq!(w.offline_spent("dev-1"), 17_013);

    let client = HubClient::connect(&hub).await.unwrap();
    let report = sync::sync_pending(&mut w, &tee, &rules, &NoModel, &client).await;
    assert_eq!((report.attempted, report.accepted, report.rejected, report.retry_later), (2, 1, 1, 0), "{report:?}");
    assert_eq!(w.payment(&ok).unwrap().status, PaymentStatus::Accepted);
    assert_eq!(w.payment(&fraud).unwrap().status, PaymentStatus::RejectedFraud);
    assert_eq!(w.offline_spent("dev-1"), 0);
    assert!(w.pending("dev-1").is_empty());

    // What reached the core: idempotency key = payment id, evidence signed by the device key and bound to the
    // intent, and a CRDT delta that rehydrates the payment on a replica holding the earlier state.
    let reqs = core.requests.lock().unwrap().clone();
    let r = reqs.iter().find(|r| r.idempotency_key == ok).unwrap();
    assert_eq!(r.debit_account_id, "w1");
    assert_eq!(r.credit_account_id, "merchant-7");
    assert_eq!(r.amount.as_ref().unwrap().amount_minor, 12_000);
    assert_eq!(r.channel, 1, "CHANNEL_MOBILE");
    assert_eq!(r.trace_id.len(), 32);
    let payload = tee::verify_sign1(&r.attestation_token, &tee.public_key_sec1()).unwrap();
    let intent_b3 = w.payment(&ok).unwrap().intent_b3;
    assert_eq!(tee::claim(&payload, tee::claims::INTENT_B3).unwrap().as_text().unwrap(), intent_b3);
    let mut mirror = Wallet::open(&before, HUB).unwrap();
    mirror.apply(&r.crdt_delta).unwrap();
    assert_eq!(mirror.payment(&ok).unwrap().amount_minor, 12_000);

    // A retried payment (e.g. the answer was lost) is deduplicated by the core.
    let mut req = sync::build_request(&mut w, &tee, &rules, &NoModel, None, &ok).unwrap();
    req.trace_id = "retry".into();
    assert_eq!(client.submit(&req).await.unwrap().status(), sync::proto::submit_payment_response::Status::Duplicate);
    client.close().await;
    assert_eq!(hub_state.metrics.accepted_total.load(Relaxed), 1);
    assert_eq!(hub_state.metrics.duplicate_total.load(Relaxed), 1);
    assert_eq!(hub_state.metrics.rejected_total.load(Relaxed), 1);
}

/// A model that always answers the same.
struct Fixed(f32);

impl difme_edge_core::ml::FraudModel for Fixed {
    fn score(&self, _: &difme_edge_core::ml::Features) -> f32 {
        self.0
    }

    fn name(&self) -> &str {
        "fixed-1"
    }
}

#[tokio::test]
async fn core_hears_from_the_hub_whether_the_device_is_genuine() {
    let core = Arc::new(FakeCore::default());
    let (mut w, tee) = device(&Wallet::genesis("w1", "INR", 1_000_000), 100_000);
    let rules = RuleEngine::offline_limit().unwrap();
    let (hub, state) = start_hub_with(core.clone(), Some(start_verifier(&tee, rules.sha256()).await)).await;
    let client = HubClient::connect(&hub).await.unwrap();
    let seen = |id: &str| core.requests.lock().unwrap().iter().rev().find(|r| r.idempotency_key == id).unwrap().clone();

    // Two payments, two nonces, both genuine; the score names its model.
    let (a, b) = (pay(&mut w, &tee, 1_000), pay(&mut w, &tee, 2_000));
    let report = sync::sync_pending(&mut w, &tee, &rules, &Fixed(0.25), &client).await;
    assert_eq!(report.accepted, 2, "{report:?}");
    assert!(seen(&a).attested && seen(&b).attested);
    assert_ne!(seen(&a).attestation_nonce, seen(&b).attestation_nonce);
    assert_eq!((seen(&a).device_id.as_str(), seen(&a).edge_fraud_score, seen(&a).score_model.as_str()), ("dev-1", 0.25, "fixed-1"));

    // The device's own word counts for nothing: a spent nonce, no evidence at all, a nonce it made up.
    let mut replay = sync::proto::SubmitPaymentRequest::decode(seen(&a).encode_to_vec().as_slice()).unwrap();
    replay.attested = true;
    client.submit(&replay).await.unwrap();
    assert!(!seen(&a).attested, "a nonce is good once");
    replay.attestation_token.clear();
    client.submit(&replay).await.unwrap();
    assert!(!seen(&a).attested, "no evidence");
    let c = pay(&mut w, &tee, 3_000);
    let mut own = sync::build_request(&mut w, &tee, &rules, &NoModel, None, &c).unwrap();
    assert_eq!(own.score_model, "", "no model ran");
    own.attested = true;
    client.submit(&own).await.unwrap();
    assert!(!seen(&c).attested, "not the verifier's nonce");
    client.close().await;

    let s = &state.appraiser.stats;
    assert_eq!((s.trusted_total.load(Relaxed), s.refused_total.load(Relaxed), s.absent_total.load(Relaxed)), (2, 2, 1));
}

#[tokio::test]
async fn a_verifier_that_is_down_stops_no_payment() {
    let core = Arc::new(FakeCore::default());
    let (hub, state) = start_hub_with(core.clone(), Some("http://127.0.0.1:1".into())).await;
    let (mut w, tee) = device(&Wallet::genesis("w1", "INR", 1_000_000), 100_000);
    pay(&mut w, &tee, 1_000);
    let client = HubClient::connect(&hub).await.unwrap();
    let report = sync::sync_pending(&mut w, &tee, &RuleEngine::offline_limit().unwrap(), &NoModel, &client).await;
    client.close().await;
    assert_eq!(report.accepted, 1, "{report:?}");
    assert!(!core.requests.lock().unwrap()[0].attested);
    assert_eq!(state.appraiser.stats.unavailable_total.load(Relaxed), 1);
}

#[tokio::test]
async fn core_outage_keeps_payments_pending_until_the_next_sync() {
    let core = Arc::new(FakeCore::default());
    let (hub, _) = start_hub(core.clone()).await;
    let (mut w, tee) = device(&Wallet::genesis("w1", "INR", 1_000_000), 100_000);
    let rules = RuleEngine::offline_limit().unwrap();
    let id = pay(&mut w, &tee, 3_000);

    core.down.store(true, Relaxed);
    let client = HubClient::connect(&hub).await.unwrap();
    let report = sync::sync_pending(&mut w, &tee, &rules, &NoModel, &client).await;
    assert_eq!((report.attempted, report.retry_later), (1, 1), "{report:?}");
    assert!(report.last_error.unwrap().contains("unavailable"));
    assert_eq!(w.payment(&id).unwrap().status, PaymentStatus::Pending);

    // a phone its owner has not registered is told so, and the payment waits for that
    core.down.store(false, Relaxed);
    core.stranger.store(true, Relaxed);
    let report = sync::sync_pending(&mut w, &tee, &rules, &NoModel, &client).await;
    assert_eq!((report.attempted, report.retry_later), (1, 1), "{report:?}");
    assert!(report.last_error.unwrap().contains("does not know this phone"));
    assert_eq!(w.payment(&id).unwrap().status, PaymentStatus::Pending);

    core.stranger.store(false, Relaxed);
    let report = sync::sync_pending(&mut w, &tee, &rules, &NoModel, &client).await;
    assert_eq!(report.accepted, 1, "{report:?}");
    assert_eq!(w.payment(&id).unwrap().status, PaymentStatus::Accepted);
    client.close().await;
}

#[tokio::test]
async fn edge_core_end_to_end_with_persistence() {
    let core = Arc::new(FakeCore::default());
    let (hub, _) = start_hub(core.clone()).await;
    let dir = std::env::temp_dir().join(format!("difme-edge-test-{}", uuid_like()));
    let cfg = EdgeConfig { data_dir: Some(dir.clone()), hub: Some(hub), ..Default::default() };

    let mut edge = EdgeCore::open(cfg.clone()).unwrap();
    let s = edge.status();
    assert_eq!((s.ledger_balance, s.rights_available), (difme_edge_core::DEMO_BALANCE, difme_edge_core::DEMO_GRANT));
    let p = edge.pay_offline("merchant-1", 25_000).unwrap();
    assert!(matches!(edge.pay_offline("merchant-1", 60_000), Err(difme_edge_core::Error::RuleDenied(_))));
    let att = edge.attestation().unwrap();
    assert!(att.self_check);
    assert_eq!(att.security_level, "SOFTWARE");

    // Simulated NFC tap returns the armed signed intent.
    let select = [&[0x00, 0xA4, 0x04, 0x00, 7][..], difme_edge_core::hce::AID, &[0]].concat();
    assert_eq!(edge.hce_apdu(&select), vec![0x90, 0x00]);
    let resp = edge.hce_apdu(&[0x80, 0xCA, 0x00, 0x01, 0x00]);
    assert_eq!(&resp[resp.len() - 2..], &[0x90, 0x00]);
    tee::verify_sign1(&resp[..resp.len() - 2], &edge.tee().public_key_sec1()).unwrap();
    let key = edge.tee().public_key_sec1();
    drop(edge);

    // Restart: same key, same pending payment.
    let mut edge = EdgeCore::open(cfg).unwrap();
    assert_eq!(edge.tee().public_key_sec1(), key);
    assert_eq!(edge.status().pending_count, 1);
    let report = edge.sync().await.unwrap();
    assert_eq!(report.accepted, 1, "{report:?}");
    assert_eq!(edge.wallet().payment(&p.id).unwrap().status, PaymentStatus::Accepted);
    assert_eq!(edge.status().last_sync.unwrap().accepted, 1);
    std::fs::remove_dir_all(dir).unwrap();
}

#[tokio::test]
async fn a_phone_hears_of_what_became_of_its_payments() {
    const ACCOUNT: &str = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";
    const SHOP: &str = "5f8b9c1d-2e3f-3a4b-9c5d-6e7f8a9b0c1d";
    let missed = Arc::new(Missed::default());
    let options = difme_quinn_hub::HubOptions { rehydration_url: Some(start_rehydration(missed.clone()).await), ..Default::default() };
    let (hub, state) = start_hub_of(Arc::new(FakeCore::default()), options).await;
    let dir = std::env::temp_dir().join(format!("difme-edge-missed-{}", uuid_like()));
    let hub_again = hub.clone();
    let cfg = EdgeConfig { data_dir: Some(dir.clone()), hub: Some(hub), ..Default::default() };
    let mut edge = EdgeCore::open(cfg.clone()).unwrap();
    edge.sync().await.unwrap();
    assert!(missed.asked.lock().unwrap().is_empty(), "a demonstration wallet has no account to ask for");
    edge.link(ACCOUNT).unwrap();
    let me = edge.registration().unwrap().0;

    // nothing set aside: nothing to spend; then what the bank holds in reserve arrives, with the real balance
    edge.sync().await.unwrap();
    assert_eq!((edge.status().rights_available, edge.status().ledger_balance), (0, 900_000));
    assert!(edge.pay_offline(SHOP, 100).is_err());
    missed.grants.lock().unwrap().insert(me.clone(), 50_000);
    edge.sync().await.unwrap();
    assert_eq!(edge.status().rights_available, 50_000);
    let [settles, refused, lost] = [10_000, 20_000, 5_013].map(|amount| edge.pay_offline(SHOP, amount).unwrap().id);

    let r = edge.sync().await.unwrap();
    assert_eq!((r.accepted, r.rejected, r.refused_later, r.catch_up_error), (2, 1, 0, None));
    let bank = || Wallet::open(missed.doc.lock().unwrap().as_ref().unwrap(), HUB).unwrap();
    assert_eq!(bank().heads(), edge.wallet().heads());
    assert_eq!(edge.status().rights_available, 20_000, "what was turned down can be spent again");

    // the ledger has decided since: one paid, one refused; the rest is not about this phone's payments
    *missed.outcomes.lock().unwrap() = vec![(refused.clone(), "ACCEPTED"), (settles.clone(), "COMPLETED"), ("another phone's".into(), "REJECTED"), (lost.clone(), "REJECTED"), (refused.clone(), "REJECTED"), (settles.clone(), "UNHEARD")];
    missed.asked.lock().unwrap().clear();
    let r = edge.sync().await.unwrap();
    assert_eq!((r.refused_later, r.catch_up_error), (2, None));
    let status = |edge: &mut EdgeCore, id: &str| edge.wallet().payment(id).unwrap().status;
    assert_eq!([&settles, &refused, &lost].map(|id| status(&mut edge, id)), [PaymentStatus::Settled, PaymentStatus::Refused, PaymentStatus::Refused]);
    assert_eq!(edge.status().rights_available, 40_000);
    assert_eq!(bank().rights(&me), 40_000, "the bank has the same wallet");
    assert_eq!(missed.asked.lock().unwrap().iter().map(|a| a.position).max(), Some(5), "confirmed once applied");

    // given back: gone here at once, and the bank hears of it
    edge.give_back(15_000).unwrap();
    assert!(edge.give_back(25_001).is_err());
    edge.sync().await.unwrap();
    assert_eq!((bank().transferred(&me, HUB), edge.status().rights_available), (15_000, 25_000));

    // position and wallet are kept: after a restart nothing goes or comes twice
    drop(edge);
    let mut edge = EdgeCore::open(cfg.clone()).unwrap();
    missed.asked.lock().unwrap().clear();
    assert_eq!(edge.sync().await.unwrap().refused_later, 0);
    let asked = missed.asked.lock().unwrap().clone();
    assert_eq!((asked.len(), asked[0].position, asked[0].automerge_changes.len()), (1, 6, 0));
    // a lost record of how far it got: everything again, to no effect
    std::fs::write(dir.join("progress.sealed"), b"x").unwrap();
    let mut edge = EdgeCore::open(cfg).unwrap();
    assert_eq!(edge.sync().await.unwrap().refused_later, 0);
    assert_eq!(edge.status().rights_available, 25_000);

    // the bank starts the document anew: the phone takes it, with a payment that only the phone knows of
    let unseen = edge.pay_offline(SHOP, 1_000).unwrap().id;
    let new = bank().renewed(difme_edge_core::wallet::now_ms() + 1, 0).unwrap().save();
    *missed.doc.lock().unwrap() = Some(new);
    let r = edge.sync().await.unwrap();
    assert_eq!((r.accepted, r.catch_up_error), (1, None));
    assert_eq!(status(&mut edge, &unseen), PaymentStatus::Accepted);
    assert_eq!((edge.wallet().payments().len(), edge.status().rights_available, bank().rights(&me)), (1, 24_000, 24_000));
    assert_eq!(bank().heads(), edge.wallet().heads());
    drop(edge);
    let mut edge = EdgeCore::open(EdgeConfig { data_dir: Some(dir.clone()), hub: Some(hub_again), ..Default::default() }).unwrap();
    assert_eq!(edge.sync().await.unwrap().catch_up_error, None);
    assert_eq!((edge.wallet().payments().len(), edge.status().rights_available), (1, 24_000));

    // a phone the bank no longer answers still delivers what it signed
    let last = edge.pay_offline(SHOP, 1_000).unwrap().id;
    *missed.refuse.lock().unwrap() = Some(tonic::Code::PermissionDenied);
    assert_eq!(edge.sync().await.unwrap().accepted, 1);
    assert_eq!(status(&mut edge, &last), PaymentStatus::Accepted);
    // it knows now that it was removed; linked again, it waits for the bank's word: its reserve went back meanwhile
    assert!(edge.pay_offline(SHOP, 100).is_err());
    edge.registration().unwrap();
    edge.link(ACCOUNT).unwrap();
    *missed.refuse.lock().unwrap() = None;
    missed.grants.lock().unwrap().insert(me.clone(), 27_000);
    assert!(edge.pay_offline(SHOP, 100).is_err());
    edge.sync().await.unwrap();
    assert_eq!(edge.status().rights_available, 0);
    for (code, why) in [(tonic::Code::PermissionDenied, "does not know this phone"), (tonic::Code::FailedPrecondition, "clock"), (tonic::Code::Unavailable, "unavailable")] {
        *missed.refuse.lock().unwrap() = Some(code);
        let r = edge.sync().await.unwrap();
        assert!(r.catch_up_error.unwrap().contains(why));
        assert_eq!(r.last_error, None, "the payments are another matter");
    }
    assert_eq!(state.metrics.catch_ups_failed_total.load(Relaxed), 4);
    std::fs::remove_dir_all(dir).unwrap();
}

#[tokio::test]
async fn sync_without_a_hub_reports_instead_of_failing() {
    let mut edge = EdgeCore::open(EdgeConfig::default()).unwrap();
    edge.pay_offline("m", 100).unwrap();
    let r = edge.sync().await.unwrap();
    assert_eq!(r.attempted, 0);
    assert!(r.last_error.unwrap().contains("no hub configured"));
    assert_eq!(edge.status().pending_count, 1);
}

fn uuid_like() -> String {
    let mut b = [0u8; 8];
    getrandom::fill(&mut b).unwrap();
    difme_edge_core::integrity::hex(&b)
}
