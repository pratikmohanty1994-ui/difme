//! Starting a wallet's document anew. An automerge document keeps every change ever made to it, so it only grows; the bank
//! replaces one that is too large by a new one with the same rights and the recent payments. A phone still has the old one,
//! maybe with payments the bank has not seen: it takes the new one and writes its own entries into it again.
//!
//! That is a merge of the values, as `Sync` in specs/tla/CrdtMerge.tla is: every entry has one writer, who knows it best.
//! A phone's `spent` counts payments that the new document no longer lists. Settled ones need nothing more; for refused
//! ones `returned` says, per phone, how much of `spent` came back. A payment is left out only after its own phone wrote
//! into the document how it ended, so a phone never takes one that was left out for one that the bank never saw.

use crate::{Error, HUB, PaymentRecord, Wallet, commit};
use automerge::transaction::Transactable;
use automerge::{ActorId, AutoCommit, ObjType, ROOT, ReadDoc, ScalarValue, Value};
use std::collections::BTreeMap;

/// Payments of the last 90 days stay listed, but no more than this many that have ended.
pub const KEEP_MS: i64 = 90 * 24 * 3600 * 1000;
pub const KEEP_COUNT: usize = 1000;
/// Payments per change: a change travels in one hub frame (64 KiB).
const PER_CHANGE: usize = 20;

impl Wallet {
    /// Per phone, the amounts of refused payments that this document no longer lists.
    pub(crate) fn returned(&self) -> BTreeMap<String, i64> {
        let Ok(m) = self.map("returned") else { return BTreeMap::new() };
        self.doc.keys(&m).map(|k| (k.clone(), self.counter(&m, &k))).collect()
    }

    /// Payments that ended may be missing from this document when they were made before this moment.
    fn listed_from(&self) -> i64 {
        self.doc.get(ROOT, "listed_from").ok().flatten().and_then(|(v, _)| crate::int(&v)).unwrap_or(i64::MIN)
    }

    /// A new document with everything this one says, without its history and without payments that ended before `from` or
    /// that are not among the last `count` that ended. Only the bank starts one.
    pub fn renewed(&self, from: i64, count: usize) -> Result<Wallet, Error> {
        if self.replica != HUB {
            return Err(Error::Wallet("only the bank starts a document anew".into()));
        }
        let all = self.payments();
        let mut ended: Vec<i64> = all.iter().filter(|p| p.status.is_over()).map(|p| p.created_ms).collect();
        ended.sort_unstable_by(|a, b| b.cmp(a));
        let from = if ended.len() > count && count > 0 { from.max(ended[count - 1]) } else { from }.max(self.listed_from());
        let (keep, gone): (Vec<PaymentRecord>, Vec<PaymentRecord>) = all.into_iter().partition(|p| !p.status.is_over() || p.created_ms >= from);
        let mut returned = self.returned();
        for p in gone.iter().filter(|p| p.status.is_refused()) {
            *returned.entry(p.payer.clone()).or_default() += p.amount_minor;
        }

        let mut w = Wallet { doc: AutoCommit::new().with_actor(ActorId::random()), replica: HUB.into() };
        w.doc.put(ROOT, "wallet_id", self.wallet_id())?;
        w.doc.put(ROOT, "currency", self.currency())?;
        w.doc.put(ROOT, "limit", self.limit())?;
        w.doc.put(ROOT, "balance", self.ledger_balance())?;
        w.doc.put(ROOT, "listed_from", from)?;
        let spent = w.doc.put_object(ROOT, "spent", ObjType::Map)?;
        for r in self.doc.keys(self.map("spent")?) {
            w.doc.put(&spent, r.as_str(), ScalarValue::counter(self.spent(&r)))?;
        }
        let (old, xfer) = (self.map("xfer")?, w.doc.put_object(ROOT, "xfer", ObjType::Map)?);
        for from in self.doc.keys(&old) {
            if let Some((Value::Object(ObjType::Map), m)) = self.doc.get(&old, from.as_str())? {
                let mine = w.doc.put_object(&xfer, from.as_str(), ObjType::Map)?;
                for to in self.doc.keys(&m) {
                    w.doc.put(&mine, to.as_str(), ScalarValue::counter(self.counter(&m, &to)))?;
                }
            }
        }
        let back = w.doc.put_object(ROOT, "returned", ObjType::Map)?;
        for (payer, amount) in &returned {
            w.doc.put(&back, payer.as_str(), *amount)?;
        }
        let payments = w.doc.put_object(ROOT, "payments", ObjType::Map)?;
        commit(&mut w.doc, "started anew");
        for some in keep.chunks(PER_CHANGE) {
            for p in some {
                w.put_payment(&payments, p)?;
            }
            commit(&mut w.doc, "payments");
        }
        Ok(w)
    }

    /// Whether these changes start a document, and not this one.
    pub fn starts_another(&mut self, changes: &[u8]) -> bool {
        let mut alone = AutoCommit::new();
        alone.load_incremental(changes).is_ok()
            && alone.get_changes(&[]).iter().any(|c| c.deps().is_empty() && self.doc.get_change_by_hash(&c.hash()).is_none())
    }

    /// Whether a replica with these heads, which sends these changes, has another document than this one.
    pub(crate) fn is_another(&mut self, changes: &[u8], heads: &[String]) -> bool {
        if changes.is_empty() {
            return heads.iter().any(|h| h.parse().map_or(true, |h| self.doc.get_change_by_hash(&h).is_none()));
        }
        let mut alone = AutoCommit::new();
        self.starts_another(changes)
            || alone.load_incremental(changes).is_ok() && alone.get_missing_deps(&[]).iter().any(|h| self.doc.get_change_by_hash(h).is_none())
    }

    /// Takes the bank's new document in place of this one, with what this phone wrote and the bank had not seen.
    pub fn adopt(&mut self, mut new: Wallet) -> Result<(), Error> {
        if new.wallet_id() != self.wallet_id() || new.currency() != self.currency() || new.limit() != self.limit() {
            return Err(Error::Wallet("not this account's wallet".into()));
        }
        new.replica.clone_from(&self.replica);
        let me = self.replica.clone();
        let net = |w: &Wallet| w.spent(&me) - w.refused(|payer| payer == me);
        let (listed, payments) = (new.listed_from(), new.map("payments")?);
        let mut changed = false;
        for p in self.payments().into_iter().filter(|p| p.payer == me) {
            match new.payment(&p.id) {
                Some(_) => _ = new.take_outcome(&p.id, p.status)?,
                None if p.status.is_over() && p.created_ms < listed => {}
                None => {
                    new.put_payment(&payments, &p)?;
                    changed = true;
                }
            }
        }
        // less than nothing: the bank knows of payments that this phone lost, for instance when it was set up again
        let unseen = net(self) - net(&new);
        if unseen > 0 {
            let spent = new.map("spent")?;
            new.bump(&spent, &me, unseen)?;
            changed = true;
        }
        if changed {
            commit(&mut new.doc, "brought over");
        }
        let given_back = self.transferred(&me, HUB) - new.transferred(&me, HUB);
        if given_back > 0 {
            new.transfer(HUB, given_back)?;
        }
        *self = new;
        Ok(())
    }
}
