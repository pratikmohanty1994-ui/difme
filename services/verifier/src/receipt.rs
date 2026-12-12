//! The receipt (`difme.verification.receipt.v1`, a compact JWS) and the node's EAT (RFC 9711, a COSE_Sign1 CWT).
//!
//! The two are bound both ways: the receipt carries the EAT (`eat`), and the EAT carries the hash of the receipt
//! without it (claim -70003), so neither can be paired with another. The EAT's nonce (claim 10) is the one the
//! node issued for this submission, so an appraiser that issued or recorded the nonce knows the EAT is fresh.
//!
//! CWT claims used: 10 nonce, 6 iat, 256 ueid; private claims (negative keys, RFC 8392 §4) -70001 kernel digest,
//! -70002 image digest (when the deployment supplies it), -70003 receipt binding, -70004 the kernels served
//! (Describe only).

use crate::sign::Signer;
use crate::spec::b64_sha256;
use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use coset::cbor::Value as Cbor;
use coset::{CoseSign1Builder, HeaderBuilder, TaggedCborSerializable, iana};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};

pub const CLAIM_NONCE: i64 = 10;
pub const CLAIM_IAT: i64 = 6;
pub const CLAIM_UEID: i64 = 256;
pub const CLAIM_KERNEL: i64 = -70001;
pub const CLAIM_IMAGE: i64 = -70002;
pub const CLAIM_RECEIPT: i64 = -70003;
pub const CLAIM_KERNELS: i64 = -70004;

/// The node's signing keys, by label in the security module.
#[derive(Clone, Debug)]
pub struct Keys {
    /// signs receipts (JWS ES256)
    pub receipt: String,
    /// signs EATs (COSE_Sign1 ES256)
    pub eat: String,
}

/// What the node says about itself in every EAT.
#[derive(Clone, Debug)]
pub struct Node {
    /// type 0x01 (random) followed by 16 bytes: the first half of sha256 of the EAT key's certificate
    pub ueid: Vec<u8>,
    pub image_digest: Option<String>,
}

impl Node {
    pub fn new(eat_certificate_b64: &str, image_digest: Option<String>) -> Result<Self, String> {
        let der = STANDARD.decode(eat_certificate_b64).map_err(|e| format!("EAT certificate: {e}"))?;
        let mut ueid = vec![0x01];
        ueid.extend_from_slice(&Sha256::digest(&der)[..16]);
        Ok(Node { ueid, image_digest })
    }
}

pub struct Issued {
    pub receipt: Value,
    pub jws: String,
    pub eat: Vec<u8>,
}

/// Signs `receipt` (every field but `eat`) and the EAT that goes with it.
pub async fn issue<S: Signer>(signer: &S, keys: &Keys, node: &Node, mut receipt: Map<String, Value>, nonce: &[u8], iat: i64) -> Result<Issued, String> {
    receipt.remove("eat");
    let kernel = receipt.get("kernel_digest").and_then(Value::as_str).ok_or("receipt without kernel_digest")?.to_string();
    let binding = crate::jcs::canonical(&Value::Object(receipt.clone())).map_err(|e| e.to_string())?;
    let binding = Sha256::digest(binding.as_bytes()).to_vec();
    let mut claims = vec![
        (CLAIM_NONCE, Cbor::Bytes(nonce.to_vec())),
        (CLAIM_IAT, Cbor::Integer(iat.into())),
        (CLAIM_UEID, Cbor::Bytes(node.ueid.clone())),
        (CLAIM_KERNEL, Cbor::Text(kernel)),
        (CLAIM_RECEIPT, Cbor::Bytes(binding)),
    ];
    if let Some(img) = &node.image_digest {
        claims.push((CLAIM_IMAGE, Cbor::Text(img.clone())));
    }
    let eat = eat(signer, &keys.eat, claims).await?;
    receipt.insert("eat".into(), Value::String(URL_SAFE_NO_PAD.encode(&eat)));
    let receipt = Value::Object(receipt);
    let jws = jws(signer, &keys.receipt, &receipt).await?;
    Ok(Issued { receipt, jws, eat })
}

/// The node's EAT for Describe: no nonce, the kernels it serves.
pub async fn describe_eat<S: Signer>(signer: &S, keys: &Keys, node: &Node, kernels: &[String], iat: i64) -> Result<Vec<u8>, String> {
    let mut claims = vec![
        (CLAIM_IAT, Cbor::Integer(iat.into())),
        (CLAIM_UEID, Cbor::Bytes(node.ueid.clone())),
        (CLAIM_KERNELS, Cbor::Array(kernels.iter().cloned().map(Cbor::Text).collect())),
    ];
    if let Some(img) = &node.image_digest {
        claims.push((CLAIM_IMAGE, Cbor::Text(img.clone())));
    }
    eat(signer, &keys.eat, claims).await
}

async fn eat<S: Signer>(signer: &S, key: &str, claims: Vec<(i64, Cbor)>) -> Result<Vec<u8>, String> {
    let map = Cbor::Map(claims.into_iter().map(|(k, v)| (Cbor::Integer(k.into()), v)).collect());
    let mut payload = Vec::new();
    coset::cbor::into_writer(&map, &mut payload).map_err(|e| e.to_string())?;
    let protected = HeaderBuilder::new().algorithm(iana::Algorithm::ES256).key_id(key.as_bytes().to_vec()).build();
    let mut sign1 = CoseSign1Builder::new().protected(protected).payload(payload).build();
    sign1.signature = signer.sign_es256(key, &sign1.tbs_data(b"")).await?;
    sign1.to_tagged_vec().map_err(|e| e.to_string())
}

/// A compact JWS (RFC 7515) of the JCS form of `payload`, ES256, with the key's certificate in `x5c`.
async fn jws<S: Signer>(signer: &S, key: &str, payload: &Value) -> Result<String, String> {
    let header = json!({"alg": "ES256", "typ": "difme.verification.receipt.v1+jws", "kid": key, "x5c": [signer.certificate(key).await?]});
    let header = URL_SAFE_NO_PAD.encode(crate::jcs::canonical(&header).map_err(|e| e.to_string())?);
    let body = URL_SAFE_NO_PAD.encode(crate::jcs::canonical(payload).map_err(|e| e.to_string())?);
    let input = format!("{header}.{body}");
    let sig = signer.sign_es256(key, input.as_bytes()).await?;
    Ok(format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig)))
}

/// A JSON value as a `data:` URI and its digest (base64url sha256 of the JCS bytes).
pub fn data_uri(v: &Value) -> Result<(String, String), String> {
    let jcs = crate::jcs::canonical(v).map_err(|e| e.to_string())?;
    Ok((format!("data:application/json;base64,{}", STANDARD.encode(jcs.as_bytes())), b64_sha256(jcs.as_bytes())))
}
