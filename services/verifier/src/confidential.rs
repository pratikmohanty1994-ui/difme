//! Confidential evaluation (ADR-036 §6): the boundary a Tier 2 evaluation of a buyer's sealed holdout runs inside.
//!
//! A buyer seals its holdout tests (AES-256-GCM) and wraps the key to a provider, so the tests are opened only inside
//! that provider's boundary: the provider unwraps the key, the sandbox decrypts and runs the cases there, and only the
//! verdict, the case digests and the signed receipt leave it. The provider's identifier goes into the evidence of
//! every receipt it took part in, so a reader of the receipt knows which boundary saw the plaintext.
//!
//! [`LocalSimulatedTee`] is the only implementation (open source, like the rest of DIFME; ADR-001): the verifier's
//! own isolated runtime (its own namespace and identity, no access to the exchange's escrow) plus the security module,
//! the emulated TEE whose keys are released only after attestation (ADR-026/031). No proprietary provider is named or
//! bundled; another one is a new implementation of this trait.

use std::future::Future;

use crate::sign::Signer;

/// The identifier of [`LocalSimulatedTee`], as receipts' evidence records it.
pub const LOCAL_SIMULATED_TEE: &str = "difme.confidential-eval.local-simulated-tee.v1";

/// A boundary that opens a buyer's sealed holdout and evaluates inside it.
pub trait ConfidentialEvalProvider: Send + Sync {
    /// The provider's identifier, recorded in the evidence of every receipt whose evaluation it hosted.
    fn id(&self) -> &str;
    /// Unwraps the holdout's AES-256 key inside the boundary. The outer `Err` is no verdict at all (the provider
    /// could not unwrap it, which may be its own fault as much as the buyer's); the inner one is the buyer's defect.
    fn open_holdout_key(&self, wrapped: &[u8]) -> impl Future<Output = Result<Result<[u8; 32], String>, String>> + Send;
}

/// The local simulated TEE: keys unwrapped by the security module under the verifier's holdout key label.
pub struct LocalSimulatedTee<'a, S> {
    /// The security module (the emulated TEE).
    pub module: &'a S,
    /// The module's RSA encryption key that buyers wrap holdout keys to.
    pub key: &'a str,
}

impl<S: Signer> ConfidentialEvalProvider for LocalSimulatedTee<'_, S> {
    fn id(&self) -> &str {
        LOCAL_SIMULATED_TEE
    }

    async fn open_holdout_key(&self, wrapped: &[u8]) -> Result<Result<[u8; 32], String>, String> {
        let key = self.module.decrypt_rsa_oaep(self.key, wrapped).await.map_err(|e| format!("holdout key not unwrapped: {e}"))?;
        Ok(<[u8; 32]>::try_from(key.as_slice()).map_err(|_| format!("holdout.wrapped_key holds {} bytes, not an AES-256 key", key.len())))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Unwraps `wrapped:<key>` under the label `holdout`; anything else is a module failure.
    struct Module;

    impl Signer for Module {
        async fn sign_es256(&self, _key: &str, _data: &[u8]) -> Result<Vec<u8>, String> {
            Err("not used".into())
        }
        async fn certificate(&self, _key: &str) -> Result<String, String> {
            Err("not used".into())
        }
        async fn decrypt_rsa_oaep(&self, key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
            match (key, data.strip_prefix(b"wrapped:")) {
                ("holdout", Some(k)) => Ok(k.to_vec()),
                _ => Err("security module: 500".into()),
            }
        }
    }

    fn tee(key: &str) -> LocalSimulatedTee<'_, Module> {
        LocalSimulatedTee { module: &Module, key }
    }

    #[tokio::test]
    async fn opens_a_key_wrapped_to_the_module() {
        let t = tee("holdout");
        assert_eq!(t.id(), LOCAL_SIMULATED_TEE);
        let mut w = b"wrapped:".to_vec();
        w.extend_from_slice(&[7u8; 32]);
        assert_eq!(t.open_holdout_key(&w).await, Ok(Ok([7u8; 32])));
    }

    #[tokio::test]
    async fn a_key_of_the_wrong_length_is_the_buyers_defect() {
        let r = tee("holdout").open_holdout_key(b"wrapped:short").await;
        assert_eq!(r, Ok(Err("holdout.wrapped_key holds 5 bytes, not an AES-256 key".into())));
    }

    #[tokio::test]
    async fn a_module_failure_is_no_verdict() {
        let r = tee("another-label").open_holdout_key(b"wrapped:x").await;
        assert_eq!(r, Err("holdout key not unwrapped: security module: 500".into()));
    }
}
