fn main() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    // Process-level memory (owner rule): one runtime worker by default; appraisal is microseconds of CPU.
    let workers: usize = std::env::var("VERIFIER_WORKER_THREADS").ok().and_then(|v| v.parse().ok()).unwrap_or(1);
    tokio::runtime::Builder::new_multi_thread().worker_threads(workers).enable_all().build()?.block_on(async {
        let verifier = std::sync::Arc::new(difme_attestation_verifier::Verifier::new(difme_attestation_verifier::policy_from_env()?));
        // Device-key files (a mounted ConfigMap) are read again every 10 s, so a device registered or removed takes
        // effect without a restart, which would drop the nonces already issued. A file that fails to parse keeps the
        // keys already loaded.
        let reload = verifier.clone();
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(std::time::Duration::from_secs(10));
            loop {
                tick.tick().await;
                match difme_attestation_verifier::device_keys_from_env() {
                    Ok(keys) => {
                        let (before, after) = (reload.device_count(), keys.len());
                        reload.set_device_keys(keys);
                        if before != after { eprintln!("attestation-verifier: {after} registered devices"); }
                    }
                    Err(e) => eprintln!("attestation-verifier: device keys not reloaded: {e}"),
                }
            }
        });
        let addr = std::env::var("VERIFIER_ADDR").unwrap_or_else(|_| "0.0.0.0:8443".into()).parse()?;
        eprintln!("attestation-verifier: gRPC (h2c; mTLS from the mesh) on {addr}");
        tonic::transport::Server::builder()
            .add_service(difme_attestation_verifier::proto::attestation_verifier_service_server::AttestationVerifierServiceServer::from_arc(verifier))
            .serve_with_shutdown(addr, async { let _ = tokio::signal::ctrl_c().await; })
            .await?;
        Ok(())
    })
}
