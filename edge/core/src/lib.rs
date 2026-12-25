//! DIFME edge wallet core (README row 5.1; ADR-005, ADR-016). Shared by the Tauri app (desktop and Android) and
//! usable on its own:
//!
//! * [`wallet`]    offline-first wallet state, an automerge document carrying the escrow CRDT of CrdtMerge.tla;
//! * [`integrity`] Blake3 sealing of everything at rest and pinning of rule components;
//! * [`tee`]       the `Tee` trait, a software key store standing in for StrongBox/KeyMint, signed payment intents
//!                 and EAT evidence in the format services/attestation appraises;
//! * [`rules`]     the Wasmtime WASI Preview 2 host running the sandboxed offline-limit rule;
//! * [`sync`]      the QUIC client for services/hub's `difme/1` protocol;
//! * [`hce`]       the APDU responder behind Host Card Emulation (simulated NFC off-device);
//! * [`ml`]        how unlike the customer an offline payment is (trained by ml/edge/train.py);
//! * [`vc`]        the holder wallet: sealed credential store, OpenID4VCI client, SD-JWT+KB presentations and
//!                 trusted-surface events (ADR-034, ADR-039).

pub mod hardware;
pub mod hce;
pub mod integrity;
pub mod ml;
pub mod rules;
pub mod sync;
pub mod tee;
pub mod vc;
pub mod wallet;

use rules::{RuleDecision, RuleEngine, RuleInput};
use serde::Serialize;
use std::path::{Path, PathBuf};
use sync::{HubEndpoint, Progress, SyncReport};
use tee::{PaymentIntent, SoftwareTee, Tee};
use wallet::{PaymentRecord, Wallet};

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("integrity: {0}")]
    Integrity(String),
    #[error("wallet: {0}")]
    Wallet(String),
    #[error("not enough offline spending rights: need {needed}, hold {held}")]
    InsufficientRights { needed: i64, held: i64 },
    #[error("refused by the offline rule: {0}")]
    RuleDenied(String),
    #[error("rule host: {0}")]
    Rule(String),
    #[error("key store: {0}")]
    Tee(String),
    #[error("key store: the keys of this wallet are not on this phone")]
    KeysGone,
    #[error("credentials: {0}")]
    Vc(String),
    #[error("sync: {0}")]
    Sync(String),
    #[error("the hub's core is unavailable")]
    HubUnavailable,
    #[error("the bank does not know this phone for this account: link it, then sync again")]
    DeviceUnknown,
    #[error("this phone's clock is more than five minutes off")]
    Clock,
    #[error("storage: {0}")]
    Io(#[from] std::io::Error),
    #[error("crdt: {0}")]
    Crdt(String),
}

impl From<difme_wallet::Error> for Error {
    fn from(e: difme_wallet::Error) -> Self {
        match e {
            difme_wallet::Error::Wallet(why) => Error::Wallet(why),
            difme_wallet::Error::InsufficientRights { needed, held } => Error::InsufficientRights { needed, held },
            difme_wallet::Error::Crdt(e) => Error::Crdt(e.to_string()),
        }
    }
}

/// How the app opens the core.
#[derive(Clone, Debug)]
pub struct EdgeConfig {
    pub wallet_id: String,
    pub device_id: String,
    pub currency: String,
    /// Where the sealed wallet and key store live; `None` keeps everything in memory.
    pub data_dir: Option<PathBuf>,
    pub hub: Option<HubEndpoint>,
    /// On first start, before the phone is linked to an account: a demonstration wallet with a made-up balance and rights.
    /// A linked phone gets both from the bank (ADR-016).
    pub simulated_provisioning: bool,
}

impl Default for EdgeConfig {
    fn default() -> Self {
        EdgeConfig {
            wallet_id: "wallet-demo".into(),
            device_id: "device-emulator".into(),
            currency: "INR".into(),
            data_dir: None,
            hub: None,
            simulated_provisioning: true,
        }
    }
}

/// Simulated provisioning amounts (minor units): ₹10,000 ledger balance, ₹2,000 of offline rights from a ₹1,00,000
/// wallet escrow limit.
pub const DEMO_LIMIT: i64 = 10_000_000;
pub const DEMO_BALANCE: i64 = 1_000_000;
pub const DEMO_GRANT: i64 = 200_000;

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WalletStatus {
    pub wallet_id: String,
    /// The wallet is an account's at the bank, not the demonstration one.
    pub linked: bool,
    pub device_id: String,
    pub currency: String,
    pub ledger_balance: i64,
    pub rights_available: i64,
    pub offline_spent: i64,
    pub pending_count: usize,
    pub payments: Vec<PaymentRecord>,
    pub hub_configured: bool,
    pub last_sync: Option<SyncReport>,
    pub rule: String,
    pub fraud_model: String,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AttestationStatus {
    pub device_id: String,
    pub security_level: &'static str,
    pub public_key_hex: String,
    pub eat_profile: &'static str,
    pub rule_sha256: String,
    pub rule_blake3: String,
    pub token_bytes: usize,
    /// The token verified against the device's own key (the hub-side verifier does the real appraisal).
    pub self_check: bool,
    /// Why the verifier would not fully trust this evidence yet.
    pub caveats: Vec<String>,
}

pub struct EdgeCore {
    cfg: EdgeConfig,
    wallet: Wallet,
    tee: Box<dyn Tee>,
    rules: RuleEngine,
    fraud: Box<dyn ml::FraudModel>,
    last_sync: Option<SyncReport>,
    progress: Progress,
    armed_intent: Option<Vec<u8>>,
    hce: hce::HceSession,
    credentials: vc::store::Store,
    offer: Option<vc::oid4vci::Offer>,
    /// An OpenID4VP request the human is looking at, with the wallet's proposed answer, until they answer or decline.
    presentation: Option<(vc::oid4vp::AuthRequest, Vec<vc::oid4vp::Selection>)>,
}

/// An OpenID4VP request as the consent screen shows it: who asks, and per credential query which stored credential
/// would answer with which claims. Nothing is sent until the human answers.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PresentationView {
    pub verifier: String,
    pub client_id: String,
    pub queries: Vec<PresentationQuery>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PresentationQuery {
    pub query_id: String,
    pub credential_id: String,
    pub kind: String,
    pub claims: Vec<String>,
    pub simulated: bool,
}

/// The human's holder identity, as a mandate names it.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Holder {
    pub jwk: serde_json::Value,
    pub iss: String,
}

/// An issuance as the UI sees it.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase", tag = "result")]
pub enum Received {
    Issued { credential: vc::store::CredentialView },
    Deferred { transaction_id: String, configuration_id: String },
}

impl From<vc::oid4vci::Outcome> for Received {
    fn from(o: vc::oid4vci::Outcome) -> Self {
        match o {
            vc::oid4vci::Outcome::Issued { credential } => Received::Issued { credential: credential.view() },
            vc::oid4vci::Outcome::Deferred { transaction_id, configuration_id } => Received::Deferred { transaction_id, configuration_id },
        }
    }
}

const WALLET_FILE: &str = "wallet.am.sealed";
const PROGRESS_FILE: &str = "progress.sealed";
const KEY_FILE: &str = "keystore.sealed";
/// The names of the hardware keys and the wrapped sealing key (hardware.rs).
const HARDWARE_FILE: &str = "keystore.hardware";
/// This installation's name, made once: two phones of one customer must not share a name.
const DEVICE_FILE: &str = "device.id";

fn device_name(cfg: &EdgeConfig) -> Result<String, Error> {
    let Some(dir) = &cfg.data_dir else { return Ok(cfg.device_id.clone()) };
    if let Ok(name) = std::fs::read_to_string(dir.join(DEVICE_FILE)) {
        return Ok(name);
    }
    // an installation from before names were made keeps the one its wallet was opened under
    if dir.join(KEY_FILE).exists() || dir.join(HARDWARE_FILE).exists() {
        return Ok(cfg.device_id.clone());
    }
    let mut id = [0u8; 16];
    getrandom::fill(&mut id).map_err(|e| Error::Tee(format!("no OS randomness: {e}")))?;
    let name = format!("phone-{}", integrity::hex(&id));
    std::fs::create_dir_all(dir)?;
    std::fs::write(dir.join(DEVICE_FILE), &name)?;
    Ok(name)
}

/// The keys of this installation. A new one gets them in the phone's hardware where it can; one that began with the
/// software store keeps it, because its credentials are bound to those keys.
fn key_store(dir: Option<&Path>, device_id: &str, chip: impl Fn() -> Option<Box<dyn hardware::KeyChip>>) -> Result<Box<dyn Tee>, Error> {
    let Some(dir) = dir else { return Ok(Box::new(SoftwareTee::generate(device_id)?)) };
    std::fs::create_dir_all(dir)?;
    let write = |name: &str, body: &[u8]| -> Result<(), Error> {
        let tmp = dir.join(format!("{name}.tmp"));
        std::fs::write(&tmp, body)?;
        Ok(std::fs::rename(tmp, dir.join(name))?)
    };
    if dir.join(KEY_FILE).exists() {
        return Ok(Box::new(SoftwareTee::import_sealed(&std::fs::read(dir.join(KEY_FILE))?)?));
    }
    if dir.join(HARDWARE_FILE).exists() {
        let chip = chip().ok_or_else(|| Error::Tee("this phone's key hardware is not available".into()))?;
        match hardware::HardwareTee::open(chip, device_id, &std::fs::read(dir.join(HARDWARE_FILE))?) {
            Err(Error::KeysGone) => {
                // The files came from another phone, or the phone dropped its keys: they can't be opened again, and the
                // other phone may still spend what its wallet holds. Set aside, and this wallet starts new.
                for name in [WALLET_FILE, vc::store::FILE, HARDWARE_FILE] {
                    if dir.join(name).exists() {
                        std::fs::rename(dir.join(name), dir.join(format!("{name}.keys-gone")))?;
                    }
                }
            }
            tee => return Ok(Box::new(tee?)),
        }
    }
    if let Some(chip) = chip() {
        // refused where the app is unsigned or the phone has no such store: then the software store, which says so
        if let Ok((tee, file)) = hardware::HardwareTee::create(chip, device_id) {
            write(HARDWARE_FILE, &file)?;
            return Ok(Box::new(tee));
        }
    }
    let tee = SoftwareTee::generate(device_id)?;
    write(KEY_FILE, &tee.export_sealed())?; // only the software store can be written out
    Ok(Box::new(tee))
}

impl EdgeCore {
    pub fn open(cfg: EdgeConfig) -> Result<Self, Error> {
        let read = |name: &str| cfg.data_dir.as_ref().map(|d| d.join(name)).filter(|p| p.exists()).map(std::fs::read).transpose();
        let tee = key_store(cfg.data_dir.as_deref(), &device_name(&cfg)?, hardware::chip)?;
        let wallet = match read(WALLET_FILE)? {
            Some(blob) => wallet::open_sealed(&blob, tee.device_id())?,
            None => Self::demonstration(&cfg, tee.device_id())?,
        };
        let credentials = vc::store::Store::load(tee.as_ref(), cfg.data_dir.as_deref())?;
        // unreadable: read again from the start, which changes nothing that was already taken in
        let progress = read(PROGRESS_FILE)?.and_then(|b| serde_json::from_slice(integrity::unseal(&b).ok()?).ok()).unwrap_or_default();
        let mut core = EdgeCore {
            credentials,
            offer: None,
            presentation: None,
            wallet,
            tee,
            rules: RuleEngine::offline_limit()?,
            fraud: Box::new(ml::OfflineRisk::shipped()),
            last_sync: None,
            progress,
            armed_intent: None,
            hce: hce::HceSession::default(),
            cfg,
        };
        let account = core.wallet.wallet_id();
        if core.linked() && !core.wallet.is_reserved() && core.wallet.pending(core.tee.device_id()).is_empty() {
            core.start_wallet(&account)?;   // from before the bank kept a replica: its balance and rights were made up
        }
        core.persist()?;
        Ok(core)
    }

    fn demonstration(cfg: &EdgeConfig, device: &str) -> Result<Wallet, Error> {
        let genesis = Wallet::genesis(&cfg.wallet_id, &cfg.currency, DEMO_LIMIT);
        let mut wallet = Wallet::open(&genesis, device)?;
        if cfg.simulated_provisioning {
            let mut hub = Wallet::open(&genesis, wallet::HUB)?;
            hub.set_ledger_balance(DEMO_BALANCE)?;
            hub.grant(device, DEMO_GRANT)?;
            wallet.sync_with(&mut hub)?;
        }
        Ok(wallet)
    }

    fn linked(&self) -> bool {
        uuid::Uuid::parse_str(&self.wallet.wallet_id()).is_ok()
    }

    /// Sets this wallet aside and starts the account's: empty until the bank has answered.
    fn start_wallet(&mut self, account: &str) -> Result<(), Error> {
        let wallet = Wallet::open(&Wallet::genesis_reserved(account, &self.cfg.currency), self.tee.device_id())?;
        if let Some(dir) = &self.cfg.data_dir {
            std::fs::rename(dir.join(WALLET_FILE), dir.join(format!("{WALLET_FILE}.{}", self.wallet.wallet_id())))?;
        }
        self.wallet = wallet;
        self.progress = Progress::default();
        self.armed_intent = None;
        self.last_sync = None;
        self.persist()
    }

    fn persist(&mut self) -> Result<(), Error> {
        Self::store(self.cfg.data_dir.as_deref(), WALLET_FILE, &wallet::seal(&mut self.wallet))
    }

    fn store(dir: Option<&Path>, name: &str, body: &[u8]) -> Result<(), Error> {
        let Some(dir) = dir else { return Ok(()) };
        std::fs::create_dir_all(dir)?;
        let tmp = dir.join(format!("{name}.tmp"));
        std::fs::write(&tmp, body)?;
        Ok(std::fs::rename(tmp, dir.join(name))?)
    }

    pub fn wallet(&mut self) -> &mut Wallet {
        &mut self.wallet
    }

    pub fn tee(&self) -> &dyn Tee {
        self.tee.as_ref()
    }

    pub fn rules(&self) -> &RuleEngine {
        &self.rules
    }

    pub fn status(&self) -> WalletStatus {
        let me = self.tee.device_id();
        let mut payments = self.wallet.payments();
        payments.reverse();
        WalletStatus {
            wallet_id: self.wallet.wallet_id(),
            linked: self.linked(),
            device_id: me.to_string(),
            currency: self.wallet.currency(),
            ledger_balance: self.wallet.ledger_balance(),
            rights_available: self.wallet.rights(me),
            offline_spent: self.wallet.offline_spent(me),
            pending_count: self.wallet.pending(me).len(),
            payments,
            hub_configured: self.cfg.hub.is_some(),
            last_sync: self.last_sync.clone(),
            rule: self.rules.description().to_string(),
            fraud_model: self.fraud.name().to_string(),
        }
    }

    /// What the bank registers for this phone: its name and its public key (SEC1, hex). It pays nothing offline from here
    /// to its next sync.
    pub fn registration(&mut self) -> Result<(String, String), Error> {
        self.not_current()?;
        Ok((self.tee.device_id().to_string(), integrity::hex(&self.tee.public_key_sec1())))
    }

    /// What the phone's chip says about that key, for the bank to check (certificates, hex); empty where it says nothing.
    pub fn key_proof(&self) -> Vec<String> {
        self.tee.key_proof().iter().map(|c| integrity::hex(c)).collect()
    }

    /// This phone's signed answer to another one that asks to be linked to the same account: its name and the signature (hex).
    pub fn answer_phone(&self, request_id: &str, device: &str, public_key: &[u8], approve: bool) -> Result<(String, String), Error> {
        if !self.linked() {
            return Err(Error::Wallet("this phone is not linked".into()));
        }
        let signature = tee::sign_phone_link(self.tee.as_ref(), &self.wallet.wallet_id(), request_id, device, public_key, approve)?;
        Ok((self.tee.device_id().to_string(), integrity::hex(&signature)))
    }

    fn not_current(&mut self) -> Result<(), Error> {
        self.progress.current = false;
        Self::store(self.cfg.data_dir.as_deref(), PROGRESS_FILE, &integrity::seal(&serde_json::to_vec(&self.progress).expect("progress to JSON")))
    }

    /// Opens the wallet of the account the bank registered this phone for. The one before it is set aside, unless it is
    /// another account's and payments in it still wait: those would never be sent.
    pub fn link(&mut self, account_id: &str) -> Result<(), Error> {
        let account = uuid::Uuid::parse_str(account_id).map_err(|_| Error::Wallet("the bank answered with no account".into()))?.to_string();
        let before = self.wallet.wallet_id();
        if before == account {
            return Ok(());
        }
        if self.linked() && !self.wallet.pending(self.tee.device_id()).is_empty() {
            return Err(Error::Wallet("payments from the account before still wait: sync them first".into()));
        }
        self.start_wallet(&account)
    }

    /// Gives up rights to spend offline. They are gone from this wallet at once; the bank puts the money behind them back
    /// into the account when it hears of it, at the next sync.
    pub fn give_back(&mut self, amount_minor: i64) -> Result<(), Error> {
        if !self.linked() {
            return Err(Error::Wallet("this phone is not linked to an account".into()));
        }
        self.wallet.grant(wallet::HUB, amount_minor)?;
        self.persist()
    }

    /// Pays offline: the sandboxed rule decides, the TEE signs the intent, the CRDT records it, the state is sealed
    /// to disk, and the signed intent is armed for an NFC tap.
    pub fn pay_offline(&mut self, payee: &str, amount_minor: i64) -> Result<PaymentRecord, Error> {
        let me = self.tee.device_id().to_string();
        let payee = payee.trim();
        if payee.is_empty() {
            return Err(Error::Wallet("payee is required".into()));
        }
        if self.linked() && !self.progress.current {
            return Err(Error::Wallet("sync with the bank first: this phone has not heard what it may spend since it was linked".into()));
        }
        let input = RuleInput {
            amount_minor,
            currency: self.wallet.currency(),
            offline_spent: self.wallet.offline_spent(&me),
            rights_available: self.wallet.rights(&me),
        };
        if let RuleDecision::Deny(reason) = self.rules.check(&input)? {
            return Err(Error::RuleDenied(reason));
        }
        let intent = PaymentIntent::new(&self.wallet.wallet_id(), &me, payee, amount_minor, &input.currency);
        let cose = tee::sign_intent(self.tee.as_ref(), &intent)?;
        self.wallet.record_payment(&intent, &cose)?;
        self.persist()?;
        self.armed_intent = Some(cose);
        self.wallet.payment(&intent.id).ok_or_else(|| Error::Wallet("payment vanished".into()))
    }

    /// Submits pending payments to the hub. A linked phone also exchanges its wallet with the bank's replica: before, so
    /// that the bank knows of every payment before its money moves, and after, to hear what became of them.
    pub async fn sync(&mut self) -> Result<SyncReport, Error> {
        let hub = self.cfg.hub.clone().ok_or_else(|| Error::Sync("no hub configured (set DIFME_HUB_ADDR and DIFME_HUB_CERT)".into()));
        let report = match hub {
            Ok(hub) => match sync::HubClient::connect(&hub).await {
                Ok(client) => {
                    let mut heard = SyncReport::default();
                    let mut caught = Ok(());
                    let linked = self.linked();
                    if linked {
                        caught = self.catch_up(&client, &mut heard).await;
                    }
                    // also when that failed: a phone that was removed may still deliver what it signed before
                    let mut r = sync::sync_pending(&mut self.wallet, self.tee.as_ref(), &self.rules, self.fraud.as_ref(), &client).await;
                    if linked && caught.is_ok() && r.attempted > 0 {
                        caught = self.catch_up(&client, &mut heard).await;
                    }
                    r.refused_later = heard.refused_later;
                    r.catch_up_error = caught.err().map(|e| e.to_string());
                    client.close().await;
                    r
                }
                Err(e) => SyncReport { last_error: Some(e.to_string()), finished_ms: wallet::now_ms(), ..Default::default() },
            },
            Err(e) => SyncReport { last_error: Some(e.to_string()), finished_ms: wallet::now_ms(), ..Default::default() },
        };
        self.persist()?;
        self.last_sync = Some(report.clone());
        Ok(report)
    }

    async fn catch_up(&mut self, client: &sync::HubClient, report: &mut SyncReport) -> Result<(), Error> {
        let dir = self.cfg.data_dir.clone();
        let keep = |w: &mut Wallet, p: &Progress| {
            Self::store(dir.as_deref(), WALLET_FILE, &wallet::seal(w))?;
            Self::store(dir.as_deref(), PROGRESS_FILE, &integrity::seal(&serde_json::to_vec(p).expect("progress to JSON")))
        };
        let caught = sync::catch_up(&mut self.wallet, self.tee.as_ref(), &mut self.progress, client, report, keep).await;
        if matches!(caught, Err(Error::DeviceUnknown)) {
            self.not_current()?; // removed: what it would sign now is refused
        }
        caught
    }

    /// Produces fresh evidence and checks it locally.
    pub fn attestation(&self) -> Result<AttestationStatus, Error> {
        let mut nonce = [0u8; 32];
        getrandom::fill(&mut nonce).map_err(|e| Error::Tee(e.to_string()))?;
        let token = tee::attest(self.tee.as_ref(), &tee::Evidence { nonce: &nonce, rule_sha256: self.rules.sha256(), intent_b3: None })?;
        let pk = self.tee.public_key_sec1();
        let self_check = tee::verify_sign1(&token, &pk)
            .map(|payload| tee::claim(&payload, tee::claims::NONCE).and_then(|v| v.as_bytes().cloned()) == Some(nonce.to_vec()))
            .unwrap_or(false);
        let mut caveats = Vec::new();
        if self.tee.security_level() == tee::SecurityLevel::Software {
            caveats.push("software key store: the keys are in the app's storage, not in the phone's hardware".into());
        } else {
            caveats.push("the key level is the phone's own word: its attestation certificates are not sent to a verifier".into());
        }
        caveats.push("checked on this phone only: at a sync the verifier's nonce is used, and only its answer counts".into());
        Ok(AttestationStatus {
            device_id: self.tee.device_id().to_string(),
            security_level: self.tee.security_level().as_str(),
            public_key_hex: integrity::hex(&pk),
            eat_profile: tee::EAT_PROFILE,
            rule_sha256: self.rules.sha256().to_string(),
            rule_blake3: self.rules.blake3().to_string(),
            token_bytes: token.len(),
            self_check,
            caveats,
        })
    }

    // ---- the holder wallet (ADR-034, ADR-039) ------------------------------------------------------------------

    fn save_credentials(&self) -> Result<(), Error> {
        self.credentials.save(self.tee.as_ref(), self.cfg.data_dir.as_deref())
    }

    pub fn holder(&self) -> Result<Holder, Error> {
        Ok(Holder { jwk: vc::surface::human_jwk(self.tee.as_ref())?, iss: vc::surface::human_iss(self.tee.as_ref())? })
    }

    pub fn credentials(&self) -> Vec<vc::store::CredentialView> {
        self.credentials.credentials.iter().map(|c| c.view()).collect()
    }

    pub fn pending_issuances(&self) -> usize {
        self.credentials.pending.len()
    }

    /// Resolves an `openid-credential-offer://` link and keeps it until the human accepts or drops it.
    pub async fn resolve_offer(&mut self, http: &impl vc::oid4vci::Http, link: &str) -> Result<vc::oid4vci::Offer, Error> {
        let o = vc::oid4vci::resolve(http, link).await?;
        self.offer = Some(o.clone());
        Ok(o)
    }

    pub async fn accept_offer(&mut self, http: &impl vc::oid4vci::Http, tx_code: Option<&str>) -> Result<Vec<Received>, Error> {
        let offer = self.offer.take().ok_or_else(|| Error::Vc("no credential offer to accept".into()))?;
        let r = vc::oid4vci::accept(http, self.tee.as_ref(), &mut self.credentials, &offer, tx_code, wallet::now_ms() / 1000).await;
        self.save_credentials()?;
        Ok(r?.into_iter().map(Received::from).collect())
    }

    pub async fn poll_deferred(&mut self, http: &impl vc::oid4vci::Http) -> Result<Vec<Received>, Error> {
        let r = vc::oid4vci::poll_deferred(http, self.tee.as_ref(), &mut self.credentials, wallet::now_ms() / 1000).await;
        self.save_credentials()?;
        Ok(r?.into_iter().map(Received::from).collect())
    }

    /// An SD-JWT+KB presentation disclosing only `claims`, for verifier `aud` and its `nonce`.
    pub fn present(&self, credential_id: &str, claims: &[&str], aud: &str, nonce: &str) -> Result<String, Error> {
        vc::present(self.tee.as_ref(), &self.credentials, credential_id, claims, aud, nonce, wallet::now_ms() / 1000)
    }

    /// Fetches the signed request an `openid4vp://` link points at, checks who signed it and matches it against the
    /// store; keeps it for [`Self::answer_presentation`]. A request the wallet cannot answer, or that its named verifier
    /// did not sign, fails here, before the human is asked anything.
    pub async fn open_presentation(&mut self, http: &impl vc::oid4vci::Http, link: &str) -> Result<PresentationView, Error> {
        self.presentation = None;
        let now = wallet::now_ms() / 1000;
        let req = vc::oid4vp::resolve(http, link, now).await?;
        let picked = vc::oid4vp::select(&req, &self.credentials, now)?;
        let queries = picked
            .iter()
            .map(|s| {
                let c = self.credentials.credentials.iter().find(|c| c.id == s.credential_id).map(|c| c.view());
                PresentationQuery {
                    query_id: s.query_id.clone(),
                    credential_id: s.credential_id.clone(),
                    kind: c.as_ref().map(|c| c.kind.clone()).unwrap_or_default(),
                    claims: s.claims.clone(),
                    simulated: c.is_some_and(|c| c.simulated),
                }
            })
            .collect();
        let view = PresentationView { verifier: req.verifier_host().to_string(), client_id: req.client_id.clone(), queries };
        self.presentation = Some((req, picked));
        Ok(view)
    }

    /// Answers the open request with exactly the claims shown (the KB-JWTs signed in the TEE) and posts it to the
    /// verifier; returns the verifier's redirect, if it gave one. The request is used once either way.
    pub async fn answer_presentation(&mut self, http: &impl vc::oid4vci::Http) -> Result<Option<String>, Error> {
        let (req, picked) = self.presentation.take().ok_or_else(|| Error::Vc("no presentation request open".into()))?;
        let body = vc::oid4vp::answer(self.tee.as_ref(), &self.credentials, &req, &picked, wallet::now_ms() / 1000)?;
        vc::oid4vp::post(http, &req, body).await
    }

    /// Declines the open request (access_denied to the verifier).
    pub async fn decline_presentation(&mut self, http: &impl vc::oid4vci::Http) -> Result<Option<String>, Error> {
        let (req, _) = self.presentation.take().ok_or_else(|| Error::Vc("no presentation request open".into()))?;
        vc::oid4vp::decline(http, &req).await
    }

    pub fn delete_credential(&mut self, id: &str) -> Result<bool, Error> {
        let gone = self.credentials.remove(id);
        self.save_credentials()?;
        Ok(gone)
    }

    /// A trusted-surface confirmation by the human (register, revoke or esign a mandate) with a fresh device EAT.
    pub fn surface_event(&self, action: &str, mandate_id: &str, digest: Option<&str>, challenge: Option<&[u8]>) -> Result<vc::surface::SurfaceEvent, Error> {
        vc::surface::event(self.tee.as_ref(), self.rules.sha256(), action, mandate_id, digest, wallet::now_ms() / 1000, challenge)
    }

    /// The human's yes to a bank permission statement (ADR-040), signed over exactly what was shown.
    pub fn confirm_statement(&self, statement: &serde_json::Value, challenge: Option<&[u8]>) -> Result<vc::surface::SurfaceEvent, Error> {
        vc::surface::confirm_statement(self.tee.as_ref(), self.rules.sha256(), statement, wallet::now_ms() / 1000, challenge)
    }

    /// The device id the attestation verifier knows this device by (its EATs name it).
    pub fn device_id(&self) -> &str {
        self.tee.device_id()
    }

    /// Signs an open mandate the human reviewed; returns the JWS and the digest the surface event must name.
    pub fn sign_mandate(&self, mandate: &serde_json::Value) -> Result<(String, String), Error> {
        vc::surface::sign_open_mandate(self.tee.as_ref(), mandate)
    }

    /// Proves to the mandate registry at `aud` that this device gave the mandates it asks for.
    pub fn mandate_list_proof(&self, aud: &str) -> Result<String, Error> {
        vc::surface::mandate_list_proof(self.tee.as_ref(), aud, wallet::now_ms() / 1000)
    }

    /// Signs a drafted TaskSpec (its JCS bytes, base64url, and their digest) with the human key; returns the JWS and kid.
    pub fn sign_task_spec(&self, spec_jcs: &str, digest: &str) -> Result<(String, String), Error> {
        vc::surface::sign_task_spec(self.tee.as_ref(), spec_jcs, digest)
    }

    /// Simulated NFC: one command APDU from a reader, answered as the HCE service would.
    pub fn hce_apdu(&mut self, apdu: &[u8]) -> Vec<u8> {
        self.hce.process(apdu, self.armed_intent.as_deref())
    }
}

#[cfg(test)]
mod presentation_tests {
    use super::*;
    use std::sync::Mutex;
    use vc::oid4vci::{Http, Request, Response};
    use vc::oid4vp::testing::{LINK, Signer};

    /// Serves its DID document and one signed request, and keeps the answers posted to it.
    struct Verifier(Mutex<Vec<(String, String)>>);

    impl Http for Verifier {
        async fn send(&self, r: Request) -> Result<Response, Error> {
            if r.method == "GET" {
                let v = Signer::new();
                let query = serde_json::json!({"credentials": [{"id": "bank", "format": "dc+sd-jwt",
                    "meta": {"vct_values": ["https://vc.difme.local/vct/BankAccountVC"]}, "claims": [{"path": ["account_ref"]}]}]});
                let body = match r.url.as_str() {
                    "https://vc.difme.local/.well-known/did.json" => v.did_document().to_string(),
                    "https://vc.difme.local/oid4vp/request/1" => v.request(&Signer::claims(wallet::now_ms() / 1000, query)),
                    _ => return Ok(Response { status: 404, body: String::new() }),
                };
                return Ok(Response { status: 200, body });
            }
            self.0.lock().unwrap().push((r.url.clone(), r.body.map(|(_, b)| b).unwrap_or_default()));
            Ok(Response { status: 200, body: r#"{"redirect_uri":"https://bank.difme.local/kyc/presented#response_code=abcdefghijklmnop"}"#.into() })
        }
    }

    #[tokio::test]
    async fn an_open_request_is_shown_then_declined_once() {
        let mut edge = EdgeCore::open(EdgeConfig::default()).unwrap();
        edge.credentials
            .put(vc::store::Credential {
                id: "c1".into(), format: "dc+sd-jwt".into(), kind: "BankAccountVC".into(), vct: "https://vc.difme.local/vct/BankAccountVC".into(),
                issuer: "https://vc.difme.local".into(), holder_alias: "cred-1".into(), sd_jwt: "a.b.c~".into(),
                claims: vec![vc::store::Claim { name: "account_ref".into(), value: "XXXXXX4821".into() }], issued_at: 1, expires_at: None, status: None, simulated: true,
            })
            .unwrap();
        let v = Verifier(Mutex::new(vec![]));
        let view = edge.open_presentation(&v, LINK).await.unwrap();
        assert_eq!(view.verifier, "vc.difme.local");
        assert_eq!(view.queries.len(), 1);
        assert_eq!((view.queries[0].kind.as_str(), view.queries[0].claims.clone(), view.queries[0].simulated), ("BankAccountVC", vec!["account_ref".to_string()], true));
        let redirect = edge.decline_presentation(&v).await.unwrap();
        assert_eq!(redirect.as_deref(), Some("https://bank.difme.local/kyc/presented#response_code=abcdefghijklmnop"));
        {
            let sent = v.0.lock().unwrap();
            assert_eq!(sent[0].0, "https://vc.difme.local/oid4vp/response/1");
            assert!(sent[0].1.contains("error=access_denied") && sent[0].1.contains("state=st4te-st4te"), "{}", sent[0].1);
        }
        assert!(edge.answer_presentation(&v).await.is_err(), "a request is used once");
        assert!(edge.open_presentation(&v, &LINK.replace("request%2F1", "request%2F2")).await.is_err(), "no such request");
        // a failed open drops the request that was open before it
        edge.open_presentation(&v, LINK).await.unwrap();
        assert!(edge.open_presentation(&v, "https://evil.example/").await.is_err());
        assert!(edge.decline_presentation(&v).await.is_err());
        assert_eq!(v.0.lock().unwrap().len(), 1);
    }
}

#[cfg(test)]
mod key_store_tests {
    use super::*;
    use hardware::{KeyChip, tests::FakeChip};
    use tee::SecurityLevel;

    fn with(c: &FakeChip) -> impl Fn() -> Option<Box<dyn KeyChip>> + use<> {
        let c = c.clone();
        move || Some(Box::new(c.clone()) as Box<dyn KeyChip>)
    }

    #[test]
    fn hardware_first_and_nothing_lost_on_the_way() {
        let base = std::env::temp_dir().join(format!("difme-keys-{}", uuid::Uuid::now_v7()));
        let (new, old) = (base.join("new"), base.join("old"));
        let chip = FakeChip::default();

        let first = key_store(Some(&new), "d", with(&chip)).unwrap();
        assert_eq!(first.security_level(), SecurityLevel::StrongBox);
        assert!(!new.join(KEY_FILE).exists());
        assert_eq!(key_store(Some(&new), "d", with(&chip)).unwrap().public_key_sec1(), first.public_key_sec1());

        // a store that doesn't answer now is an error, never a new wallet
        std::fs::write(new.join(WALLET_FILE), b"w").unwrap();
        *chip.down.lock().unwrap() = true;
        assert!(key_store(Some(&new), "d", with(&chip)).is_err());
        assert!(key_store(Some(&new), "d", || None).is_err());
        assert!(new.join(WALLET_FILE).exists() && new.join(HARDWARE_FILE).exists());

        // no usable hardware: software, kept from then on
        let soft = key_store(Some(&old), "d", with(&chip)).unwrap();
        assert_eq!(soft.security_level(), SecurityLevel::Software);
        *chip.down.lock().unwrap() = false;
        assert_eq!(key_store(Some(&old), "d", with(&chip)).unwrap().public_key_sec1(), soft.public_key_sec1());

        // the files on another phone: set aside, and a new wallet
        let other = key_store(Some(&new), "d", with(&FakeChip::default())).unwrap();
        assert_ne!(other.public_key_sec1(), first.public_key_sec1());
        assert!(!new.join(WALLET_FILE).exists() && new.join(format!("{WALLET_FILE}.keys-gone")).exists());
        std::fs::remove_dir_all(&base).unwrap();
    }
}
