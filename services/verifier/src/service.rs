//! `difme.verifier.v1.VerifierService`: nonce challenge, submission, the job that runs a kernel and signs the
//! receipt, and the hand-off of the receipt to the exchange. The node has no escrow access of any kind: all it can
//! do to a task is deliver a signed receipt, which the exchange appraises before anything moves.

use crate::confidential::{ConfidentialEvalProvider, LocalSimulatedTee};
use crate::kernels::sandbox::Sealed;
use crate::kernels::{self, Job, Kernel, Kind, Outcome, Toolbox, Verdict};
use crate::receipt::{self, Keys, Node};
use crate::sign::Signer;
use crate::spec::{self, Spec};
use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use proto::verifier_service_server::VerifierService;
use proto::*;
use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tonic::{Request, Response, Status};

pub mod proto {
    tonic::include_proto!("difme.verifier.v1");
}

/// How long a challenge nonce may wait for its submission.
pub const NONCE_TTL_MS: i64 = 10 * 60_000;
const MAX_NONCES: usize = 65_536;
/// Finished verifications kept for GetVerification before the oldest are dropped.
const MAX_RECORDS: usize = 10_000;
pub const MAX_ARTIFACT: usize = 8 << 20;

#[derive(Clone, Debug)]
pub struct Config {
    pub spiffe_id: String,
    pub keys: Keys,
    /// The security module's RSA encryption key Tier 2 holdout keys are wrapped to.
    pub holdout_key: String,
    pub image_digest: Option<String>,
    /// exchange-svc base URL; receipts are POSTed to `{exchange}/v1/tasks/{task_id}/receipts`
    pub exchange: Option<String>,
    /// hosts (`host` or `host:port`) artifacts may be fetched from over http(s); `data:` URIs need none
    pub artifact_hosts: Vec<String>,
    pub work_dir: PathBuf,
    pub concurrency: usize,
}

impl Config {
    pub fn from_env() -> Self {
        let var = |k: &str| std::env::var(k).ok().filter(|v| !v.is_empty());
        Config {
            spiffe_id: var("VERIFIER_SPIFFE_ID").unwrap_or_else(|| "spiffe://difme.local/ns/verifier/sa/verifier".into()),
            keys: Keys {
                receipt: var("VERIFIER_RECEIPT_KEY").unwrap_or_else(|| "verifier-receipt".into()),
                eat: var("VERIFIER_EAT_KEY").unwrap_or_else(|| "verifier-eat".into()),
            },
            holdout_key: var("VERIFIER_HOLDOUT_KEY").unwrap_or_else(|| "verifier-holdout".into()),
            image_digest: var("VERIFIER_IMAGE_DIGEST"),
            exchange: var("VERIFIER_EXCHANGE_URL").map(|u| u.trim_end_matches('/').to_string()),
            artifact_hosts: var("VERIFIER_ARTIFACT_HOSTS").map(|v| v.split(',').map(|h| h.trim().to_string()).filter(|h| !h.is_empty()).collect()).unwrap_or_default(),
            work_dir: var("VERIFIER_WORK_DIR").map(PathBuf::from).unwrap_or_else(std::env::temp_dir),
            concurrency: var("VERIFIER_CONCURRENCY").and_then(|v| v.parse().ok()).filter(|n| *n > 0).unwrap_or(1),
        }
    }
}

#[derive(Clone, Debug, Default)]
struct Record {
    state: State,
    tier: Tier,
    verdict: proto::Verdict,
    receipt_jws: Vec<u8>,
    eat: Vec<u8>,
    evidence_uri: String,
    failure: String,
}

struct Inner<S> {
    cfg: Config,
    toolbox: Toolbox,
    kernels: Vec<Kernel>,
    signer: S,
    node: tokio::sync::OnceCell<Node>,
    nonces: Mutex<HashMap<Vec<u8>, (String, i64)>>,
    records: Mutex<BTreeMap<String, Record>>,
    slots: tokio::sync::Semaphore,
    http: reqwest::Client,
}

/// The service; cheap to clone (one shared state).
pub struct Verifier<S> {
    inner: Arc<Inner<S>>,
}

impl<S> Clone for Verifier<S> {
    fn clone(&self) -> Self {
        Verifier { inner: self.inner.clone() }
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

impl<S: Signer> Verifier<S> {
    pub fn new(cfg: Config, toolbox: Toolbox, kernels: Vec<Kernel>, signer: S) -> Result<Self, String> {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|e| e.to_string())?;
        let slots = tokio::sync::Semaphore::new(cfg.concurrency);
        Ok(Verifier {
            inner: Arc::new(Inner {
                cfg,
                toolbox,
                kernels,
                signer,
                node: tokio::sync::OnceCell::new(),
                nonces: Mutex::new(HashMap::new()),
                records: Mutex::new(BTreeMap::new()),
                slots,
                http,
            }),
        })
    }

    pub fn kernels(&self) -> &[Kernel] {
        &self.inner.kernels
    }

    async fn node(&self) -> Result<&Node, String> {
        let i = &self.inner;
        i.node.get_or_try_init(|| async { Node::new(&i.signer.certificate(&i.cfg.keys.eat).await?, i.cfg.image_digest.clone()) }).await
    }

    fn set(&self, id: &str, f: impl FnOnce(&mut Record)) {
        let mut records = self.inner.records.lock().expect("records lock");
        if let Some(r) = records.get_mut(id) {
            f(r);
        }
    }

    /// The nonce, if it was issued for this task, has not expired and was not used; it is used up either way.
    fn take_nonce(&self, nonce: &[u8], task_id: &str, now: i64) -> bool {
        let issued = self.inner.nonces.lock().expect("nonce lock").remove(nonce);
        issued.is_some_and(|(task, exp)| task == task_id && now <= exp)
    }

    fn check_uri(&self, uri: &str) -> Result<(), String> {
        if uri.starts_with("data:") {
            return Ok(());
        }
        let url = reqwest::Url::parse(uri).map_err(|e| format!("artifact_uri: {e}"))?;
        if !matches!(url.scheme(), "http" | "https") {
            return Err("artifact_uri: data:, http or https".into());
        }
        let host = url.host_str().ok_or("artifact_uri: no host")?;
        let with_port = url.port_or_known_default().map(|p| format!("{host}:{p}")).unwrap_or_default();
        if self.inner.cfg.artifact_hosts.iter().any(|h| h == host || *h == with_port) {
            Ok(())
        } else {
            Err(format!("artifact_uri: host {host} is not one artifacts are fetched from"))
        }
    }

    async fn fetch(&self, uri: &str) -> Result<Vec<u8>, String> {
        if let Some(rest) = uri.strip_prefix("data:") {
            let (meta, data) = rest.split_once(',').ok_or("data URI without ','")?;
            if !meta.ends_with(";base64") {
                return Err("data URI must be base64".into());
            }
            if data.len() > MAX_ARTIFACT / 3 * 4 + 4 {
                return Err(format!("artifact over {MAX_ARTIFACT} bytes"));
            }
            return STANDARD.decode(data).map_err(|e| format!("data URI: {e}"));
        }
        self.check_uri(uri)?;
        let mut resp = self.inner.http.get(uri).send().await.map_err(|e| format!("artifact fetch: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("artifact fetch: {}", resp.status()));
        }
        let mut body = Vec::new();
        while let Some(chunk) = resp.chunk().await.map_err(|e| format!("artifact fetch: {e}"))? {
            if body.len() + chunk.len() > MAX_ARTIFACT {
                return Err(format!("artifact over {MAX_ARTIFACT} bytes"));
            }
            body.extend_from_slice(&chunk);
        }
        Ok(body)
    }

    /// Runs the kernel and returns its outcome; `Err` when no verdict can be given at all (the artifact could not
    /// be fetched, or is not the one committed to).
    async fn judge(&self, spec: &Spec, kernel: &Kernel, artifact_digest: &str, artifact_uri: &str) -> Result<Outcome, String> {
        let bytes = self.fetch(artifact_uri).await?;
        let got = format!("sha256:{}", kernels::hex(&<sha2::Sha256 as sha2::Digest>::digest(&bytes)));
        if got != artifact_digest {
            return Err(format!("the artifact at artifact_uri has digest {got}, not {artifact_digest}"));
        }
        let artifact: Value = match serde_json::from_slice(&bytes) {
            Ok(v @ Value::Object(_)) => v,
            _ => return Ok(Outcome::new(Verdict::Counterexample, "the artifact is not a JSON object")),
        };
        let problem = match &spec.problem_digest {
            None => None,
            Some(pinned) => match artifact.get("problem") {
                Some(p) if spec::json_digest(p).as_deref() == Ok(pinned.as_str()) => Some(p),
                _ => return Ok(Outcome::new(Verdict::Counterexample, "artifact.problem is not the problem the TaskSpec pins")),
            },
        };
        let key = match (kernel.kind, problem.and_then(|p| p.get("holdout"))) {
            (Kind::SandboxWasi, Some(h)) => match self.holdout_key(h).await? {
                Ok(k) => Some(k),
                Err(e) => return Ok(Outcome::new(Verdict::Inconclusive, format!("problem: {e}"))),
            },
            _ => None,
        };
        let sealed = (kernel.kind == Kind::SandboxWasi).then(|| Sealed {
            task_id: &spec.task_id,
            public_tests_digest: spec.public_tests_digest.as_deref(),
            holdout: spec.holdout.as_ref(),
            key: key.as_ref(),
        });
        let dir = tempfile::Builder::new().prefix("job-").tempdir_in(&self.inner.cfg.work_dir).map_err(|e| format!("scratch directory: {e}"))?;
        let job = Job { constraints: &spec.formal_constraints, problem, artifact: &artifact, sealed };
        Ok(kernels::check(kernel, &self.inner.toolbox, &job, dir.path()).await)
    }

    /// The boundary Tier 2 holdouts are opened in (ADR-036 §6): the local simulated TEE, the only provider.
    fn confidential(&self) -> LocalSimulatedTee<'_, S> {
        LocalSimulatedTee { module: &self.inner.signer, key: &self.inner.cfg.holdout_key }
    }

    /// The holdout's AES-256 key, opened by the confidential evaluation provider. The outer `Err` is no verdict at all
    /// (the provider could not unwrap it, which may be its fault as much as the buyer's); the inner one is the buyer's
    /// defect (inconclusive).
    async fn holdout_key(&self, holdout: &Value) -> Result<Result<[u8; 32], String>, String> {
        let Some(wrapped) = holdout.get("wrapped_key").and_then(Value::as_str).and_then(|w| STANDARD.decode(w).ok()) else {
            return Ok(Err("holdout.wrapped_key: base64".into()));
        };
        self.confidential().open_holdout_key(&wrapped).await
    }

    async fn run(self, id: String, spec: Spec, kernel: Kernel, artifact_digest: String, artifact_uri: String, nonce: Vec<u8>) {
        let _slot = self.inner.slots.acquire().await.expect("semaphore never closed");
        self.set(&id, |r| r.state = State::Running);
        let outcome = match self.judge(&spec, &kernel, &artifact_digest, &artifact_uri).await {
            Ok(o) => o,
            Err(e) => {
                eprintln!("verifier: {id} task {}: no verdict: {e}", spec.task_id);
                return self.set(&id, |r| {
                    r.state = State::Failed;
                    r.failure = e;
                });
            }
        };
        match self.sign(&spec, &kernel, &artifact_digest, &nonce, &outcome).await {
            Ok((issued, evidence_uri)) => {
                let verdict = issued.receipt["verdict"].as_str().unwrap_or_default().to_string();
                let rid = issued.receipt["receipt_id"].as_str().unwrap_or_default().to_string();
                eprintln!("verifier: {id} task {} kernel {}: {verdict} ({})", spec.task_id, kernel.name(), outcome.reason);
                self.set(&id, |r| {
                    r.state = State::Done;
                    r.verdict = proto_verdict(outcome.verdict);
                    r.receipt_jws = issued.jws.clone().into_bytes();
                    r.eat = issued.eat.clone();
                    r.evidence_uri = evidence_uri;
                });
                self.deliver(&spec.task_id, &rid, &issued.jws, &issued.eat).await;
            }
            Err(e) => {
                eprintln!("verifier: {id} task {}: receipt not signed: {e}", spec.task_id);
                self.set(&id, |r| {
                    r.state = State::Failed;
                    r.failure = format!("receipt not signed: {e}");
                });
            }
        }
    }

    async fn sign(&self, spec: &Spec, kernel: &Kernel, artifact_digest: &str, nonce: &[u8], o: &Outcome) -> Result<(receipt::Issued, String), String> {
        let checker = o.checker.as_ref().map(|c| json!({"exit": c.code, "timed_out": c.timed_out, "output": c.output}));
        let evidence = json!({
            "type": "difme.verification.evidence.v1",
            "task_id": spec.task_id,
            "spec_digest": spec.digest,
            "kernel": kernel.description,
            "kernel_digest": kernel.digest,
            "artifact_digest": artifact_digest,
            "verdict": o.verdict.as_str(),
            "reason": o.reason,
            "checker": checker,
        });
        let mut evidence = evidence;
        if let Some(d) = &o.details {
            evidence["details"] = d.clone();
        }
        if kernel.kind == Kind::SandboxWasi && spec.holdout.is_some() {
            // the boundary that saw the holdout's plaintext
            evidence["confidential_eval"] = json!(self.confidential().id());
        }
        let (evidence_uri, evidence_digest) = receipt::data_uri(&evidence)?;
        let iat = now_ms() / 1000;
        let mut r = Map::new();
        r.insert("type".into(), json!("difme.verification.receipt.v1"));
        r.insert("receipt_id".into(), json!(uuid::Uuid::now_v7().to_string()));
        r.insert("task_id".into(), json!(spec.task_id));
        r.insert("spec_digest".into(), json!(spec.digest));
        r.insert("kernel_digest".into(), json!(kernel.digest));
        r.insert("artifact_digest".into(), json!(artifact_digest));
        r.insert("verdict".into(), json!(o.verdict.as_str()));
        r.insert("evidence_bundle_digest".into(), json!(evidence_digest));
        r.insert("iat".into(), json!(iat));
        if o.verdict == Verdict::Counterexample {
            let witness = json!({
                "type": "difme.verification.witness.v1",
                "task_id": spec.task_id,
                "artifact_digest": artifact_digest,
                "kernel_digest": kernel.digest,
                "reason": o.reason,
                "checker": checker,
            });
            r.insert("counterexample_witness_digest".into(), json!(spec::json_digest(&witness)?));
        }
        let node = self.node().await?;
        let issued = receipt::issue(&self.inner.signer, &self.inner.cfg.keys, node, r, nonce, iat).await?;
        Ok((issued, evidence_uri))
    }

    /// Hands the receipt to the exchange, three tries; a refusal there is final (the exchange decides).
    async fn deliver(&self, task_id: &str, receipt_id: &str, jws: &str, eat: &[u8]) {
        let Some(base) = &self.inner.cfg.exchange else { return };
        let url = format!("{base}/v1/tasks/{task_id}/receipts");
        let body = json!({"receipt_jws": jws, "eat": URL_SAFE_NO_PAD.encode(eat)}).to_string();
        for attempt in 0..3u32 {
            if attempt > 0 {
                tokio::time::sleep(Duration::from_secs(4u64.pow(attempt - 1))).await;
            }
            let sent = self.inner.http.post(&url).header("content-type", "application/json").header("idempotency-key", receipt_id).body(body.clone()).send().await;
            match sent {
                Ok(r) if r.status().is_server_error() => eprintln!("verifier: receipt {receipt_id} → exchange: {}, retrying", r.status()),
                Ok(r) => {
                    let status = r.status();
                    let text = r.text().await.unwrap_or_default();
                    return eprintln!("verifier: receipt {receipt_id} → exchange: {status} {}", text.chars().take(200).collect::<String>());
                }
                Err(e) => eprintln!("verifier: receipt {receipt_id} → exchange: {e}, retrying"),
            }
        }
        eprintln!("verifier: receipt {receipt_id} not delivered; GetVerification still serves it");
    }
}

fn proto_verdict(v: Verdict) -> proto::Verdict {
    match v {
        Verdict::Affirmed => proto::Verdict::Affirmed,
        Verdict::Counterexample => proto::Verdict::Counterexample,
        Verdict::Inconclusive => proto::Verdict::Inconclusive,
    }
}

fn proto_tier(t: u8) -> Tier {
    match t {
        1 => Tier::Formal,
        2 => Tier::Sandbox,
        3 => Tier::Policy,
        4 => Tier::Physical,
        _ => Tier::Unspecified,
    }
}

#[tonic::async_trait]
impl<S: Signer> VerifierService for Verifier<S> {
    async fn challenge(&self, req: Request<ChallengeRequest>) -> Result<Response<ChallengeResponse>, Status> {
        let task_id = req.into_inner().task_id;
        if !spec::is_uuid7(&task_id) {
            return Err(Status::invalid_argument("task_id: a UUIDv7"));
        }
        let mut nonce = vec![0u8; 32];
        getrandom::fill(&mut nonce).map_err(|e| Status::internal(format!("no randomness: {e}")))?;
        let now = now_ms();
        let expires = now + NONCE_TTL_MS;
        let mut nonces = self.inner.nonces.lock().expect("nonce lock");
        if nonces.len() >= MAX_NONCES {
            nonces.retain(|_, (_, exp)| *exp >= now);
            if nonces.len() >= MAX_NONCES {
                return Err(Status::resource_exhausted("too many outstanding challenges"));
            }
        }
        nonces.insert(nonce.clone(), (task_id, expires));
        Ok(Response::new(ChallengeResponse { nonce, expires_at_ms: expires }))
    }

    async fn submit(&self, req: Request<SubmitRequest>) -> Result<Response<SubmitResponse>, Status> {
        let r = req.into_inner();
        if !spec::is_uuid7(&r.task_id) {
            return Err(Status::invalid_argument("task_id: a UUIDv7"));
        }
        if !spec::is_digest(&r.artifact_digest) {
            return Err(Status::invalid_argument("artifact_digest: sha256:<hex>"));
        }
        self.check_uri(&r.artifact_uri).map_err(Status::invalid_argument)?;
        if !self.take_nonce(&r.nonce, &r.task_id, now_ms()) {
            return Err(Status::failed_precondition("nonce: not one this node issued for the task, expired, or used"));
        }
        let spec = spec::parse(&r.task_spec_jcs).map_err(Status::invalid_argument)?;
        if spec.task_id != r.task_id {
            return Err(Status::invalid_argument("the TaskSpec is for another task"));
        }
        let kernel = self
            .inner
            .kernels
            .iter()
            .find(|k| k.digest == spec.kernel_digest)
            .cloned()
            .ok_or_else(|| Status::failed_precondition(format!("this node does not serve kernel {}", spec.kernel_digest)))?;
        if kernel.kind.tier() != spec.tier {
            return Err(Status::invalid_argument(format!("kernel {} is tier {}, the TaskSpec says {}", kernel.name(), kernel.kind.tier(), spec.tier)));
        }
        if let Some(pinned) = &spec.policy_wasm_digest {
            let served = kernel.description["files"]["policy.wasm"].as_str().map(|h| format!("sha256:{h}"));
            if served.as_deref() != Some(pinned.as_str()) {
                return Err(Status::invalid_argument(format!("kernel {} does not run the policy module the TaskSpec pins", kernel.name())));
            }
        }
        // the TaskSpec binds the problem, and the wrapped key travels in it (problem.holdout.wrapped_key); a key on
        // the side would be one the buyer never committed to
        if !r.holdout_key_wrapped.is_empty() {
            return Err(Status::invalid_argument("holdout_key_wrapped: unused; the wrapped key travels in the pinned problem (holdout.wrapped_key)"));
        }
        let id = uuid::Uuid::now_v7().to_string();
        {
            let mut records = self.inner.records.lock().expect("records lock");
            while records.len() >= MAX_RECORDS {
                let done = records.iter().find(|(_, v)| matches!(v.state, State::Done | State::Failed)).map(|(k, _)| k.clone());
                match done {
                    Some(k) => records.remove(&k),
                    None => return Err(Status::resource_exhausted("verification queue full")),
                };
            }
            records.insert(id.clone(), Record { state: State::Queued, tier: proto_tier(spec.tier), ..Default::default() });
        }
        tokio::spawn(self.clone().run(id.clone(), spec, kernel, r.artifact_digest, r.artifact_uri, r.nonce));
        Ok(Response::new(SubmitResponse { verification_id: id, state: State::Queued as i32 }))
    }

    async fn get_verification(&self, req: Request<GetVerificationRequest>) -> Result<Response<GetVerificationResponse>, Status> {
        let id = req.into_inner().verification_id;
        let r = self.inner.records.lock().expect("records lock").get(&id).cloned().ok_or_else(|| Status::not_found("no such verification"))?;
        Ok(Response::new(GetVerificationResponse {
            state: r.state as i32,
            tier: r.tier as i32,
            verdict: r.verdict as i32,
            receipt_jws: r.receipt_jws,
            eat: r.eat,
            evidence_bundle_uri: r.evidence_uri,
            failure: r.failure,
        }))
    }

    async fn describe(&self, _: Request<DescribeRequest>) -> Result<Response<DescribeResponse>, Status> {
        let i = &self.inner;
        let digests: Vec<String> = i.kernels.iter().map(|k| k.digest.clone()).collect();
        let node = self.node().await.map_err(Status::unavailable)?;
        let eat = receipt::describe_eat(&i.signer, &i.cfg.keys, node, &digests, now_ms() / 1000).await.map_err(Status::unavailable)?;
        let kernels = i.kernels.iter().map(|k| proto::Kernel { tier: proto_tier(k.kind.tier()) as i32, digest: k.digest.clone(), name: k.name().into() }).collect();
        Ok(Response::new(DescribeResponse { spiffe_id: i.cfg.spiffe_id.clone(), eat, kernels }))
    }
}
