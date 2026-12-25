//! DIFME QUIC hub (PDF §5.2). Edge devices open a QUIC connection (ALPN `difme/1`) and send one payment per
//! bidirectional stream: a 4-byte big-endian length, then a protobuf `SubmitPaymentRequest`. The hub forwards it to
//! the core's `PaymentCommandService` over gRPC and answers on the same stream with the length-prefixed
//! `SubmitPaymentResponse`. A stream that starts with an empty frame asks for an attestation challenge instead (see
//! `attest`); one that starts with two carries a phone's request for the events its account missed, relayed to
//! rehydration-svc and answered with as many frames as there are (`handle_catch_up`). Unidirectional streams carry device telemetry (see `telemetry`). Every outcome, telemetry
//! record and session change is published to the live dashboards (`dashboard`, server-sent events).
//!
//! Parts (README row 5.2): `session` (admission, per-device activity, in-flight coalescing by idempotency key),
//! `bridge` (tonic gRPC client to the core with retries, deadlines, trace propagation and a circuit breaker),
//! `telemetry` (relay to OTLP/HTTP logs), `dashboard` (topics, replay on reconnect). The local QUIC relay for the
//! scenario D proxy chain is the `quic-relay` crate next to this one.

pub mod attest;
pub mod bridge;
pub mod dashboard;
pub mod session;
pub mod telemetry;

pub mod proto {
    tonic::include_proto!("difme.payments.v1");
}

use bridge::{BridgeConfig, GrpcBridge};
use dashboard::{DashboardRelay, TOPIC_PAYMENTS, TOPIC_SESSIONS, TOPIC_TELEMETRY};
use proto::payment_command_service_client::PaymentCommandServiceClient;
use proto::rehydration_service_client::RehydrationServiceClient;
use proto::{DeviceChallengeRequest, RehydrateRequest, SubmitPaymentRequest, SubmitPaymentResponse};
use prost::Message;
use session::{Claim, SessionConfig, SessionManager};
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, AtomicU64, Ordering::Relaxed};
use telemetry::{TelemetryConfig, TelemetryRecord, TelemetryRelay, TelemetrySink};
use tonic::transport::{Channel, Endpoint};

/// Stream reset code: the core could not be reached (or its circuit is open); the device retries with the same key.
pub const RESET_CORE_UNAVAILABLE: u32 = 1;
/// A payment plug-in (ADR-016) refused the payment, or could not decide (trap, deadline, bad answer): fail closed.
pub const RESET_POLICY_REFUSED: u32 = 2;
/// Core takes no payments for this account from this device (its owner has not registered it at the bank, or has
/// removed it): sending the payment again does not help. 3 is not used.
pub const RESET_DEVICE_UNKNOWN: u32 = 4;
/// The time in a phone's signed request is too far from core's.
pub const RESET_CLOCK: u32 = 5;
/// A phone's catch-up is over by then, or it asks again from where it got to.
const CATCH_UP_DEADLINE: std::time::Duration = std::time::Duration::from_secs(20);

pub const ALPN: &[u8] = b"difme/1";
/// Largest frame accepted from a device; a payment request is a few hundred bytes.
pub const MAX_FRAME: usize = 64 * 1024;

/// A Prometheus histogram of seconds over fixed bounds.
#[derive(Default)]
pub struct Times {
    buckets: [AtomicU64; BOUNDS_MS.len()],
    count: AtomicU64,
    sum_us: AtomicU64,
}

/// From a phone beside the hub to a poor mobile network.
const BOUNDS_MS: [u64; 10] = [5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000];

impl Times {
    pub fn record(&self, t: std::time::Duration) {
        if let Some(i) = BOUNDS_MS.iter().position(|b| t <= std::time::Duration::from_millis(*b)) {
            self.buckets[i].fetch_add(1, Relaxed);
        }
        self.count.fetch_add(1, Relaxed);
        self.sum_us.fetch_add(t.as_micros() as u64, Relaxed);
    }

    fn render(&self, name: &str) -> String {
        let mut out = format!("# TYPE {name} histogram\n");
        let mut upto = 0;
        for (b, n) in BOUNDS_MS.iter().zip(&self.buckets) {
            upto += n.load(Relaxed);
            out += &format!("{name}_bucket{{le=\"{}\"}} {upto}\n", *b as f64 / 1000.0);
        }
        let all = self.count.load(Relaxed).max(upto);
        out + &format!("{name}_bucket{{le=\"+Inf\"}} {all}\n{name}_sum {}\n{name}_count {all}\n", self.sum_us.load(Relaxed) as f64 / 1e6)
    }
}

/// Counters exported at /metrics. Hand-rolled atomics instead of a metrics crate: a few bytes, no allocation.
#[derive(Default)]
pub struct Metrics {
    pub connections_open: AtomicI64,
    pub streams_total: AtomicU64,
    pub accepted_total: AtomicU64,
    pub duplicate_total: AtomicU64,
    pub rejected_total: AtomicU64,
    pub errors_total: AtomicU64,
    pub catch_ups_total: AtomicU64,
    pub catch_ups_failed_total: AtomicU64,
    /// From a phone's first packet to an open connection.
    pub handshake: Times,
    /// The way to the phone and back, as the connection knew it when it ended.
    pub round_trip: Times,
    /// From a payment's stream to the end of its answer, core included.
    pub payment: Times,
    pub packets_sent: AtomicU64,
    pub packets_lost: AtomicU64,
}

impl Metrics {
    pub fn render(&self) -> String {
        format!(
            "# TYPE difme_hub_connections_open gauge\ndifme_hub_connections_open {}\n\
             # TYPE difme_hub_streams_total counter\ndifme_hub_streams_total {}\n\
             # TYPE difme_hub_payments_total counter\n\
             difme_hub_payments_total{{outcome=\"accepted\"}} {}\n\
             difme_hub_payments_total{{outcome=\"duplicate\"}} {}\n\
             difme_hub_payments_total{{outcome=\"rejected\"}} {}\n\
             # TYPE difme_hub_errors_total counter\ndifme_hub_errors_total {}\n\
             # TYPE difme_hub_catch_ups_total counter\n\
             difme_hub_catch_ups_total{{outcome=\"answered\"}} {}\n\
             difme_hub_catch_ups_total{{outcome=\"failed\"}} {}\n\
             # TYPE difme_hub_quic_packets_sent_total counter\ndifme_hub_quic_packets_sent_total {}\n\
             # TYPE difme_hub_quic_packets_lost_total counter\ndifme_hub_quic_packets_lost_total {}\n{}{}{}",
            self.connections_open.load(Relaxed),
            self.streams_total.load(Relaxed),
            self.accepted_total.load(Relaxed),
            self.duplicate_total.load(Relaxed),
            self.rejected_total.load(Relaxed),
            self.errors_total.load(Relaxed),
            self.catch_ups_total.load(Relaxed),
            self.catch_ups_failed_total.load(Relaxed),
            self.packets_sent.load(Relaxed),
            self.packets_lost.load(Relaxed),
            self.handshake.render("difme_hub_quic_handshake_seconds"),
            self.round_trip.render("difme_hub_quic_round_trip_seconds"),
            self.payment.render("difme_hub_payment_seconds")
        )
    }
}

/// Tunables for `State::with_options`; `Default` matches `State::new`.
#[derive(Clone, Default)]
pub struct HubOptions {
    pub sessions: SessionConfig,
    pub bridge: BridgeConfig,
    pub telemetry: TelemetryConfig,
    /// None: telemetry reaches only the dashboards and the counters.
    pub telemetry_sink: Option<Arc<dyn TelemetrySink>>,
    /// The attestation verifier's gRPC endpoint. None: no payment counts as attested.
    pub attestation_url: Option<String>,
    /// rehydration-svc's gRPC endpoint. None: phones can't catch up here.
    pub rehydration_url: Option<String>,
    /// Dashboard events kept for reconnecting subscribers (0 = 256).
    pub dashboard_replay: usize,
    /// WASI plug-ins (ADR-016) that serve `check-payment`: each must allow a payment before it reaches core.
    pub plugins: Vec<Arc<difme_wasi_host::Plugin>>,
}

/// Shared by the QUIC and HTTP sides.
pub struct State {
    pub metrics: Metrics,
    /// Live-dashboard relay: payments, telemetry and session topics, replayable by event id.
    pub dashboard: DashboardRelay,
    pub sessions: Arc<SessionManager>,
    pub bridge: GrpcBridge,
    pub appraiser: attest::Appraiser,
    pub telemetry: TelemetryRelay,
    pub core: PaymentCommandServiceClient<Channel>,
    pub rehydration: Option<RehydrationServiceClient<Channel>>,
    pub plugins: Vec<Arc<difme_wasi_host::Plugin>>,
    pub plugin_refusals: AtomicU64,
}

impl State {
    /// `core_url` is the gRPC endpoint (h2c), e.g. http://quarkus-cmd-svc.core-platform.svc:9000. Connects lazily.
    pub fn new(core_url: &str) -> Result<Arc<Self>, Box<dyn std::error::Error + Send + Sync>> {
        Self::with_options(core_url, HubOptions::default())
    }

    /// Call from inside a Tokio runtime when a telemetry sink is given (its batching task is spawned here).
    pub fn with_options(core_url: &str, opts: HubOptions) -> Result<Arc<Self>, Box<dyn std::error::Error + Send + Sync>> {
        let channel = Endpoint::from_shared(core_url.to_string())?
            .connect_timeout(std::time::Duration::from_secs(2))
            .timeout(std::time::Duration::from_secs(5))
            .connect_lazy();
        let core = PaymentCommandServiceClient::new(channel);
        let rehydration = match &opts.rehydration_url {
            Some(url) => Some(RehydrationServiceClient::new(
                Endpoint::from_shared(url.clone())?.connect_timeout(std::time::Duration::from_secs(2)).timeout(CATCH_UP_DEADLINE).connect_lazy(),
            )),
            None => None,
        };
        Ok(Arc::new(State {
            metrics: Metrics::default(),
            dashboard: DashboardRelay::new(if opts.dashboard_replay == 0 { 256 } else { opts.dashboard_replay }),
            sessions: SessionManager::new(opts.sessions),
            bridge: GrpcBridge::new(core.clone(), opts.bridge),
            appraiser: attest::Appraiser::new(opts.attestation_url.as_deref())?,
            telemetry: TelemetryRelay::new(opts.telemetry_sink, opts.telemetry),
            core,
            rehydration,
            plugins: opts.plugins.into_iter().filter(|p| p.serves("check-payment")).collect(),
            plugin_refusals: AtomicU64::new(0),
        }))
    }

    /// Everything exported at /metrics.
    pub fn render_metrics(&self) -> String {
        let s = &self.sessions;
        format!(
            "{}{}{}{}# TYPE difme_hub_sessions_active gauge\ndifme_hub_sessions_active {}\n\
             # TYPE difme_hub_sessions_opened_total counter\ndifme_hub_sessions_opened_total {}\n\
             # TYPE difme_hub_sessions_refused_total counter\ndifme_hub_sessions_refused_total {}\n\
             # TYPE difme_hub_payments_coalesced_total counter\ndifme_hub_payments_coalesced_total {}\n\
             # TYPE difme_hub_dashboard_subscribers gauge\ndifme_hub_dashboard_subscribers {}\n\
             # TYPE difme_hub_dashboard_events_total counter\ndifme_hub_dashboard_events_total {}\n\
             # TYPE difme_hub_plugin_refusals_total counter\ndifme_hub_plugin_refusals_total {}\n",
            self.metrics.render(),
            self.bridge.render_metrics(),
            self.appraiser.render_metrics(),
            self.telemetry.render_metrics(),
            s.active(),
            s.opened_total.load(Relaxed),
            s.refused_total.load(Relaxed),
            s.coalesced_total.load(Relaxed),
            self.dashboard.subscribers(),
            self.dashboard.published_total.load(Relaxed),
            self.plugin_refusals.load(Relaxed)
        )
    }
}

/// A QUIC endpoint plus the certificate it presents (dev: self-signed, so clients and tests can pin it).
pub struct QuicServer {
    pub endpoint: quinn::Endpoint,
    pub cert_der: Vec<u8>,
}

/// Binds the QUIC endpoint. Without a certificate pair a self-signed one is generated (dev and tests); a cluster mounts
/// one from its own CA, which the phones trust (HUB_TLS_CERT, HUB_TLS_KEY).
pub fn bind_quic(addr: SocketAddr, cert_and_key: Option<(Vec<u8>, Vec<u8>)>) -> Result<QuicServer, Box<dyn std::error::Error + Send + Sync>> {
    let (cert_der, key_der) = match cert_and_key {
        Some(pair) => pair,
        None => {
            let ck = rcgen::generate_simple_self_signed(vec!["quinn-hub".into(), "localhost".into()])?;
            (ck.cert.der().to_vec(), ck.signing_key.serialize_der())
        }
    };
    bind_quic_identity(
        addr,
        vec![rustls::pki_types::CertificateDer::from(cert_der)],
        rustls::pki_types::PrivateKeyDer::Pkcs8(key_der.into()),
    )
}

/// Reads a PEM certificate chain and private key (PKCS#8, PKCS#1 or SEC1), e.g. a cert-manager `kubernetes.io/tls`
/// Secret mounted as files.
pub fn load_pem_identity(
    cert_path: &str,
    key_path: &str,
) -> Result<(Vec<rustls::pki_types::CertificateDer<'static>>, rustls::pki_types::PrivateKeyDer<'static>), Box<dyn std::error::Error + Send + Sync>> {
    use rustls::pki_types::pem::PemObject;
    let chain = rustls::pki_types::CertificateDer::pem_file_iter(cert_path)?.collect::<Result<Vec<_>, _>>()?;
    if chain.is_empty() {
        return Err(format!("{cert_path}: no certificate").into());
    }
    Ok((chain, rustls::pki_types::PrivateKeyDer::from_pem_file(key_path)?))
}

/// Reads every certificate in a PEM file into a root store (the CA a client trusts).
pub fn load_pem_roots(path: &str) -> Result<rustls::RootCertStore, Box<dyn std::error::Error + Send + Sync>> {
    use rustls::pki_types::pem::PemObject;
    let mut roots = rustls::RootCertStore::empty();
    for cert in rustls::pki_types::CertificateDer::pem_file_iter(path)? {
        roots.add(cert?)?;
    }
    if roots.is_empty() {
        return Err(format!("{path}: no certificate").into());
    }
    Ok(roots)
}

/// Binds the QUIC endpoint with a given certificate chain (leaf first) and key.
pub fn bind_quic_identity(
    addr: SocketAddr,
    chain: Vec<rustls::pki_types::CertificateDer<'static>>,
    key: rustls::pki_types::PrivateKeyDer<'static>,
) -> Result<QuicServer, Box<dyn std::error::Error + Send + Sync>> {
    let cert_der = chain.first().ok_or("empty certificate chain")?.to_vec();
    Ok(QuicServer { endpoint: quinn::Endpoint::server(server_config(chain, key)?, addr)?, cert_der })
}

/// Reads the PEM pair again every `period` and serves new connections with it once it changed (cert-manager renews the
/// Secret in place). A pair that can't be read, as in the middle of an update, leaves the current one in use.
pub async fn follow_pem_identity(endpoint: quinn::Endpoint, cert_path: String, key_path: String, period: std::time::Duration) {
    let read = || (std::fs::read(&cert_path).ok(), std::fs::read(&key_path).ok());
    let mut current = read();
    loop {
        tokio::time::sleep(period).await;
        let found = read();
        if found == current {
            continue;
        }
        match load_pem_identity(&cert_path, &key_path).and_then(|(chain, key)| server_config(chain, key)) {
            Ok(config) => {
                endpoint.set_server_config(Some(config));
                current = found;
                eprintln!("quinn-hub: renewed certificate in use");
            }
            Err(e) => eprintln!("quinn-hub: changed certificate not used: {e}"),
        }
    }
}

fn server_config(
    chain: Vec<rustls::pki_types::CertificateDer<'static>>,
    key: rustls::pki_types::PrivateKeyDer<'static>,
) -> Result<quinn::ServerConfig, Box<dyn std::error::Error + Send + Sync>> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let mut tls = rustls::ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_single_cert(chain, key)?;
    tls.alpn_protocols = vec![ALPN.to_vec()];
    let mut server = quinn::ServerConfig::with_crypto(Arc::new(quinn::crypto::rustls::QuicServerConfig::try_from(tls)?));
    let mut transport = quinn::TransportConfig::default();
    transport
        .max_concurrent_bidi_streams(64u32.into())          // per device: bounded in-flight payments
        .max_concurrent_uni_streams(16u32.into())           // telemetry streams
        .keep_alive_interval(Some(std::time::Duration::from_secs(15)));
    server.transport_config(Arc::new(transport));
    Ok(server)
}

/// Accepts connections until the endpoint closes.
pub async fn serve_quic(endpoint: quinn::Endpoint, state: Arc<State>) {
    while let Some(incoming) = endpoint.accept().await {
        let state = state.clone();
        tokio::spawn(async move {
            let began = std::time::Instant::now();
            let Ok(conn) = incoming.await else { return };
            state.metrics.handshake.record(began.elapsed());
            let guard = match state.sessions.open(conn.remote_address()) {
                Ok(g) => g,
                Err(refused) => {
                    conn.close(quinn::VarInt::from_u32(refused.code()), refused.reason());
                    return;
                }
            };
            let session = guard.session.clone();
            state.metrics.connections_open.fetch_add(1, Relaxed);
            state.dashboard.publish(TOPIC_SESSIONS, format!(r#"{{"session":{},"event":"open"}}"#, session.id));
            loop {
                tokio::select! {
                    bi = conn.accept_bi() => {
                        let Ok((send, recv)) = bi else { break };
                        let (state, session) = (state.clone(), session.clone());
                        tokio::spawn(async move {
                            state.metrics.streams_total.fetch_add(1, Relaxed);
                            session.touch();
                            if handle_stream(send, recv, &state, &session).await.is_err() {
                                state.metrics.errors_total.fetch_add(1, Relaxed);
                            }
                        });
                    }
                    uni = conn.accept_uni() => {
                        let Ok(recv) = uni else { break };
                        let (state, session) = (state.clone(), session.clone());
                        tokio::spawn(async move {
                            state.metrics.streams_total.fetch_add(1, Relaxed);
                            if handle_telemetry(recv, &state, &session).await.is_err() {
                                state.metrics.errors_total.fetch_add(1, Relaxed);
                            }
                        });
                    }
                }
            }
            let path = conn.stats().path;
            state.metrics.round_trip.record(path.rtt);
            state.metrics.packets_sent.fetch_add(path.sent_packets, Relaxed);
            state.metrics.packets_lost.fetch_add(path.lost_packets, Relaxed);
            state.metrics.connections_open.fetch_sub(1, Relaxed);
            state.dashboard.publish(TOPIC_SESSIONS, format!(r#"{{"session":{},"event":"close"}}"#, session.id));
            drop(guard);
        });
    }
}

type BoxError = Box<dyn std::error::Error + Send + Sync>;

async fn handle_stream(mut send: quinn::SendStream, mut recv: quinn::RecvStream, state: &State, session: &session::Session) -> Result<(), BoxError> {
    let first = read_frame(&mut recv).await?;
    if first.is_empty() {
        let second = read_frame(&mut recv).await?;
        if second.is_empty() {
            return handle_catch_up(send, recv, state).await;
        }
        return handle_challenge(send, &second, state).await;
    }
    let began = std::time::Instant::now();
    let mut request = SubmitPaymentRequest::decode(first.as_slice())?;
    session.payments.fetch_add(1, Relaxed);
    // A retry of a payment that is still in flight (same idempotency key) waits for the first attempt's answer.
    let outcome = match state.sessions.claim(&request.idempotency_key) {
        Claim::Follower(rx) => session::wait(rx).await,
        Claim::Leader(claim) => {
            if let Err(why) = check_plugins(state, &request).await {
                state.plugin_refusals.fetch_add(1, Relaxed);
                claim.complete(Err(session::Refusal::new(RESET_POLICY_REFUSED, why.clone())));
                let _ = send.reset(quinn::VarInt::from_u32(RESET_POLICY_REFUSED));
                return Err(why.into());
            }
            request.attested = state.appraiser.appraise(&request).await;
            let outcome = match state.bridge.submit(request).await {
                Ok(r) => {
                    record(state, &r);
                    Ok(r.encode_to_vec())
                }
                Err(e) => {
                    let unknown = matches!(&e, bridge::BridgeError::Core(s) if s.code() == tonic::Code::PermissionDenied);
                    Err(session::Refusal::new(if unknown { RESET_DEVICE_UNKNOWN } else { RESET_CORE_UNAVAILABLE }, e.to_string()))
                }
            };
            claim.complete(outcome.clone());
            outcome
        }
    };
    match outcome {
        Ok(body) => {
            write_frame(&mut send, &body).await?;
            send.finish()?;
            state.metrics.payment.record(began.elapsed());
            Ok(())
        }
        Err(e) => {
            let _ = send.reset(quinn::VarInt::from_u32(e.reset));
            Err(e.why.into())
        }
    }
}

/// Relays the verifier's nonce. Without one the stream is reset and the device sends evidence the verifier will not
/// find fresh, so its payment counts as not attested.
async fn handle_challenge(mut send: quinn::SendStream, request: &[u8], state: &State) -> Result<(), BoxError> {
    let request = DeviceChallengeRequest::decode(request)?;
    match state.appraiser.challenge(&request.device_id).await {
        Ok(answer) => {
            write_frame(&mut send, &answer.encode_to_vec()).await?;
            send.finish()?;
            Ok(())
        }
        Err(e) => {
            let _ = send.reset(quinn::VarInt::from_u32(RESET_CORE_UNAVAILABLE));
            Err(e.into())
        }
    }
}

/// Relays a phone's request for missed events. Nothing is checked here: rehydration-svc has core check the phone's
/// signature against the phones its account's owner registered, so the hub can't read an account's events either.
async fn handle_catch_up(mut send: quinn::SendStream, mut recv: quinn::RecvStream, state: &State) -> Result<(), BoxError> {
    let request = RehydrateRequest::decode(read_frame(&mut recv).await?.as_slice())?;
    let relay = async {
        let mut client = state.rehydration.clone().ok_or_else(|| tonic::Status::unavailable("no rehydration service configured"))?;
        let mut answers = client.rehydrate(tokio_stream::once(request)).await?.into_inner();
        while let Some(answer) = answers.message().await? {
            write_frame(&mut send, &answer.encode_to_vec()).await.map_err(|e| tonic::Status::aborted(e.to_string()))?;
        }
        Ok::<_, tonic::Status>(())
    };
    let outcome = tokio::time::timeout(CATCH_UP_DEADLINE, relay).await.unwrap_or_else(|_| Err(tonic::Status::deadline_exceeded("catch-up")));
    match outcome {
        Ok(()) => {
            state.metrics.catch_ups_total.fetch_add(1, Relaxed);
            send.finish()?;
            Ok(())
        }
        Err(e) => {
            state.metrics.catch_ups_failed_total.fetch_add(1, Relaxed);
            let reset = match e.code() {
                tonic::Code::PermissionDenied | tonic::Code::InvalidArgument => RESET_DEVICE_UNKNOWN,
                tonic::Code::FailedPrecondition => RESET_CLOCK,
                _ => RESET_CORE_UNAVAILABLE,
            };
            let _ = send.reset(quinn::VarInt::from_u32(reset));
            Err(format!("catch-up: {:?} {}", e.code(), e.message()).into())
        }
    }
}

/// The payment as plug-ins see it (JSON; no attestation token or CRDT delta), run through every `check-payment`
/// plug-in on the blocking pool (fuel, deadline and memory limits apply per call). Fails closed: a refusal, a trap or
/// an answer without `"allow": true` stops the payment.
pub async fn check_plugins(state: &State, r: &SubmitPaymentRequest) -> Result<(), String> {
    if state.plugins.is_empty() {
        return Ok(());
    }
    let input = serde_json::json!({
        "idempotencyKey": r.idempotency_key, "debitAccountId": r.debit_account_id, "creditAccountId": r.credit_account_id,
        "amountMinor": r.amount.as_ref().map(|m| m.amount_minor).unwrap_or(0),
        "currency": r.amount.as_ref().map(|m| m.currency.clone()).unwrap_or_default(),
        "channel": r.channel, "edgeFraudScore": r.edge_fraud_score, "targetBank": r.target_bank,
    })
    .to_string();
    for p in &state.plugins {
        let (p, input) = (p.clone(), input.clone());
        let answer = tokio::task::spawn_blocking(move || p.call("check-payment", &input).map(|a| (p.describe().to_string(), a)))
            .await
            .map_err(|e| format!("plug-in task: {e}"))?;
        let (name, a) = answer.map_err(|e| format!("plug-in: {e}"))?;
        let v: serde_json::Value = serde_json::from_str(&a).map_err(|_| format!("{name}: answer is not JSON"))?;
        if v.get("allow") != Some(&serde_json::Value::Bool(true)) {
            return Err(format!("refused by {name}: {}", v.get("reason").and_then(|r| r.as_str()).unwrap_or("no reason given")));
        }
    }
    Ok(())
}

/// Reads telemetry frames until the device finishes the stream. An invalid record is counted and skipped; a frame
/// over the size limit ends the stream (the length can't be trusted to resynchronise).
async fn handle_telemetry(mut recv: quinn::RecvStream, state: &State, session: &session::Session) -> Result<(), BoxError> {
    loop {
        let mut len = [0u8; 4];
        match recv.read_exact(&mut len).await {
            Ok(()) => {}
            Err(quinn::ReadExactError::FinishedEarly(0)) => return Ok(()),
            Err(e) => return Err(e.into()),
        }
        let n = u32::from_be_bytes(len) as usize;
        if n > telemetry::MAX_TELEMETRY_FRAME {
            state.telemetry.stats.invalid_total.fetch_add(1, Relaxed);
            let _ = recv.stop(quinn::VarInt::from_u32(2));
            return Err(format!("telemetry frame of {n} bytes exceeds the limit").into());
        }
        let mut buf = vec![0u8; n];
        recv.read_exact(&mut buf).await?;
        session.touch();
        match telemetry::parse_record(&buf) {
            Ok(body) => {
                session.telemetry_records.fetch_add(1, Relaxed);
                let rec = TelemetryRecord { session: session.id, received_ms: session::now_ms(), body };
                if state.dashboard.subscribers() > 0 {
                    state.dashboard.publish(TOPIC_TELEMETRY, serde_json::to_string(&rec)?);
                }
                state.telemetry.push(rec);
            }
            Err(_) => {
                state.telemetry.stats.invalid_total.fetch_add(1, Relaxed);
            }
        }
    }
}

fn record(state: &State, r: &SubmitPaymentResponse) {
    use proto::submit_payment_response::Status;
    let outcome = match r.status() {
        Status::Accepted => { state.metrics.accepted_total.fetch_add(1, Relaxed); "ACCEPTED" }
        Status::Duplicate => { state.metrics.duplicate_total.fetch_add(1, Relaxed); "DUPLICATE" }
        Status::RejectedFraud | Status::RejectedRateLimit => { state.metrics.rejected_total.fetch_add(1, Relaxed); r.status().as_str_name() }
        Status::Unspecified => "UNSPECIFIED",
    };
    // Published even without subscribers: the ring lets a dashboard that reconnects catch up.
    state.dashboard.publish(TOPIC_PAYMENTS, format!(r#"{{"paymentId":"{}","status":"{}"}}"#, r.payment_id, outcome));
}

pub async fn read_frame(recv: &mut quinn::RecvStream) -> Result<Vec<u8>, Box<dyn std::error::Error + Send + Sync>> {
    let mut len = [0u8; 4];
    recv.read_exact(&mut len).await?;
    let n = u32::from_be_bytes(len) as usize;
    if n > MAX_FRAME {
        return Err(format!("frame of {n} bytes exceeds {MAX_FRAME}").into());
    }
    let mut buf = vec![0u8; n];
    recv.read_exact(&mut buf).await?;
    Ok(buf)
}

pub async fn write_frame(send: &mut quinn::SendStream, body: &[u8]) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    send.write_all(&(body.len() as u32).to_be_bytes()).await?;
    send.write_all(body).await?;
    Ok(())
}

/// Health, metrics, sessions and the live-dashboard relay (SSE) on one small HTTP listener. Port 9100 is cluster
/// internal: `/v1/sessions` lists device addresses.
pub fn http_router(state: Arc<State>) -> axum::Router {
    use axum::extract::Query;
    use axum::http::HeaderMap;
    use axum::response::sse::{Event, KeepAlive, Sse};
    use axum::routing::get;
    use std::collections::{HashMap, HashSet};
    use tokio_stream::StreamExt;
    axum::Router::new()
        .route("/healthz", get(|| async { "ok" }))
        .route("/metrics", get({ let s = state.clone(); move || async move { s.render_metrics() } }))
        .route("/v1/sessions", get({ let s = state.clone(); move || async move { axum::Json(s.sessions.snapshot()) } }))
        .route("/v1/events", get({
            let s = state.clone();
            move |Query(q): Query<HashMap<String, String>>, headers: HeaderMap| async move {
                let topics: Option<HashSet<String>> = q.get("topics").map(|t| t.split(',').map(|x| x.trim().to_string()).filter(|x| !x.is_empty()).collect());
                let last = headers.get("last-event-id").and_then(|v| v.to_str().ok()).and_then(|v| v.parse().ok());
                let stream = s.dashboard.subscribe(topics, last).map(|e| {
                    let ev = Event::default().event(e.topic).data(e.data.clone());
                    Ok::<_, std::convert::Infallible>(if e.id > 0 { ev.id(e.id.to_string()) } else { ev })
                });
                Sse::new(stream).keep_alive(KeepAlive::default())
            }
        }))
}
