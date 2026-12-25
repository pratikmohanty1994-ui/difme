// The app's commands are declared so each window gets only the ones its capability grants (capabilities/*.json):
// the wallet window the wallet, credential and bank commands, the mandates its owner gave (mandates_held, mandate_stop), task_sign (a TaskSpec the customer funds), the agent permission commands (permission_confirm, approval_launch_link, agent_return) and open_app, the embedded role apps only exchange_call,
// the standalone wallet (window "wallet", tauri.wallet.conf.json) only the credential and presentation commands and its
// launch link; OfferMate (window "offermate", tauri.offermate.conf.json) its own sign-in, offermate_call, offermate_open
// (agent PSP consent pages only), read_page (one page of a named store, when the shopper asks), read_offers (a named bank's public offer page), open_store (a named store or link host, in the browser), voice_* (hearing a request on the phone, voice.rs) and the device commands an approval needs (mandate_sign, surface_confirm, presentation_*).
fn main() {
    let commands = &[
        "wallet_status", "hear_cards", "link_phone", "answer_phone", "pay_offline", "give_back", "sync", "attestation", "open_app", "exchange_call", "bank_call", "holder_identity",
        "credentials_list", "credential_offer", "credential_accept", "credentials_poll", "credential_delete",
        "surface_confirm", "mandate_sign", "mandates_held", "mandate_stop", "task_sign", "permission_confirm", "approval_launch_link", "agent_return", "wallet_launch_link", "bank_sign_in", "bank_logout", "presentation_open",
        "presentation_answer", "presentation_decline", "offermate_sign_in", "offermate_logout", "offermate_session",
        "offermate_call", "offermate_open", "read_page", "read_offers", "open_store",
        "voice_status", "voice_fetch", "voice_forget", "voice_ready", "voice_hear",
    ];
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(tauri_build::AppManifest::new().commands(commands)))
        .expect("tauri build");
}
