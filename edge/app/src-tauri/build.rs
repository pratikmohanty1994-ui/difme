// The app's commands are declared so each window gets only the ones its capability grants (capabilities/*.json):
// the wallet window the wallet commands and open_app, the embedded role apps only exchange_call.
fn main() {
    let commands = &["wallet_status", "pay_offline", "sync", "attestation", "open_app", "exchange_call"];
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(tauri_build::AppManifest::new().commands(commands)))
        .expect("tauri build");
}
