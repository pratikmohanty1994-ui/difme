// The app's commands are declared so each window gets only the ones its capability grants (capabilities/*.json):
// the wallet window the wallet, credential and bank commands and open_app, the embedded role apps only exchange_call,
// the standalone wallet (window "wallet", tauri.wallet.conf.json) only the credential and presentation commands and its
// launch link; OfferMate (window "offermate", tauri.offermate.conf.json) only its own sign-in and offermate_call.
fn main() {
    let commands = &[
        "wallet_status", "pay_offline", "sync", "attestation", "open_app", "exchange_call", "bank_call", "holder_identity",
        "credentials_list", "credential_offer", "credential_accept", "credentials_poll", "credential_present", "credential_delete",
        "surface_confirm", "mandate_sign", "wallet_launch_link", "bank_sign_in", "bank_logout", "presentation_open",
        "presentation_answer", "presentation_decline", "offermate_sign_in", "offermate_logout", "offermate_session",
        "offermate_call",
    ];
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(tauri_build::AppManifest::new().commands(commands)))
        .expect("tauri build");
}
