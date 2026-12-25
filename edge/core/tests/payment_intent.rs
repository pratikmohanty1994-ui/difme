//! The signatures core checks (services/core cmd-svc, SignedIntent.java): a payment and a request for missed events; and the phone's name and account.
//! `UPDATE_VECTORS=1` writes the shared vectors again.

use difme_edge_core::tee::{self, PaymentIntent, SoftwareTee, Tee};
use difme_edge_core::wallet::replica::{Request, replicate};
use difme_edge_core::{EdgeConfig, EdgeCore, integrity};

const ACCOUNT: &str = "0b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f";

#[test]
fn the_signature_is_the_one_core_checks() {
    let tee = SoftwareTee::from_seed("phone-vector", [7; 32]).unwrap();
    let intent = PaymentIntent {
        id: "019b5f0c-7a10-7cc3-9f00-2a0d3f6b5e11".into(),
        wallet_id: ACCOUNT.into(),
        payer: "phone-vector".into(),
        payee: "5f8b9c1d-2e3f-3a4b-9c5d-6e7f8a9b0c1d".into(),
        amount_minor: 1_234_567,
        currency: "INR".into(),
        created_ms: 1_766_620_800_123,
    };
    let signature = tee::intent_signature(&tee::sign_intent(&tee, &intent).unwrap()).unwrap();
    assert_eq!(signature.len(), 64);
    let now = serde_json::to_string_pretty(&serde_json::json!({
        "publicKey": integrity::hex(&tee.public_key_sec1()), "signature": integrity::hex(&signature), "intent": intent,
    })).unwrap() + "\n";
    same("payment-intent", &now);

    let changes = b"what changed".to_vec();
    let (position, heads) = (1_766_620_800_123_456i64, [7u8; 64]);
    let signature = tee::sign_catch_up(&tee, ACCOUNT, 1_766_620_800_123, position, &changes, &heads).unwrap();
    same("catch-up", &(serde_json::to_string_pretty(&serde_json::json!({
        "accountId": ACCOUNT, "deviceId": "phone-vector", "atMs": 1_766_620_800_123i64, "position": position, "heads": integrity::hex(&heads),
        "changes": integrity::hex(&changes), "signature": integrity::hex(&signature),
    })).unwrap() + "\n"));

    let (other, request) = (SoftwareTee::from_seed("phone-new", [8; 32]).unwrap().public_key_sec1(), "019b5f0c-7a10-7cc3-9f00-2a0d3f6b5e13");
    let signature = tee::sign_phone_link(&tee, ACCOUNT, request, "phone-new", &other, true).unwrap();
    same("phone-link", &(serde_json::to_string_pretty(&serde_json::json!({
        "accountId": ACCOUNT, "deviceId": "phone-vector", "requestId": request, "newDeviceId": "phone-new", "newPublicKey": integrity::hex(&other),
        "code": tee::link_code(request, &other), "signature": integrity::hex(&signature),
    })).unwrap() + "\n"));
}

fn same(name: &str, now: &str) {
    let path = format!("{}/tests/vectors/{name}.json", env!("CARGO_MANIFEST_DIR"));
    if std::env::var_os("UPDATE_VECTORS").is_some() {
        std::fs::write(&path, now).unwrap();
    }
    assert_eq!(std::fs::read_to_string(&path).unwrap(), now);
}

#[test]
fn a_phone_keeps_its_own_name_and_opens_the_account_it_was_linked_to() {
    let dir = |n: &str| std::env::temp_dir().join(format!("difme-link-{n}-{}", uuid::Uuid::now_v7().simple()));
    let (a, b) = (dir("a"), dir("b"));
    let open = |d: &std::path::Path| EdgeCore::open(EdgeConfig { data_dir: Some(d.into()), ..Default::default() }).unwrap();
    let mut phone = open(&a);
    let (name, key) = phone.registration().unwrap();
    assert!(name.starts_with("phone-") && key.starts_with("04") && key.len() == 130, "{name} {key}");
    assert_ne!(name, open(&b).registration().unwrap().0, "two phones, two names");

    // the demonstration wallet goes, with what was tried in it
    phone.pay_offline("someone", 5_000).unwrap();
    assert!(phone.link("not an account").is_err());
    phone.link(ACCOUNT).unwrap();
    let s = phone.status();
    assert_eq!((s.wallet_id.as_str(), s.pending_count), (ACCOUNT, 0));
    assert!(a.join("wallet.am.sealed.wallet-demo").exists());

    // nothing to spend until the bank has set something aside
    assert_eq!((s.ledger_balance, s.rights_available, s.linked), (0, 0, true));
    assert!(phone.pay_offline("someone", 5_000).is_err() && phone.give_back(1).is_err());
    let bank = replicate(&Request {
        wallet_id: ACCOUNT, currency: "INR", doc: None, device: &name, changes: &[], heads: &[], grants: &[(name.clone(), 20_000)].into(), balance: 0, max: 1 << 15, renew_over: 1 << 20,
    }).unwrap();
    phone.wallet().apply(&bank.changes).unwrap();
    phone.give_back(1_000).unwrap();
    assert_eq!(phone.status().rights_available, 19_000);

    // a real account's waiting payments are never left behind
    assert!(phone.pay_offline("someone", 5_000).unwrap_err().to_string().contains("sync"), "not before the bank has answered this phone itself");
    let intent = PaymentIntent::new(ACCOUNT, &name, "someone", 5_000, "INR");
    let cose = tee::sign_intent(phone.tee(), &intent).unwrap();
    phone.wallet().record_payment(&intent, &cose).unwrap();
    phone.give_back(1_000).unwrap(); // which also stores the wallet
    phone.link(ACCOUNT).unwrap();
    assert_eq!(phone.status().pending_count, 1, "linking again changes nothing");
    assert!(phone.link("1b5e1f3a-9d2c-3c4d-8e5f-6a7b8c9d0e1f").is_err());
    drop(phone);
    let mut again = open(&a);
    assert_eq!((again.registration().unwrap(), again.status().wallet_id.as_str(), again.status().pending_count), ((name, key), ACCOUNT, 1));
    for d in [a, b] {
        std::fs::remove_dir_all(d).unwrap();
    }
}
