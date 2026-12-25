//! The bank's replica of a wallet: takes in what a phone changed, sets the hub's grants to what core holds in reserve,
//! and hands the phone what it lacks. A function of its inputs; core keeps the document and calls it under a lock on it,
//! so the hub's entries have one writer.

use crate::{Error, HUB, PaymentRecord, Wallet, fresh, now_ms};
use automerge::{ObjType, ROOT, ReadDoc, Value};
use std::collections::BTreeMap;

pub struct Request<'a> {
    pub wallet_id: &'a str,
    pub currency: &'a str,
    /// The bank's document; none yet: it starts here.
    pub doc: Option<&'a [u8]>,
    /// The phone that asks. Core has checked its signature.
    pub device: &'a str,
    /// What the phone changed.
    pub changes: &'a [u8],
    /// The heads of the phone's document.
    pub heads: &'a [String],
    /// Per phone of the account, what core has set aside for it in all, less what was paid back when it was removed.
    pub grants: &'a BTreeMap<String, i64>,
    /// What the account holds, to show.
    pub balance: i64,
    /// Bytes of changes to answer with, at most (one larger change goes alone).
    pub max: usize,
    /// A document larger than this is started anew.
    pub renew_over: usize,
}

pub struct Answer {
    pub doc: Vec<u8>,
    /// What the phone lacks, and whether that is all of it.
    pub changes: Vec<u8>,
    pub complete: bool,
    /// The heads of the bank's document: the phone need not send what they cover.
    pub heads: Vec<String>,
    /// Per phone, the rights it has given back in all.
    pub given_back: BTreeMap<String, i64>,
}

/// @return an error when the phone changed anything that is not its own; the bank's document then stays as it was
pub fn replicate(r: &Request<'_>) -> Result<Answer, Error> {
    let genesis;
    let doc = match r.doc {
        Some(d) => d,
        None => {
            genesis = Wallet::genesis_reserved(r.wallet_id, r.currency);
            &genesis
        }
    };
    let mut bank = Wallet::open(doc, HUB)?;
    if bank.wallet_id() != r.wallet_id || !bank.is_reserved() {
        return Err(Error::Wallet("not this account's wallet".into()));
    }
    // A phone that still has the document from before this one was started gets this one whole. What it sent stays on the
    // phone, which brings it over (Wallet::adopt).
    let mut theirs: &[String] = r.heads;
    if bank.is_another(r.changes, r.heads) {
        theirs = &[];
    } else if !r.changes.is_empty() {
        let before = Entries::of(&bank);
        bank.apply(r.changes)?;
        before.only_changed_by(r.device, &Entries::of(&bank))?;
    }
    for (device, total) in r.grants {
        bank.set_granted(device, *total)?;
    }
    if bank.ledger_balance() != r.balance {
        bank.set_ledger_balance(r.balance)?;
    }
    let mut doc = bank.save();
    if doc.len() > r.renew_over {
        let mut new = bank.renewed(now_ms() - fresh::KEEP_MS, fresh::KEEP_COUNT)?;
        let smaller = new.save();
        if smaller.len() < doc.len() / 2 {   // else it is large for what it must keep, and starting anew each time gains nothing
            (bank, doc, theirs) = (new, smaller, &[]);
        }
    }
    let (changes, complete) = bank.changes_after(theirs, r.max);
    let given_back = r.grants.keys().map(|d| (d.clone(), bank.transferred(d, HUB))).collect();
    Ok(Answer { doc, changes, complete, heads: bank.heads(), given_back })
}

/// Everything in the document that has one writer.
struct Entries {
    root: Vec<(String, String)>,
    spent: BTreeMap<String, i64>,
    xfer: BTreeMap<(String, String), i64>,
    returned: BTreeMap<String, i64>,
    payments: BTreeMap<String, PaymentRecord>,
    ids: Vec<String>,
}

impl Entries {
    fn of(w: &Wallet) -> Self {
        let counters = |key: &str| -> BTreeMap<String, i64> {
            let Ok(m) = w.map(key) else { return BTreeMap::new() };
            w.doc.keys(&m).map(|k| (k.clone(), w.counter(&m, &k))).collect()
        };
        let mut xfer = BTreeMap::new();
        if let Ok(m) = w.map("xfer") {
            for from in w.doc.keys(&m) {
                match w.doc.get(&m, from.as_str()) {
                    Ok(Some((Value::Object(ObjType::Map), to))) => {
                        xfer.extend(w.doc.keys(&to).map(|t| ((from.clone(), t.clone()), w.counter(&to, &t))));
                    }
                    _ => _ = xfer.insert((from, String::new()), 0),
                }
            }
        }
        Entries {
            root: w.doc.keys(ROOT).map(|k| {
                let v = match w.doc.get(ROOT, k.as_str()) {
                    Ok(Some((Value::Scalar(v), _))) => format!("{v:?}"),
                    Ok(Some((Value::Object(_), id))) => id.to_string(),
                    _ => String::new(),
                };
                (k, v)
            }).collect(),
            spent: counters("spent"),
            xfer,
            returned: w.returned(),
            payments: w.payments().into_iter().map(|p| (p.id.clone(), p)).collect(),
            ids: w.map("payments").map(|m| w.doc.keys(&m).collect()).unwrap_or_default(),
        }
    }

    fn only_changed_by(&self, device: &str, after: &Entries) -> Result<(), Error> {
        let refuse = |what: &str| Err(Error::Wallet(format!("the phone changed {what}")));
        if self.root != after.root || self.returned != after.returned {
            return refuse("what only the bank writes");
        }
        let others = |m: &BTreeMap<String, i64>| -> Vec<(String, i64)> { m.iter().filter(|(k, _)| *k != device).map(|(k, v)| (k.clone(), *v)).collect() };
        if others(&self.spent) != others(&after.spent) || self.spent.get(device).unwrap_or(&0) > after.spent.get(device).unwrap_or(&0) {
            return refuse("what was spent");
        }
        for (k, v) in &after.xfer {
            let before = self.xfer.get(k).copied();
            // a phone gives its rights back to the bank only: the money behind them is set aside for this phone
            let own = k.0 == device && k.1 == HUB && *v >= before.unwrap_or(0);
            if !own && before != Some(*v) {
                return refuse("rights that are not its own");
            }
        }
        if self.xfer.keys().any(|k| !after.xfer.contains_key(k)) {
            return refuse("rights that are not its own");
        }
        // an entry that can't be read as a payment is nobody's
        if after.ids.len() != after.payments.len() || self.payments.keys().any(|id| !after.payments.contains_key(id)) {
            return refuse("a payment into something else");
        }
        for (id, p) in &after.payments {
            let same = match self.payments.get(id) {
                None => p.payer == device && p.amount_minor > 0,
                Some(b) if b.payer == device => {
                    (&p.payer, &p.payee, p.amount_minor, &p.currency, p.created_ms) == (&b.payer, &b.payee, b.amount_minor, &b.currency, b.created_ms)
                }
                Some(b) => p == b,
            };
            if !same {
                return refuse("a payment that is not its own");
            }
        }
        Ok(())
    }
}
