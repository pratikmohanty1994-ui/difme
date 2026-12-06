# ADR status: what is built and what is still open (audit 2026-12-05)

An ADR counts as done only when every open item in it is closed; partly built items stay in this table.

Every ADR in [decisions.md](decisions.md) was read in full and its open claims were checked against the code with
`git grep` (not against the ADR's own wording). "Open" means not built, or built but never run where the ADR says it
must run. Update this file whenever an ADR item closes. Earlier status answers missed ADR-018's matching-engine items:
this list replaces them.

## No open item stated in the ADR or found in the code
ADR-001, 003–010, 013–015, 019, 021, 023 (closed 2026-12-05: count-once proven by `rule-d02` in the `fraud-rules` workflow), 029.

## Open, per ADR

| ADR | Open item | Evidence |
|---|---|---|
| 002 | The PDF's multi-region topology: only modelled as overlays (ADR-028), never brought up | no real site |
| 011 | Bulk files at 10M records in ≤ 5 min: the YugabyteDB lookup throughput caveat is not re-measured | ADR text |
| 012 | process-gateway's native-image revisit | ADR text |
| 016 | Done 2026-12-05: hub WASI plug-in host (`services/hub/wasi-host`: Wasmtime sandbox, Blake3 pin, capability grants, fuel / deadline / memory limits; payment-path plug-ins fail closed) and FR-01 shipped as a WASI component (`services/hub/plugins/fr01-buy`, pinned `fr01_buy.wasm`) | `wasi-host/tests/plugin.rs`, `wasi-host/tests/fr01.rs` |
| 017 | Same resilience treatment for the remaining consumers and services | ADR text |
| **018** | **Aeron Cluster**: built 2026-12-05 as ADR-032 step 3 (`ClusteredMatching`, `exchange-engine` StatefulSet, snapshot retention); open only until its cluster run passes | `ClusterFailoverTest`, `LogRetentionTest` |
| **018** | **CLOB** (continuous limit order book): only the SBBA sealed-bid auction exists | no order-book code; the name appears only in the PWA's simulation data |
| 018 | Rails: card agentic credentials for a **second network** (Mastercard Agent Pay / MDES role): scheme-sim plays the Visa VIC/VTS role only; Mastercard exists in the hsm (CVN 16–21) and card-issuer chip code | no MDES role in scheme-sim |
| 018 | Escrow leg as a pre-authorisation on the buyer's card (amendments 2026-12-05/06): pre-auth at execution, the buyer's card presented as soon as the merchant presents the partner's (a sale: at execution; else `POST /auctions/{id}/presentment`), B in escrow until the dispute window (7 days from delivery) closes, then the partner is paid; zero-amount extensions (Mastercard) until a later presentment. Open: the Visa release-and-re-authorise for a hold lapsing before presentment; a cluster run end to end (PH-EE `DifmeCardHold` → Hyperswitch patch 0004 → acquirer → scheme → issuer) | `TestPreAuthExtendCompleteLapse` (issuer, scheme), `TestAcquirerPreAuthorisationCaptureVoidExtend`, `CardTasksTest.holdsExtendsCapturesAndVoids`, `ExchangeResourceTest.buyersCardHoldIsExtendedCapturedEarlyOnDeclineAndPaidOutAfterTheWindow`, `awardIsExecutedOverTheRailsWithFailoverToTheBackup` |
| 018 | Rails: PA escrow and UPI exist as ports with simulators (`EscrowPort`/`SimEscrow`, `UpiReservePort`), no real-system adapter (UPI Reserve Pay deferred by ADR-030) | exchange-rails |
| 020 | Partly built 2026-12-05: FR-02…FR-09 live on a request-for-quotes exchange (`exchange-svc` `fulfil/ServiceExchange`, `/v1/exchange/services`): per-pack eligibility rules (`rules/request_eligibility.dmn`) and request schemas, quotes ranked by the kernel score, collateral, escrow hold, failover with slashing, a fulfilment verifier per pack over Ed25519-signed party attestations (`Verifiers`), payment / refund / reputation; provider rails are simulators (`SimProviders`, ADR-018). requests, provider scores and their escrow holds are kept in `StateStore` and restored at start. Open: not yet run on the cluster | `ServiceExchangeTest`, `ServiceExchangeResourceTest` |
| 020 | ShopBot / Buying Partner PWAs embedded in the Tauri edge app | Done 2026-12-05: `edge/app/scripts/embed-pwas.sh` builds both into the app (no service worker); the wallet opens each in its own window, granted only `exchange_call`, which forwards exchange API calls to `DIFME_GATEWAY`; the pages keep the IPC-only CSP. Checked: both bundles render under that CSP and reach the exchange only over IPC | `difme-edge-app` tests, `App.test.ts` |
| 020 / 016 | WASI wrapping of vertical packs for third parties | Built 2026-12-05 for FR-01 (`services/hub/plugins/fr01-buy`): ranking, collateral, slashing, reputation and the conservation split with the pack's parameters; 162 vectors written by the Java kernel (`PluginVectorsTest`) replayed through the pinned component under the hub's WASI host. Further packs wrap the same way when a third party needs one | `PluginVectorsTest`, `wasi-host/tests/fr01.rs` |
| 022 | Interim payment-hub deletion and the remaining Mojaloop pieces listed in the ADR | ADR text |
| 024 | Built 2026-12-05, cluster run pending: back-office card screens (`backoffice/apps/cards`); the issuer's own card vault, a separate security module `hsm-issuervault` (keys `card-index`, `card-vault`, only card-issuer may call it) with card-issuer's own database, instead of a second Tartarus instance (whose master key would sit in OpenBao, outside the TEE) | code |
| 025 | Partly built 2026-12-05: IRAC classification / provisioning, collections and the co-lending arithmetic (`saga-orchestrator` `lending`, daily `PortfolioWorkflow` over Fineract). Collections queue screen built 2026-12-05 (saga-orchestrator `/v1/lending/collections`, route `back-office-lending`, settlements app tab). Co-lending partner ledger in Fineract built 2026-12-05 (partner fund per loan, partner-share journals and reversals, GLs by code; `CoLendingRun`). Open: escrow settlement of the partner payable through the rails; the Fineract additions in `mifos-reuse.md` (charge-off, restructuring, penal charge, reports, loan events) | code |
| 026 | Partly built. Built 2026-12-05: card-present authorisation (ARQC → ARPC, scripts, CVV/iCVV/dCVV/CVC3, PIN translation), script results, PIN CHANGE / PUT DATA; module card side (`CardSideTest`); **`services/pos-sim`** (POS terminal + chip cards in their own module `hsm-possim`: SDA + CDA with the terminal recovering keys from the scheme EMV CA, genuine ARQC, DUKPT PIN, P2PE track 2, ARPC and script verification, **DSRP** remote payments); iso-adapter decrypts P2PE and translates DUKPT PINs in the acquirer's own module (`hsm-acquirer`, zone PIN key imported RSA-wrapped from the network's); scheme EMV CA (`emv-ca`) certifies the issuer key so card-issuer makes bureau files on the cluster. Code complete; already done (audit 2026-12-05): the app off `appPinBlock` (`/pin/generate` returns no PIN data, the PIN reaches the app once as a JWE, `ci/card-issuer-live.sh`). Open, cluster only: the genuine flow (`ci/card-present-check.py --pos-sim`) and the LMK rotation drill (`ci/hsm-rotation-drill.sh`, last step of the cluster verify). Dropped by the owner's rule (no open-source implementation or reference vectors; checked pyemv 1.5, OpenEMV, hsm-sim 2026-12-05): AES chip cryptograms, Mastercard AAV/SPA2, Amex AEVV | code checked 2026-12-05 |
| 027 | Code complete 2026-12-05: scheme-issued ACS signing certificate (scheme CA, `ACS_SCHEME_CA_URL`), 3DS Server for merchant-initiated FIDO/SPC (real Chromium), device data in Tazama (rule D03), multi-select and information templates used by the high-value policy. Open: the cluster run of `ci/threeds-check.py` step 5 (app-channel chain against the scheme root, high-value information screen) | `highvalue_test.go`, `ca_test.go`, `ci/threeds-check.py` |
| 028 | Scenarios A–D never brought up on a real site (BGP, ClusterMesh, WireGuard untested) | ADR text |
| 030 | All open items built 2026-12-05 (issuer fields, commerce events, agent registration, MPP Client/Server Enablers, UCP handler `dev.difme.agentpay` with order events, RBI e-mandate/AFA rules); waiting on a cluster run of `ci/agent-psp-check.py`. Step 7 (stored balance + virtual card) deferred by the owner; UPI Reserve Pay deferred | plan table |
| 031 | Built 2026-12-05: dynamic key exchange of zone PIN keys under a ZMK on the acquirer ↔ network ISO 8583 link (0800/161, field 53 generation). Network/issuer split built 2026-12-05: the network has its own module (`hsm-network`), CVK and issuer ZPK cross under `zmk-iss`, issuer cert signed over the public key only. DIFME's Mojaloop connector moved to its own module (`hsm-difmefsp`), closing gap (b) in code (cluster run pending); gap (c) built 2026-12-05: seven entity namespaces (card-network, acquirer, merchant, agent-psp, partner-agent, payee-bank, mojaloop) with own waypoints and Cilium caller fences; fence on `rails` built 2026-12-05; Hyperswitch moved to `acquirer` 2026-12-05; open: cluster run | ADR text |
| 032 / 033 | Step 3 built 2026-12-05 (code + tests, not yet on the cluster): the engine as an Aeron Cluster service with snapshot + replay and leader failover (`ClusteredMatching`, `ClusterFailoverTest`), exchange-svc as its client (`transport=cluster`, `ClusterTransportTest`), `exchange-engine` StatefulSet. FIX message log built (Aeron Archive in exchange-svc, on a claim; `FixGatewayTest` reads it back). Archive retention built 2026-12-05 (engine log: `LogRetention` after each snapshot; FIX log: time-based caps on Artio's prune, 30 days). L2 resume built 2026-12-05 (close sequence numbers, retained closes in the snapshot, `CatchUp` after a gap or a new leader). Open: first cluster run with the engine and the message log; L2 views for mandates and settings from the log; Archive → YugabyteDB projector built 2026-12-05 (engine inputs, close timers, closes and rankings; cluster run pending), awards and fills journaled 2026-12-05 (`TradeJournal` → `exchange_trade`, `TradeJournalTest`); journal retention and day-partitioned report tables built 2026-12-05 (`ReportDaysTest` on PostgreSQL 16); the StateStore retirement still open; exchange-svc /dev/shm SIGBUS from the 2026-12-05 run fixed (1 MiB cluster terms, fixed driver dir); FIX TLS built (edge Gateway listener `fix` + TCPRoute, `fix-check.py --tls-ca`), first cluster run pending; edge key in the TEE. Edge proxy pods enrolled in the ambient mesh 2026-12-05 (pod label + permissive PeerAuthentication; cluster run pending). Done 2026-12-05: FIX credential hashes persisted (state-store kind `fix-credential`, `FixCredentialsTest`) | ADR text, code |

Done 2026-12-05: ADR-018 SBE codecs on the matching path; ADR-020 back-office Exchange screens (REST lookups plus a live
WebSocket blotter, `OpsStream`) — audit was already in the compliance remote (`AuditExplorer`).

## Bids and REST (owner question 2026-12-05; closed the same day)

Nothing inside the auction window is REST any more:
- **In the window:** OME's resting bids (in process, onto the engine's Aeron stream) and FIX quotes (Artio → admission →
  Aeron). `POST /v1/exchange/auctions/{id}/bids` is **removed** (code and OpenAPI); its tests call the shared
  `BidAdmission` directly.
- **Outside the window** (HTTP is fine: before the window opens or after it closes): opening an intent, execute, the
  partner agent's purchase, settlement, mandates and settings.

**Latency gate.** Timing admission found it at p50 1.0 ms / p99 1.9 ms per bid, 10–20× over NFR-02: Fluxnova's FEEL
interpreter evaluated the eligibility table on every bid. The pack tables now run compiled to Java (`CompiledTable`; the
DMN files stay the source and Fluxnova the authoring tool; anything outside the simple subset, or a null input, falls
back to the engine, and `CompiledTableTest` checks 15,000 random inputs give the engine's exact rows). After: p50
1.7 µs, p99 27 µs, p99.9 105 µs over 8,000 bids (`BidLatencyGateTest`, gate p99 < 100 µs). The service exports the
same timer (`difme_exchange_bid_admission_seconds`); `ci/fix-check.py` prints it on the cluster.

Partners' own custom rules (FEEL field expressions, FIRST hit policy) run compiled too: `FeelExpr` covers literals,
attributes, `+ - * /`, comparisons, `and`/`or` and parentheses with FEEL's decimal arithmetic (DECIMAL128); anything
else, a null or a zero divisor goes to the engine. `CustomRulesCompiledTest` checks 18,000 random orders on 120 random
tables against the engine (and that most are decided compiled). The gate's mandate now carries custom rules with a
FLAG, so every measured bid runs them and appends the flag to the evidence: best-of-three p99 41–48 µs, p50 ~5 µs.
