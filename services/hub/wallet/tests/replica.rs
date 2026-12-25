//! The bank's replica against phones that sync in any order, repeat themselves, are removed, or cheat.

use difme_wallet::replica::{Answer, Request, replicate};
use difme_wallet::{Error, HUB, PaymentStatus, Signed, Wallet};
use std::collections::BTreeMap;

const W: &str = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";

struct Bank {
    doc: Option<Vec<u8>>,
    grants: BTreeMap<String, i64>,
}

impl Bank {
    fn new(grants: &[(&str, i64)]) -> Self {
        Bank { doc: None, grants: grants.iter().map(|(d, n)| (d.to_string(), *n)).collect() }
    }

    fn take(&mut self, device: &str, changes: &[u8], heads: &[String], max: usize) -> Result<Answer, Error> {
        let a = replicate(&Request { wallet_id: W, currency: "INR", doc: self.doc.as_deref(), device, changes, heads, grants: &self.grants, balance: 77, max })?;
        self.doc = Some(a.doc.clone());
        Ok(a)
    }

    fn wallet(&self) -> Wallet {
        Wallet::open(self.doc.as_ref().unwrap(), HUB).unwrap()
    }
}

/// As edge/core's catch_up: until neither side lacks anything.
fn sync(w: &mut Wallet, bank: &mut Bank, max: usize) {
    let mut theirs = Vec::new();
    for _ in 0..200 {
        let (changes, sent) = w.changes_after(&theirs, max);
        let a = bank.take(&w.replica().to_string(), &changes, &w.heads(), max).unwrap();
        w.apply(&a.changes).unwrap();
        theirs = a.heads;
        if sent && a.complete { return; }
    }
    panic!("no end");
}

fn phone(name: &str) -> Wallet {
    Wallet::open(&Wallet::genesis_reserved(W, "INR"), name).unwrap()
}

fn pay(w: &mut Wallet, id: &str, amount: i64) -> Result<(), Error> {
    let s = Signed { id: id.into(), payer: w.replica().into(), payee: "shop".into(), amount_minor: amount, currency: "INR".into(), created_ms: 1, digest: "00".into() };
    w.record_payment(s, b"")
}

#[test]
fn two_phones_of_one_account_see_each_others_grants_and_payments() {
    let mut bank = Bank::new(&[("phone-a", 100), ("phone-b", 50)]);
    let (mut a, mut b) = (phone("phone-a"), phone("phone-b"));
    assert!(pay(&mut a, "p0", 1).is_err(), "nothing before the bank has set it aside");
    sync(&mut a, &mut bank, 1 << 15);
    sync(&mut b, &mut bank, 1 << 15);
    pay(&mut a, "p1", 60).unwrap();
    pay(&mut b, "p2", 50).unwrap();
    assert!(matches!(pay(&mut b, "p3", 1), Err(Error::InsufficientRights { held: 0, .. })));
    for w in [&mut a, &mut b, ] { sync(w, &mut bank, 1 << 15); }
    sync(&mut a, &mut bank, 1 << 15);
    for w in [&a, &b, &bank.wallet()] {
        assert_eq!((w.rights("phone-a"), w.rights("phone-b"), w.total_spent(), w.ledger_balance()), (40, 0, 110, 77));
        assert_eq!(w.payments().len(), 2);
    }
    assert_eq!(a.heads(), b.heads());
    let size = bank.doc.clone();
    sync(&mut a, &mut bank, 1 << 15);
    assert_eq!(size, bank.doc, "nothing new, nothing written");
}

#[test]
fn more_than_fits_in_one_answer_comes_in_parts() {
    let mut bank = Bank::new(&[("phone-a", 100), ("phone-b", 50)]);
    let (mut a, mut b) = (phone("phone-a"), phone("phone-b"));
    sync(&mut a, &mut bank, 300);
    for i in 0..20 { pay(&mut a, &format!("p{i}"), 1).unwrap(); }
    sync(&mut a, &mut bank, 300);
    sync(&mut b, &mut bank, 300);
    assert_eq!(a.heads(), bank.wallet().heads());
    assert_eq!(b.payments().len(), 20);
}

#[test]
fn rights_given_back_are_gone_from_the_phone_first() {
    let mut bank = Bank::new(&[("phone-a", 100)]);
    let mut a = phone("phone-a");
    sync(&mut a, &mut bank, 1 << 15);
    pay(&mut a, "p1", 30).unwrap();
    assert!(a.grant(HUB, 71).is_err());
    a.grant(HUB, 70).unwrap();
    assert!(pay(&mut a, "p2", 1).is_err());
    let changes = a.changes_after(&bank.wallet().heads(), 1 << 15).0;
    for _ in 0..2 {
        let r = bank.take("phone-a", &changes, &a.heads(), 1 << 15).unwrap();
        assert_eq!(r.given_back["phone-a"], 70, "the same however often it is sent");
    }
    // a refused payment comes back to the phone, not to the account
    a.take_outcome("p1", PaymentStatus::Refused).unwrap();
    assert_eq!(a.rights("phone-a"), 30);
}

#[test]
fn a_removed_phone_has_no_rights_once_its_reserve_is_paid_back() {
    let mut bank = Bank::new(&[("phone-a", 100)]);
    let mut a = phone("phone-a");
    sync(&mut a, &mut bank, 1 << 15);
    // spends 30 that never arrive; meanwhile it is removed, and later the 100 go back to the account
    pay(&mut a, "late", 30).unwrap();
    bank.grants.insert("phone-a".into(), 0);
    sync(&mut a, &mut bank, 1 << 15);
    assert!(pay(&mut a, "more", 1).is_err());
    a.take_outcome("late", PaymentStatus::Refused).unwrap();
    assert_eq!(a.rights("phone-a"), 0);
    // linked again, with a new amount
    bank.grants.insert("phone-a".into(), 40);
    sync(&mut a, &mut bank, 1 << 15);
    assert_eq!(a.rights("phone-a"), 40);
}

#[test]
fn a_phone_that_lost_its_wallet_gets_back_what_is_still_in_reserve() {
    let mut bank = Bank::new(&[("phone-a", 100)]);
    let mut a = phone("phone-a");
    sync(&mut a, &mut bank, 1 << 15);
    pay(&mut a, "p1", 30).unwrap();
    sync(&mut a, &mut bank, 1 << 15);
    pay(&mut a, "lost", 20).unwrap();
    let mut anew = phone("phone-a");
    assert_eq!(anew.rights("phone-a"), 0);
    sync(&mut anew, &mut bank, 1 << 15);
    assert_eq!(anew.rights("phone-a"), 70);
}

#[test]
fn a_phone_changes_only_what_is_its_own() {
    let mut bank = Bank::new(&[("phone-a", 100), ("phone-b", 50)]);
    let (mut a, mut b) = (phone("phone-a"), phone("phone-b"));
    sync(&mut a, &mut bank, 1 << 15);
    pay(&mut a, "p1", 10).unwrap();
    sync(&mut a, &mut bank, 1 << 15);
    sync(&mut b, &mut bank, 1 << 15);
    let before = bank.doc.clone();
    let mut cheat = |what: &str, replica: &str, act: &dyn Fn(&mut Wallet)| {
        let mut w = Wallet::open(&b.save(), replica).unwrap();
        act(&mut w);
        let changes = w.changes_after(&b.heads(), usize::MAX).0;
        assert!(!changes.is_empty(), "{what}");
        assert!(matches!(bank.take("phone-b", &changes, &[], 1 << 15), Err(Error::Wallet(_))), "{what}");
    };
    cheat("the balance", HUB, &|w| w.set_ledger_balance(1_000).unwrap());
    cheat("another phone's rights", "phone-a", &|w| w.grant(HUB, 5).unwrap());
    cheat("rights to another phone", "phone-b", &|w| w.grant("phone-a", 5).unwrap());
    cheat("another phone's payment", "phone-a", &|w| pay(w, "forged", 5).unwrap());
    cheat("another payment's outcome", "phone-b", &|w| w.set_status("p1", PaymentStatus::Refused).unwrap());
    bank.take("phone-b", b"noise", &[], 1 << 15).unwrap(); // no changes in it
    assert_eq!(bank.doc, before);
    // its own go through
    pay(&mut b, "p2", 5).unwrap();
    sync(&mut b, &mut bank, 1 << 15);
    assert_eq!(bank.wallet().rights("phone-b"), 45);
}
