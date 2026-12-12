use difme_verifier::{kernels, service, sign};

fn main() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let toolbox = kernels::Toolbox::from_env();
    let served = kernels::kernels(&toolbox)?;
    if served.is_empty() {
        return Err("no kernel has its checker configured (VERIFIER_Z3, VERIFIER_CARCARA, …)".into());
    }
    for k in &served {
        eprintln!("verifier: kernel {} tier {} {}", k.name(), k.kind.tier(), k.digest);
    }
    let cfg = service::Config::from_env();
    let hsm = std::env::var("VERIFIER_HSM_URL").map_err(|_| "VERIFIER_HSM_URL: the security module that holds the node's keys")?;
    let workers: usize = std::env::var("VERIFIER_WORKER_THREADS").ok().and_then(|v| v.parse().ok()).unwrap_or(2);
    tokio::runtime::Builder::new_multi_thread().worker_threads(workers).enable_all().build()?.block_on(async {
        let verifier = service::Verifier::new(cfg, toolbox, served, sign::HsmSigner::new(hsm)?)?;
        let addr = std::env::var("VERIFIER_ADDR").unwrap_or_else(|_| "0.0.0.0:8443".into()).parse()?;
        eprintln!("verifier: gRPC (h2c; mTLS from the mesh) on {addr}");
        tonic::transport::Server::builder()
            .add_service(service::proto::verifier_service_server::VerifierServiceServer::new(verifier))
            .serve_with_shutdown(addr, shutdown())
            .await?;
        Ok(())
    })
}

/// SIGTERM (the kubelet) or SIGINT.
async fn shutdown() {
    use tokio::signal::unix::{SignalKind, signal};
    match signal(SignalKind::terminate()) {
        Ok(mut term) => {
            tokio::select! {
                _ = term.recv() => {}
                _ = tokio::signal::ctrl_c() => {}
            }
        }
        Err(_) => {
            let _ = tokio::signal::ctrl_c().await;
        }
    }
}
