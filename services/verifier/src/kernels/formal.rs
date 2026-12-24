//! Tier 1 (ADR-037): formal certificates. The verifier never trusts a solver's say-so; it checks a certificate with
//! a small, independent checker.
//!
//! | kernel             | artifact                         | checker   | affirmed when                                |
//! |--------------------|----------------------------------|-----------|----------------------------------------------|
//! | `smt-model`        | values for every declared const  | Z3        | the constraints with those values are `sat`  |
//! | `smt-unsat-alethe` | Alethe proof of the constraints  | Carcara   | `valid` (a `holey` proof is inconclusive)    |
//! | `smt-unsat-cpc`    | CPC proof of the constraints     | Ethos     | `correct` (an `incomplete` one is not)        |
//! | `sat-drat`         | DRAT refutation of the CNF       | drat-trim | `s VERIFIED`                                 |
//! | `tla-tlc`          | module `Impl`                    | TLC       | exit 0 on the pinned properties and config   |
//! | `tla-apalache`     | module `Impl`                    | Apalache  | exit 0 up to the pinned length               |
//!
//! cvc5 proofs come in two formats because cvc5's own rewrite rules are published only in CPC syntax: Carcara
//! checks Alethe proofs, and fine-grained theory steps that it cannot check come out `holey`; Ethos, from the cvc5
//! project, checks CPC proofs against those rules and against the constraints themselves (`--reference`), so a
//! proof of some other problem is refused.

use super::{Job, Kernel, Kind, Outcome, Toolbox, Verdict};
use crate::sexp::{self, Sexp};
use crate::tools::{self, Run};
use serde_json::Value;
use std::collections::BTreeMap;
use std::path::Path;

/// File names the checkers report errors against; an error located in the problem is the buyer's, not the provider's.
const PROBLEM: &str = "problem.smt2";
const PROOF: &str = "proof";

pub async fn check(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path) -> Outcome {
    let r = match kernel.kind {
        Kind::SmtModel => smt_model(kernel, tb, job, dir).await,
        Kind::SmtUnsatAlethe => smt_unsat(kernel, tb, job, dir, Format::Alethe).await,
        Kind::SmtUnsatCpc => smt_unsat(kernel, tb, job, dir, Format::Cpc).await,
        Kind::SatDrat => sat_drat(kernel, tb, job, dir).await,
        Kind::TlaTlc | Kind::TlaApalache => tla(kernel, tb, job, dir).await,
        Kind::Fulfil | Kind::SandboxWasi | Kind::ConformanceAa => return Outcome::new(Verdict::Inconclusive, format!("{} is not a formal kernel", kernel.name())),
    };
    r.unwrap_or_else(|e| e)
}

type Checked = Result<Outcome, Outcome>;

fn spec_defect(reason: impl Into<String>) -> Outcome {
    Outcome::new(Verdict::Inconclusive, format!("problem: {}", reason.into()))
}

fn provider_fault(reason: impl Into<String>) -> Outcome {
    Outcome::new(Verdict::Counterexample, reason.into())
}

async fn exec(kernel: &Kernel, tb: &Toolbox, args: Vec<String>, dir: &Path, env: &[(&str, String)]) -> Result<Run, Outcome> {
    tools::run(&kernel.program, &args, dir, env, &limits(kernel, tb))
        .await
        .map_err(|e| Outcome::new(Verdict::Inconclusive, format!("{} could not start: {e}", kernel.name())))
}

fn limits(kernel: &Kernel, tb: &Toolbox) -> tools::Limits {
    let mut l = tb.limits.clone();
    if matches!(kernel.kind, Kind::TlaTlc | Kind::TlaApalache) {
        l.address_space = None; // the JVM is held by -Xmx and the pod's memory limit
    }
    l
}

fn write(dir: &Path, name: &str, text: &str) -> Result<(), Outcome> {
    std::fs::write(dir.join(name), text).map_err(|e| Outcome::new(Verdict::Inconclusive, format!("scratch file {name}: {e}")))
}

fn artifact_text<'a>(job: &'a Job<'_>, field: &str) -> Result<&'a str, Outcome> {
    job.artifact.get(field).and_then(Value::as_str).ok_or_else(|| provider_fault(format!("artifact.{field}: a string is required")))
}

// ---- the buyer's constraints ---------------------------------------------------------------------------------------

/// SMT-LIB commands a TaskSpec's constraints may use. Everything else (`check-sat`, options, `include`, `exit`, …)
/// is the verifier's to add, or not at all.
const CONSTRAINT_COMMANDS: [&str; 7] = ["set-logic", "declare-sort", "define-sort", "declare-const", "declare-fun", "define-fun", "assert"];

/// The constraints as parsed commands: `set-logic` at most once and first, at least one `assert`.
fn constraints(job: &Job<'_>) -> Result<Vec<Sexp>, Outcome> {
    let mut cmds = Vec::new();
    for (i, c) in job.constraints.iter().enumerate() {
        let parsed = sexp::parse_all(c).map_err(|e| spec_defect(format!("formal_constraints[{i}]: {e}")))?;
        cmds.extend(parsed);
    }
    for (i, c) in cmds.iter().enumerate() {
        match c.head() {
            Some("set-logic") if i == 0 => {}
            Some("set-logic") => return Err(spec_defect("set-logic must come first, once")),
            Some(h) if CONSTRAINT_COMMANDS.contains(&h) => {}
            _ => return Err(spec_defect(format!("command not allowed in formal_constraints: {c}"))),
        }
    }
    if !cmds.iter().any(|c| c.head() == Some("assert")) {
        return Err(spec_defect("formal_constraints assert nothing"));
    }
    Ok(cmds)
}

/// One command per line, so a checker's line numbers say whose text an error is in.
fn script(cmds: &[Sexp]) -> String {
    cmds.iter().map(|c| format!("{c}\n")).collect()
}

// ---- smt-model -----------------------------------------------------------------------------------------------------

async fn smt_model(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path) -> Checked {
    let cmds = constraints(job)?;
    // the constants the model must give: declare-const, and declare-fun of no arguments
    let mut consts = Vec::new();
    for c in &cmds {
        let it = c.items();
        match c.head() {
            Some("declare-const") => consts.push(it.get(1).and_then(Sexp::symbol).ok_or_else(|| spec_defect(format!("malformed {c}")))?.to_string()),
            Some("declare-fun") => match it.get(2) {
                Some(Sexp::List(args)) if args.is_empty() => consts.push(it[1].symbol().ok_or_else(|| spec_defect(format!("malformed {c}")))?.to_string()),
                _ => return Err(spec_defect("smt-model checks constants only; declare-fun with arguments needs an unsat kernel")),
            },
            _ => {}
        }
    }
    let Some(assignments) = job.artifact.get("assignments").and_then(Value::as_object) else {
        return Err(provider_fault("artifact.assignments: an object of SMT-LIB values is required"));
    };
    let mut values = BTreeMap::new();
    for (name, v) in assignments {
        if !consts.contains(name) {
            return Err(provider_fault(format!("assignment to {name}, which the constraints do not declare")));
        }
        let text = v.as_str().ok_or_else(|| provider_fault(format!("assignments.{name}: an SMT-LIB value as a string")))?;
        let value = match sexp::parse_all(text) {
            Ok(mut one) if one.len() == 1 => one.remove(0),
            _ => return Err(provider_fault(format!("assignments.{name}: not one SMT-LIB term"))),
        };
        if !is_value(&value) {
            return Err(provider_fault(format!("assignments.{name}: {value} is not a literal value")));
        }
        values.insert(name.clone(), value);
    }
    if let Some(missing) = consts.iter().find(|c| !values.contains_key(*c)) {
        return Err(provider_fault(format!("no value for {missing}")));
    }

    let mut text = script(&cmds);
    let first_value_line = cmds.len() + 1;
    for (name, value) in &values {
        text.push_str(&format!("(assert (= {name} {value}))\n"));
    }
    text.push_str("(check-sat)\n");
    write(dir, PROBLEM, &text)?;
    let secs = tb.limits.wall.as_secs().max(1);
    // smtlib2_compliant: strict SMT-LIB sorts (by default Z3 coerces, e.g. a Bool where an Int belongs)
    let args = vec!["-smt2".into(), "smtlib2_compliant=true".into(), format!("-T:{secs}"), "-memory:1536".into(), PROBLEM.into()];
    let run = exec(kernel, tb, args, dir, &[]).await?;
    if run.timed_out {
        return Ok(Outcome::new(Verdict::Inconclusive, "z3 timed out").with(&run));
    }
    // Z3 reports `(error "line L column C: …")` and carries on; an error in the provider's lines is theirs.
    if let Some(line) = run.stdout.lines().find(|l| l.starts_with("(error")) {
        let at = line.split("line ").nth(1).and_then(|r| r.split(' ').next()).and_then(|n| n.parse::<usize>().ok());
        return Ok(match at {
            Some(l) if l >= first_value_line => provider_fault(format!("a value is ill-sorted: {line}")),
            _ => spec_defect(format!("z3: {line}")),
        }
        .with(&run));
    }
    let answer = run.stdout.lines().map(str::trim).rfind(|l| !l.is_empty()).unwrap_or("");
    Ok(match answer {
        "sat" => Outcome::new(Verdict::Affirmed, "the model satisfies the constraints"),
        "unsat" => provider_fault("the model violates the constraints"),
        _ => Outcome::new(Verdict::Inconclusive, format!("z3 answered {answer:?}")),
    }
    .with(&run))
}

/// A closed literal: numeral, decimal, `#x`/`#b`, string, `true`/`false`, `(- v)`, `(/ v v)`, `(_ bvN w)`.
fn is_value(v: &Sexp) -> bool {
    match v {
        Sexp::Numeral(_) | Sexp::Decimal(_) | Sexp::Bits(_) | Sexp::Str(_) => true,
        Sexp::Symbol(s) => s == "true" || s == "false",
        Sexp::List(items) => match (v.head(), items.len()) {
            (Some("-"), 2) => is_value(&items[1]),
            (Some("/"), 3) => is_value(&items[1]) && is_value(&items[2]),
            (Some("_"), 3) => {
                items[1].symbol().and_then(|s| s.strip_prefix("bv")).is_some_and(|n| !n.is_empty() && n.bytes().all(|c| c.is_ascii_digit()))
                    && matches!(items[2], Sexp::Numeral(_))
            }
            _ => false,
        },
        _ => false,
    }
}

// ---- smt-unsat-alethe / smt-unsat-cpc -----------------------------------------------------------------------------

#[derive(Clone, Copy)]
enum Format {
    Alethe,
    Cpc,
}

/// Proof commands each format may contain; nothing that reads files, consults an oracle or declares new rules.
fn proof_commands(f: Format) -> &'static [&'static str] {
    match f {
        Format::Alethe => &["assume", "step", "anchor", "define-fun"],
        Format::Cpc => &["define", "assume", "assume-push", "step", "step-pop"],
    }
}

async fn smt_unsat(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path, format: Format) -> Checked {
    let cmds = constraints(job)?;
    let mut problem = script(&cmds);
    problem.push_str("(check-sat)\n");
    let proof_text = artifact_text(job, "proof")?;
    let mut proof = sexp::parse_all(proof_text).map_err(|e| provider_fault(format!("proof: {e}")))?;
    // cvc5 prints a proof as one list of commands; both checkers take it with or without that outer list
    if let [Sexp::List(items)] = proof.as_slice()
        && items.first().is_some_and(|c| matches!(c, Sexp::List(_)))
    {
        proof = items.clone();
    }
    if proof.is_empty() {
        return Err(provider_fault("proof: empty"));
    }
    if let Some(bad) = proof.iter().find(|c| !c.head().is_some_and(|h| proof_commands(format).contains(&h))) {
        let shown: String = bad.to_string().chars().take(80).collect();
        return Err(provider_fault(format!("proof: command not allowed: {shown}")));
    }
    write(dir, PROBLEM, &problem)?;
    write(dir, PROOF, &script(&proof))?;
    let args = match format {
        Format::Alethe => vec!["check".into(), PROOF.into(), PROBLEM.into()],
        Format::Cpc => {
            let sig = tb.cpc_signature.as_ref().expect("kernel exists only with its signature").join("Cpc.eo");
            vec![format!("--include={}", sig.display()), format!("--reference={PROBLEM}"), "--require-proof-of-false".into(), PROOF.into()]
        }
    };
    let run = exec(kernel, tb, args, dir, &[]).await?;
    if run.timed_out {
        return Ok(Outcome::new(Verdict::Inconclusive, "proof checker timed out").with(&run));
    }
    let out = run.output();
    let problem_error = out.lines().any(|l| match format {
        Format::Alethe => l.trim_start().starts_with(&format!("--> in file {PROBLEM}:")),
        Format::Cpc => l.starts_with(&format!("Error: {PROBLEM}:")),
    });
    if problem_error {
        return Ok(spec_defect("the checker refused the constraints").with(&run));
    }
    let first = run.stdout.lines().map(str::trim).find(|l| !l.is_empty()).unwrap_or("");
    Ok(match (format, run.code, first) {
        (Format::Alethe, Some(0), "valid") => Outcome::new(Verdict::Affirmed, "Carcara: valid"),
        (Format::Alethe, Some(0), "holey") => Outcome::new(Verdict::Inconclusive, "Carcara: holey (steps it could not check)"),
        (Format::Alethe, Some(1), "invalid") => provider_fault("Carcara: invalid proof"),
        (Format::Cpc, Some(0), "correct") => Outcome::new(Verdict::Affirmed, "Ethos: correct"),
        (Format::Cpc, Some(0), "incomplete") => Outcome::new(Verdict::Inconclusive, "Ethos: incomplete (trusted steps)"),
        // Ethos aborts (SIGABRT, 134 through a shell) on any refusal: a wrong step, a proof of another problem, no
        // proof of false
        (Format::Cpc, None | Some(134), _) if out.contains("Error:") => provider_fault("Ethos: proof refused"),
        _ => Outcome::new(Verdict::Inconclusive, format!("checker ended {:?}: {first:?}", run.code)),
    }
    .with(&run))
}

// ---- sat-drat ------------------------------------------------------------------------------------------------------

async fn sat_drat(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path) -> Checked {
    let cnf = job.problem.and_then(Value::as_str).ok_or_else(|| spec_defect("the pinned problem must be a DIMACS CNF string"))?;
    dimacs(cnf).map_err(spec_defect)?;
    let proof = artifact_text(job, "proof")?;
    drat_text(proof).map_err(|e| provider_fault(format!("proof: {e}")))?;
    write(dir, "problem.cnf", cnf)?;
    write(dir, PROOF, proof)?;
    let secs = tb.limits.wall.as_secs().max(1);
    let run = exec(kernel, tb, vec!["problem.cnf".into(), PROOF.into(), "-t".into(), secs.to_string()], dir, &[]).await?;
    // drat-trim ends its progress lines with '\r'
    let said = |s: &str| run.stdout.split(['\r', '\n']).any(|l| l.trim() == s);
    Ok(if run.timed_out {
        Outcome::new(Verdict::Inconclusive, "drat-trim timed out")
    } else if said("s VERIFIED") && run.code == Some(0) {
        Outcome::new(Verdict::Affirmed, "drat-trim: s VERIFIED")
    } else if said("s NOT VERIFIED") {
        provider_fault("drat-trim: s NOT VERIFIED")
    } else {
        Outcome::new(Verdict::Inconclusive, format!("drat-trim ended {:?} without a verdict", run.code))
    }
    .with(&run))
}

/// DIMACS CNF: comments, one `p cnf V C` header, then exactly C clauses over variables 1..=V, each ending in 0.
fn dimacs(text: &str) -> Result<(), String> {
    let mut header: Option<(u64, u64)> = None;
    let (mut clauses, mut open) = (0u64, false);
    for line in text.lines().map(str::trim).filter(|l| !l.is_empty() && !l.starts_with('c')) {
        if let Some(h) = line.strip_prefix("p ") {
            let f: Vec<&str> = h.split_whitespace().collect();
            match (header, f.as_slice()) {
                (None, ["cnf", v, c]) => header = Some((v.parse().map_err(|_| "header: variables")?, c.parse().map_err(|_| "header: clauses")?)),
                _ => return Err("one 'p cnf <vars> <clauses>' header".into()),
            }
            continue;
        }
        let (vars, _) = header.ok_or("clauses before the 'p cnf' header")?;
        for t in line.split_whitespace() {
            let lit: i64 = t.parse().map_err(|_| format!("not a literal: {t:?}"))?;
            if lit == 0 {
                clauses += 1;
                open = false;
            } else if lit.unsigned_abs() > vars {
                return Err(format!("literal {lit} beyond {vars} variables"));
            } else {
                open = true;
            }
        }
    }
    let (_, declared) = header.ok_or("no 'p cnf' header")?;
    if open || clauses != declared {
        return Err(format!("{clauses} complete clauses, header says {declared}"));
    }
    Ok(())
}

/// Textual DRAT: lines of literals ending in 0, optionally starting with `d` (deletion). Binary DRAT is refused, so
/// the checker sees exactly what was read here.
fn drat_text(text: &str) -> Result<(), String> {
    for (n, line) in text.lines().enumerate().map(|(n, l)| (n + 1, l.trim())).filter(|(_, l)| !l.is_empty()) {
        let body = line.strip_prefix("d ").unwrap_or(line);
        let lits: Vec<&str> = body.split_whitespace().collect();
        if lits.last() != Some(&"0") || lits.iter().any(|t| t.parse::<i64>().is_err()) || lits[..lits.len() - 1].contains(&"0") {
            return Err(format!("line {n}: literals ending in a single 0"));
        }
    }
    Ok(())
}

// ---- tla-tlc / tla-apalache ----------------------------------------------------------------------------------------

/// The pinned problem: `{"module": <properties module, EXTENDS Impl>, "cfg": <TLC config>, "length"?: <Apalache bound>}`.
async fn tla(kernel: &Kernel, tb: &Toolbox, job: &Job<'_>, dir: &Path) -> Checked {
    let p = job.problem.and_then(Value::as_object).ok_or_else(|| spec_defect("the pinned problem must be {module, cfg}"))?;
    let module = p.get("module").and_then(Value::as_str).ok_or_else(|| spec_defect("problem.module"))?;
    let cfg = p.get("cfg").and_then(Value::as_str).ok_or_else(|| spec_defect("problem.cfg"))?;
    let name = module_name(module).ok_or_else(|| spec_defect("problem.module: no '---- MODULE <name> ----' line"))?;
    if name == "Impl" {
        return Err(spec_defect("the properties module cannot be named Impl"));
    }
    let imp = artifact_text(job, "module")?;
    if module_name(imp).as_deref() != Some("Impl") {
        return Err(provider_fault("artifact.module must be 'MODULE Impl'"));
    }
    write(dir, &format!("{name}.tla"), module)?;
    write(dir, "Impl.tla", imp)?;
    write(dir, "problem.cfg", cfg)?;
    let heap = format!("-Xmx{}m", tb.jvm_heap_mb);
    let (args, env): (Vec<String>, Vec<(&str, String)>) = match kernel.kind {
        Kind::TlaTlc => (
            vec![
                "-XX:+UseSerialGC".into(),
                heap,
                "-cp".into(),
                tb.tla2tools.as_ref().expect("kernel exists only with tla2tools").display().to_string(),
                "tlc2.TLC".into(),
                "-workers".into(),
                "1".into(),
                "-noGenerateSpecTE".into(),
                "-metadir".into(),
                dir.join("states").display().to_string(),
                "-config".into(),
                "problem.cfg".into(),
                format!("{name}.tla"),
            ],
            vec![("HOME", dir.display().to_string())],
        ),
        _ => {
            let length = match p.get("length") {
                None => 10,
                Some(v) => v.as_u64().filter(|l| (1..=100).contains(l)).ok_or_else(|| spec_defect("problem.length: 1..100"))?,
            };
            (
                vec![
                    "-XX:+UseSerialGC".into(),
                    heap,
                    format!("-Djava.io.tmpdir={}", dir.display()),
                    "-jar".into(),
                    tb.apalache.as_ref().expect("kernel exists only with apalache").display().to_string(),
                    "check".into(),
                    format!("--out-dir={}", dir.join("out").display()),
                    "--config=problem.cfg".into(),
                    format!("--length={length}"),
                    format!("{name}.tla"),
                ],
                vec![("HOME", dir.display().to_string())],
            )
        }
    };
    let run = exec(kernel, tb, args, dir, &env).await?;
    let checker = if kernel.kind == Kind::TlaTlc { "TLC" } else { "Apalache" };
    Ok(match (kernel.kind, run.code) {
        _ if run.timed_out => Outcome::new(Verdict::Inconclusive, format!("{checker} timed out")),
        (_, Some(0)) => Outcome::new(Verdict::Affirmed, format!("{checker}: no property violated")),
        // TLC: 10 assumption, 11 deadlock, 12 safety, 13 liveness, 14 assert; Apalache: 12 counterexample found
        (Kind::TlaTlc, Some(c @ 10..=14)) => provider_fault(format!("TLC: property violated (exit {c})")),
        (Kind::TlaApalache, Some(12)) => provider_fault("Apalache: property violated within the bound"),
        // parse, type or configuration errors (TLC 150-153, Apalache 75/120/255) cannot be told apart by module,
        // so they never slash
        (_, c) => Outcome::new(Verdict::Inconclusive, format!("{checker} ended {c:?} without a verdict")),
    }
    .with(&run))
}

/// The name on a module's `---- MODULE <name> ----` line (four or more dashes on each side).
fn module_name(text: &str) -> Option<String> {
    let line = text.lines().map(str::trim).find(|l| l.starts_with("----"))?;
    let mut words = line.trim_matches('-').split_whitespace();
    (words.next()? == "MODULE").then_some(())?;
    let name = words.next()?;
    let ok = !name.is_empty() && name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_') && name.bytes().any(|c| c.is_ascii_alphabetic());
    (ok && words.next().is_none()).then(|| name.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_are_closed_literals() {
        for ok in ["0", "12", "1.5", "#x0f", "#b1", "\"s\"", "true", "(- 3)", "(/ 1 2)", "(- (/ 1 2))", "(_ bv5 8)"] {
            assert!(is_value(&sexp::parse_all(ok).unwrap()[0]), "{ok}");
        }
        for bad in ["x", "(+ 1 2)", "(- 1 2)", "(_ bv 8)", "(_ bv5 x)", "(f 1)", "(! 1 :named a)"] {
            assert!(!is_value(&sexp::parse_all(bad).unwrap()[0]), "{bad}");
        }
    }

    #[test]
    fn dimacs_is_read_strictly() {
        assert!(dimacs("c x\np cnf 2 2\n1 -2 0\n2 0\n").is_ok());
        assert!(dimacs("p cnf 2 2\n1 -2 0 2 0\n").is_ok());
        assert!(dimacs("p cnf 2 2\n1 -2 0\n").is_err());
        assert!(dimacs("p cnf 1 1\n2 0\n").is_err());
        assert!(dimacs("1 0\np cnf 1 1\n").is_err());
        assert!(dimacs("p cnf 1 1\n1\n").is_err());
        assert!(dimacs("p cnf 1 1\np cnf 1 1\n1 0\n").is_err());
    }

    #[test]
    fn drat_is_textual() {
        assert!(drat_text("1 2 0\nd 1 2 0\n0\n").is_ok());
        assert!(drat_text("1 2\n").is_err());
        assert!(drat_text("1 0 2 0\n").is_err());
        assert!(drat_text("a 0\n").is_err());
    }

    #[test]
    fn module_names_come_from_the_header() {
        assert_eq!(module_name("---- MODULE Impl ----\nx == 1\n===="), Some("Impl".into()));
        assert_eq!(module_name("------------- MODULE Props_2 -------------"), Some("Props_2".into()));
        assert_eq!(module_name("---- MODULE ../x ----"), None);
        assert_eq!(module_name("MODULE Impl"), None);
    }
}
