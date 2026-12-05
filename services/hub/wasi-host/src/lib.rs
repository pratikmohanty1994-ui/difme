//! Wasmtime sandbox for WASI Preview 2 plug-ins (ADR-016), shared by the QUIC hub (services/hub) and the edge app
//! (edge/core). Every call runs in a fresh [`Store`] with:
//!
//! * **no ambient authority**: the WASI context grants no preopened directory, environment variable, argument,
//!   socket, name lookup or stdio unless [`Capabilities`] names it. A granted directory is read-only unless marked
//!   writable; a granted TCP address is the only address the plug-in may connect to (no bind, listen or UDP);
//! * a **fuel** budget (deterministic instruction count) and an **epoch deadline** (wall clock, driven by one ticker
//!   thread per [`Sandbox`]), so neither a tight loop nor a slow host call can hold a caller;
//! * a **memory cap** (linear memory, tables, instances);
//! * an **integrity gate**: the component's Blake3 must match its pinned digest before it is compiled.
//!
//! [`Plugin`] runs components of the generic `difme:plugin` world (services/hub/wit/plugin.wit: JSON in, JSON out).
//! Hosts of other worlds (the edge's `difme:rules` offline-limit rule) use [`Sandbox::linker`], [`Sandbox::store`]
//! and their own `bindgen!` output on the same sandbox.

use std::fmt;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use wasmtime::component::{Component, Linker, ResourceTable};
use wasmtime::{Config, Engine, ResourceLimiter, Store, StoreLimits, StoreLimitsBuilder, Trap};
use wasmtime_wasi::sockets::SocketAddrUse;
use wasmtime_wasi::{FsPerms, WasiCtx, WasiCtxBuilder, WasiCtxView, WasiView};

pub use wasmtime;

/// How often the epoch advances. Deadlines are rounded up to whole ticks (plus one for the tick in progress).
pub const EPOCH_TICK: Duration = Duration::from_millis(2);

/// Why a plug-in could not be loaded or did not answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Error {
    /// The component's Blake3 does not match its pin (or the pin is malformed).
    Integrity(String),
    /// The bytes are not a component of the expected world, or the engine refused them.
    Load(String),
    /// A grant could not be set up (e.g. a granted directory does not exist on the host).
    Grant(String),
    /// The fuel budget ran out.
    OutOfFuel,
    /// The epoch deadline passed.
    Deadline,
    /// The plug-in tried to grow memory (or tables, instances) past its cap.
    Memory,
    /// Any other trap.
    Trap(String),
    /// The plug-in ran to completion and returned an error.
    Plugin(String),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Integrity(m) => write!(f, "integrity: {m}"),
            Error::Load(m) => write!(f, "load: {m}"),
            Error::Grant(m) => write!(f, "grant: {m}"),
            Error::OutOfFuel => f.write_str("plug-in ran out of fuel"),
            Error::Deadline => f.write_str("plug-in passed its deadline"),
            Error::Memory => f.write_str("plug-in exceeded its memory limit"),
            Error::Trap(m) => write!(f, "trap: {m}"),
            Error::Plugin(m) => write!(f, "plug-in error: {m}"),
        }
    }
}

impl std::error::Error for Error {}

/// A directory the plug-in may open, mapped to a guest path.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DirGrant {
    pub host: PathBuf,
    pub guest: String,
    pub writable: bool,
}

/// What a plug-in may reach besides its own memory. `Default` grants nothing.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Capabilities {
    pub dirs: Vec<DirGrant>,
    /// Environment variables visible to the plug-in (the host's own environment is never inherited).
    pub env: Vec<(String, String)>,
    /// Exact addresses the plug-in may open TCP connections to. Nothing else: no bind, listen, accept or UDP.
    pub tcp_connect: Vec<SocketAddr>,
    /// Pass the plug-in's stderr to the host's (diagnostics). Off by default.
    pub stderr: bool,
}

/// Per-call budgets.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Limits {
    pub fuel: u64,
    pub deadline: Duration,
    pub memory_bytes: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Limits { fuel: 50_000_000, deadline: Duration::from_millis(250), memory_bytes: 32 << 20 }
    }
}

/// Store data: the WASI context plus the resource limiter, which records whether it refused a growth so a trap that
/// follows (the guest's allocator aborting) is reported as [`Error::Memory`].
pub struct HostState {
    wasi: WasiCtx,
    table: ResourceTable,
    limits: StoreLimits,
    memory_refused: bool,
}

impl HostState {
    pub fn memory_refused(&self) -> bool {
        self.memory_refused
    }
}

impl WasiView for HostState {
    fn ctx(&mut self) -> WasiCtxView<'_> {
        WasiCtxView { ctx: &mut self.wasi, table: &mut self.table }
    }
}

impl ResourceLimiter for HostState {
    fn memory_growing(&mut self, current: usize, desired: usize, maximum: Option<usize>) -> wasmtime::Result<bool> {
        let ok = self.limits.memory_growing(current, desired, maximum)?;
        self.memory_refused |= !ok;
        Ok(ok)
    }

    fn table_growing(&mut self, current: usize, desired: usize, maximum: Option<usize>) -> wasmtime::Result<bool> {
        let ok = self.limits.table_growing(current, desired, maximum)?;
        self.memory_refused |= !ok;
        Ok(ok)
    }

    fn instances(&self) -> usize {
        self.limits.instances()
    }

    fn tables(&self) -> usize {
        self.limits.tables()
    }

    fn memories(&self) -> usize {
        self.limits.memories()
    }
}

/// One Wasmtime engine (fuel and epoch interruption on, component model on) plus the thread that advances its epoch.
pub struct Sandbox {
    engine: Engine,
    stop: Arc<AtomicBool>,
    ticker: Option<std::thread::JoinHandle<()>>,
}

impl Sandbox {
    pub fn new() -> Result<Arc<Self>, Error> {
        let mut config = Config::new();
        config.wasm_component_model(true).consume_fuel(true).epoch_interruption(true);
        let engine = Engine::new(&config).map_err(load_err)?;
        let stop = Arc::new(AtomicBool::new(false));
        let ticker = {
            let (engine, stop) = (engine.clone(), stop.clone());
            std::thread::Builder::new()
                .name("wasi-epoch".into())
                .spawn(move || {
                    while !stop.load(Ordering::Relaxed) {
                        std::thread::sleep(EPOCH_TICK);
                        engine.increment_epoch();
                    }
                })
                .map_err(|e| Error::Load(format!("epoch ticker: {e}")))?
        };
        Ok(Arc::new(Sandbox { engine, stop, ticker: Some(ticker) }))
    }

    pub fn engine(&self) -> &Engine {
        &self.engine
    }

    /// A linker with WASI Preview 2 (synchronous bindings). What a plug-in can actually do through it is decided per
    /// store by its [`Capabilities`].
    pub fn linker(&self) -> Result<Linker<HostState>, Error> {
        let mut linker = Linker::new(&self.engine);
        wasmtime_wasi::p2::add_to_linker_sync(&mut linker).map_err(load_err)?;
        Ok(linker)
    }

    /// Checks the pin, then compiles the component.
    pub fn compile(&self, wasm: &[u8], pinned_blake3: &str) -> Result<Component, Error> {
        verify_pinned(wasm, pinned_blake3)?;
        Component::from_binary(&self.engine, wasm).map_err(load_err)
    }

    /// A fresh store for one call: the granted capabilities only, a full fuel tank and a deadline from now.
    pub fn store(&self, caps: &Capabilities, limits: &Limits) -> Result<Store<HostState>, Error> {
        let mut wasi = WasiCtxBuilder::new();
        for d in &caps.dirs {
            let perms = if d.writable { FsPerms::ReadWrite } else { FsPerms::ReadOnly };
            wasi.preopened_dir(&d.host, &d.guest, perms)
                .map_err(|e| Error::Grant(format!("directory {}: {e:#}", d.host.display())))?;
        }
        for (k, v) in &caps.env {
            wasi.env(k, v);
        }
        if !caps.tcp_connect.is_empty() {
            let allowed: Arc<[SocketAddr]> = caps.tcp_connect.clone().into();
            wasi.allow_tcp(true).socket_addr_check(move |addr, usage| {
                let ok = match usage {
                    SocketAddrUse::TcpConnect => allowed.contains(&addr),
                    // connect() binds implicitly to the wildcard address with an ephemeral port first.
                    SocketAddrUse::TcpBind => addr.ip().is_unspecified() && addr.port() == 0,
                    _ => false,
                };
                Box::pin(async move { ok })
            });
        }
        if caps.stderr {
            wasi.inherit_stderr();
        }
        let host = HostState {
            wasi: wasi.build(),
            table: ResourceTable::new(),
            limits: StoreLimitsBuilder::new().memory_size(limits.memory_bytes).instances(8).tables(8).memories(4).build(),
            memory_refused: false,
        };
        let mut store = Store::new(&self.engine, host);
        store.limiter(|h| h);
        store.set_fuel(limits.fuel).map_err(load_err)?;
        let ticks = limits.deadline.as_micros().div_ceil(EPOCH_TICK.as_micros()).max(1) as u64 + 1;
        store.set_epoch_deadline(ticks);
        store.epoch_deadline_trap();
        Ok(store)
    }

    /// Maps an error from a call into the store to the reason a caller can act on.
    pub fn classify(store: &Store<HostState>, e: wasmtime::Error) -> Error {
        match e.downcast_ref::<Trap>() {
            Some(Trap::OutOfFuel) => Error::OutOfFuel,
            Some(Trap::Interrupt) => Error::Deadline,
            _ if store.data().memory_refused() => Error::Memory,
            _ => Error::Trap(format!("{e:#}")),
        }
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.ticker.take() {
            let _ = t.join();
        }
    }
}

/// Blake3 of `bytes`, lowercase hex.
pub fn blake3_hex(bytes: &[u8]) -> String {
    blake3::hash(bytes).to_hex().to_string()
}

/// SHA-256 of `bytes`, lowercase hex (what the attestation verifier lists as an approved Wasm build).
pub fn sha256_hex(bytes: &[u8]) -> String {
    use sha2::Digest;
    sha2::Sha256::digest(bytes).iter().map(|b| format!("{b:02x}")).collect()
}

/// Constant-time comparison of `bytes`' Blake3 with a pinned hex digest.
pub fn verify_pinned(bytes: &[u8], pinned_hex: &str) -> Result<(), Error> {
    let pinned = blake3::Hash::from_hex(pinned_hex.trim()).map_err(|e| Error::Integrity(format!("bad pin: {e}")))?;
    if blake3::hash(bytes) == pinned { Ok(()) } else { Err(Error::Integrity("component does not match its pinned Blake3".into())) }
}

fn load_err(e: impl fmt::Display) -> Error {
    Error::Load(format!("{e:#}"))
}

mod bindings {
    wasmtime::component::bindgen!({ world: "plugin", path: "../wit" });
}

use bindings::{Plugin as PluginWorld, PluginPre};

/// A loaded `difme:plugin` component: pinned, compiled once, instantiated per call in a fresh sandboxed store.
pub struct Plugin {
    sandbox: Arc<Sandbox>,
    pre: PluginPre<HostState>,
    caps: Capabilities,
    limits: Limits,
    describe: String,
    operations: Vec<String>,
    sha256: String,
    blake3: String,
}

impl Plugin {
    pub fn load(sandbox: Arc<Sandbox>, wasm: &[u8], pinned_blake3: &str, caps: Capabilities, limits: Limits) -> Result<Self, Error> {
        let component = sandbox.compile(wasm, pinned_blake3)?;
        let linker = sandbox.linker()?;
        let pre = PluginPre::new(linker.instantiate_pre(&component).map_err(load_err)?).map_err(load_err)?;
        let mut me = Plugin { sandbox, pre, caps, limits, describe: String::new(), operations: Vec::new(), sha256: sha256_hex(wasm), blake3: blake3_hex(wasm) };
        let (mut store, p) = me.instantiate()?;
        let h = p.difme_plugin_handler();
        me.describe = h.call_describe(&mut store).map_err(|e| Sandbox::classify(&store, e))?;
        me.operations = h.call_operations(&mut store).map_err(|e| Sandbox::classify(&store, e))?;
        Ok(me)
    }

    fn instantiate(&self) -> Result<(Store<HostState>, PluginWorld), Error> {
        let mut store = self.sandbox.store(&self.caps, &self.limits)?;
        let p = self.pre.instantiate(&mut store).map_err(|e| Sandbox::classify(&store, e))?;
        Ok((store, p))
    }

    /// Runs `op` on `input` (JSON) in a fresh sandbox and returns the plug-in's JSON answer.
    pub fn call(&self, op: &str, input: &str) -> Result<String, Error> {
        let (mut store, p) = self.instantiate()?;
        match p.difme_plugin_handler().call_call(&mut store, op, input) {
            Ok(Ok(out)) => Ok(out),
            Ok(Err(msg)) => Err(Error::Plugin(msg)),
            Err(e) => Err(Sandbox::classify(&store, e)),
        }
    }

    pub fn describe(&self) -> &str {
        &self.describe
    }

    pub fn operations(&self) -> &[String] {
        &self.operations
    }

    pub fn serves(&self, op: &str) -> bool {
        self.operations.iter().any(|o| o == op)
    }

    pub fn capabilities(&self) -> &Capabilities {
        &self.caps
    }

    pub fn limits(&self) -> &Limits {
        &self.limits
    }

    pub fn sha256(&self) -> &str {
        &self.sha256
    }

    pub fn blake3(&self) -> &str {
        &self.blake3
    }
}
