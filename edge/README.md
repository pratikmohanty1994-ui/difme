# DIFME edge app (README row 5.1, ADR-005, ADR-016)

An offline-first wallet for a phone: Vue 3 UI in a Tauri 2 shell over a Rust core. Pays offline from pre-granted
spending rights and syncs with the QUIC hub (services/hub) when connected.

| Part | What it is | Checks |
|---|---|---|
| `core/` | wallet state as an automerge CRDT (escrow balances, pending payments), Blake3 integrity, a simulated TEE (software key store standing in for StrongBox/KeyMint) that signs payment intents (COSE_Sign1) and produces EAT tokens the attestation verifier appraises, a Wasmtime WASI Preview 2 host for sandboxed rules, the HCE APDU responder, QUIC sync with the hub, and the holder wallet (`src/vc/`, ADR-039): holder keys and sealing in the key store, a sealed credential store, an OpenID4VCI client, SD-JWT+KB presentations, trusted-surface events and mandate signatures | `cargo test -p difme-edge-core`: CRDT merge, rule via the WASM component, attestation against `services/attestation`, sync against `services/hub`; `DIFME_VC_URL=http://127.0.0.1:8095 cargo test -p difme-edge-core --test vc_wallet` against a running vc-mandate-svc |
| `rules/offline-limit` | the offline limit rule as a WASI P2 component (`wit/offline-limit.wit`); its own workspace, built by `rules/build.sh` for wasm32-wasip2 | used by the core's rule tests |
| `app/` (bank) | Mobile banking demo (ADR-034, ADR-038), modelled on the self-service flows of the open-source Mifos Mobile app (MPL-2.0) over the Apache Fineract self-service API: accounts and transactions, transfers to beneficiaries, loans; **Ask DIFME** (the front door: in-house under a mandate, or a drafted TaskSpec for the exchange, signed and funded on the trusted surface); **Mandates** (review and sign on the trusted surface with per-claim disclosure toggles, caps, document hashes, kill switch); the offline wallet as a tab. `src/bank.ts` holds the API and a deterministic simulation (every screen it feeds says `simulated`) until the gateway forwards vc-mandate-svc and Fineract self-service calls; the Fineract mapping (`toMinor`, `fromFineractSavings`, `tptTransferBody`) is already tested | `npm test`: `bank.test.ts`, `App.test.ts` (ask → review → sign → stop; draft → fund; transfer) |
| `app/` | Vue 3 UI: balance and offline rights, pay offline, sync, device attestation (`src/api.ts` calls the core; outside Tauri a stand-in with the same rules answers), and buttons that open the embedded ShopBot and Buying Partner apps (ADR-020; `scripts/embed-pwas.sh` builds them from `pwa/discountai` into `dist/shopbot`, `dist/investor`) | `npm test` (vitest), `npm run typecheck` |
| `app/src-tauri/` | Tauri 2 shell: the core behind the wallet commands (`wallet_status`, `pay_offline`, `sync`, `attestation`), the credential commands (`credentials_list`, `credential_offer`, `credential_accept`, `credentials_poll`, `credential_present`, `credential_delete`, `holder_identity`), the human's confirmations (`surface_confirm`, `mandate_sign`) and `bank_call` (an allow-list of bank API paths through `DIFME_GATEWAY`; the issuer `DIFME_VC_ISSUER`, default `https://vc.difme.local`, is routed there too), state in the app's data directory, strict IPC-only CSP. `open_app` opens a role app in its own window; those windows are granted only `exchange_call` (`capabilities/role-apps.json`), which forwards `/v1/exchange/` requests to the gateway in `DIFME_GATEWAY` (https, or http to loopback) | `cargo test -p difme-edge-app` |

Run on desktop: `cd app && npm ci && npx tauri dev` (needs WebKitGTK 4.1 on Linux).

## Android (not built here: no Android SDK/NDK in this environment)

1. Install Android Studio's SDK and NDK; set `ANDROID_HOME` and `NDK_HOME`.
2. `cd app && npx tauri android init`, which generates `src-tauri/gen/android` (not committed).
3. Then run `npx tauri android dev` (emulator) or `npx tauri android build`.

Still to add for the phone: the Kotlin side of NFC and background sync.
- A `HostApduService` that hands each APDU to the core's `hce_apdu` (the Rust responder exists, `core/src/hce.rs`).
- A WorkManager job that calls `sync` when the device is online.
- A real StrongBox/KeyMint key store behind the core's `Tee` trait, in place of the software one.
- ONNX scoring on the device: the core has the interface (`core/src/ml.rs`); no model is shipped yet.
