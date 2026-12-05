# ADR status: what is built and what is still open (audit 2026-12-05)

Every ADR in [decisions.md](decisions.md) was read in full and its open claims were checked against the code with
`git grep` (not against the ADR's own wording). "Open" means not built, or built but never run where the ADR says it
must run. Update this file whenever an ADR item closes. Earlier status answers missed ADR-018's matching-engine items:
this list replaces them.

## No open item stated in the ADR or found in the code
ADR-001, 003–010, 013–015, 019, 021, 029.

## Open, per ADR

| ADR | Open item | Evidence |
|---|---|---|
| 002 | The PDF's multi-region topology: only modelled as overlays (ADR-028), never brought up | no real site |
| 011 | Bulk files at 10M records in ≤ 5 min: the YugabyteDB lookup throughput caveat is not re-measured | ADR text |
| 012 | process-gateway's native-image revisit | ADR text |
| 016 | Hub WASI plug-in host **done 2026-12-05** (`services/hub/wasi-host`: Wasmtime sandbox, Blake3 pin, capability grants, fuel / deadline / memory limits; payment-path plug-ins fail closed). Open: FR-01 shipped as a WASI component | code |
| 017 | Same resilience treatment for the remaining consumers and services | ADR text |
| **018** | **Aeron Cluster**: Raft-replicated, deterministic order book (ADR-032 step 3) | no `io.aeron.cluster` |
| **018** | **CLOB** (continuous limit order book): only the SBBA sealed-bid auction exists | no order-book code; the name appears only in the PWA's simulation data |
| 018 | Rails: card agentic credentials for a **second network** (Mastercard Agent Pay / MDES role): scheme-sim plays the Visa VIC/VTS role only; Mastercard exists in the hsm (CVN 16–21) and card-issuer chip code | no MDES role in scheme-sim |
| 018 | Rails: PA escrow and UPI exist as ports with simulators (`EscrowPort`/`SimEscrow`, `UpiReservePort`), no real-system adapter (UPI Reserve Pay deferred by ADR-030) | exchange-rails |
| 020 | FR-02…FR-09 are declared packs only (no rules, rail adapters, fulfilment verifiers) | `verticals/fr02…fr09` |
| 020 | ShopBot / Buying Partner PWAs embedded in the Tauri edge app | not embedded |
| 020 / 016 | WASI wrapping of vertical packs for third parties | not built |
| 022 | Interim payment-hub deletion and the remaining Mojaloop pieces listed in the ADR | ADR text |
| 023 | **Done 2026-12-05**: the double-count claim was stale (ACS authentications go to typology `difme-3ds-risk`); count-once proven by `rule-d02` against PostgreSQL in the `fraud-rules` workflow and part 3 of `ci/tazama-cluster-check.py` | — |
| 024 | Separate vault instance for the issuer (back-office card screens **done 2026-12-05**: `backoffice/apps/cards`) | ADR text |
| 025 | IRAC classification / provisioning, collections and the co-lending arithmetic **done 2026-12-05** (`saga-orchestrator` `lending`, daily `PortfolioWorkflow` over Fineract). Open: co-lending wired to Fineract (partner ledger, escrow settlement); back-office collections queue screen | code |
| 026 | **Card-present authorisation flow done 2026-12-05** (online ARQC → ARPC in the 0110, issuer scripts in tag 72, CVV/iCVV/dCVV/CVC3, PIN translation acquirer ZPK → issuer ZPK; `card-present` workflow against pyemv; cluster wiring check informational until it passes once). Issuer script results (9F5B: performed → done, failed → re-sent), PIN CHANGE (Visa and M/Chip formats) and PUT DATA (offline limits) scripts **done 2026-12-05**, equal to pyemv. Security-module side **done 2026-12-05** (`CardSideTest`): card GENERATE AC / ARPC / script MAC / PIN CHANGE, SDA (SSAD in perso) / DDA / CDA signing and terminal-side verification, RSA-OAEP key exchange between modules, terminal AES DUKPT key loading, PIN and P2PE, acquirer P2PE decryption. In progress: the POS/card simulator service (`services/pos-sim`), DSRP and the genuine-cryptogram end-to-end on the cluster. LMK rotation drill through KBS/OpenBao on the cluster; app off `appPinBlock`. Blocked (no public spec/vectors): Mastercard AAV/SPA2, Amex AEVV, AES chip cryptograms. **Done (ADR text was stale):** AES DUKPT (X9.24-3 vectors), weak-PIN refusal, PIN generation, ATC replay at clearing, field 55 at clearing | code checked 2026-12-05 |
| 027 | Scheme-issued ACS signing certificate from OpenBao; FIDO/SPC with a real third-party 3DS Server; device data in Tazama's model; multi-select / information-only templates unused | ADR text |
| 028 | Scenarios A–D never brought up on a real site (BGP, ClusterMesh, WireGuard untested) | ADR text |
| 030 | Step 3 rest: richer issuer fields, commerce events; step 4: MPP Client Enabler and the UCP payment handler at the agent PSP; RBI e-mandate / AFA rules to confirm before real Indian cards; step 7 (stored balance + virtual card) deferred by the owner | plan table |
| 031 | Gap (b): network and issuer still share one security module (needs a ZMK-wrapped key exchange); gap (c): one namespace per entity, with NetworkPolicies | ADR text |
| 032 / 033 | Step 3 Aeron Cluster with snapshot + replay; L2 read views from the engine's output; Archive → YugabyteDB projector (ADR-033); FIX message log (needs Aeron Archive); FIX TLS; FIX credential hashes are in memory only | ADR text, code |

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
