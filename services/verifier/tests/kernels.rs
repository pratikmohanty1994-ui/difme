//! The Tier 1 kernels against the real checkers. Each test runs when the checker it needs is configured
//! (`VERIFIER_Z3`, `VERIFIER_CARCARA`, `VERIFIER_ETHOS` + `VERIFIER_CPC_SIGNATURE`, `VERIFIER_DRAT_TRIM`,
//! `VERIFIER_JAVA` + `VERIFIER_TLA2TOOLS` / `VERIFIER_APALACHE`), as in the verifier image, whose build runs them
//! all with `VERIFIER_REQUIRE_ALL` set; elsewhere a test without its checker says it was skipped.

use difme_verifier::kernels::{self, Job, Kernel, Kind, Toolbox, Verdict};
use serde_json::{Value, json};

fn fixture(name: &str) -> String {
    std::fs::read_to_string(format!("{}/tests/fixtures/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
}

/// The fixture's commands without `(check-sat)`: a TaskSpec's `formal_constraints`.
fn constraints(name: &str) -> Vec<String> {
    fixture(name).lines().filter(|l| !l.trim().is_empty() && l.trim() != "(check-sat)").map(str::to_string).collect()
}

fn kernel(kind: Kind) -> Option<(Toolbox, Kernel)> {
    let tb = Toolbox::from_env();
    let k = kernels::kernels(&tb).unwrap().into_iter().find(|k| k.kind == kind);
    if k.is_none() {
        // the image build sets VERIFIER_REQUIRE_ALL: there, a kernel without its checker is a broken image
        assert!(std::env::var_os("VERIFIER_REQUIRE_ALL").is_none(), "{} is not configured", kind.name());
        eprintln!("skipped: {} is not configured", kind.name());
    }
    k.map(|k| (tb, k))
}

async fn verdict(tb: &Toolbox, k: &Kernel, constraints: &[String], problem: Option<&Value>, artifact: Value) -> (Verdict, String) {
    let dir = tempfile::tempdir().unwrap();
    let o = kernels::check(k, tb, &Job { constraints, problem, artifact: &artifact, sealed: None }, dir.path()).await;
    (o.verdict, o.reason)
}

fn lines(v: &[&str]) -> Vec<String> {
    v.iter().map(|s| s.to_string()).collect()
}

#[tokio::test]
async fn smt_model_is_evaluated_by_z3() {
    let Some((tb, k)) = kernel(Kind::SmtModel) else { return };
    let c = lines(&["(set-logic QF_LIA)", "(declare-const x Int) (declare-const y Int)", "(assert (> x 3)) (assert (>= y 0)) (assert (< (+ x y) 10))"]);
    let model = |x: &str, y: &str| json!({"kind": "smt-model", "assignments": {"x": x, "y": y}});
    assert_eq!(verdict(&tb, &k, &c, None, model("4", "0")).await, (Verdict::Affirmed, "the model satisfies the constraints".into()));
    assert_eq!(verdict(&tb, &k, &c, None, model("1", "0")).await.0, Verdict::Counterexample);
    // the provider's own faults: an ill-sorted value, a term that is not a literal, a missing or an extra name
    assert_eq!(verdict(&tb, &k, &c, None, model("true", "0")).await.0, Verdict::Counterexample);
    assert_eq!(verdict(&tb, &k, &c, None, model("(+ 2 2)", "0")).await.0, Verdict::Counterexample);
    let missing = json!({"kind": "smt-model", "assignments": {"x": "4"}});
    assert_eq!(verdict(&tb, &k, &c, None, missing).await.0, Verdict::Counterexample);
    let extra = json!({"kind": "smt-model", "assignments": {"x": "4", "y": "0", "z": "1"}});
    assert_eq!(verdict(&tb, &k, &c, None, extra).await.0, Verdict::Counterexample);
    // the buyer's: a command the constraints may not carry, or constraints Z3 refuses
    let with_command = [c.clone(), lines(&["(check-sat)"])].concat();
    assert_eq!(verdict(&tb, &k, &with_command, None, model("4", "0")).await.0, Verdict::Inconclusive);
    let ill_sorted = lines(&["(declare-const x Int) (declare-const y Int)", "(assert (> x true))"]);
    assert_eq!(verdict(&tb, &k, &ill_sorted, None, model("4", "0")).await.0, Verdict::Inconclusive);
    // and an artifact for another kernel
    assert_eq!(verdict(&tb, &k, &c, None, json!({"kind": "sat-drat"})).await.0, Verdict::Counterexample);
}

#[tokio::test]
async fn alethe_proofs_are_checked_by_carcara() {
    let Some((tb, k)) = kernel(Kind::SmtUnsatAlethe) else { return };
    let c = constraints("bool.smt2");
    let proof = fixture("bool.alethe");
    let art = |p: &str| json!({"kind": "smt-unsat-alethe", "proof": p});
    assert_eq!(verdict(&tb, &k, &c, None, art(&proof)).await, (Verdict::Affirmed, "Carcara: valid".into()));
    // a resolution step that does not follow from its premises
    let broken = proof.replace(":premises (t1 t4 t6)", ":premises (t1 t4)");
    assert_ne!(broken, proof);
    assert_eq!(verdict(&tb, &k, &c, None, art(&broken)).await.0, Verdict::Counterexample);
    // a valid proof of other constraints
    let other = lines(&["(set-logic QF_UF)", "(declare-const p Bool) (declare-const q Bool)", "(assert (or p q))"]);
    assert_eq!(verdict(&tb, &k, &other, None, art(&proof)).await.0, Verdict::Counterexample);
    // commands outside the proof format never reach the checker
    assert_eq!(verdict(&tb, &k, &c, None, art("(set-option :print-success true)")).await.0, Verdict::Counterexample);
}

#[tokio::test]
async fn cpc_proofs_are_checked_by_ethos_against_the_constraints() {
    let Some((tb, k)) = kernel(Kind::SmtUnsatCpc) else { return };
    let art = |p: String| json!({"kind": "smt-unsat-cpc", "proof": p});
    let (arith, bool_) = (constraints("p.smt2"), constraints("bool.smt2"));
    assert_eq!(verdict(&tb, &k, &arith, None, art(fixture("p.cpc"))).await, (Verdict::Affirmed, "Ethos: correct".into()));
    assert_eq!(verdict(&tb, &k, &bool_, None, art(fixture("bool.cpc"))).await.0, Verdict::Affirmed);
    // an assumption that is not one of the constraints, and a proof of other constraints
    assert_eq!(verdict(&tb, &k, &arith, None, art(fixture("pbad.cpc"))).await.0, Verdict::Counterexample);
    assert_eq!(verdict(&tb, &k, &arith, None, art(fixture("bool.cpc"))).await.0, Verdict::Counterexample);
    // reading files and trusting oracles are not proof steps
    assert_eq!(verdict(&tb, &k, &arith, None, art("(include \"/etc/passwd\")".into())).await.0, Verdict::Counterexample);
    // constraints Ethos refuses are the buyer's problem, not a slash
    let bad = lines(&["(set-logic QF_LIA)", "(declare-const x Int)", "(assert (> x 3 4 +))"]);
    assert_eq!(verdict(&tb, &k, &bad, None, art(fixture("p.cpc"))).await.0, Verdict::Inconclusive);
}

#[tokio::test]
async fn drat_refutations_are_checked_by_drat_trim() {
    let Some((tb, k)) = kernel(Kind::SatDrat) else { return };
    let cnf = Value::String(fixture("f.cnf"));
    let art = |p: &str| json!({"kind": "sat-drat", "proof": p});
    assert_eq!(verdict(&tb, &k, &[], Some(&cnf), art(&fixture("f.drat"))).await.0, Verdict::Affirmed);
    assert_eq!(verdict(&tb, &k, &[], Some(&cnf), art("0\n")).await.0, Verdict::Counterexample);
    // a satisfiable CNF has no refutation
    let sat = Value::String(fixture("sat.cnf"));
    assert_eq!(verdict(&tb, &k, &[], Some(&sat), art(&fixture("f.drat"))).await.0, Verdict::Counterexample);
    assert_eq!(verdict(&tb, &k, &[], Some(&cnf), art("1 2")).await.0, Verdict::Counterexample);
    // a broken or missing pinned problem never slashes
    assert_eq!(verdict(&tb, &k, &[], Some(&json!("p cnf 1 1\n2 0\n")), art("0\n")).await.0, Verdict::Inconclusive);
    assert_eq!(verdict(&tb, &k, &[], None, art("0\n")).await.0, Verdict::Inconclusive);
}

async fn tla(kind: Kind) {
    let Some((tb, k)) = kernel(kind) else { return };
    let problem = |inv: &str| json!({"module": fixture("Properties.tla"), "cfg": format!("INIT Init\nNEXT Next\nINVARIANT {inv}\n"), "length": 5});
    let art = |m: String| json!({"kind": kind.name(), "module": m});
    let imp = fixture("Impl.tla");
    assert_eq!(verdict(&tb, &k, &[], Some(&problem("Bounded")), art(imp.clone())).await.0, Verdict::Affirmed);
    assert_eq!(verdict(&tb, &k, &[], Some(&problem("TooTight")), art(imp.clone())).await.0, Verdict::Counterexample);
    assert_eq!(verdict(&tb, &k, &[], Some(&problem("Bounded")), art(imp.replace("MODULE Impl", "MODULE Other"))).await.0, Verdict::Counterexample);
    // a properties module that does not parse is the buyer's defect
    let broken = json!({"module": fixture("Properties.tla").replace("x <= 3", "x <="), "cfg": "INIT Init\nNEXT Next\nINVARIANT Bounded\n"});
    assert_eq!(verdict(&tb, &k, &[], Some(&broken), art(imp)).await.0, Verdict::Inconclusive);
}

#[tokio::test]
async fn tla_modules_are_model_checked_by_tlc() {
    tla(Kind::TlaTlc).await;
}

#[tokio::test]
async fn tla_modules_are_bounded_checked_by_apalache() {
    tla(Kind::TlaApalache).await;
}
