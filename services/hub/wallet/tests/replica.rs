//! The bank's replica against phones that sync in any order, repeat themselves, are removed, or cheat.

use difme_wallet::replica::{Answer, Request, replicate};
use difme_wallet::{Error, HUB, PaymentStatus, Signed, Wallet};
use std::collections::BTreeMap;

const W: &str = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";

struct Bank {
    doc: Option<Vec<u8>>,
    grants: BTreeMap<String, i64>,
    renew_over: usize,
}

impl Bank {
    fn new(grants: &[(&str, i64)]) -> Self {
        Bank { doc: None, grants: grants.iter().map(|(d, n)| (d.to_string(), *n)).collect(), renew_over: usize::MAX }
    }

    fn take(&mut self, device: &str, changes: &[u8], heads: &[String], max: usize) -> Result<Answer, Error> {
        let a = replicate(&Request { wallet_id: W, currency: "INR", doc: self.doc.as_deref(), device, changes, heads, grants: &self.grants, balance: 77, max, renew_over: self.renew_over })?;
        self.doc = Some(a.doc.clone());
        Ok(a)
    }

    fn wallet(&self) -> Wallet {
        Wallet::open(self.doc.as_ref().unwrap(), HUB).unwrap()
    }
}

/// As edge/core's catch_up: until neither side lacks anything.
fn sync(w: &mut Wallet, bank: &mut Bank, max: usize) {
    assert!(rounds(w, bank, max, 200), "no end");
}

/// At most `n` requests, after which the phone is stopped; true when nothing is left to do.
fn rounds(w: &mut Wallet, bank: &mut Bank, max: usize, n: usize) -> bool {
    let (mut theirs, mut new) = (Vec::new(), None::<Wallet>);
    for _ in 0..n {
        let (changes, sent) = if new.is_some() { (Vec::new(), true) } else { w.changes_after(&theirs, max) };
        let heads = new.as_mut().unwrap_or(w).heads();
        let a = bank.take(&w.replica().to_string(), &changes, &heads, max).unwrap();
        if new.is_none() && w.starts_another(&a.changes) {
            new = Some(Wallet::open(&a.changes, w.replica()).unwrap());
        } else {
            new.as_mut().unwrap_or(w).apply(&a.changes).unwrap();
        }
        theirs = a.heads;
        if a.complete && let Some(whole) = new.take() {
            w.adopt(whole).unwrap();
        } else if new.is_none() && sent && a.complete {
            return true;
        }
    }
    false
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

/// Rights of both phones and what was spent, as everyone sees it.
fn agreed(phones: &[&Wallet], bank: &Bank) -> (i64, i64, i64) {
    let see = |w: &Wallet| (w.rights("phone-a"), w.rights("phone-b"), w.total_spent());
    let bank = see(&bank.wallet());
    for w in phones { assert_eq!(see(w), bank, "{}", w.replica()); }
    bank
}

#[test]
fn a_document_started_anew_keeps_every_right_and_what_the_bank_had_not_seen() {
    let mut bank = Bank::new(&[("phone-a", 10_000), ("phone-b", 10_000)]);
    let (mut a, mut b) = (phone("phone-a"), phone("phone-b"));
    for w in [&mut a, &mut b] { sync(w, &mut bank, 1 << 15); }
    for n in 0..60 {   // 20 settled, 20 refused, 20 taken but not at the ledger yet
        let id = format!("a{n:03}");
        pay(&mut a, &id, 10).unwrap();
        a.set_status(&id, [PaymentStatus::Settled, PaymentStatus::Refused, PaymentStatus::Accepted][n % 3]).unwrap();
    }
    pay(&mut b, "b-seen", 100).unwrap();
    for w in [&mut a, &mut b] { sync(w, &mut bank, 1 << 15); }

    // b goes on without a network: a refusal the bank's document has not heard of, new payments, one of them refused, rights given back
    b.set_status("b-seen", PaymentStatus::Refused).unwrap();
    for (id, status) in [("b-new", None), ("b-back", Some(PaymentStatus::RejectedFraud))] {
        pay(&mut b, id, 1_000).unwrap();
        if let Some(s) = status { b.set_status(id, s).unwrap(); }
    }
    b.grant(HUB, 500).unwrap();
    let mine = (b.rights("phone-b"), b.spent("phone-b"));

    let before = bank.doc.as_ref().unwrap().len();
    bank.renew_over = before / 2;
    sync(&mut a, &mut bank, 2_000);   // in parts
    assert!(bank.doc.as_ref().unwrap().len() < before / 2, "{before} -> {}", bank.doc.as_ref().unwrap().len());
    assert_eq!(a.payments().len(), 21, "a's payments that are still under way, and b's");
    assert_eq!(a.rights("phone-a"), 10_000 - 400);
    assert!(!rounds(&mut b, &mut bank, 700, 2), "stopped half way");
    sync(&mut b, &mut bank, 700);
    assert_eq!((b.rights("phone-b"), mine.0), (10_000 - 1_000 - 500, mine.0));
    assert_eq!(b.rights("phone-b"), mine.0);
    assert_eq!(b.payment("b-new").unwrap().status, PaymentStatus::Pending);
    sync(&mut a, &mut bank, 1 << 15);
    agreed(&[&a, &b], &bank);
    assert_eq!(bank.take("phone-b", &[], &b.heads(), 1 << 15).unwrap().given_back["phone-b"], 500);

    // the new document is a wallet like the old one, also for a phone that is set up again
    a.set_status("a002", PaymentStatus::Refused).unwrap();
    pay(&mut a, "a-last", 9_610).unwrap();
    assert!(pay(&mut a, "a-over", 1).is_err());
    let mut again = phone("phone-b");
    for _ in 0..2 {
        for w in [&mut a, &mut again, &mut b] { sync(w, &mut bank, 1 << 15); }
    }
    assert_eq!(agreed(&[&a, &b, &again], &bank).0, 0);
}

#[test]
fn a_phone_cannot_say_that_refused_money_came_back() {
    use automerge::{ObjType, ROOT, ReadDoc, transaction::Transactable};
    let mut bank = Bank::new(&[("phone-a", 100)]);
    bank.renew_over = 0;
    let mut a = phone("phone-a");
    sync(&mut a, &mut bank, 1 << 15);
    for doc in [a.save(), { bank.doc = Some(bank.wallet().renewed(0, 0).unwrap().save()); bank.doc.clone().unwrap() }] {
        bank.renew_over = usize::MAX;
        bank.doc = Some(doc.clone());
        let mut raw = automerge::AutoCommit::load(&doc).unwrap();
        let heads = raw.get_heads();
        let m = match raw.get(ROOT, "returned").unwrap() {
            Some((_, m)) => m,
            None => raw.put_object(ROOT, "returned", ObjType::Map).unwrap(),
        };
        raw.put(&m, "phone-a", 1_000i64).unwrap();
        let changes = raw.save_after(&heads);
        assert!(bank.take("phone-a", &changes, &[], 1 << 15).is_err());
    }
}

/// The same story told to a bank that keeps its first document and to one that starts anew all the time ends the same.
#[test]
fn starting_anew_changes_nothing_in_any_order() {
    let mut seed = 0x9e37_79b9_7f4a_7c15u64;
    let mut anew = 0;
    for story in 0..12 {   // 150 stories passed on 2026-12-25; more than these take minutes
        let mut steps = Vec::new();
        for _ in 0..60 {
            seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17;
            steps.push((seed % 7, (seed >> 8) as usize % 2, (seed >> 16) as i64 % 40 + 1, seed >> 32));
        }
        let mut ends = Vec::new();
        for renew_over in [usize::MAX, 0] {
            let mut bank = Bank::new(&[("phone-a", 400), ("phone-b", 400)]);
            bank.renew_over = renew_over;
            let mut phones = [phone("phone-a"), phone("phone-b")];
            for w in &mut phones { sync(w, &mut bank, 1 << 15); }
            for (n, &(what, who, amount, pick)) in steps.iter().enumerate() {
                let w = &mut phones[who];
                match what {
                    0 | 1 => _ = pay(w, &format!("{who}-{n:03}"), amount),
                    2 | 3 => {   // how one of its payments ended; what has ended does not change
                        let mine: Vec<_> = (0..n).filter_map(|i| w.payment(&format!("{who}-{i:03}"))).filter(|p| !p.status.is_over()).collect();
                        if !mine.is_empty() {
                            let to = [PaymentStatus::Accepted, PaymentStatus::Settled, PaymentStatus::Refused][pick as usize / 97 % 3];
                            w.take_outcome(&mine[pick as usize % mine.len()].id, to).unwrap();
                        }
                    }
                    4 => _ = w.grant(HUB, amount),
                    5 => _ = rounds(w, &mut bank, 300, 1 + pick as usize % 3),
                    _ => sync(w, &mut bank, 1 << 15),
                }
            }
            for i in [0, 1, 0] { sync(&mut phones[i], &mut bank, 1 << 15); }
            anew += (renew_over == 0 && bank.wallet().starts_another(&Wallet::genesis_reserved(W, "INR"))) as i32;
            ends.push((agreed(&[&phones[0], &phones[1]], &bank), bank.wallet().transferred("phone-b", HUB)));
        }
        assert_eq!(ends[0], ends[1], "story {story}");
    }
    assert!(anew > 9, "only {anew} stories had their document started anew");
}
