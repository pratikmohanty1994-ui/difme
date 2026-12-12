//! Signatures made inside the security module (the emulated TEE). The verifier never holds a private key: it names
//! a key by label, sends the bytes to be signed and gets back an ES256 signature (raw `r‖s`, 64 bytes), and reads
//! the key's certificate to put in its JWS headers. The keys are created inside the module at bootstrap and
//! released to it only by the key broker after attestation (ADR-026/031), as for every other DIFME signer. The same
//! holds for the Tier 2 holdout key: buyers wrap it to the module's RSA encryption key, and only the module unwraps it.

use std::future::Future;

pub trait Signer: Send + Sync + 'static {
    /// ES256 over `data` (the module hashes with SHA-256): 64 bytes, `r‖s`.
    fn sign_es256(&self, key: &str, data: &[u8]) -> impl Future<Output = Result<Vec<u8>, String>> + Send;
    /// The key's X.509 certificate, DER in standard base64 (an `x5c` entry).
    fn certificate(&self, key: &str) -> impl Future<Output = Result<String, String>> + Send;
    /// RSA-OAEP with SHA-256 and MGF1-SHA-256 (JWE `RSA-OAEP-256`): unwraps `data` with the module's encryption key.
    fn decrypt_rsa_oaep(&self, key: &str, data: &[u8]) -> impl Future<Output = Result<Vec<u8>, String>> + Send;
}

/// The security module's HTTP API: `POST /v1/sign/es256 {"key","data":hex}`, `POST /v1/rsa/decrypt {"key","data":hex}`
/// and `GET /v1/certs/<label>`.
pub struct HsmSigner {
    base: String,
    http: reqwest::Client,
}

impl HsmSigner {
    pub fn new(base: impl Into<String>) -> Result<Self, String> {
        let http = reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(10))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|e| e.to_string())?;
        Ok(HsmSigner { base: base.into().trim_end_matches('/').to_string(), http })
    }

    async fn field(&self, req: reqwest::RequestBuilder, name: &str) -> Result<String, String> {
        let resp = req.send().await.map_err(|e| format!("security module: {e}"))?;
        let status = resp.status();
        let body = resp.text().await.map_err(|e| format!("security module: {e}"))?;
        if !status.is_success() {
            return Err(format!("security module: {status}: {}", body.chars().take(200).collect::<String>()));
        }
        let v: serde_json::Value = serde_json::from_str(&body).map_err(|e| format!("security module: {e}"))?;
        v.get(name).and_then(|s| s.as_str()).map(str::to_string).ok_or_else(|| format!("security module: no {name} in the answer"))
    }
}

impl Signer for HsmSigner {
    async fn sign_es256(&self, key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
        let body = serde_json::json!({"key": key, "data": crate::kernels::hex(data)}).to_string();
        let req = self.http.post(format!("{}/v1/sign/es256", self.base)).header("content-type", "application/json").body(body);
        let sig = unhex(&self.field(req, "signature").await?)?;
        if sig.len() != 64 {
            return Err(format!("security module: ES256 signature of {} bytes, not 64", sig.len()));
        }
        Ok(sig)
    }

    async fn certificate(&self, key: &str) -> Result<String, String> {
        if !key.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_') {
            return Err(format!("key label {key:?}"));
        }
        let cert = self.field(self.http.get(format!("{}/v1/certs/{key}", self.base)), "x5c").await?;
        // the module may wrap the base64; an x5c entry must not be
        Ok(cert.split_whitespace().collect())
    }

    async fn decrypt_rsa_oaep(&self, key: &str, data: &[u8]) -> Result<Vec<u8>, String> {
        let body = serde_json::json!({"key": key, "data": crate::kernels::hex(data)}).to_string();
        let req = self.http.post(format!("{}/v1/rsa/decrypt", self.base)).header("content-type", "application/json").body(body);
        unhex(&self.field(req, "data").await?)
    }
}

fn unhex(s: &str) -> Result<Vec<u8>, String> {
    if !s.len().is_multiple_of(2) || !s.is_ascii() {
        return Err("not hex".into());
    }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).map_err(|_| "not hex".to_string())).collect()
}
