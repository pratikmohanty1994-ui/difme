# Next session: start here (updated 2026-12-25)

## First: the shopper's budget must carry every agreed parameter (owner, 2026-12-25)

ADR-030, "The mandate (one model, every vocabulary)", is the agreed list. OfferMate's budget has: most per order, per month, least saving, end
date, card, address. Missing: **merchants** (allowed, preferred), **categories**, **goods and their conditions** (kind of product, quantity, ratings),
**least per order**, **recurrence** (so many purchases a day, week or month), and the **purchase type** in words.

Each one, end to end, or it isn't shown: `intent.ts` reads it with the words it came from; the confirmation page and form show it; it is in the signed
`policy_constraints` (`difme.mandate.open.v1`); `offermate-svc` picks only offers inside it; `vc-mandate-svc` `check` refuses a purchase
outside it; the card mandate at agent-psp carries it and the consent page shows it. Today `check` compares caps, date, address and counterparty only
(the exchange or own card, not the shop). Then the demo, ADR-042, the website's FAQ ("can't be limited to certain shops") and the film.

**The owner, 2026-12-25: show every mandate parameter that Visa and Mastercard allow.** The app shows each in plain words, with a "card network
details" view that gives the network's own field name and value. Read both public references again before building.

| Shown as | Visa (VIC mandate, `internal/vic/vic.go`) | Mastercard (Verifiable Intent, public draft 0.1) |
|---|---|---|
| Stores: allowed, preferred | `preferredMerchantName` | `checkout.allowed_merchants`, `payment.allowed_payees` |
| Category | `merchantCategory`, `merchantCategoryCode` | not in ADR-030's list; check |
| What to buy | `description` | `checkout.line_items` |
| How many | `quantity` | `checkout.line_items` |
| Most (and least) per order, currency | `declineThreshold` {`amount`, `currencyCode`} | `payment.amount_range` |
| Total budget | none; ours | `payment.budget` |
| Valid until, buy on | `effectiveUntilTime` | expiry, `payment.execution_date` |
| How often | `recurringFrequency` | `payment.agent_recurrence` |
| You are present, or not | `purchaseType` | open or closed mandate |
| Which agent | registered agent, its key | `cnf` |
| Which mandate | `mandateId` | the mandate's digest |

A limit only one network has is still enforced by our mandate service on every card, and the app says who checks it. Mastercard's own fields for
agentic tokens aren't public, so nothing may claim to be them.

## Then: the OfferMate film, second cut (owner said yes, 2026-12-25)

Add screens to the demo app (`edge/app/src/offermate`, `fake.ts`), then record again with `docs/film/` (voice, stage, recorder, mix).
Paths in those scripts are the old scratch folder's; the voice model (Kokoro, Apache-2.0) must be downloaded again. Four new parts, 60 to 75 s:

1. **Finding coupons:** the store's codes are collected, those that don't fit are dropped, the best mix with a bank offer is kept.
2. **A store with no agent connection:** the agent's own browser fills in the checkout, inside the budget. No demo screen yet.
3. **The store or bank asks for the person** (sign-in, one-time code): the agent stops before paying and never reads the code. The
   shopper is notified and finishes it, or a buying partner does on their own phone (`PurchaseCard.vue` exists, not filmed).
4. **How the store knows it was us:** tracked visit, pending, confirmed after the return period, cashback.

Simulated parts stay labelled on screen. Don't commit the film or the app builds.

Then, in order:
- Cluster check `core,security,streaming,fraud,process,rails`: not started; needs a finished `images` run on `main`. Don't push to `main` while it runs.
- ADR-016: open the push server (publisher rules, a read-only edge route for `/difme-<32 hex>/json`, `PUSH_URL` for `cmd-svc`); then ADR-024.
- Small: while watching a price, the card shows the partner's price instead of the lower own-card one (`RunThread.vue`).

## Where things stand (2026-12-13)
- **OfferMate (ADR-042) is built and green in CI** (272f7bdf onward): front end, `offermate-svc`, partner side, edge
  auth, deploy profile `offermate`, web image, test-signed arm64 APK (`offermate-apk` artifact). Not yet run on a
  cluster: dispatch `cluster-verify` with profiles `core,security,vc,rails,offermate` (one cluster at a time);
  `ci/offermate-check.py` gates it. For an APK that reaches a dev cluster, dispatch `offermate-apk` with that
  cluster's CA (`kubectl -n ingress-system get secret difme-ca -o jsonpath='{.data.ca\.crt}'`).
- **Architecture on one page:** [`architecture/context-diagram.md`](architecture/context-diagram.md).
- **ADR-040 C4 done:** Tazama `rule-d05` (code and tests; deployment waits for the C3 rail).

## Remaining, in order (each its own commit; read the spec before building; mark anything unpublished `simulated`)
1. Cluster run of the `offermate` profile; fix what it finds; then close task N2–N5 in `adr-status.md`.
2. **B7** (owner 2026-12-13: each customer's own bank-app device key signs their TaskSpecs). Done: B7a 628a74dc
   (exchange: `POST /v1/tasks/principals` for delegating buyers, `kid` = RFC 7638 thumbprint selects
   `<buyer>#<kid>`, `GET /v1/tasks/{id}/principal` for ownership). D's `ConfidentialEvalProvider` is in e5cbadff.
   B7b 40c9b689 (rails-worker `Delegation` + `/bank/v1/delegation/*`, off unless
   `difme.railsworker.delegation.enabled`): opening needs the device kid and the customer's own open mandate
   (`holder_jkt` == kid, 3431dc57); every call checks ownership through the exchange's task principal; option A
   (owner 2026-12-13): the fee ceiling is held on the customer's savings account (Fineract holdAmount, datatable
   `difme_task_hold`) before funding, and a 60 s sweep settles ended tasks (COMPLETED: fee to the "DIFME task escrow"
   account; REJECTED: slashed bond credited; EXPIRED: release only). Next, in order:
   Deployment b9a8ae14: datatable `difme_task_hold` and the hold/release grants; delegation on in rails-worker and its
   callers' policy; spec-compiler admits rails-worker; `TASKS_DELEGATING_BUYERS` in the ome overlay; exchange-svc's
   Service on core-platform's waypoint (XFCC) with its API port admitted only from the waypoint and observability.
   B7c 1cdf3841: core `sign_task_spec` (the audited JCS bytes, kid = holder-key thumbprint), shell `task_sign`,
   `delegation.ts` + `TaskDelegation.vue` (draft, audit, sign, award, fund, receipts, refund). Left before an end-to-end
   run: (1) the customer's open mandate for the task route must be real: the bank app's mandates are still simulated
   (A6), and vc-mandate-svc needs an agent key distinct from the human's in `principals.agent`/`cnf`, for which the
   facade has none yet (a facade key made in the emulated TEE, as offermate-svc's agent key); (2) the escrow account
   starts empty, so a slashed-bond credit waits (row PAYING, retried) until fees have reached it.
   - B7d built 2026-12-24: `ci/ome-check.py` (offer → bid → award → fund → submit → receipt with EAT → settle or slash,
     and 20 jobs each settled within 400 ms); passed locally. Left: the run `core,security,rails,ome`.
   Earlier text: bank app Ask wired to the front door (`spec-compiler`, now deployed in core-platform: admit the bank app's
   caller in `spec-compiler-callers`), task status, bids, receipts; `ome` profile run with `ci/ome-check.py`.
   The front door asks the exchange for its verifier's kernels since 2026-12-24 (`GET /v1/tasks/kernels`).
3. **ADR-040:** C1–C6 built (2026-12-24). Left: the cluster run of `openfinance`, the conformance suite against the
   gateway. Institutions have their edge route since 2026-12-24 (`aa-enclave.difme.local`).
   **ADR-036 intake** built (2026-12-24): MCP and A2A at `market.difme.local`; its cluster check is in `openfinance`.
4. **D:** `ConfidentialEvalProvider` SPI done (e5cbadff, verifier CI green); the 400 ms task settle is measured in `ci/ome-check.py`.
5. **A2–A7** cluster run of the vc profile with the bank app flows.
6. ADR-011, 017, 020 and 022 are closed (2026-12-24, `docs/architecture/adr-status.md`). ADR-018: the escrow
   pre-authorisation on the cluster (the rails run).
7. Fix tasks, fixed; cluster run 49067430676 (`core,security,fraud,process,rails`) failed at deploy, not in the
   checks: Keycloak "Database operation failed", Temporal crash loops and probe timeouts across core-platform (the
   runner overloaded by five profiles). Rerun split: `core,security,fraud,rails` then `core,security,process,rails`.
   lending reports and penal charge currency (1cedad13); 3-D Secure frictionless and live buy fail closed without the
   fraud profile, so the checks now say so (71004fb6); the pos-sim card gets its own funded savings account (96 came
   from a missing account 1); the engine snapshot check waits for every member's start line. Read that run's report,
   fix what is left, then run `core,security,vc,rails,offermate` for item 1.

Standing rules: no raw Aadhaar number anywhere; no AI-triggered eSign; every private key in the emulated TEE; OSI
licences only; agents never approve a payment, release an address or sign.

---

## Before 2026-12-13

**Current work: the delegation platform (VC/mandates, front door, TaskSpec market, independent verifier, bank app).
Read [`docs/plan/delegation-platform.md`](plan/delegation-platform.md) first: it has the owner's decisions, the
standing rules, what is done, the next step, and every step to the end with how to check it.** The sections below are
the earlier (2026-11) handoff and still hold for the payments/cards/rails work.

---

## Earlier handoff (updated 2026-11-22, night)

Read this, then `docs/status.md`.

## 0. Latest (2026-11-22, night) — read first
- **Late night additions (all pushed):**
  - ACS challenge store sealed at rest: Postgres keeps only `{"sealed": …}` (AES-GCM under the hsm's card-vault key, aad = acsTransID). No card number is in clear (test `TestPostgresSealedDocumentHasNoCardNumber`).
  - Hyperswitch network tokenization wired to scheme-sim `/nts`:
    - scheme-sim publishes the nts-jwe public key (from the hsm) on `GET /nts/public-key`;
    - Hyperswitch's init container `nts-public-key` writes the URLs and that key;
    - its own JWE key and the shared API key are generated by dev-secrets and seeded into OpenBao;
    - the router turns network tokens on only when both halves are present.
    - Not checked yet: a live tokenise → fetch (TAVV) call through Hyperswitch on the cluster. Eligibility and alt-id are v2-only or unused: their URLs point at /nts paths that return 404.
  - Semgrep literal-secret rule narrowed: OAuth form fields such as `"&client_secret=" + value` no longer fail core-services.
  - Earlier tonight:
    - AES DUKPT (X9.24-3) to ZPK;
    - DS simulator (`cmd/ds`) and the durable ACS store;
    - ntadapter;
    - PIN generation and the weak-PIN list;
    - F2 (the openbao-config Job);
    - fail-fast `up.sh`/`verify-profile.sh` (rejected Applications).
- **Also built tonight:** credit gate complete (interest, delinquency bucket D1, chargeback); card-issuer statements and
  grace; loan origination end to end (BPMN/DMN/forms, Temporal workflows, Fineract booking, Keycloak/Fineract users);
  3DS risk without double counting (ACS → Tazama pain.001 → typology difme-3ds-risk, D01 scores pain.001);
  Keycloak's Argo CD app label fixed (it never deployed before). `ci/tazama-e2e.sh` now also checks the pain.001
  path (run locally with DOCKER_BUILD_ARGS proxy + TAZAMA_DOCKERFILE adding the proxy CA, see the scratchpad copy).
- **Keys only in the (emulated) TEE, enforced:** services/hsm starts only through attested key release (own KBS
  client; Trustee app `tee-key-release` in `security`; OpenBao mount `kbs`, roles `trustee-kbs` read-only and
  `hsm-bootstrap` create-only); no keys in Secrets (`ci/no-key-material.sh` in verify); ACS holds no keys (signing
  and HMAC in the hsm). Verified against real Trustee: `ci/hsm-key-release-test.sh` (needs TRUSTEE_DIR checkout).
- **card-issuer built** (`services/card-issuer`, Go): debit on Fineract savings holds, credit line with issuer-enforced
  open-to-buy, CVV2/dCVV2/PIN (ISO-4 from the app) via the hsm, issuer authorisation/clearing/reversal, ACS card
  lookup, Postgres store with the **card vault** (PAN only as HMAC index + AES-GCM ciphertext, keys in the hsm).
  The switch (scheme-sim) delegates issuer decisions to it (CVV2 field 48, PIN field 52, 0200 cleared, 0400 reversed).
  Live: `ci/card-issuer-live.sh` (Fineract docker + hsm + scheme-sim + ISO adapter + ACS) PASS.
- **Cluster:** apps `card-security` (hsm attested, ACS, card-issuer) and `tee-key-release`; images difme-hsm,
  difme-card-issuer, difme-scheme-sim (with acs). Not yet run on a cluster: next cluster-verify with
  core,streaming,security,rails,fraud. Watch: Trustee pod start (init keys, OpenBao login), hsm first-start bootstrap,
  Keycloak client card-issuer → Fineract user card-issuer (same mechanism as fineract-service-users, still failing in
  run 2: see §3).
 Owner rules still apply: commits as `pratikmohanty1994
<pratikmohanty1994@users.noreply.github.com>`, no assistant trailers (process.md rule 15); free and open source only
(OSI; no BSL/SSPL/ELv2); `[skip ci]` unless a run is wanted; one cluster-verify at a time; push to `main` and mirror to
the session branch; nothing runs on the owner's PC.

## 0b. Master pending list (updated 2026-11-23 00:55 UTC; parallelism cut to ≤2 agents, owner flagged token use): owner = who is on it
| # | Item | State / owner |
|---|---|---|
| 1 | **Cluster-verify run 10 (45173832405, 2026-11-23): core, streaming, security, rails, fraud all CONVERGED.** Keycloak, Trustee (attested key release), hsm, card-issuer, ACS, Mailpit, Fineract (service users job done), Hyperswitch, PH-EE ams/channel + waypoint, all 8 Tazama pods incl. D02. Fixes on the way (runs 5–9): Keycloak JAVA_OPTS (G1 vs SerialGC), Keycloak pod in the ambient mesh (STRICT mTLS database-tier), curl init uid 100, memory requests from measured use (PH-EE 256Mi, yb-tserver 384Mi, RisingWave 128Mi), verify-profile prints Argo CD conditions. Known: PH-EE flow job needs the **process** profile (Fluxnova); one exchange-svc revision pending on memory (old revision serving); live-buy smoke missed the 50 ms auction window once on an overloaded node; Hyperswitch "network tokenization on" not checked (healthy pods' logs are not captured) | done |
| 2 | PH-EE: B5 images (9df00081), D1/C2/C3 manifests (d8c7d767), D2 modernised on **Spring Boot 4.1.1 / Spring 7.0.9 / Camel 4.22.2**, Java 25 runtime (544266dd; Boot 3.5 failed the Trivy gate). Trivy 0 HIGH/CRITICAL; unit tests and Fluxnova job pickup verified locally. Secrets added (fd5f322d). Images not built yet; not run on a cluster | **Done**, cluster check pending |
| 3 | D3 retire the interim hub. **Step 1 done** (20c9444e): channel patch 0002 starts DifmeOnUsTransfer when the payee is in the same FSP. Remaining, in order: (a) **account provisioning: done** (c5e3ebc7: the hub's Fineract client registers ACCOUNT_ID = external id on every account it resolves, live-tested). Was: ams resolves parties through Fineract interop (`/interoperation/parties/{type}/{id}` → savings external id), so every exchange account (escrow, partners, merchants: payment-hub creates them on first use by external id, cbs/Fineract.java) needs an ACCOUNT_ID identifier = its external id. Either the PH-EE PartyRegistration flow (not converted yet; ams worker for it) or a small provisioning step; (b) **exchange PhEePaymentHub: built** (unit-tested against a fake channel + Fluxnova; off until DIFME_EXCHANGE_PHEE_CHANNEL_URL is set): transfers = on-us transfers via /channel/transfer (X-CorrelationID = move id, Keycloak client-credentials token); deposits = transfer from `card-settlement`; status from Fluxnova history by clientCorrelationId (end event done/failed/operator); a retry looks the move up first (no second start); cards stay on the hub. **Switched on in config** (6a54c696: exchange-rails ConfigMap URLs + Secret exchange-phee). **Next: images core group (exchange-svc with PhEePaymentHub was committed with [skip ci]), then a cluster run with process+rails; the rails report shows "exchange escrow:" lines (PH-EE on / booking failures)**; (c) **card checkout on PH-EE: built** (owner 2026-11-24: "PH-EE flow with a hyperswitch worker"): flows processes/ph-ee/DifmeCardCheckout + DifmeCardRefund (one external task each, topics hyperswitch-charge/-refund), answered by services/core/rails-worker (Fluxnova external-task worker → Hyperswitch; cards on file in Secret rails-worker-cards, the flows carry only the card reference); PhEePaymentHub starts the flow (business key = payment id, so a retry never charges twice), then credits `merchant-<m>` with an on-us transfer from card-settlement (refused → card refunded); refunds debit the merchant first, then refund the card (refused → debit undone). On via DIFME_EXCHANGE_PHEE_CARD_FLOWS=true; unit-tested (PhEePaymentHubTest 9, CardTasksTest 2). **Next: images core group (exchange-svc + rails-worker), cluster run process+rails+fraud: live buy through the flow, "card checkout:" report lines; then delete payment-hub**. Fraud check before capture moved into the flow (2026-11-24): authorise → tazama-check → capture / hold for review / cancel (59), same verdict rules and fail-closed default as the hub (CardTasksTest 4, PhEePaymentHubTest 10); (d) **Mojaloop switch: manifests + images written** (2026-11-24): Argo app `mojaloop-switch` (rails): Testing Toolkit hub with routing generated from participants.json (ConfigMap over a scratch spec_files), the other bank payeefsp (SDK scheme adapter on Valkey db 3, Kafka/JWS off; simulator with party 919900000001); images difme-mojaloop-{testing-toolkit,sdk-scheme-adapter,simulator} from vendor/mojaloop (deploy/images/mojaloop, images.yml group `mojaloop`); PH-EE mojaloop connector back to 1 replica. Images built and booted locally (read-only root, cluster settings): a party lookup went difme → switch → payeefsp SDK → simulator → PUT /parties back through the switch to difme. **Next: build the mojaloop image group on Actions, then the cluster run shows it converged**; (e) re-run the 2026-11-21 money tests: **cross-bank check written** (ci/mojaloop-cluster-check.py, rails report, informational): xbank-check (funded via the hub) pays MSISDN 919900000001 at payeefsp through PH-EE PayerFundTransfer + the switch; checks the success end event and the Fineract debit; D4 gaps: ~~fulfilment check at commit~~ **done** (patch ph-ee-mojaloop/0004, FulfilmentCheckTest 3; compiled by the next ph-ee images build), GET /transfers after commit | next |
| 4 | ACS FIDO/WebAuthn + SPC (3DS 2.3.1) | **Done** (8ad871cf) |
| 5 | ACS: passcodes by email / email-to-SMS (Mailpit) **done** (3044d704); 3DS Method + browser data in risk **done** (5f24fe38). Open: scheme-issued signing cert from OpenBao on the cluster, real app push, device data into Tazama | main session |
| 6 | Crypto/CMS remainders **done**; follow-ups **done** (8896e03c): field 55 at clearing, ATC replay, PIN only via reveal (live PASS). Open: rotation round trip with live Trustee | done |
| 7 | Blocked (no public spec/reference): Mastercard AAV/SPA2, Amex AEVV, AES chip cryptograms, Interac | blocked |
| 8 | Edge app §5.1 (Tauri 2, Rust core, automerge, Wasmtime, simulated TEE, HCE/WorkManager stubs) | Rust core **done** (08e80adc); Tauri/Vue app unfinished, local `edge/app/` only; agent **paused** (token use) |
| 9 | §5.2 hub remainder: session manager, telemetry/dashboard relays, tonic gRPC bridge | **Done** (30f11af7, with the scenario D QUIC relay) |
| 10 | §13 deployment scenarios A–D **built** (dceab319, ADR-028): generated overlays, Fleet root per region, OpenTofu roots B/C + module test, guide docs/deployment-scenarios.md. Not brought up on a real site | done (CI-validated) |
| 11 | Hyperswitch: B4 admin API check; live network-token tokenise → fetch (TAVV) on the cluster | cluster run after 1 |
| 12 | Fraud: D02 deployed and running on the cluster (run 10). Local Tazama e2e cannot build here (npm crash behind this proxy); CI builds the images | done on cluster |
| 13 | **All 14 profiles converged** (run 13, 45259101257, 2026-11-23), after: dev memory halving on CI (fc3d6a70), pod-level ambient for non-mesh namespaces that use database-tier/cache-tier (lakehouse, governance, harbor; Keycloak earlier), Superset metadata on postgres-docdb (YugabyteDB migration SerializationFailure), Polaris bootstrap job in the mesh. PH-EE flows deploy with process in; hsm keys by attestation; exchange state survives a restart. Fixed after the run (bdc0338a): hub-mode partner card default (live buy always declined 14), summary step never fails the run, NT check via exec. Open: dbt lineage smoke crash-looped; ml FAIL path; scale-to-zero decision; next all-profiles run should be green | next: one confirming run |
| 14 | Docs: status.md / component-reuse.md / README matrix status column (F1) | main session, ongoing |
| 15 | Owner: A5 archive old repo, A6 revoke token, C4 interopUser, E1–E3, Codespaces idle timeout, arm64 VM, Hyperswitch key path, jPOS switch migration (later) | owner |

## 1. The carried-over list (A–F): what is done

| # | Item | State |
|---|---|---|
| A1 | Image names → `ghcr.io/pratikmohanty1994-ui/…` | **Done** |
| A2 | Argo CD repoURLs → this repo | **Done** (also Fleet, Tekton, bootstrap, Kyverno signing identity) |
| A3 | Actions enabled, `images.yml` / `verify.yml` green | **Done**: every image group green 2026-11-22 |
| A4 | Actions secrets / ghcr permissions | **Done**: none needed (GITHUB_TOKEN + keyless cosign); packages publish |
| A5 | Archive `pratikmohanty1994/difme` | **Owner** |
| A6 | Revoke the token pasted in chat | **Owner** (do this first) |
| B1 | Build every changed image (payment hub, Hyperswitch) | **Done**: all built and signed, both platforms |
| B2 | Cluster sync breaks the old hub / missing Hyperswitch image | **Resolved**: cluster run 2 (45020164756) rails **converged** |
| B3 | Hyperswitch OOM in 16 GB | **Resolved**: `-j 1`, router opt-level 0, LLD on arm64 (no bigger runner needed) |
| B4 | Router on OpenBao secrets, `/health`, admin API call | **Partly**: router up on OpenBao secrets (555 migrations), readiness `/health`; admin API call not yet checked |
| B5 | Image workflows for PH-EE connectors and Mojaloop | **Pending** |
| C1 | Cluster checks | OpenBao login/injector/seed for Hyperswitch **done**; Fineract `fineract-service-users` **failing** (CrashLoop, see §3); VMPodScrape / Hyperswitch telemetry **not verified** |
| C2 | Istio RequestAuthentication + AuthorizationPolicy for PH-EE channel | **Pending** (with the PH-EE manifests) |
| C3 | PH-EE pods' metrics label/annotation | **Pending** (with the PH-EE manifests) |
| C4 | Fineract demo user `interopUser` (super user) | **Owner yes/no**, then delete/disable in the bootstrap job |
| D1–D5 | PH-EE + Mojaloop manifests, Spring Boot 3 / Camel 4 / Java 25 upgrade, switch the exchange and delete the interim hub, known gaps, exchange rails wiring | **Pending** |
| E1 | Temporal vs Fluxnova | **Owner** |
| E2 | CKEditor GPL badge vs Quill | **Done** 2026-12-13: Quill; CKEditor removed |
| E3 | WTFPL `dom-set`, `spark-md5` | **Owner** |
| E4 | Hyperswitch runner vs features | **Resolved** by B3 |
| E5 | Testing Toolkit reports on FerretDB | **Noted** (only if reports are kept) |
| F1 | Keep status.md / component-reuse.md current | Ongoing |
| F2 | OpenBao `initialize` blocks only run on first init | **Done**: `openbao-config` Job applies requests rendered from values.yaml idempotently |

## 2. Done this session (beyond A–F)
- Tazama replaces Hyperswitch FRM (ADR-023): built from source on DIFME's stack, rules 901/902/D01/D02, payment-hub
  fraud check before capture, verified end to end locally.
- Network tokens in scheme-sim (ADR-024); attested key release Trustee + OpenBao (ADR-026).
- Fineract credit gate (ADR-025): revolving line works; limit enforced by card-issuer (Fineract's own is not revolving).
- Security module `services/hsm` (jPOS): CVV2, CVV, CAVV + HTTP interface; card-cryptography plan
  (`docs/architecture/card-cryptography-plan.md`, incl. dCVV/dCVV2 and full CAVV lifecycle).
- Lightweight 3DS ACS (ADR-027) connected to CMS, Tazama, hsm and the authorisation switch; `ci/acs-e2e.sh` passes.

## 3. Cluster runs
Also 2026-11-24: exchange-svc rolls out with maxSurge 0 (single writer of its durable state; render.py `store`); live
buy retries once when the attempt failed before execute (bid window) and says so; the §11.1 FAIL path (server-side
scoring) is reported on its own line and names a fallback instead of passing as "NOT USED" inside the live buy.
**Account provisioning moved off payment-hub (2026-11-24, built, unit-tested):** flow processes/ph-ee/DifmeOpenAccount
(task fineract-open-account) answered by the worker, now **services/core/rails-worker** (was hyperswitch-worker; one pod
for DIFME's PH-EE flows: card checkout/refund + account opening; Fineract client from payment-hub's cbs/Fineract.java).
The exchange runs it once per account before its first transfer (business key open-<name>;
DIFME_EXCHANGE_PHEE_OPEN_ACCOUNTS=true). The cross-bank check opens and funds its payer through PH-EE alone (on-us from
card-settlement) and reads balances from Fineract: nothing in the exchange's path or the checks needs payment-hub now.
Tests: PhEePaymentHubTest 12, CardTasksTest 4, AccountTasksTest 2. **payment-hub deleted** (after the green cluster run): code, image, manifests, Argo app; the exchange connects to the
rails whenever the PH-EE channel is configured (card flows and account opening always on).

### Keys only in the emulated TEE + scheme-issued certificates (owner 2026-11-24)
- **Mojaloop ILP keys** (`ilp-difme`, `ilp-payeefsp`) generated inside services/hsm; `/v1/ilp/<institution>/hmac`, one
  caller each (mesh policy); PH-EE connector patch 0005, SDK adapter patch ml-sdk-adapter/0001 (byte-identical to
  upstream). Keys added after a site's first start: `key-<label>` create-only resources, rotated with the LMK.
- **Notary seed** by attested key release from Trustee (`difme/notary/seed`, created once by the notary, OpenBao role
  `notary-bootstrap`); Trustee and notary pods join the mesh, so Trustee's caller policy is enforced (it wasn't before).
- **Scheme CA:** key `scheme-ca` (RSA-CA, root "DIFME Card Scheme Root CA") in services/hsm, signed only by scheme-sim
  (`/v1/ca/scheme-ca/sign-digest`); scheme-sim issues on `POST /ca/acs-signing` (CSR made and signed in the module:
  `/v1/csr/<key>`); the ACS obtains its signing certificate at start (`ACS_SCHEME_CA_URL`) and presents [leaf, root].
- OpenBao's seal key: now in the TEE (2026-11-30, security/openbao-seal: trustee-root -> seal-module -> transit seal; proven locally, cluster proof pending an hsm image build).
- Not in the TEE, by design or blocked (owner): (formerly OpenBao's unseal key: the root of the key-release chain; production:
  cloud KMS / PKCS#11 auto-unseal), third-party apps' internal keys read from their own config (Hyperswitch master/hash
  keys: its key-manager API could be served by services/hsm, later; Superset, Harbor, Form.io, Grafana), and passwords /
  client secrets (credentials, not keys).
- All held until the PH-EE cluster run: worktree scratchpad/keys-tee (applied to main by the check-in, then images
  hsm, phee, mojaloop, notary, scheme rebuilt).

### Review findings (2026-11-24, after going through the whole session)
- **Held-for-review card payments are never resolved (owner decision needed):** on a Tazama alert DifmeCardCheckout ends
  "review" with the card authorised; the buyer's real-time authorisation is answered 96, and nothing approves or cancels
  the hold (the interim hub had a review endpoint nobody called). Options: (a) in a real-time authorisation, an alert
  declines and cancels the hold (like an interdiction); (b) keep holds and add an operator review (back office) that
  captures or cancels, with an expiry that cancels.
- Run 14 stopped at rails, so 9 of the 14 profiles (and the rails report: network tokenization, hsm, PH-EE flows; the
  dbt lineage smoke) were not checked after run 13. The next PH-EE run covers rails+fraud; an all-profiles run should
  follow once payment-hub is gone (memory).
- Every commit since 2026-11-23 carried [skip ci], so the verify workflow hasn't run on them. Checked locally: render
  checks, generated manifests, no key material, catalog dirs, YAML parse, kustomization file references. Not checked
  locally: kustomize build (no binary here), TLA+, API linters (no API changes). The next push without [skip ci] (the
  payment-hub deletion) runs it.
- replay-engine image: its manifest's signing step hit a ghcr.io timeout (images run 45302041542); rebuild with the next
  core build.
- D4 GET /transfers after commit: patch ph-ee-mojaloop/0006 answers it (in-memory history of a day; unit-tested).
  The cluster check (mojaloop transfer state, after the inbound leg) is not yet run: needs a rails run with the new image.
- **Least privilege (fixed 2026-11-24):** client `rails-worker` → Fineract user `rails-worker`, role "Account opening".
  Was: the rails-worker opened accounts with Keycloak client `fineract-admin`,
  which maps to Fineract's superuser `mifos` (component-reuse said: bootstrap job and the interim hub only). Fix: a
  `rails-worker` client mapped to a Fineract user whose role may only create/approve/activate clients and savings
  accounts and register interop identifiers (realm import + the fineract-service-users job), like `ph-ee-ams`.
- Planned earlier and still open (master list / §4–5): ACS scheme-issued signing cert from OpenBao, real app push, 3DS
  device data into Tazama; Hyperswitch B4 admin API check and a live network-token tokenise → fetch (TAVV) on the
  cluster; rotation round trip with live Trustee; LMK rotation drill and the key store rendered by the attested release;
  first cluster run of card-security's callers; card-issuer credit parts (interest, delinquency, chargeback) and the
  Hyperswitch JWE adapter; ml + fraud scorer FAIL path on a cluster, dbt lineage; edge app (Tauri/Vue UI unfinished);
  README coverage matrix paths; component-reuse/status upkeep; owner: arm64 VM retry, jPOS switch migration (later).

### Run 74 (47458279411, 2026-12-05; core,security,streaming,fraud,process,rails): entity security modules blocked
- base, core, security, streaming, fraud and process converged; rails failed fast after ~19 min: hsm-agentpsp,
  hsm-partneragent and hsm-payeefsp crash-looped ("HTTP/1.1 header parser received no bytes" at KbsClient.attest): the
  KBS's mesh rule `trustee-kbs-callers` admitted only rails/sa/hsm and the notary, so ztunnel reset the new modules'
  attestation. The agent-payment stages (partner_stage, partner_buy_stage) did not run.
- Fixed: the three entity modules' service accounts added to `trustee-kbs-callers` (the resource policy still releases
  each only its own difme/hsm-<entity>/* keys). Also since dceb320a: mesh caller policies for agent-psp and
  partner-agent (c98803b9), and the matching engine on Aeron (ADR-032 step 1, 7e0e41ca; needs a core image).
- Next run (75) re-checks everything run 74 should have: the entity modules up, partner_stage, partner_buy_stage,
  maxPurchases with confirmations, Mojaloop inbound through hsm-payeefsp, the new caller policies, exchange-svc on Aeron.

### Run 73 (47406630375, 2026-12-04; core,security,streaming,fraud,process,rails): partner agents green
- Base converged in ~3 min; all six converged. New, all passed:
  - partner-agent module (ADR-031 gap a): partners 9000001 and 9000002 enrol their own agents at the agent PSP (two
    identities, no key in any answer, keys sealed by the security module's partner-agent-vault through the mesh-guarded
    paths); the partner's standing mandate (PURCHASE_AUTONOMOUS, merchants DIFME marketplace + DIFME shop) approved once
    with the passkey; OME-style credential asks for INR 160.00 and 90.00 -> 200 unattended; a merchant outside the list
    -> 403 merchant_not_in_mandate; a partner without a mandate -> 409 no_mandate;
  - agent PSP mandate with a list of merchants: a merchant outside it -> 403 merchant_not_in_mandate;
  - shop takes the shopper's shipping address per purchase: on the session (ready_for_complete) and at complete (ACP
    path; the order carries ship_to);
  - exchange-svc now asks the partner-agent module for credentials (log: "purchase credentials from the buying partners'
    agents"); the live card checkout (partner 1000007, no agent there) kept the card on file: charge -> Tazama NO_ALERT
    -> capture, as before.
- Unchanged and green: VIC, browser agent, owner controls, registry pause, 3DS, network tokens, Mojaloop cross-bank and
  inbound, TEE separation, LMK drill, exchange state survives a restart.
- Images 47398403679 (scheme, core, hsm at ac6624c1).

### Run 72 (47368766517, 2026-12-04; core,security,streaming,fraud,process,rails): everything green, adoptions proven
- Two earlier attempts (46609920181 cancelled, 46628741537 core timed out) failed because a `ci/browser/node_modules`
  symlink had been committed: Argo CD refuses a repo with out-of-bounds symlinks (`ComparisonError` on every app).
  Removed in 936321dd (`.gitignore` now `node_modules`, without the slash, so a symlink file is ignored too). Base
  then converged in ~3 min.
- All six converged. New in this run (ADR-030 6a), all passed:
  - attended mandate (default PURCHASE_HITL): first purchase covered by the mandate approval; the second -> 202
    APPROVAL_REQUIRED -> cardholder approves by passkey -> credential -> charged;
  - shop mandate `autonomous` -> PURCHASE_AUTONOMOUS (the buying-partner case: no per-purchase approval);
  - shop-agent: OpenAPI x-payment-info (3 paid ops), UCP checkout + complete, the retried complete with the same
    Idempotency-Key replayed the same order, ACP delegate_payment, MPP 402 -> paid, unsigned request 401;
  - owner controls: above the auto-pay threshold -> 202; total lowered (at once) -> 403 agent_total_limit; removing it
    -> 202 CONFIRM_REQUIRED -> passkey -> applied; paused -> 403 agent_paused;
  - registry: the PSP pauses the agent at the network -> the shop refuses its signed request 403 agent_paused;
  - exchange-svc's verifier on the tighter RFC 9421 profile: signed 200, signed for another host 401.
- Unchanged and green: VIC credential + one-time code, browser agent, 3DS (SPC, challenge, app, 3RI), card checkout,
  network tokens, Mojaloop cross-bank and inbound, TEE separation, LMK drill, exchange state survives a restart.
  Tazama D01 `.err Fraud scorer unavailable` is expected (no ml profile in this set).

### Run 71 (46557610666, 2026-12-01; core,security,streaming,fraud,process,rails): everything green
- All six converged. Every rails check passed:
  - card checkout in real time: Tazama NO_ALERT -> capture;
  - network tokens: save-card (token + TAVV) and the off-session payment on the saved token (NTID);
  - agent payments (ADR-030): the merchant's agent-signature check (200 / 401); a VIC credential issued after a
    real-time risk verdict, encrypted to the agent PSP and signed by the network (hsm vic-sign), verified; charged by
    the merchant through Hyperswitch as payment_method network_token -> succeeded; the same credential again refused;
    the scheme marks the transaction agent-initiated ("VIC <instruction>");
  - browser channel: a one-time 3-digit code typed into a card form -> succeeded; the same code again refused;
  - inbound Mojaloop (other bank -> DIFME, COMPLETED, +120), cross-bank, TEE separation, LMK drill.
- Images: hyperswitch 46521250785 (attempt 2 after a runner loss), scheme-sim from the same run.

### Run 70 (46502297404, 2026-11-30; core,security,streaming,fraud,process,rails): the agent's credential is issued
- All six converged. Tazama now finds pain.001 evaluations (difme-evaluation.sql): the tazama 3DS check and the VIC
  risk call got verdicts (D01 .err without the ml scorer, weight 0 -> NO_ALERT).
- VIC: credential issued, ENCRYPTED to the agent PSP (JWE) and SIGNED by the network (hsm vic-sign), verified by the
  agent; the merchant's agent-signature check ok.
- Hyperswitch refused the charge: "network_token is not supported by stripe_test" (the test connector's get_url
  routes only card/upi/wallet/pay_later). Fix: patch hyperswitch/0003.
- Browser channel: the one-time code was declined 54: the scheme compared the token's expiry (field 14) with the
  card's. Fix: on a token payment the network checks the token; field 14 is not the card's expiry (not compared, not
  sent to the issuer).
- Card checkout, network tokens (save-card + off-session), inbound Mojaloop, TEE separation, LMK drill: ok.

### Run 69 (46483178860, 2026-11-30; core,security,streaming,fraud,process,rails): card checkout and network tokens pass
- All six converged.
- Card checkout in real time with Tazama: charge -> tazama-check NO_ALERT -> capture succeeded (velocity weights fixed).
- Network tokens end to end: save-card payment succeeded (token issued + TAVV), and the OFF-SESSION payment on the
  saved token SUCCEEDED (hyperswitch 0002: the acquirer's NTID kept and sent back; the scheme accepts a token MIT that
  names an approved payment, field 62).
- Inbound Mojaloop ok again (COMPLETED, +120); TEE separation ok; LMK drill ok; merchant agent-signature check ok.
- VIC: still no risk verdict (8 s). Cause: Tazama's evaluation table derives messageid from pacs.002 only, so a
  pain.001's evaluation has messageid NULL and getreportbymsgid never finds it (the ACS's 3-D Secure risk was never
  answered either). Fix: deploy/platform/fraud/tazama/difme-evaluation.sql (schema.sh applies it once), tested on
  Postgres 18.

### Run 68 (46454890967, 2026-11-30; core,security,streaming,fraud,process,rails): inbound Mojaloop passes
- All six converged; 2.8 GiB available after rails.
- Inbound Mojaloop end to end: other bank -> DIFME transfer HTTP 200, state COMPLETED, DIFME account 9850 -> 9970
  (+120): ok (patches 0008 minor units + 0009 fulfilment). TEE separation ok, LMK drill ok.
- VIC: TMS accepted the pain.001 now (TenantId fix) but gave no verdict within 3 s on the loaded cluster ->
  RISK_DECLINED (fail closed). VIC budget raised to 8 s.
- Network tokens: no card checkout ran before the check (live buy found no award), so the check created the merchant
  and got 401 creating the connector with the admin key: it now falls back to the merchant's own key, as rails-worker
  does (same in the VIC check).
- Live buy: "no award, standing bids 0" before process and rails (ok on the retry in between): the auction's bid window
  closes before standing bids arrive on the busier node (streaming + fraud added). Known flake, not a regression.
- Off-session on the saved token: fixed in c55c9bd8 (hyperswitch 0002 NTID, scheme field-62 MIT), images pending.

### Run 67 (46427844838, 2026-11-30; core,security,streaming,fraud,process,rails): all six converged
- Memory held: 3.1 GiB available after rails (earlyoom line 1.6), swap 3.9 GiB.
- Network tokens: the save-card payment SUCCEEDED (acquirer TAVV-prefix fix). Off-session with the saved method: "No
  eligible connector" (IR_39) though stripe_test is in the token connector list; the saved method shows
  recurring_enabled false. Open.
- Agent signatures: exchange-svc admitted the signed agent request (200) and refused the one signed for another host
  (401).
- VIC: the credential was refused by the real-time risk check, fail closed: TMS answered 400. Cause: the sample
  pain.001 carries "TenantId", which TMS's schema forbids (it comes from authentication). The ACS's 3-D Secure risk
  calls had the same fault (every evaluation UNKNOWN -> challenge). Fixed in acs.Tazama (shared).
- Card checkout: Tazama answered ALERT -> cancel on every purchase. The 901/902 typology weighted each rule's normal
  band (.01) 100, so two normal results reached the alert threshold. Fixed: normal 0, elevated 100, high 200.
- Inbound Mojaloop: the transfer COMMITTED and DIFME's account was credited (9850 -> 9970, +120: the minor-units fix
  works). The payer's SDK then failed: DIFME's answer had no fulfilment (parse() carries none). Fix: patch 0009.
- TEE separation ok, LMK drill ok, cross-bank ok.

### Run 66 (46413984304, 2026-11-30; core,security,process,fraud,rails): OpenBao on the transit seal; fraud needs streaming
- base, core, security (310 s, with openbao-seal: trustee-root -> seal-module -> OpenBao's transit seal; no unseal
  Secret any more), process converged; the live buy passed.
- fraud FAILED: every Tazama pod crash-looped on "Failed to resolve difme-kafka-bootstrap.streaming.svc": Tazama runs
  on Kafka from the `streaming` profile. rails didn't run. Next: core,security,streaming,fraud,process,rails (ml left
  out for memory: without the scorer rule D01 answers .err, weight 0, so Tazama still decides).

### Run 65 (46393666256, 2026-11-30; core,security,process,rails): green; three named causes
- Converged: base 278 s, core 205 s, security 525 s, process 104 s, rails 316 s. TEE separation ok, LMK drill ok,
  cross-bank Mojaloop ok (payer 10000 -> 9850).
- Card checkout decides in real time: Tazama wasn't deployed (no `fraud` profile), so every check was UNKNOWN ->
  cancel (fail closed, as designed). The next rails run needs `fraud`.
- Inbound Mojaloop: the lookup now completes (ams Jackson dates fixed). The payee's quote then threw
  NumberFormatException: the ILP packet amount went to `Long.valueOf` as "1.2". Fix: patch ph-ee-mojaloop/0008
  (minor units, Mojaloop SDK convention).
- Network tokens: the save-card payment was declined 05. The token service hands Hyperswitch the cryptogram without
  its "TAVV:" prefix, so the acquirer sent it as CVV2. Fix: on a token number, a CVC that isn't a 3–4 digit code is a
  TAVV (acquirer.tokenCryptogram); a 3-digit CVC stays CVV2 (an agent's one-time code).
- VIC: Hyperswitch answered 422 "payment_method_data doesn't correspond to the specified payment_method":
  `network_token` data needs `payment_method`/`payment_method_type` `network_token`, enabled on the merchant's
  connector. Fix in ci/vic-cluster-check.py.

### Run 64 (46346822344, 2026-11-30; core,security,process,rails): network token issued; inbound cause found
Green (TEE separation ok, LMK drill ok, cross-bank ok). **Network tokens through Hyperswitch work up to the charge:**
the token service logged "token issued for card ...0015" and "cryptogram (TAVV) issued". Hyperswitch then sent the
network token to its test connector, which answered 501 (not implemented). Patch hyperswitch/0001 (committed, compiles
with the router's features) teaches that connector network tokens; it needs the hyperswitch image. **Inbound
Mojaloop:** the PayeePartyLookup step stalled in the ams connector. Jackson failed on InteropAccountDTO["activatedOn"]
(LocalDate): DIFME's ams.yml configures Camel's JSON format (ignore unknown fields), and that stops Camel from picking
up the application's ObjectMapper with JavaTimeModule. Fix (config only): auto-discover-object-mapper plus
module-class-names JavaTimeModule. Also on: the scheme's VIC role (VIC_RP_ID) and ci/vic-cluster-check.py (an agent's
VIC credential charged through Hyperswitch, refused on replay, agent-marked at the scheme). Needs images scheme,
hyperswitch, core (rails-worker: real-time fraud decision).

### Run 63 (46337045080, 2026-11-30; core,security,process,rails): Hyperswitch does call the token service
Green (TEE separation ok, LMK drill ok, cross-bank ok). **Network tokens: the call happens.** The new token-service
logging shows "nts: generate request (800 bytes)" followed by "nts: refused 400 BAD_CARD: card data incomplete".
Hyperswitch JSON-encodes the card data twice (network_tokenization.rs applies encode_to_string_of_json twice), so the
decrypted plaintext is a JSON string holding the object. Fix: scheme-sim's token service unwraps that layer (new test
TestGenerateAcceptsDoubleEncodedCardData; the response side is parsed once, so it's unchanged). Needs images scheme.
**D4 answers for unknown transfers:** the switch asked DIFME GET /transfers/e9534d7a-... and DIFME's connector
answered PUT .../error 3208 "Transfer ID not found" (that transfer was DIFME's own outbound one, not a payee
transfer). **Inbound:** the connector started PayeePartyLookup-default 3 s after the switch's lookup, but no answer
reached the SDK within 30 s. The check now prints that instance's steps and variables from Fluxnova history, and the
ams connector's log lines.

### Run 62 (46327323696, 2026-11-30; core,security,process,rails): inbound lookup answered; NT still silent
Green (TEE separation ok, LMK drill ok, cross-bank ok). **Inbound:** patch 0007 works: the switch logged the
lookup's response from DIFME ("Response: get /parties/MSISDN/919800000001"). Then it logged "No forward rules are
matched", and the SDK timed out 30 s after the start. DIFME's PUT /parties callback carries FSPIOP-Destination
payeefsp, which has a rule, so the unmatched request is still unidentified. Changes: the check prints wider log tails
(switch requests with FSPIOP headers, the connector's lookup lines). The switch gets the GET /transfers/{ID} rules
D4 needs (regenerated from participants.json). **Network tokens:** BIN registered (200), both flags on, card saved
off_session. Still 0 tokenisations and IR_39 on the off-session charge. The router lines were only generic span
events (now filtered out). The scheme's token service now logs every generate request and every refusal, so a
rejected call (JWE, key, eligibility) is no longer silent. Needs images scheme.

### Run 61 (46317519469, 2026-11-29; core,security,process,rails): inbound one step further; NT ran too early
Green (TEE separation ok, LMK drill ok, cross-bank ok). **Inbound:** the domain fix worked; the connector failed
next on "Party with dfspId: null". The switch's GET /parties carries no FSPIOP-Destination, and upstream looks the
payee tenant up by it. Fix: patch ph-ee-mojaloop/0007 falls back to the tenant the Host header picked (builds).
**Network tokens:** the check ran before any card checkout, so merchant difme_marketplace didn't exist yet ("no API
key (HTTP 401)"). Reading the rails-worker's bootstrap showed the real reason charges on saved cards fail: it
creates the card connector with recurring_enabled false for credit and debit. That is why saved cards came back
"recurring_enabled: False" and the off-session charge found "No eligible connector" (run 60). Fixes: rails-worker
sets recurring_enabled true (unit tests 7/7); the NT check creates the merchant and connector the same way when they
don't exist yet. Needs images core (rails-worker) and phee (0007).

### Run 60 (46311558285, 2026-11-29; core,security,process,rails): both open legs now have a named cause
Green (TEE separation ok, LMK drill ok, cross-bank ok). **Inbound Mojaloop:** the SDK answered 504 "Timeout resolving
payee". The switch's GET /parties/MSISDN/919800000001 to DIFME got 400. The connector threw "Party with domain:
ph-ee-connector-mojaloop.rails.svc, not configured!": it picks the tenant by the request's Host header, and the
DIFME config had domain "". Fix: domain = ph-ee-connector-mojaloop.rails.svc (only the inbound lookup uses it).
**Network tokens:** both profile flags now on, but still 0 tokenisations. The off-session charge's real error: "No
eligible connector was found for the current payment method configuration" (IR_39). Without a network token or
mandate reference, nothing can charge the saved card. pre_payment_tokenization runs only if the card's network after
Hyperswitch's BIN lookup is Visa/Mastercard/Amex, and the BIN table doesn't know 437551. Fix: the check registers BIN
437551 as Visa credit (admin POST /cards/create) and prints the router's own log lines on network tokens.

### Run 59 (46299873301 attempt 2, 2026-11-29; core,security,streaming,ml,fraud): rule D01 scores for real
Attempt 1 never got a cluster: Docker Hub refused registry:2. Fixed afterwards: make registries pre-pulls it with
retries and falls back to mirror.gcr.io. Attempt 2 green. **Rule D01 answers with the model's own score:** "tazama
payment ...: status ALRT, typologies difme-901-902@1.0.0=200 difme-fraud-model@1.0.0=0; rule D01: .01", and the 3DS
path "difme-3ds-risk@1.0.0=0; rule D01: .01". .01 is the scorer's ALLOW band (score < 150 on the x1000 scale);
.err would mean onnx-serving didn't answer in time. Server-side scoring ok ("server:fraud-gbt-0.1.0"). Tazama end to
end ok. Live buy: ok in the fraud section; the ml section's "no award" is the known bid-window flake.

### Run 58 (46293906844, 2026-11-29; core,security,process,rails): off_session sticks; still no network token
Green. TEE separation ok, LMK drill ok, cross-bank ok. **Network tokens:** the mandate-connector fix works: the
save-card payment kept setup_future_usage off_session (payment method active). But still 0 tokenisations, and the
off-session charge got 400 (the check printed only the empty filter, now the raw error). Cause: this Hyperswitch
asks for a network token before the connector call only when the profile also has is_pre_network_tokenization_enabled
(payments.rs is_pre_network_tokenization_enabled: both flags, customer acceptance, connector in
network_transaction_id_supported_connectors). The check now sets both flags. **Inbound Mojaloop:** the SDK's POST
/transfers didn't answer within the check's 20 s. Now it gets 90 s, and on failure the check prints the tails of the
SDK, switch and connector logs.

### Run 57 (46288531796, 2026-11-29; core,security,streaming,lakehouse): warehouse created; Trino wake 43 s
Green. **The Iceberg warehouse exists:** polaris-catalog went "polaris ready", "create catalog difme: HTTP 201",
"catalog_admin -> service_admin: HTTP 201", "CATALOG_MANAGE_CONTENT -> catalog_admin: HTTP 201". The Flink
event-archive runs and writes (about 1.4 GB written in the I/O report). Trino's scale-to-zero wake again took 43 s.
The dbt job then failed only on lineage: dbt-ol couldn't resolve marquez.governance.svc (the governance profile
wasn't deployed). Fix: the dbt job runs dbt-ol only when Marquez resolves, otherwise plain dbt build ("lineage
off"); the report prints dbt's "Done. PASS=" line ahead of errors.

### Run 56 (46280408010, 2026-11-29; core,security,streaming,lakehouse): catalog job's wait never ended
Timed out. polaris-catalog backed off until its 1200 s deadline, which deleted the pod and its log; dbt and the Flink
archive still had no warehouse. Reproduced locally against apache/polaris:1.8.0: the job's readiness probe, an
unauthenticated POST to /oauth/tokens, gets **HTTP 500** in 1.8, and the loop only accepted 2xx/4xx. Everything after
it works on 1.8: token issued; catalog difme created (201) with the SeaweedFS endpoint, path style and stsUnavailable;
catalog_admin assigned (201); CATALOG_MANAGE_CONTENT granted (201); /v1/config?warehouse=difme resolves. Fix: the job
waits on the management port's /q/health/ready (200), and restartPolicy is Never, so a failed try's pod and log stay.

### Run 55 (46274502731, 2026-11-29; core,security,process,rails): green; TEE separation and LMK drill again
Green. TEE separation ok (hsm keys refused to the notary's measurement: 403 PolicyDeny). LMK drill ok: rotate,
store and rollback all with the same keys. Mojaloop cross-bank ok (10000 -> 9850). Card checkout runs through PH-EE
(charge succeeded; tazama-check "fraud UNKNOWN -> review" because fraud isn't in a rails run). Live buy "no award"
is the known bid-window flake. Open, both fixed after the run:
- **Inbound Mojaloop leg:** the SDK refused amount "1.20" (FSPIOP amounts have no trailing zeros). The check now
  sends "1.2". So the D4 transfer-state check (it runs after inbound) didn't run yet.
- **Network tokens:** the saved card came back "setup_future_usage: on_session", 0 tokenisations, and the off-session
  charge got 400. Hyperswitch downgrades off_session to on_session unless the connector is a card mandate connector
  (authorize_flow.rs). Fix: stripe_test added to mandates.supported_payment_methods.card.{credit,debit} and to
  network_transaction_id_supported_connectors (env overrides, upstream lists kept).

### Run 54 (46265776290 attempt 2, 2026-11-29; core,security,streaming,lakehouse): Polaris up, catalog job hung
Attempt 1 never got a cluster: port 443 was already taken on the runner. Attempt 2: the polaris-bootstrap init container
fixed the schema, and Polaris 1.8 started and synced. But job polaris-catalog sat "Running" for 41 min, its wait
loop's curl had no timeout, and its log never reached the report. So there is still no warehouse; dbt again got "Unable
to find warehouse difme". Trino itself is reachable ("trino ready after 3s"). Fix: every curl in the job has a timeout;
waits are bounded and log each try; the job has activeDeadlineSeconds 1200. The failure report now prints the log of
any unhealthy Job.

### Run 53 (46260582818, 2026-11-29; core,security,streaming,lakehouse): Polaris 1.8 bootstrap has no schema
Failed fast after 924 s: polaris-bootstrap crash-looped on "ERROR: no schema has been selected to create in". Polaris
1.8's schema-v6.sql creates unqualified tables in polaris_schema but, unlike 1.0, no longer creates that schema. Fix: an
init container on the bootstrap job, running as the database owner, creates polaris_schema (IF NOT EXISTS) first.

### Run 52 (46255421497, 2026-11-29; core,security,streaming,lakehouse): Trino cold start works; no warehouse
Green. **Trino's scale-to-zero wake works:** with Trino scaled to 0, a dbt run woke it through KEDA (its
wait-for-trino pod carries difme/wakes-trino=true) and it was ready in 43 s ("trino ready after 36s" in dbt). Trino now
authenticates to Polaris (no 401/403: the oauth scope fix holds). dbt then failed: "Unable to find warehouse difme".
Nothing ever created the difme catalog that Trino, the Flink archive and dbt all use. Polaris 1.0 can't even describe
S3-compatible storage: its management spec has no endpoint or path-style fields, and roleArn is required. Fix:
- Polaris and its admin tool upgraded to 1.8.0, whose AwsStorageConfigInfo has endpoint, pathStyleAccess and
  stsUnavailable;
- the Polaris server gets static S3 keys;
- a new job polaris-catalog creates "difme" on s3://lakehouse/ with SeaweedFS's endpoint, path style and no STS,
  then grants catalog_admin to service_admin;
- Trino turns vended credentials off and uses static S3 keys, as the Flink archive does.

### Run 51 (46250624602, 2026-11-29; core,security,process,rails): Trustee per-resource separation works
Green. **Trustee per-resource separation proven:** the hsm image presenting the notary's measurement (svn 2) asked for
difme/hsm/lmk and got "HTTP 403 PolicyDeny: Access denied by policy". The hsm (svn 1) still got its keys, and the
notary (now svn 2) still released its seed and witnesses (published keys exchange-svc, notary-1; witness yes).
**LMK drill passed again** (generation 2, from the store, rollback, all the same keys). Both checks are gating now.
Card checkout, the probe payment (200) and Mojaloop were ok.
Network tokens: tokenization is now on for the profile (HTTP 200, true), and the save-card payment succeeded, but no
payment_method_id came back and the scheme saw 0 tokenisations, so the card wasn't saved. The check now prints the
save fields and the customer's saved payment methods.

### Run 50 (46245484038, 2026-11-29; core,security,streaming,ml,fraud)
Green: every profile converged, ml and fraud together. **§11.1 FAIL path with the server-side scorer works**: "server-side
scoring: ok (auction ..., server:fraud-gbt-0.1.0)", i.e. the exchange scored the intent with onnx-serving. Tazama end
to end ok (payment ALRT; 3DS difme-3ds-risk only). D01 still shows 0 in both typologies, which is either a low score
(.01) or the scorer not reached (.err); both weigh 0. The Tazama check now prints D01's own sub-rule and reason. The
ml section's live buy got "no award" (standing bids 0), the known bid-window flake; the fraud section's retry was ok.
Then the Trustee per-resource separation was pushed (f2c997d6).

### Run 49 (46240924860, 2026-11-29; core,security,process,rails): LMK rotation drill ok
Green. **LMK rotation drill with the live Trustee KBS and OpenBao passed** (ci/hsm-rotation-drill.sh):
- the hsm logged "LMK rotated to generation 2 (10 DES keys translated, 11 key blocks re-wrapped); old keys erased";
- it then restarted on generation 2, released by attestation;
- Argo CD restored the manifest, which rolled it back to generation 1.

DES check values, CVV2, AES-CMAC and the scheme CA certificate were identical at all four points, as hashes.
Card checkout charges succeeded, the probe payment was 200 and Mojaloop was ok. The network-token check stopped at its
first call: v1 business profile routes take the merchant's API key, not the admin key (401). Fixed in
ci/hyperswitch-nt-check.py; it runs again in the next rails run.

### Run 48 (46236528975, 2026-11-29; core,security,streaming,lakehouse)
Green: all profiles converged, lakehouse included. KEDA's ScaledObjects are ready: trino (target trino-coordinator,
idle), superset (idle, outside its window), projection-svc and rehydration-svc. A Trino wake wasn't exercised: the
dbt lineage smoke runs only with Marquez (governance profile), and Trino was still within its 600 s cool-down at
report time. Added to the lakehouse report: "trino cold start" scales Trino to 0, starts a dbt run (its
wait-for-trino carries difme/wakes-trino=true), and reports the time until Trino is ready, the dbt result (Iceberg
models through Polaris: the oauth scope fix) and any Polaris/401/403 lines in Trino's log.

### Run 47 (46232995739, 2026-11-29; core,security,streaming,fraud): Tazama end to end ok, gating
Green. Payment: ALRT (difme-901-902=200, fraud model=0). The ACS's 3-D Secure pain.001: typologies
difme-3ds-risk@1.0.0=0 only (no double counting; 0 because the fraud scorer isn't in these profiles, so D01 gives
.err). The pain.001 path works end to end on the cluster for the first time. It took three fixes:
1. TMS routing without QUOTING;
2. the typology processor taking pain.001;
3. the adjudicator taking pain.001.

### Run 46 (46228040728, 2026-11-29; core,security,streaming,fraud): cause of the missing 3DS evaluation
The new stage logs show TMS handling the pain.001 ("Handle Pain001 request ... End") and rule D01 scoring it. D01
reported "Fraud scorer unavailable: fetch failed": the scorer isn't in these profiles, so it gives .err, weighted 0.
Then the typology processor dropped it with "Unsupported structured transaction type". Upstream Tazama v4's typology
processor and event adjudicator (two places) only take pacs.002 through. Fix: both evaluate pain.001 like pacs.002,
keyed by CstmrCdtTrfInitn.GrpHdr.MsgId (as rule D01 does). The change is in the vendored source and recorded as
vendor/patches/tazama-typology-processor/0002 and tazama-event-adjudicator/0002.

### Run 45 (46223202095, 2026-11-29; with fraud): failed on the new Tazama gate
Every profile converged and Mojaloop was ok. The Tazama payment evaluation worked (ALRT, 901-902=200, fraud model=0).
TMS now accepts the ACS's pain.001 (no more 404), but no evaluation came back for it within 60 s ("typologies none"),
so the gating Tazama check failed the run, which is what it's for. The network map routes pain.001.001.11 to
difme-3ds-risk (rule D01 only), and TMS's handlePain001 saves the message and notifies the event director, so the
message is lost further down the pipeline. On a failed check the report now prints each stage's errors and pain
lines (tms, event-director, rule-d01, typology-processor, event-adjudicator).

### Run 44 (46219525988, 2026-11-29; core,security,process,rails; first run after the hub deletion)
Green. exchange-svc logs "rails: Mifos PH-EE (...): escrow as on-us transfers, card payments through
DifmeCardCheckout, accounts through DifmeOpenAccount"; no payment hub anywhere. Charges succeeded, then tazama-check
UNKNOWN → review (fraud isn't in the run; the live buy answered 96, as expected). Probe payment 200, router restarts
0, Mojaloop ok. Since then:
- Tazama TMS routes pain.001/pain.013 without QUOTING (9125c9a6, image built);
- the Mojaloop and Tazama checks are gating. The Mojaloop check's exit code was masked by `| cut`, now read through
  PIPESTATUS; the Tazama check was `|| true`.

### Run 43 (46212584916, 2026-11-29; core,security,streaming,process,rails,fraud)
Green: every profile converged, streaming and fraud included; swap peaked near 4.2 GB with 3 GB still available.
Mojaloop ok; probe payment 200 in 0.04 s; router restarts 0. In the rails section (Tazama not yet deployed, since
fraud comes last) the charge succeeded and tazama-check returned UNKNOWN → review. With fraud deployed, the Tazama end-to-end check returned a real verdict, ALRT (typologies
difme-901-902=200), and the live buy after the fraud profile got 96: Tazama alerted, so the payment is held for review
(policy: ALERT → review), as designed. So card checkout on PH-EE is proven from authorisation through Tazama's
verdict to the hold. Capture after NALT is covered by unit tests, not yet seen on the cluster: the test partners trip
the velocity typologies. New finding: Tazama's TMS has no pain.001 route (404), so the 3DS-data evaluation path
fails; follow-up.
Then the payment-hub deletion went in (96ba31de, rebased from 6da25714): the exchange-rails conflict was resolved,
keeping the restart Job and the Luhn partner cards and dropping the CARD_FLOWS/OPEN_ACCOUNTS flags. exchange-rails 17,
exchange-svc 31 and rails-worker 7 tests pass, and all 65 kustomizations render.

### Run 42 (46208751959, 2026-11-29): card checkout through PH-EE works
Green; Mojaloop ok; router restarts 0. Root cause of runs 36-41: the router's telemetry export. Traces and metrics
went to alloy.observability.svc, which isn't deployed outside the observability profile, and every connector call
blocked a worker thread until the 30 s request timeout. With telemetry off when the collector doesn't resolve:
- probe payment: HTTP 200 in 0.038 s, status succeeded;
- three auction charges: DifmeCardCheckout → rails-worker → Hyperswitch → acquirer (iso-adapter) → scheme, each
  "succeeded" (0200, rc=00, 1 600 000);
- tazama-check: verdict UNKNOWN → "review" (fraud isn't in this run, so the payment is held, fail closed), and the
  live buy answered 96. Expected.
Follow-up: the charges come back "succeeded", not "requires_capture". The acquirer always sends a 0200 purchase, and
Hyperswitch's test processor reports it captured, so the "authorise, then capture after the fraud check" split
doesn't hold: a held or interdicted payment is already captured. Fix: the acquirer honours manual capture (0100
authorisation, then capture through the processor's capture call) or the checkout refunds instead of cancelling.
Next: run core,security,streaming,process,rails,fraud for the Tazama verdict, capture and merchant credit.
Done (rails-worker, not yet deployed): Hyperswitch's test processor sends no capture_method, and its Capture and Void
are NotImplemented (vendor/hyperswitch dummyconnector.rs), so charges are always captured. The worker's cancel now
refunds an already captured payment in full (refund id "fraud-<paymentId>", safe to retry), and the decline says
"(authorisation refunded)". Capture of a captured payment was already a no-op. Payments held for review stay
captured until someone decides (owner item: held payments).

### Run 41 (46204757184, 2026-11-29)
Green; Mojaloop ok. With 1 router worker the router was killed again (Error/137), so after the connector call its
worker thread is *blocked*, not awaiting. The control is decisive: the router's request shape over raw TCP from its
own pod (an HTTP/1.1 keep-alive POST with the Authorization key) got "200 OK in 5 ms", and iso-adapter answered the
router's charges in 1-6 ms (the scheme authorised 1 600 000). The block is inside the router's connector-call path.
Suspect: telemetry. The router exports traces and metrics to alloy.observability.svc:4317, but Alloy is only in the
observability profile, so it's absent from these runs. Fix: the router's start command turns traces and metrics off
when that collector doesn't resolve, and logs it; workers back to 4. The report prints the router's telemetry flags.

### Run 40 (46200731554, 2026-11-29)
Green; Mojaloop ok. The acquirer auth fix works: the router's charge reached iso-adapter (200 in 4 ms), and the scheme
authorised it (0200, 1 600 000, rc=00). The router still returned only at its 30 s timeout, so the worker saw "request
timed out", and the probe payment hung 60 s. iso-adapter's reply is a normal HTTP/1.1 response with a Content-Length,
and curl and raw sockets from the router's pod get replies at once, so the router process isn't acting on a reply that
has arrived. Suspect: Hyperswitch's global reqwest client (a OnceCell static) shared by the actix workers, each on its
own single-threaded runtime. Experiment: ROUTER__SERVER__WORKERS=1, plus a control from the router pod (an HTTP/1.1
keep-alive POST with the Authorization key over raw TCP, timed to the status line).

### Run 39 (46195174148, 2026-11-28): cause found
Green; Mojaloop ok. iso-adapter's new request log shows the router's connector call arriving
("<- POST /dummy-connector/payment len=330 proto=HTTP/1.1") and refused at once: "-> 401 in 4ms". Hyperswitch's
dummy connector sends the connector account's key as the raw Authorization header (get_auth_header), while the
acquirer checked only an "api-key" header (which my probes used, so they passed). Fix (scheme image): the acquirer
takes the key from Authorization (raw or "Bearer"), falling back to api-key; the test sends it the way Hyperswitch
does and covers both. Still open: why the router then waited 30 s on a 401 that came back in 4 ms. Watch it on the
next run once payments succeed.

### Run 38 (46189230650, 2026-11-28)
Green; Mojaloop ok. The router has ROUTER__CONNECTORS__DUMMYCONNECTOR__BASE_URL=http://iso-adapter.rails.svc:8080/dummy-connector
and no proxy variables, and a raw HTTP request from the router's own container gets "200 OK" from iso-adapter. The
acquirer again answered direct (0.005 s) and via the mesh (0.63 s); the scheme authorised only those two. So the
router's connector request leaves, but iso-adapter never answers it. iso-adapter logged no requests, so I couldn't
tell whether it arrived. Change (scheme image): iso-adapter logs each request on arrival and on completion (method,
path, length, transfer encoding, status, time; no card data), and the server gets read/write timeouts so a stalled
body fails instead of hanging.

### Run 37 (46184857755, 2026-11-28)
Green; Mojaloop ok; restarts 0. The acquirer works: straight through a port-forward, HTTP 200 in 0.015 s; from a pod in
rails (the mesh), 200 in 0.65 s. The scheme authorised both (0200, rc=00), and those were its only two transactions,
so the router's own connector calls never reached iso-adapter. Next: the base URL the router process actually has, and
a raw TCP request to iso-adapter from the router's container.

### Run 36 (46180694427, 2026-11-28)
Green; Mojaloop ok; restarts 0; scheme 0 transactions. The first request's steps show the payment reaching the
connector: SEND_REQUEST to the test processor at 19:56:46.843, and CALL_CONNECTOR_API returning at 19:57:16.845,
exactly the router's 30 s connector timeout. So iso-adapter (the acquirer, /dummy-connector/payment) never answers the
router, although its own ISO timeout is 5 s and its handler answers every case quickly. The report now calls the
acquirer two ways with the same body: straight through a port-forward (the app), and from a pod in rails (the mesh
path the router takes).

### Run 35 (46176545613, 2026-11-28)
Green; Mojaloop ok; router restarts 0; scheme 0 transactions; the probe payment hung 60 s. The PaymentsCreate lines
were all "Lock busy by other request" every 500 ms. That lock is Hyperswitch's per-payment-id Redis lock, so the
worker's HTTP retry (same payment_id) waits behind its own first attempt, which hangs while holding it. The probe
(fresh id) hung too, so the first request of every payment stalls somewhere after taking its lock. The report now
drops the lock-busy lines to show the first request's own steps.

### Run 34 (46172194821, 2026-11-28)
Green; Mojaloop ok. Router restarts 0 (4 workers, tolerant liveness), and the probe got its API key. Its POST /payments
still hung the full 60 s, and the scheme processed 0 transactions. So the payment flow waits on something before (or
at) the connector call, with the router otherwise healthy. The INFO lines aren't visible (the WARN filter only showed
superposition polling). The report now prints the PaymentsCreate flow's own lines to find the last step reached.

### Run 33 (46164667537, 2026-11-28; cancelled after 76 min)
The rails profile converged, but the report hung on the Hyperswitch probe: a curl with no timeout, to a router busy
with the worker's charges (the live buy got 504 at 16:49; the probe never returned until the cancel at 17:44). The
report's curls now all have timeouts.

### Run 32 (46160781853, 2026-11-28)
Green; Mojaloop ok. With pools of 10, a 10 s × 6 liveness probe and 200m CPU, the router was still killed (Error/137).
The two first payments timed out; from 16:06:11 the router was alive but closing connections with no reply, and
SIGTERM came at 16:07:46. So the workers were blocked, not slow. The scheme had processed no transactions, so the
payments never reached it (run 31's 05 came from Hyperswitch or the acquirer). Changes: 4 router workers (2 let two
stuck payments starve /health); the report filters the superposition polling noise out of the previous container's
log and counts the scheme's transactions.

### Run 31 (46156708772, 2026-11-28; Hyperswitch router at opt-level 1)
Green; Mojaloop ok. The first two concurrent payments still timed out (30 s each) and the kubelet killed the router
(Error/137). After the restart, a charge got a real answer for the first time: "declined 05" (Do not honour). So the
payment path works end to end, and the stall isn't the optimisation level. Likely cause: the 3-connection DB pools
(two first payments waiting on connections up to 30 s), a small CPU share (50m, divided by 4 on CI), and the default
1 s liveness timeout. Fix: master/replica pools 10, liveness timeout 10 s × 6, CPU request 200m. The 05: scheme-sim
answers 05 for a blocked card or a bad token/CAVV, and card-issuer for a failed CVV2. The acquirer forwards no CVC,
so the report now lists the scheme's last transactions (masked PAN, MTI, response code) to find which.

### Run 30 (46140676202, 2026-11-28)
Green; Mojaloop ok. The router's last termination was Error/137 after "SIGTERM received": the kubelet killed it on
the liveness probe, not an OOM kill. Its last request was PaymentsCreate; both workers were stuck in payments, so
/health stopped answering. So the bigger stack only turned the overflow into a long CPU-bound stall in unoptimised
code. Fix at the source: the router crate is now built at opt-level 1 (Dockerfile; the 24 GB swapfile carries the
compiler's peak). The 64 MiB stacks stay as a margin.

### Run 29 (46137122539, 2026-11-28)
Green; Mojaloop ok. With 64 MiB stacks the payment changed from an instant crash to a hang: two POST /payments timed
out (30 s each), then the router restarted and later attempts were dropped again. iso-adapter received no call, so the
router fails before reaching the connector. A hang that still ends in a restart points to runaway recursion or an OOM
kill rather than just large frames. The report now prints the router's last termination reason and the previous
container's log messages; the probe waits for the router to be ready.

### Runs 27-28 (2026-11-28, core,security,process,rails)
Both green, and Mojaloop ok in both. In run 27, POST /payments had its connection closed again, even with the
transport retry, so a stale pooled connection wasn't the cause. Run 28's direct payment probe got the same (curl exit 52
after 2 s), and the router had restarted with "fatal runtime error: stack overflow, aborting". The router crate is
built at opt-level 0 (to fit the 16 GB build), and unoptimised async frames overflow the image's 6 MiB worker stacks
on the payment path. Fix: RUST_MIN_STACK=64 MiB on the deployment; only the pages actually used are committed.

### Run 26 (46125828501, 2026-11-28, core,security,process,rails)
Green. The merchant and connector setup now got through: no refusals, and the admin key answered 200. The charge
failed once with "PSP unreachable: HTTP/1.1 header parser received no bytes". The JDK client had reused a pooled
keep-alive connection that the router had already closed. The report read the worker log 15 s later and showed no
second attempt. The live buy got 504; without fraud the checkout would hold the payment anyway. Mojaloop
cross-bank ok. Fix: the PSP client retries once on a transport error. Every call is keyed by DIFME's ids, so a
repeat is safe. The report now waits 20 s and also prints worker errors.

### Runs 23-25 (2026-11-28, core,security,process,rails)
- Runs 23 (two attempts) and 24 failed in core. Kyverno's admission controller restarted over and over (6 times in
  run 24), each time right after verifying image attestations. While it restarted, its startup probe answered "tls:
  internal error" and webhook calls ended in EOF/502, so the fail-closed webhooks blocked four core Deployments.
  Its certificates, endpoints and caBundle were all fine. The runner image had changed (ubuntu-24.04 20261116 ->
  20261122: kernel 7.0.0, Docker 28.0.4). Fix: admission controller memory limit 1Gi (chart default 384Mi; request
  unchanged, policies unchanged). The report now prints Kyverno's logs, its last termination reason and its certs
  when its webhooks fail.
- Run 25 (46121453341): green; all profiles converged. Mojaloop cross-bank ok (10000 -> 9850); ACS certificate from
  the scheme CA; network tokenization on. The Hyperswitch merchant now exists (admin key -> 200). The card charge
  still failed twice:
  1. The first connector list after the merchant was created answered "API key not provided or invalid". The
     worker had already set its API key, so the retry skipped the connector step altogether. Fix: keep the key only
     once the connector exists. On 401, the connector calls fall back to the merchant's own key, and an existing
     connector counts as success.
  2. "Json deserialize error: card number invalid": the seeded test PANs (…0001, …0019, …0027) fail the Luhn
     check. Fix: Luhn-valid seeds (…0007, …0015, …0023) in scheme-sim, exchange-rails and dev-secrets. The
     rails-worker refuses a non-Luhn PAN at start.

### Run 22 result (45424562151, core,security,process,rails; 2026-11-24)
Green. The probe settled it: the router's admin key (router.env from OpenBao) and the Secret's have the same hash, and
both the real key and the default test_admin get 401 on GET /accounts/difme_marketplace. Cause (router source): the
merchant-route admin auth passes, then looks up the route's merchant; a missing merchant makes it fall back to API-key
auth, which answers 401, so "merchant not found" looks like a refused key. The worker created the merchant only on 404,
so it never did, and every later admin call failed. Fixed: create unless the lookup is 200, accept "already exists"; the
test fake models the router's 401.

### Run 21 result (45414414868, core,security,process,rails; 2026-11-24)
Green again; Mojaloop cross-bank ok again (10000 -> 9850); the channel 403 is gone (escrow bookings accepted at the
waypoint); account opening ok; ACS certificate from the scheme CA; network tokenization on. Card checkout still blocked:
Hyperswitch answers 401 to the admin key even in the right form ("Authorization: admin-api-key=<key>"), the report's
probe too, so the key value differs from the router's. The live buy timed out waiting for the charge. Next run's probe
compares a hash of the router's key (router.env from OpenBao) with the Secret's and tries the built-in default
test_admin.

### Run 20 result (45398742032, core,security,process,rails; 2026-11-24): green, Mojaloop end to end
All four profiles converged. **Mojaloop cross-bank payment works end to end:** xbank-check opened through
DifmeOpenAccount (least-privilege client), funded on-us (DifmeOnUsTransfer done), paid MSISDN 919900000001 at payeefsp
through PayerFundTransfer + the switch (success end), Fineract 10000 -> 9850. **ACS signing certificate issued by "DIFME
Card Scheme Root CA"** (scheme CA key in the security module), network tokenization on, escrow + card-settlement
accounts opened. Still failing:
- Hyperswitch admin auth: the router reads `Authorization: admin-api-key=<key>` (V2AdminApiAuth, also behind the
  merchant-route variants), not an `admin-api-key` or `api-key` header: fixed in the worker (test fake now requires it)
  and the report's probe.
- The exchange's escrow booking: PH-EE channel 403 "RBAC: access denied" at the waypoint: the realm role is in claim
  `authorities` (the client's mapper), the policy only checked realm_access.roles: now either is accepted. The live buy
  timed out (504) waiting on that booking.

### Run 19 result (45389945403, core,security,process,rails; 2026-11-24)
core, security, process converged; rails failed: the ACS crash-looped. Its log: POST http://hsm.rails.svc:8700/v1/csr/acs-sign
"connection reset by peer". Root cause: an ordering deadlock. The waypoint lived in the PH-EE app (rails wave 2) while
hsm, the ACS and scheme-sim deploy in wave 0. Without the waypoint, calls to hsm went straight to its pods (which admit
only the waypoint) and were reset, so the ACS never became healthy and wave 2 never came. Network tokenization failed
the same way (scheme-sim needs hsm for the token service's public key). Fixed: the waypoint (renamed rails-waypoint) is
defined in card-security, wave 0. Separately, the worker's Hyperswitch admin header was wrong ("admin-api-key"; the
router reads "api-key"): fixed in 1b5081d1, core image rebuilt.

### Run 18 result (45377690439, core,security,process,rails; 2026-11-24): first green run of the day
All four profiles converged. **The exchange runs on PH-EE now** ("escrow movements through Mifos PH-EE; card payments
through PH-EE DifmeCardCheckout"), after the exchange-rails restart: the live buy drove DifmeOpenAccount and
DifmeCardCheckout through the rails-worker. Money didn't move yet:
- account opening refused: "User has no authority to: ACTIVATE_CLIENT" (least-privilege role) → added ACTIVATE_CLIENT;
- the card charge: "PSP create api key refused: API key not provided or invalid" (Hyperswitch admin key);
- the ACS restarted 6x (it exits without its scheme-issued certificate) and network tokenization was off this run (the
  token service's public key, served via the security module, wasn't available): both call the security module, now
  behind the rails waypoint. Diagnostics added for run 19 (ACS current/previous logs, scheme-sim CA/NTS lines, hsm
  refusals, a direct check of the Hyperswitch admin key).

### Run 17 result (45359895795, core,security,process,rails,lakehouse; 2026-11-24)
core, security, process, **rails converged**; the notary starts from **attested key release** and witnesses evidence;
hsm keys by attestation; rails-worker up on all topics; DifmeOpenAccount completed. Findings (diagnostics worked):
- **The exchange never switched to PH-EE** (no exchange "rails:" line, no card tasks): it reads exchange-rails at start
  and nothing restarted it after the rails profile. Fixed: exchange-rails-restart Job (as exchange-evidence-restart);
  the live buy waits for that rollout.
- **On-us stalled at Local Quote:** ams failed parsing Fineract 1.16's interop reply (UnrecognizedPropertyException on
  resourceId/resourceIdentifier). Fixed: patch ph-ee-common/0003 (DTOs ignore unknown fields) + Camel Jackson setting.
- **Quote error 2001:** the payee simulator's fee was "NaN" (FEE_MULTIPLIER unset), the switch rejected it (400).
  Fixed: FEE_MULTIPLIER "0".
- **lakehouse failed:** flink-archive needs the Flink operator (streaming profile). Scale-to-zero worked as designed
  (dbt's init container: "trino ready after 3s"); dbt itself fails: Trino → Polaris OAuth "invalid_scope" (to look at in
  the lakehouse run, with streaming).

### Run 16 result (45348130568, core,security,process,rails,lakehouse; 2026-11-24)
core converged; **security failed**: the notary crash-looped ("KBS auth: Connection reset by peer") and the exchange
followed (notary unreachable at start). Cause: Trustee joined the mesh, so its caller AuthorizationPolicy finally
applied, and it matched on paths; ztunnel enforces only L4 and resets connections an ALLOW rule with paths would match.
The same mistake was in the new hsm-callers rules (ILP/CA paths). **Fixed:** Trustee's rule is L4 (hsm + notary
identities, port 8080); the hsm Service goes through the rails waypoint (ph-ee-waypoint), where the path rules are
enforced, and hsm pods accept only the waypoint. A scan finds no other selector-based policy with L7 attributes.

### Run 15 result (45331437349, core,security,process,rails,fraud; 2026-11-24)
core, security, process, **rails converged** (PH-EE healthy, Mojaloop switch + payeefsp running, rails-worker running:
**DifmeOpenAccount completed on the cluster**); live buy ok 4x; network tokenization on; hsm keys by attestation.
**Not yet shown:** card checkout through PH-EE (the report's worker pattern still matched the old start-up line, and the
exchange's rails line wasn't printed; fixed in verify-profile). **Mojaloop cross-bank failed:** the on-us funding transfer
stayed ACTIVE for 2 min; PayerFundTransfer aborted after Payee Quote (diagnostics added: flow steps with the open one,
error variables, error lines of ams/mojaloop/channel/switch/payeefsp). **fraud failed:** Tazama needs Kafka, i.e. the
streaming profile, which this run left out (memory): run fraud together with streaming.

### Run 14 result (45291141393, core,security,streaming,process,rails; 2026-11-24)
core, security, streaming, process **converged**; live buy ok four times. rails failed only on ph-ee: the ams connector
never passed its startup probe and timed out calling Fluxnova while idle (5m CPU). Cause: memory pressure by the time
rails deployed (node RAM 79%, **swap 3.8 GiB**): its JVM was swapped out. No PH-EE/mesh config changed since run 13.
Decision: the PH-EE runs use the profiles they need only (core,security,process,rails,fraud: no streaming, 2.1 GiB).
Images core+mojaloop dispatched 01:05 UTC (exchange with card flows, rails-worker, Mojaloop switch + payeefsp).

Run 3 (45026327939, core,streaming,security,rails,fraud) dispatched 13:13 UTC with the Tazama uid fix and failing-pod log capture; a check-in is scheduled.

### Run 3 result (45026327939)
core, streaming, security, rails **converged**; fraud failed only because rule D02's image was never built (committed
with [skip ci]); the other 8 Tazama pods **ran** (uid 1000 fix confirmed). fineract-service-users: "no token from
Keycloak: HTTP 000" — Keycloak was never deployed: its Argo CD Application was rejected for an invalid label
(`difme/pdf-section: "4.1/ADR-010"`). **Fixed** in render.py (labels sanitised); D02 image builds with the next images
run (services/fraud-rules changed). Next: cluster run 4 with core,streaming,security,rails,fraud after images.

### Run 2 result and fixes pushed
core, streaming, security, **rails converged**; **fraud failed**:
- Tazama pods `CreateContainerConfigError`: `runAsNonRoot` with the image's non-numeric user `node`. **Fixed**:
  `runAsUser/runAsGroup: 1000` (render.py). Needs the next cluster run.
- `fineract-service-users` CrashLoop; logs were not captured. Likely cause: the Keycloak client-credentials token
  (`service-account-fineract-admin`) maps to no Fineract user, so the first API call is 401. cluster-verify now saves
  events + logs of every failing pod (`failing-pods.txt` in the artifact) to confirm. Fix options: map the service
  account's username claim to Fineract's seed user, or seed that user in Fineract's DB.

## 3b. Crypto modules built this session (services/hsm, 37 tests, every value cross-checked; summary in ADR-026 "Progress … later")
| Area | Done (reference) | Still open |
|---|---|---|
| Keys | ceremony, generate, KCV, ZMK exchange; TR-31 **B and D** (psec interop); AES KBPK; **labelled key store** (HSM_KEYS / HSM_DEV_KEYS) | LMK rotation drill; key store rendered from OpenBao by the attested release |
| CNP | CVV2, CVV, CAVV, dCVV2; **TAVV** in scheme-sim (CAVV layout, result 3, ECI 07) | Mastercard AAV/SPA2, Amex AEVV (specs not public); attempts CAVV |
| PIN | Visa PVV generate/verify, **IBM 3624 offset** (ext), ZPK→ZPK translation (psec); **DUKPT TDES** (X9.24-1 vector); **ISO 9564 format 4** AES PIN blocks ↔ format 0 (psec) | AES DUKPT (X9.24-3; needs published vectors); PIN generation/weak-PIN list; app PIN reveal |
| Chip | ARQC/ARPC Visa CVN 10/18/22, Mastercard CVN 16/**17/20/21** (pyemv); dCVV, CVC3 | Interac; AES chip cryptograms (no open reference); TC/AAC at clearing (same function) |
| Scripts | script MAC Visa CVN 10/18/22 (pyemv); **offline PIN change** script, PIN + MAC byte-exact (pyemv) | Mastercard script formats; confidentiality-only commands |
| Messages | ISO 9797-1 alg 3 retail MAC (psec); AES-CMAC (NIST SP 800-38B vectors) | MAC verify endpoints; P2PE data encryption |
| Perso | **issuer (02) and ICC (04) certificates**, verified by jPOS's Book 2 recovery | issuer RSA key under the LMK; perso file for a card bureau |
| Service | HTTP endpoints for CAVV, CVV/CVV2, dCVV/dCVV2, CVC3, PIN (PVV, translate, ISO-4), ARQC/ARPC, script MAC, retail MAC, CMAC; **image difme-hsm, rails app card-security** (hsm + ACS) | first cluster run of card-security; callers in card-issuer (not built) |
Correction to the plan: pyemv's Visa CVN 22 is TDES (option B, common session keys), not AES.

## 4. Owner's latest asks, still open
1. **"Finish all crypto modules"** (progress in §3b): build every remaining row of `card-cryptography-plan.md` in `services/hsm` (keys/TR-31,
   CNP incl. dCVV2/AAV/TAVV, PIN incl. ISO-4/AES DUKPT/IBM 3624, chip ARQC/ARPC incl. AES CVN 22, dCVV/CVC3, issuer
   scripts, personalisation RSA, MACs/terminals), each cross-checked with psec/pyemv/published vectors, then wire the
   callers (card-issuer, scheme-sim TSP) and delete the stopgaps.
2. **ACS on EMV 3DS 2.3.1: DONE 2026-11-22** (ADR-027 "EMV 3DS 2.3.1 alignment": versions, channels incl. 3RI, PA/NPA, OTP, single-select, OOB app, decoupled, browser HTML + notificationURL, app JWE verified with jwcrypto). Remaining 3DS items are ADR-027's "Still open". Original ask for reference: 2.3.1 message fields (e.g. `messageVersion`
   2.3.1, `acsInfoInd`, `threeDSRequestorAuthenticationInfo`, `transStatusReason` codes incl. 2.3.1 additions,
   device channels 01 app / 02 browser / 03 3RI, message categories 01 PA / 02 NPA), challenge UIs: native text
   (OTP), single/multi select, out-of-band (DIFME app push with biometric), HTML; browser challenge page with
   base64url CReq/CRes and `notificationURL`; app channel JWE (ECDH-ES ephemeral key from the SDK, A128CBC-HS256 /
   A128GCM); decoupled authentication (`acsDecConInd`); 3RI; SPC/FIDO (WebAuthn) for 2.3.1 where possible; RReq/RRes
   with the DS; a DS simulator; attempts CAVV; durable challenge store.
3. **Image + manifests for hsm and ACS** (rails), mTLS AuthorizationPolicy naming callers, LMK via attested release.

## 5. Everything else pending (overall)
- **Cards:** card-issuer (CMS: debit/prepaid on Fineract savings with holds, then credit with open-to-buy, statements,
  grace, renewal), card vault, Hyperswitch JWE adapter for network tokens; credit gate parts still to run (interest,
  delinquency bucket, chargeback).
- **Lending:** loan origination on Form.io + Fluxnova + DMN + Tazama (ADR-025).
- **Fraud:** D02 end to end and its image; Tazama double counting of 3DS authentications (separate network map).
- **Payment hub:** PH-EE modernisation, rails manifests (PH-EE, Mojaloop), retire the interim Temporal hub (D1–D5).
- **Actions runs:** rails + fraud on a cluster (next run), all profiles at once (run 5), ml + fraud scorer and the
  FAIL path on a cluster, dbt lineage, dev memory halving, scale-to-zero decision after run 5.
- **PDF gaps:** §5.1 edge app, §13 deployment scenarios, rest of the §5.2 QUIC hub; README coverage matrix paths.
- **Later (owner):** migrate the authorisation switch to jPOS.
- **Owner actions:** A5, A6, C4, E1–E3; Codespaces idle timeout 30 min; retry the free arm64 VM.

## 6. Local tooling notes
JDK 25 at `/opt/jdk25` (system java is older: set JAVA_HOME); Maven/Gradle in `/opt`; Go 1.26; psec and pyemv via
pip; Docker may need `nohup dockerd` and mirror.gcr.io for Docker Hub 429s; Fineract test: `apache/fineract:latest`
(1.16.1 tag absent) with Postgres, see `ci/fineract-credit-gate.sh`.
