//! The platform's attestation verifier approves exactly the rule component the core ships: its manifest's
//! VERIFIER_APPROVED_WASM must name this build's SHA-256, or every device EAT fails the binary_hash check.

#[test]
fn the_attestation_verifier_approves_the_pinned_rule() {
    let manifest = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/../../deploy/platform/security/attestation/verifier.yaml"))
        .expect("verifier manifest");
    let sha = difme_edge_core::integrity::sha256_hex(difme_edge_core::rules::OFFLINE_LIMIT_WASM);
    let line = manifest.lines().find(|l| l.contains("VERIFIER_APPROVED_WASM")).expect("VERIFIER_APPROVED_WASM in the manifest");
    assert!(line.contains(&sha), "verifier.yaml approves {line}, the core ships {sha}");
}
