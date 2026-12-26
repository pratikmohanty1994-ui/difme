# DIFME edge app (README row 5.1, ADR-005, ADR-016)

An offline-first wallet for a phone: Vue 3 UI in a Tauri 2 shell over a Rust core. Pays offline from pre-granted
spending rights and syncs with the QUIC hub (services/hub) when connected.

| Part | What it is | Checks |
|---|---|---|
| `core/` | wallet state as an automerge CRDT (escrow balances, pending payments), Blake3 integrity, keys in the phone's hardware (Android Keystore, Secure Enclave; a software store elsewhere) that sign payment intents (COSE_Sign1) and produce EAT tokens the attestation verifier appraises, a Wasmtime WASI Preview 2 host for sandboxed rules, the HCE APDU responder, QUIC sync with the hub, and the holder wallet (`src/vc/`, ADR-039): holder keys and sealing in the key store, a sealed credential store, an OpenID4VCI client, SD-JWT+KB presentations, trusted-surface events and mandate signatures | `cargo test -p difme-edge-core`: CRDT merge, rule via the WASM component, attestation against `services/attestation`, sync against `services/hub`; `DIFME_VC_URL=http://127.0.0.1:8095 cargo test -p difme-edge-core --test vc_wallet` against a running vc-mandate-svc |
| `rules/offline-limit` | the offline limit rule as a WASI P2 component (`wit/offline-limit.wit`); its own workspace, built by `rules/build.sh` for wasm32-wasip2 | used by the core's rule tests |
| `app/` (CrestMate) | The bank app, named CrestMate (ADR-051): mobile banking (ADR-034, ADR-038), modelled on the self-service flows of the open-source Mifos Mobile app (MPL-2.0) over the Apache Fineract self-service API: accounts and transactions, transfers to beneficiaries, loans; **Ask DIFME** (the front door: in-house under a mandate, or a drafted TaskSpec for the exchange, signed and funded on the trusted surface); **Mandates** (review and sign on the trusted surface with per-claim disclosure toggles, caps, document hashes, kill switch); the offline wallet as a tab; **Invest** (ADR-035: execution-only mutual fund orders, folios and monthly SIPs through mf-sim, the riskometer on every scheme, the folio and SIP credentials handed to the wallet); a KYC card on Home read from the customer's own BankAccountVC (route, balance cap, upgrade date). `src/bank.ts` and `src/invest.ts` hold the APIs and deterministic simulations (every screen they feed says `simulated`). Built with `VITE_DIFME_BANK=gateway`, the app asks the customer to sign in (`bank_login`) and then reads accounts, loans, transactions and beneficiaries and makes transfers through Fineract self-service (`src/gateway.ts`), and places MF orders through the `bank-app` route on `bank.difme.local`; delegation (Ask, Mandates) still answers from the simulation there | `npm test`: `bank.test.ts`, `invest.test.ts`, `gateway.test.ts`, `App.test.ts` (ask → review → sign → stop; draft → fund; transfer; invest → folio credential; KYC card; sign-in) |
| `app/` | Vue 3 UI: balance and offline rights, pay offline, sync, the phones that may pay from the account (list, remove, a notice of each new one), device attestation (`src/api.ts` calls the core; outside Tauri a stand-in with the same rules answers), and buttons that open the embedded ShopBot and Buying Partner apps (ADR-020; `scripts/embed-pwas.sh` builds them from `pwa/discountai` into `dist/shopbot`, `dist/investor`) | `npm test` (vitest), `npm run typecheck` |
| `app/src-tauri/` | Tauri 2 shell: the core behind the wallet commands (`wallet_status`, `link_phone`, `pay_offline`, `give_back`, `sync`, `attestation`), the credential commands (`credentials_list`, `credential_offer`, `credential_accept`, `credentials_poll`, `credential_delete`, `holder_identity`), OpenID4VP (`presentation_open`, then `presentation_answer` or `presentation_decline` after the consent screen), the human's confirmations (`surface_confirm`, `mandate_sign`) `bank_sign_in` / `bank_logout` (the customer's sign-in at `DIFME_IDP`, default `https://id.difme.local/realms/difme`, public client `difme-bank-app`: authorization code with PKCE S256 in the system browser and a loopback redirect, RFC 8252; the shell keeps the access token and never returns it to the page) and `bank_call` (an allow-list of bank API paths through `DIFME_GATEWAY`, sent with the customer's token when signed in; the wallet core's issuer and verifier calls go to the issuer's own origin `DIFME_VC_ISSUER`, default `https://vc.difme.local`, under the same allow-list), state in the app's data directory, strict IPC-only CSP. `open_app` opens a role app in its own window; those windows are granted only `exchange_call` (`capabilities/role-apps.json`), which forwards `/v1/exchange/` requests to the gateway in `DIFME_GATEWAY` (https, or http to loopback) | `cargo test -p difme-edge-app` |

| `app/wallet.html`, `app/src/wallet/` | The standalone holder wallet (ADR-039): the bank app's wallet code (core holder key, sealed credential store, OpenID4VCI) with only the credential screens; as its own app (identifier `dev.difme.wallet`) it keeps its own key and store. Offers arrive as an `openid-credential-offer://` deep link (Tauri's deep-link plugin; the shell keeps the launch link for `wallet_launch_link` and sends later ones to the `wallet` window as `credential-offer-link`; any other scheme is dropped), as a photo of a QR code (read by the web view where it can, otherwise by jsQR in the page), or pasted. Its window gets only the credential commands (`capabilities/wallet.json`): no bank calls, payments, mandate signatures or role apps. Outside the app, `wallet.html?offer=<link>` stands in for the deep link | `npm test` (`src/wallet/WalletApp.test.ts`); `cargo test -p difme-edge-app` (only offer links come in) |

Run on desktop: `cd app && npm ci && npx tauri dev` (needs WebKitGTK 4.1 on Linux). The standalone wallet:
`npm run tauri:wallet` (dev) or `npm run build:wallet` (`src-tauri/tauri.wallet.conf.json`: product "DIFME Wallet",
identifier `dev.difme.wallet`, the `wallet` window on `wallet.html`, the `openid-credential-offer` scheme). On Linux the
scheme is registered by the installed bundle (deb/AppImage .desktop entry); `tauri dev` also tries to register it.

## Android

The workflows build and sign test APKs and walk them on an emulator: `bank-apk` (CrestMate, the bank app, and the standalone wallet
with `app: wallet`) and `offermate-apk`. On your own machine:

1. Install Android Studio's SDK and NDK; set `ANDROID_HOME` and `NDK_HOME`.
2. `cd app && npx tauri android init --config src-tauri/tauri.bank.conf.json` (or `tauri.wallet.conf.json`), which generates
   `src-tauri/gen/android` (not committed), then `npm run android:bank` (or `android:wallet`): our activity, icon and manifest.
3. `npx tauri android build --apk --config src-tauri/tauri.bank.conf.json` (or the wallet's).

- An Android app has no environment: the real apps take their addresses (`DIFME_GATEWAY`, `DIFME_IDP`, `DIFME_VC_ISSUER`, ...)
  from the build. The wallet needs `DIFME_GATEWAY` and `DIFME_VC_ISSUER`.
- `openid-credential-offer://` and `openid4vp://` links open the wallet (the scheme list in its config). They are no https
  domains, so no App Link is verified for them.
- Keys: the core uses Android Keystore by itself (`core/src/hardware.rs`); the app's `JNI_OnLoad` gives it the virtual machine.
- The score of an offline payment (`core/src/ml.rs`) comes from a model learned on simulated payments (`ml/edge/train.py`),
  and its name says so. It only informs the bank until there is one from real payments.
- Still to add for the phone: a `HostApduService` that hands each NFC APDU to the core's `hce_apdu` (`core/src/hce.rs`).

OfferMate on iPhone: the workflow `offermate-ios` shows the steps (macOS with Xcode only). To put it on a phone, set your
own team (`APPLE_DEVELOPMENT_TEAM`) and leave out `--no-sign`.
