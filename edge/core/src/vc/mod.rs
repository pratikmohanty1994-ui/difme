//! The holder wallet (ADR-034, ADR-039): one wallet, embedded in the bank app and also run standalone.
//!
//! * [`store`]    credentials sealed under the TEE's sealing key;
//! * [`oid4vci`]  OpenID4VCI 1.0 pre-authorized issuance into that store, one TEE holder key per credential;
//! * [`oid4vp`]   OpenID4VP 1.0 requests answered from that store, with the claims the human approved;
//! * [`sdjwt`]    issued-credential checks and SD-JWT+KB presentations of the claims the human chose;
//! * [`surface`]  trusted-surface events and mandate signatures with the human's holder key;
//! * [`jose`]     the JWS, JWK and JCS pieces they share.

pub mod jose;
pub mod oid4vci;
pub mod oid4vp;
pub mod sdjwt;
pub mod store;
pub mod surface;

use crate::Error;
use crate::tee::Tee;
use serde_json::Value;

/// A presentation for a verifier (OVSE): only `claims` are disclosed, bound to `aud` and `nonce`.
pub fn present(tee: &dyn Tee, st: &store::Store, credential_id: &str, claims: &[&str], aud: &str, nonce: &str, now: i64) -> Result<String, Error> {
    let c = st.get(credential_id).ok_or_else(|| jose::vc(format!("no credential {credential_id}")))?;
    if c.expires_at.is_some_and(|e| e <= now) {
        return Err(jose::vc("the credential has expired"));
    }
    sdjwt::present(tee, &c.holder_alias, &c.sd_jwt, claims, aud, nonce, now)
}

/// Stores a credential issued outside OpenID4VCI to a holder key of this wallet (the UIDAI sandbox issues to a key
/// the wallet names in its request): checked like any other before it is kept.
pub fn import(tee: &dyn Tee, st: &mut store::Store, sd_jwt: &str, issuer: &str, issuer_jwks: &[Value], alias: &str, simulated: bool, now: i64) -> Result<store::Credential, Error> {
    let jwk = jose::ec_jwk(&tee.holder_key(alias)?)?;
    let c = oid4vci::to_credential(sd_jwt, issuer, issuer_jwks, alias, &jwk, now, simulated)?;
    st.put(c.clone())?;
    Ok(c)
}
