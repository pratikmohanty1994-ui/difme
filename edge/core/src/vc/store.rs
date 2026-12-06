//! The credential store: every credential the wallet holds, and issuances the issuer deferred, as one JSON document
//! sealed with the TEE's sealing key (AES-256-GCM; the key never leaves the store). Nothing here is readable on disk.
//!
//! No value shaped like an Aadhaar number is ever stored (ADR-034 §8): a credential carrying one is refused before
//! it reaches this store.

use super::jose::vc;
use crate::Error;
use crate::tee::Tee;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::path::Path;

const AAD: &[u8] = b"difme-edge-credentials-v1";
pub const FILE: &str = "credentials.sealed";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Claim {
    pub name: String,
    pub value: Value,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct StatusRef {
    pub uri: String,
    pub idx: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Credential {
    /// The issuer's `jti` when present, else a local UUIDv7.
    pub id: String,
    pub format: String,
    /// The credential type: the last path segment of `vct` (`BankAccountVC`, …).
    pub kind: String,
    pub vct: String,
    pub issuer: String,
    /// The TEE holder key the credential is bound to.
    pub holder_alias: String,
    /// The issued SD-JWT (`<jwt>~<disclosures>~`).
    pub sd_jwt: String,
    pub claims: Vec<Claim>,
    pub issued_at: i64,
    pub expires_at: Option<i64>,
    pub status: Option<StatusRef>,
    /// The issuer marks sandbox credentials (e.g. the UIDAI sandbox) so the UI can say so.
    pub simulated: bool,
}

/// What the UI sees of a credential: everything but the token itself.
#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CredentialView {
    pub id: String,
    pub kind: String,
    pub vct: String,
    pub issuer: String,
    pub claims: Vec<Claim>,
    pub issued_at: i64,
    pub expires_at: Option<i64>,
    pub status: Option<StatusRef>,
    pub simulated: bool,
}

impl Credential {
    pub fn view(&self) -> CredentialView {
        CredentialView {
            id: self.id.clone(), kind: self.kind.clone(), vct: self.vct.clone(), issuer: self.issuer.clone(), claims: self.claims.clone(),
            issued_at: self.issued_at, expires_at: self.expires_at, status: self.status.clone(), simulated: self.simulated,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Pending {
    pub transaction_id: String,
    pub issuer: String,
    pub configuration_id: String,
    pub deferred_endpoint: String,
    pub access_token: String,
    pub holder_alias: String,
    pub since: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Store {
    pub credentials: Vec<Credential>,
    pub pending: Vec<Pending>,
}

impl Store {
    pub fn open(tee: &dyn Tee, sealed: Option<&[u8]>) -> Result<Self, Error> {
        match sealed {
            None => Ok(Store::default()),
            Some(b) => serde_json::from_slice(&tee.unseal(AAD, b)?).map_err(|e| vc(format!("credential store: {e}"))),
        }
    }

    pub fn seal(&self, tee: &dyn Tee) -> Result<Vec<u8>, Error> {
        tee.seal(AAD, &serde_json::to_vec(self).map_err(|e| vc(e.to_string()))?)
    }

    pub fn load(tee: &dyn Tee, dir: Option<&Path>) -> Result<Self, Error> {
        let blob = dir.map(|d| d.join(FILE)).filter(|p| p.exists()).map(std::fs::read).transpose()?;
        Self::open(tee, blob.as_deref())
    }

    pub fn save(&self, tee: &dyn Tee, dir: Option<&Path>) -> Result<(), Error> {
        if let Some(d) = dir {
            std::fs::create_dir_all(d)?;
            let tmp = d.join(format!("{FILE}.tmp"));
            std::fs::write(&tmp, self.seal(tee)?)?;
            std::fs::rename(tmp, d.join(FILE))?;
        }
        Ok(())
    }

    /// Adds (or replaces, by id) a credential. Refused when any claim value looks like an Aadhaar number.
    pub fn put(&mut self, c: Credential) -> Result<(), Error> {
        for cl in &c.claims {
            if contains_aadhaar_like(&cl.value.to_string()) {
                return Err(vc(format!("claim {} holds an Aadhaar-shaped number; the wallet never stores one", cl.name)));
            }
        }
        self.credentials.retain(|x| x.id != c.id);
        self.credentials.push(c);
        Ok(())
    }

    pub fn get(&self, id: &str) -> Option<&Credential> {
        self.credentials.iter().find(|c| c.id == id)
    }

    pub fn remove(&mut self, id: &str) -> bool {
        let n = self.credentials.len();
        self.credentials.retain(|c| c.id != id);
        n != self.credentials.len()
    }
}

/// The platform guard's shape (AadhaarGuard, policies/semgrep/aadhaar.yaml): `(^|\D)[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}(\D|$)`.
pub fn contains_aadhaar_like(s: &str) -> bool {
    let b = s.as_bytes();
    let digit = |i: usize| b.get(i).is_some_and(u8::is_ascii_digit);
    // positions reachable after the match so far; separators are optional and independent, so track a small set
    (0..b.len()).any(|start| {
        if !matches!(b[start], b'2'..=b'9') || (start > 0 && digit(start - 1)) {
            return false;
        }
        let mut ends = vec![start];
        for group in 0..3 {
            let mut next = Vec::new();
            for &i in &ends {
                let mut starts = vec![i];
                if group > 0 && matches!(b.get(i), Some(b' ' | b'-')) {
                    starts.push(i + 1);
                }
                for j in starts {
                    if (0..4).all(|k| digit(j + k)) {
                        next.push(j + 4);
                    }
                }
            }
            ends = next;
        }
        ends.iter().any(|&e| !digit(e))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tee::SoftwareTee;

    fn cred(id: &str, value: &str) -> Credential {
        Credential {
            id: id.into(), format: "dc+sd-jwt".into(), kind: "BankAccountVC".into(), vct: "https://vc.difme.local/vct/BankAccountVC".into(),
            issuer: "https://vc.difme.local".into(), holder_alias: "cred-1".into(), sd_jwt: "a.b.c~".into(),
            claims: vec![Claim { name: "account_ref".into(), value: Value::String(value.into()) }], issued_at: 1, expires_at: None, status: None, simulated: false,
        }
    }

    #[test]
    fn sealed_and_bound_to_the_key_store() {
        let tee = SoftwareTee::from_seed("d", [3; 32]).unwrap();
        let mut s = Store::default();
        s.put(cred("1", "XXXXXX4821")).unwrap();
        let blob = s.seal(&tee).unwrap();
        assert!(!String::from_utf8_lossy(&blob).contains("XXXXXX4821"), "plaintext on disk");
        assert_eq!(Store::open(&tee, Some(&blob)).unwrap().credentials, s.credentials);
        let other = SoftwareTee::from_seed("d", [4; 32]).unwrap();
        assert!(Store::open(&other, Some(&blob)).is_err());
        let mut bad = blob.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert!(Store::open(&tee, Some(&bad)).is_err());
    }

    #[test]
    fn never_stores_an_aadhaar_shaped_value() {
        let mut s = Store::default();
        for v in ["2345 6789 0123", "234567890123", "x 2345-6789-0123 y", "2345 67890123", "23456789-0123"] {
            assert!(s.put(cred("1", v)).is_err(), "{v}");
        }
        for v in ["XXXX XXXX 0123", "1234 5678 9012", "23456789012", "2345678901234", "DIFM0000001"] {
            assert!(!contains_aadhaar_like(v), "{v}");
        }
        assert!(s.credentials.is_empty());
    }
}
