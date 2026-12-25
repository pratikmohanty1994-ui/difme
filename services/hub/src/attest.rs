//! The hub as a RATS relying party (PDF §11.1): it relays the attestation verifier's challenge to a device and has the
//! evidence that comes back with a payment appraised (services/attestation). Core gets the verdict, never the device's
//! own word for it. Anything but a clean pass, an unreachable verifier included, means "not attested": the payment goes
//! on and core gives its on-device score no weight.

pub mod proto {
    tonic::include_proto!("difme.attestation.v1");
}

use crate::proto::{DeviceChallengeResponse, SubmitPaymentRequest};
use proto::attestation_verifier_service_client::AttestationVerifierServiceClient;
use proto::{ChallengeRequest, VerifyRequest};
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};
use std::time::Duration;
use tonic::transport::{Channel, Endpoint};

/// A verifier that takes longer than this counts as absent; a payment does not wait for it.
const DEADLINE: Duration = Duration::from_millis(500);

#[derive(Default)]
pub struct AttestStats {
    pub trusted_total: AtomicU64,
    /// Evidence the verifier looked at and refused.
    pub refused_total: AtomicU64,
    /// Payments without evidence.
    pub absent_total: AtomicU64,
    /// The verifier did not answer.
    pub unavailable_total: AtomicU64,
}

pub struct Appraiser {
    client: Option<AttestationVerifierServiceClient<Channel>>,
    pub stats: AttestStats,
}

impl Appraiser {
    /// `url`: the verifier's gRPC endpoint (h2c), connected lazily. None: no payment counts as attested.
    pub fn new(url: Option<&str>) -> Result<Self, tonic::transport::Error> {
        let client = match url {
            Some(u) => Some(AttestationVerifierServiceClient::new(
                Endpoint::from_shared(u.to_string())?.connect_timeout(DEADLINE).timeout(DEADLINE).connect_lazy(),
            )),
            None => None,
        };
        Ok(Appraiser { client, stats: AttestStats::default() })
    }

    /// A nonce the verifier issued to this device.
    pub async fn challenge(&self, device_id: &str) -> Result<DeviceChallengeResponse, String> {
        let mut c = self.client.clone().ok_or("no attestation verifier configured")?;
        let r = c.challenge(ChallengeRequest { device_id: device_id.into() }).await.map_err(|e| format!("attestation verifier: {}", e.code()))?;
        let r = r.into_inner();
        Ok(DeviceChallengeResponse { nonce: r.nonce, expires_at_ms: r.expires_at_ms })
    }

    /// Whether the payment's evidence passed every check. Spends the nonce.
    pub async fn appraise(&self, r: &SubmitPaymentRequest) -> bool {
        if r.attestation_token.is_empty() || r.device_id.is_empty() {
            self.stats.absent_total.fetch_add(1, Relaxed);
            return false;
        }
        let Some(mut c) = self.client.clone() else {
            self.stats.unavailable_total.fetch_add(1, Relaxed);
            return false;
        };
        let answer = c
            .verify(VerifyRequest {
                device_id: r.device_id.clone(),
                eat_token: r.attestation_token.clone(),
                nonce: r.attestation_nonce.clone(),
                fraud_score: r.edge_fraud_score,
                wasm_module_sha256: r.rule_sha256.clone(),
                device_key: r.device_key.clone(),
            })
            .await;
        let (counter, trusted) = match answer {
            Ok(v) if v.get_ref().trusted => (&self.stats.trusted_total, true),
            Ok(_) => (&self.stats.refused_total, false),
            Err(_) => (&self.stats.unavailable_total, false),
        };
        counter.fetch_add(1, Relaxed);
        trusted
    }

    pub fn render_metrics(&self) -> String {
        let s = &self.stats;
        format!(
            "# TYPE difme_hub_attestations_total counter\n\
             difme_hub_attestations_total{{outcome=\"trusted\"}} {}\n\
             difme_hub_attestations_total{{outcome=\"refused\"}} {}\n\
             difme_hub_attestations_total{{outcome=\"absent\"}} {}\n\
             difme_hub_attestations_total{{outcome=\"unavailable\"}} {}\n",
            s.trusted_total.load(Relaxed),
            s.refused_total.load(Relaxed),
            s.absent_total.load(Relaxed),
            s.unavailable_total.load(Relaxed)
        )
    }
}
