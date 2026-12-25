//! The offline wallet document (services/hub/wallet, shared with the bank's replica of it), as this phone keeps it.

pub use difme_wallet::{HUB, PaymentRecord, PaymentStatus, Signed, Wallet, now_ms, replica};

use crate::{Error, integrity, tee::PaymentIntent};

impl From<&PaymentIntent> for Signed {
    fn from(i: &PaymentIntent) -> Self {
        Signed {
            id: i.id.clone(),
            payer: i.payer.clone(),
            payee: i.payee.clone(),
            amount_minor: i.amount_minor,
            currency: i.currency.clone(),
            created_ms: i.created_ms,
            digest: i.digest_hex(),
        }
    }
}

/// Document bytes sealed with a Blake3 digest, for storage.
pub fn seal(wallet: &mut Wallet) -> Vec<u8> {
    integrity::seal(&wallet.save())
}

pub fn open_sealed(blob: &[u8], replica: &str) -> Result<Wallet, Error> {
    Ok(Wallet::open(integrity::unseal(blob)?, replica)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_changed_file_does_not_open() {
        let mut w = Wallet::open(&Wallet::genesis("w1", "INR", 100), "a").unwrap();
        let mut blob = seal(&mut w);
        assert_eq!(open_sealed(&blob, "a").unwrap().heads(), w.heads());
        let n = blob.len();
        blob[n - 1] ^= 1;
        assert!(matches!(open_sealed(&blob, "a"), Err(Error::Integrity(_))));
    }
}
