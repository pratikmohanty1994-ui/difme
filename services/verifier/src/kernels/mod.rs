//! The kernels a verifier node serves. A kernel is one fixed way of judging an artifact (a checker program, its
//! pinned files and the rules below); its digest is what a TaskSpec pins in `verification.kernel_digest`, so the
//! buyer knows before funding exactly what will decide the job, and a receipt names the kernel that did.
//!
//! Verdicts follow one rule across kernels: **affirmed** only when a checker accepted a certificate;
//! **counterexample** only when the provider's own artifact is at fault (a wrong model, an invalid proof, a property
//! violated); **inconclusive** for everything that cannot be laid at the provider's door — a defect in the buyer's
//! pinned problem, a timeout, a checker that could not finish, a proof with unchecked (trusted) steps. A
//! counterexample slashes the provider's bond, so it is never inferred from silence.

pub mod formal;

use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::io::Read;
use std::path::{Path, PathBuf};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Verdict {
    Affirmed,
    Counterexample,
    Inconclusive,
}

impl Verdict {
    pub fn as_str(self) -> &'static str {
        match self {
            Verdict::Affirmed => "affirmed",
            Verdict::Counterexample => "counterexample",
            Verdict::Inconclusive => "inconclusive",
        }
    }
}

/// What a kernel concluded and why. `checker` is the tail of the checker's own report, kept in the evidence bundle.
#[derive(Debug)]
pub struct Outcome {
    pub verdict: Verdict,
    pub reason: String,
    pub checker: Option<CheckerReport>,
}

#[derive(Debug, Clone)]
pub struct CheckerReport {
    pub code: Option<i32>,
    pub timed_out: bool,
    pub output: String,
}

impl Outcome {
    pub fn new(verdict: Verdict, reason: impl Into<String>) -> Self {
        Outcome { verdict, reason: reason.into(), checker: None }
    }
    fn with(mut self, run: &crate::tools::Run) -> Self {
        let out = run.output();
        // the last 16 KiB: where checkers put their verdict and first error
        let tail = out.char_indices().rev().nth(16 * 1024).map_or(out.as_str(), |(i, _)| &out[i..]);
        self.checker = Some(CheckerReport { code: run.code, timed_out: run.timed_out, output: tail.to_string() });
        self
    }
}

/// What one job hands a kernel. The service has already checked the artifact's digest and, when the spec pins
/// one, that `problem` is the pinned problem.
pub struct Job<'a> {
    /// `verification.formal_constraints` from the TaskSpec (SMT-LIB 2 commands).
    pub constraints: &'a [String],
    /// The problem pinned by `verification.problem_digest` (a CNF, or a TLA+ properties module and its config).
    pub problem: Option<&'a Value>,
    /// The provider's artifact (a JSON document whose `kind` names this kernel).
    pub artifact: &'a Value,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// A model for the constraints, evaluated by Z3.
    SmtModel,
    /// An unsatisfiability proof in Alethe, checked by Carcara.
    SmtUnsatAlethe,
    /// An unsatisfiability proof in CPC, checked by Ethos against the constraints.
    SmtUnsatCpc,
    /// A DRAT refutation of the pinned CNF, checked by drat-trim.
    SatDrat,
    /// The provider's TLA+ module model-checked by TLC against the pinned properties.
    TlaTlc,
    /// The same, bounded and symbolic, by Apalache.
    TlaApalache,
}

impl Kind {
    pub const ALL: [Kind; 6] = [Kind::SmtModel, Kind::SmtUnsatAlethe, Kind::SmtUnsatCpc, Kind::SatDrat, Kind::TlaTlc, Kind::TlaApalache];

    pub fn name(self) -> &'static str {
        match self {
            Kind::SmtModel => "smt-model",
            Kind::SmtUnsatAlethe => "smt-unsat-alethe",
            Kind::SmtUnsatCpc => "smt-unsat-cpc",
            Kind::SatDrat => "sat-drat",
            Kind::TlaTlc => "tla-tlc",
            Kind::TlaApalache => "tla-apalache",
        }
    }

    /// The `verification.tier` this kernel serves (ADR-037).
    pub fn tier(self) -> u8 {
        1
    }

    /// Whether a TaskSpec using this kernel must pin a problem (`verification.problem_digest`).
    pub fn needs_problem(self) -> bool {
        matches!(self, Kind::SatDrat | Kind::TlaTlc | Kind::TlaApalache)
    }
}

/// Where the checker programs are, from the environment (the verifier image sets these).
#[derive(Clone, Debug, Default)]
pub struct Toolbox {
    pub z3: Option<PathBuf>,
    pub carcara: Option<PathBuf>,
    pub ethos: Option<PathBuf>,
    /// The CPC signature directory (`Cpc.eo` and its includes), from the cvc5 release the proofs come from.
    pub cpc_signature: Option<PathBuf>,
    pub drat_trim: Option<PathBuf>,
    pub java: Option<PathBuf>,
    pub tla2tools: Option<PathBuf>,
    pub apalache: Option<PathBuf>,
    pub limits: crate::tools::Limits,
    /// `-Xmx` for TLC and Apalache, MiB.
    pub jvm_heap_mb: u64,
}

impl Toolbox {
    pub fn from_env() -> Self {
        let path = |k: &str| std::env::var_os(k).filter(|v| !v.is_empty()).map(PathBuf::from);
        let num = |k: &str, d: u64| std::env::var(k).ok().and_then(|v| v.parse().ok()).unwrap_or(d);
        let secs = num("VERIFIER_KERNEL_TIMEOUT_S", 120);
        Toolbox {
            z3: path("VERIFIER_Z3"),
            carcara: path("VERIFIER_CARCARA"),
            ethos: path("VERIFIER_ETHOS"),
            cpc_signature: path("VERIFIER_CPC_SIGNATURE"),
            drat_trim: path("VERIFIER_DRAT_TRIM"),
            java: path("VERIFIER_JAVA"),
            tla2tools: path("VERIFIER_TLA2TOOLS"),
            apalache: path("VERIFIER_APALACHE"),
            limits: crate::tools::Limits {
                wall: std::time::Duration::from_secs(secs),
                cpu_s: secs,
                ..Default::default()
            },
            jvm_heap_mb: num("VERIFIER_JVM_HEAP_MB", 1024),
        }
    }

    /// The program and pinned files of a kernel, or `None` when this node lacks a tool it needs.
    fn tool(&self, kind: Kind) -> Option<(PathBuf, Vec<(String, PathBuf)>)> {
        let one = |role: &str, p: &Option<PathBuf>| p.clone().map(|p| (role.to_string(), p));
        let jdk = || {
            let java = self.java.clone()?;
            // <jdk>/bin/java → <jdk>/lib/modules: the class library the checker runs on
            let modules = java.parent()?.parent()?.join("lib/modules");
            Some(vec![("java".to_string(), java), ("jdk/lib/modules".to_string(), modules)])
        };
        let (program, pinned) = match kind {
            Kind::SmtModel => (self.z3.clone()?, vec![one("z3", &self.z3)?]),
            Kind::SmtUnsatAlethe => (self.carcara.clone()?, vec![one("carcara", &self.carcara)?]),
            Kind::SmtUnsatCpc => {
                let mut v = vec![one("ethos", &self.ethos)?];
                v.extend(tree("cpc", self.cpc_signature.as_ref()?).ok()?);
                (self.ethos.clone()?, v)
            }
            Kind::SatDrat => (self.drat_trim.clone()?, vec![one("drat-trim", &self.drat_trim)?]),
            Kind::TlaTlc => {
                let mut v = jdk()?;
                v.push(one("tla2tools.jar", &self.tla2tools)?);
                (self.java.clone()?, v)
            }
            Kind::TlaApalache => {
                let mut v = jdk()?;
                v.push(one("apalache.jar", &self.apalache)?);
                (self.java.clone()?, v)
            }
        };
        Some((program, pinned))
    }
}

/// Every file under `dir`, as (`prefix/relative/path`, path), in byte order of the relative path.
fn tree(prefix: &str, dir: &Path) -> std::io::Result<Vec<(String, PathBuf)>> {
    fn walk(base: &Path, dir: &Path, out: &mut Vec<(String, PathBuf)>) -> std::io::Result<()> {
        for e in std::fs::read_dir(dir)? {
            let p = e?.path();
            if p.is_dir() {
                walk(base, &p, out)?;
            } else {
                let rel = p.strip_prefix(base).map_err(std::io::Error::other)?.to_string_lossy().into_owned();
                out.push((rel, p));
            }
        }
        Ok(())
    }
    let mut out = Vec::new();
    walk(dir, dir, &mut out)?;
    out.sort_by(|a, b| a.0.cmp(&b.0));
    Ok(out.into_iter().map(|(r, p)| (format!("{prefix}/{r}"), p)).collect())
}

fn sha256_file(p: &Path) -> std::io::Result<String> {
    let mut f = std::fs::File::open(p)?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 1 << 20];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(hex(&h.finalize()))
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// A kernel this node can run, with its digest.
#[derive(Clone, Debug)]
pub struct Kernel {
    pub kind: Kind,
    /// `sha256:<hex>` of the JCS description: kernel name, verifier version and the sha256 of every pinned file.
    pub digest: String,
    /// The checker program (for TLC and Apalache, the JVM).
    pub program: PathBuf,
    pub description: Value,
}

impl Kernel {
    pub fn name(&self) -> &'static str {
        self.kind.name()
    }
}

/// The kernels whose tools are present, each with its digest. Reads every pinned file once (startup only).
pub fn kernels(tb: &Toolbox) -> std::io::Result<Vec<Kernel>> {
    let mut out = Vec::new();
    for kind in Kind::ALL {
        let Some((program, pinned)) = tb.tool(kind) else { continue };
        let mut files = serde_json::Map::new();
        for (role, p) in &pinned {
            files.insert(role.clone(), Value::String(sha256_file(p).map_err(|e| std::io::Error::new(e.kind(), format!("{}: {e}", p.display())))?));
        }
        let description = json!({
            "kernel": kind.name(),
            "tier": kind.tier(),
            "verifier": concat!("difme-verifier/", env!("CARGO_PKG_VERSION")),
            "files": files,
        });
        let jcs = crate::jcs::canonical(&description).expect("integers and strings only");
        let digest = format!("sha256:{}", hex(&Sha256::digest(jcs.as_bytes())));
        out.push(Kernel { kind, digest, program, description });
    }
    Ok(out)
}

/// Runs `kernel` on `job` in the scratch directory `dir` (empty, owned by this job).
pub async fn check(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path) -> Outcome {
    match job.artifact.get("kind").and_then(Value::as_str) {
        Some(k) if k == kernel.name() => {}
        other => return Outcome::new(Verdict::Counterexample, format!("artifact kind {other:?} is not {}", kernel.name())),
    }
    if kernel.kind.needs_problem() && job.problem.is_none() {
        return Outcome::new(Verdict::Inconclusive, format!("{} needs a problem pinned by verification.problem_digest", kernel.name()));
    }
    formal::check(kernel, tb, job, dir).await
}
