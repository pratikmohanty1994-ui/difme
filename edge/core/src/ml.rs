//! How unlike the customer an offline payment is, worked out on the phone (ADR-016). A logistic regression over what the
//! phone already knows; ml/edge/train.py trains it, on simulated payments until there are real ones, and its name says so.
//! The score goes to the bank with the payment. It stops nothing here, and at the bank only when the bank trusts the model.

use crate::wallet::{PaymentRecord, Wallet};
use serde::Deserialize;

const HOUR_MS: i64 = 3_600_000;

/// What the device knows about a payment when it scores it.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Features {
    pub amount_minor: i64,
    /// The mean of the phone's payments before this one, when there are three or more.
    pub usual_minor: Option<f64>,
    /// Payments in the hour before this one.
    pub last_hour: usize,
    pub new_payee: bool,
    /// How much of what the phone may spend offline is spent and not yet heard of by the bank, 0 to 1.
    pub reserve_used: f64,
}

impl Features {
    pub fn of(wallet: &Wallet, p: &PaymentRecord) -> Self {
        let before: Vec<_> = wallet.payments().into_iter().filter(|b| b.payer == p.payer && b.id != p.id && b.created_ms <= p.created_ms).collect();
        let (spent, left) = (wallet.offline_spent(&p.payer) as f64, wallet.rights(&p.payer).max(0) as f64);
        Features {
            amount_minor: p.amount_minor,
            usual_minor: (before.len() >= 3).then(|| before.iter().map(|b| b.amount_minor as f64).sum::<f64>() / before.len() as f64),
            last_hour: before.iter().filter(|b| p.created_ms - b.created_ms < HOUR_MS).count(),
            new_payee: before.iter().all(|b| b.payee != p.payee),
            reserve_used: if spent + left > 0.0 { spent / (spent + left) } else { 0.0 },
        }
    }

    /// In the order of `FEATURES` in ml/edge/train.py.
    fn inputs(&self) -> [f64; 4] {
        let times = self.usual_minor.filter(|u| *u > 0.0).map_or(0.0, |u| (self.amount_minor as f64 / u).log2().clamp(-3.0, 5.0));
        [times, self.last_hour.min(10) as f64, f64::from(self.new_payee), self.reserve_used]
    }
}

pub trait FraudModel: Send + Sync {
    /// Probability-like score in [0, 1]; higher is riskier.
    fn score(&self, features: &Features) -> f32;
    fn name(&self) -> &str;
    /// False when there is no model behind the score, which then says nothing about the payment.
    fn ran(&self) -> bool {
        true
    }
}

/// The model that ships with the app.
#[derive(Deserialize)]
pub struct OfflineRisk {
    name: String,
    bias: f64,
    weights: [f64; 4],
}

impl OfflineRisk {
    pub fn shipped() -> Self {
        serde_json::from_str(include_str!("../model/offline-risk.json")).expect("the model the app was built with")
    }

    fn weigh(&self, inputs: [f64; 4]) -> f64 {
        let sum = self.bias + self.weights.iter().zip(inputs).map(|(w, x)| w * x).sum::<f64>();
        1.0 / (1.0 + (-sum).exp())
    }
}

impl FraudModel for OfflineRisk {
    fn score(&self, features: &Features) -> f32 {
        self.weigh(features.inputs()) as f32
    }

    fn name(&self) -> &str {
        &self.name
    }
}

/// No model on the device: scores 0 and leaves the decision to the server-side check.
pub struct NoModel;

impl FraudModel for NoModel {
    fn score(&self, _features: &Features) -> f32 {
        0.0
    }

    fn name(&self) -> &str {
        "none"
    }

    fn ran(&self) -> bool {
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scores_as_the_training_did() {
        let file: serde_json::Value = serde_json::from_str(include_str!("../model/offline-risk.json")).unwrap();
        for e in file["examples"].as_array().unwrap() {
            let x: Vec<f64> = e["inputs"].as_array().unwrap().iter().map(|v| v.as_f64().unwrap()).collect();
            assert!((OfflineRisk::shipped().weigh(x.try_into().unwrap()) - e["score"].as_f64().unwrap()).abs() < 1e-6, "{e}");
        }
        assert!(file["simulated"] == true && OfflineRisk::shipped().name().ends_with("-simulated"), "a model from made-up payments says so");
    }

    #[test]
    fn a_phone_that_is_emptied_stands_out() {
        let device = "phone-1";
        let genesis = Wallet::genesis("w", "INR", 1_000_000);
        let (mut w, mut hub) = (Wallet::open(&genesis, device).unwrap(), Wallet::open(&genesis, crate::wallet::HUB).unwrap());
        hub.set_ledger_balance(1_000_000).unwrap();
        hub.grant(device, 500_000).unwrap();
        w.sync_with(&mut hub).unwrap();
        let mut pay = |payee: &str, amount: i64, at: i64| {
            let mut i = crate::tee::PaymentIntent::new("w", device, payee, amount, "INR");
            i.created_ms = at;
            w.record_payment(&i, &[1]).unwrap();
            let p = w.payments().into_iter().find(|p| p.created_ms == at).unwrap();
            let f = Features::of(&w, &p);
            (OfflineRisk::shipped().score(&f), f)
        };
        let day = 24 * HOUR_MS;
        for n in 1..=3 {
            assert!(pay("shop", 10_000, n * day).0 < 0.05);
        }
        let (usual, _) = pay("shop", 12_000, 4 * day);
        assert!(usual < 0.1, "{usual}");
        pay("other", 200_000, 5 * day);
        let (taken, f) = pay("other", 250_000, 5 * day + 60_000);
        assert_eq!((f.last_hour, f.new_payee, f.usual_minor.is_some()), (1, false, true));
        assert!(taken > 0.85 && f.reserve_used > 0.95, "{taken} {f:?}");
    }
}
