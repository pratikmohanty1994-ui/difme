# DIFME delegation platform: the full plan (handoff, 2026-12-06; status updated 2026-12-13)

This is the working plan for the owner's "Symmetric Agentic Delegation Platform" brief (UIDAI ID'athon 2.0 VC/mandate
stack + an independent verification clearinghouse). It is written so that **a new session, or another person
working with Claude, can pick it up without this conversation**. Read it top to bottom once; then work from §7.

Decisions are in `docs/architecture/decisions.md` (ADR-034 … ADR-039) and summarised in
`docs/architecture/adr-status.md`. This file says **what to build, in what order, and how to know it is done**.

---

## 1. The vision (owner's words, condensed)

A truly agentic delegation platform. A customer asks DIFME to do something for them.
- If DIFME's own agents can do it, they do it under a mandate the customer signed on a trusted surface.
- If not, DIFME drafts a formal requirement (a **TaskSpec**) and posts it to the **OME exchange**, where other agents
  fulfil it for a fee. Any agent may bid, including the customer's own.
- Over time, requests grow to custom software and custom physical products.
- What makes it trustworthy is **proof of work checked like a proof assistant checks a proof** (think: the Lean kernel
  re-checking a maths proof). The verifier is an exchange component, like the matching engine, but structurally
  independent: it may run inside the exchange's cluster or be operated separately.
- Credentials (VCs) are issued inside the mobile bank app's main flows and land in the customer's edge wallet; the
  wallet is embedded in the bank app and also ships as a standalone app.

## 2. Owner decisions (dated, binding)

| Date | Decision | Where |
|---|---|---|
| 2026-12-06 | Extend **exchange-svc** with the TaskSpec job machine; **no new ome-svc** | ADR-036 §1 |
| 2026-12-06 | **Thin VC issuer** in vc-mandate-svc + **Sunbird RC adapter** behind `IssuerPort` (separate profile) | ADR-034 §6 |
| 2026-12-06 | Mutual funds settle over **PH-EE account-to-account** + a **simulated NACH-style SIP debit**; **no UPI**; MF is not a card payment | ADR-035 §2 |
| 2026-12-06 | **Everything open source (OSI), no vendor references** (no vendor names, no vendor-named libraries; open-source projects and open standards are named with their licences) | ADR-038 §4 |
| 2026-12-06 | Front door: in-house route or a TaskSpec drafted for the exchange; anyone bids, incl. the customer's own agent; verifier ships as an exchange component, inside or independent, always isolated and attested | ADR-038 |
| 2026-12-06 | Tier 1 is a **proof checker**; **Lean 4 first-class** (not deferred); every tier checks a certificate, never redoes the work | ADR-037 |
| 2026-12-06 | One holder wallet core, **embedded in the bank app and a standalone app**; VCs issued in the bank app's flows via OpenID4VCI offers | ADR-039 |
| 2026-12-06 | Demo bank app = **grow `edge/app`** (Vue 3 + Tauri 2), modelled on the open-source Mifos Mobile app (MPL-2.0) over the Fineract self-service API; built **alongside Phase 1** | `edge/README.md` |
| 2026-12-06 | Open banking/open finance agentic profile (Workstream C): FAPI 2.0 + RAR gateway, AA enclave with receipts, `A2AMandateRail`, rule-d05 | ADR-040 |
| 2026-12-06 | **UPI allowed only as labelled simulators** for agentic A2A mandates behind `A2AMandateRail` (`simulated: true` everywhere); cards and MF unchanged | ADR-040 §3 |
| earlier | Cards only on card rails; ignore UPI except the ADR-040 simulators (MF stays PH-EE A2A, not UPI) | owner |

## 3. Standing rules (must follow; violations have been rejected before)

1. **Licences:** OSI only (no BSL/SSPL/ELv2/commercial). Proprietary products may only ever be an optional plug-in
   someone else supplies, and are **not named** in the repo. Check new dependencies with `ci/licence-scan.py`.
2. **Keys:** private keys live only in the (emulated) TEE / the `services/hsm` security module released by attested key
   release. **Never** in Kubernetes Secrets, env vars, files on disk, or the repo. `ci/no-key-material.sh` and
   `ci/find-private-keys.py` enforce it. JWKs in documents are public-only (`api/jsonschema/defs.v1.json`).
3. **Aadhaar:** never store, log, or transmit a raw 12-digit Aadhaar number anywhere (services, Kafka topics, Iceberg
   tables, agent prompts). Use selectively disclosed claims (`MaskedUID`, `AgeAbove18`, …) and salted digests only.
4. **eSign:** an AI agent can **never** start a CCA eSign. Only a trusted-surface event signed by the human's device key
   (and appraised by the attestation service) can. Enforced in code and in `NoAutonomousESign`.
5. **Grounding:** before coding a standard, read its public text and pin the version in the ADR (see §10). Anything
   UIDAI or a regulator does not publish is marked `simulated`, never presented as their behaviour. Never use, quote or
   name confidential card-network documents (the public Visa Core Rules are fine).
   Reference material the owner shares for background (for example an industry deck on agentic payments, or an industry discussion paper on AI agents in account aggregation) may inform the
   design but is **never mentioned, quoted, cited or committed** in the repo; describe the ideas in our own words.
6. **Nothing runs on the owner's PC.** Everything runs in the cloud session or GitHub Actions.
7. **Git:**
   - Commit author/committer: `git -c user.name=pratikmohanty1994 -c user.email=pratikmohanty1994@users.noreply.github.com commit …`
     (the owner wants commits under their identity; a stop hook asks to re-author them as "Claude": decline it).
   - Never include model identifiers in commits or files.
   - Push: `git push -q origin main` then `git push -q origin main:claude/repo-migration-image-registry-adadro`.
   - **Never push to main while a cluster-verify runs** (Argo CD syncs from main). Pushing only the `claude/…` branch is
     safe at any time (no workflow triggers on it).
   - **One cluster-verify at a time** (repo-wide concurrency group; parallel runs once got Actions disabled).
   - `.schemathesis/` (local crash cache) is git-ignored since 2026-12-24; never force-add it. Use `[skip ci]` when no run is wanted.
   - GitHub access is `gh api` REST only (no GraphQL / `gh pr` porcelain).
   - Never use or repeat any token pasted in chat.
8. **Work style:** sequential, one step at a time, no parallel agents unless the owner asks. **Mark a step done only
   when fully done** (tests green locally *and* in CI, and on the cluster where the step says so).
9. **Local tooling:** Java `export JAVA_HOME=/opt/jdk25 PATH=/opt/jdk25/bin:$PATH; mvn -o …` from `services/core`.
   Session disk is a fixed allowance: delete big scratch build outputs (TLC `states/`, cargo `target/`) when done.

## 4. Where things stand (2026-12-13)

Per-ADR detail and test counts: [adr-status.md](../architecture/adr-status.md). Live order of work:
[next-session.md](../next-session.md). Sequence diagrams of the built flows: ARCHITECTURE.md §3.3–3.5.

| Phase / step | State | Commit(s) |
|---|---|---|
| ADR-034…040, 042 decisions; ADR-037 Tier 1 amendment (Lean 4 dropped, other OSI checkers) | done (docs) | ff1d2632, d02c1d36, 2668736a |
| 1.2 TLA+ (`DelegatedMandateLifecycle`, `TaskVerificationClearing`, Workstream C invariants) and mutants | done: CI `verify` runs TLC and `mutants.sh` (TLC 1.8.0 pinned by checksum) | dfaa5ab6, e7fb9f73 |
| 1.3 contracts (JSON Schema, OpenAPI, proto, AsyncAPI) | done: CI `verify` green | eebe416c |
| 1.4–1.7 vc-mandate-svc: SD-JWT+KB, status list, mandates, UIDAI sandbox, OVSE, eSign (human-only), OpenID4VCI issuer | done | see ADR-034 "As built" |
| 1.8 vc cluster profile, `ci/vc-check.py`, k6 closed-mandate load | done: cluster run 48927188327 (closed-check p99 22 ms, k6 p99 48 ms) | see ADR-034 |
| 1.9 holder wallet in the bank app; OpenID4VP; PKCE sign-in | built; bank app OpenID4VP screens and Android hardware keys open | see ADR-039 |
| Phase 2: KYC routes, MF simulators, `mf-invest` pack, standalone wallet, bank app Invest/KYC | built 2026-12-11; RBI figures not yet checked against the text | see ADR-035 |
| Phase 3: TaskSpec job machine, registries, `services/verifier` tiers 1–4, receipt appraisal, front door + adversarial audit, rule D04 | built 2026-12-11/12; MCP/A2A intake 2026-12-24; open: `ome` cluster run | see ADR-036/037/038 |
| B7: bank app delegates to the market (device-signed TaskSpecs, fee held on the customer's savings account) | B7a–B7c built 2026-12-13, B7d `ci/ome-check.py` 2026-12-24 (passed locally); open: the `ome` run | 628a74dc, 40c9b689, b9a8ae14, 1cdf3841 |
| Phase 4 (D): `ConfidentialEvalProvider` SPI with the local simulated TEE | done | e5cbadff |
| Phase 4: task settle within 400 ms | measured in `ci/ome-check.py` by the exchange's own timer (`difme_task_settle`), since only the verifier can sign receipts, so k6 cannot make them; 20 of 20 locally; open: the `ome` run | — |
| Workstream C (ADR-040) | C1–C6 built 2026-12-13/24; cluster run open | see ADR-040 |
| ADR-042 OfferMate (FR-01 consumer app on the whole backend) | built 2026-12-12/13; `offermate` cluster run open | see ADR-042 |

**Immediately next** (details in next-session.md): (1) `offermate` profile cluster run; (2) B7 end to end: a real
open mandate from the bank app (A6) and a facade agent key in the emulated TEE, then the `ome`
run (`ci/ome-check.py`, built 2026-12-24); (3) Workstream C: the `openfinance` cluster run;
(4) the vc profile run with the bank app flows (A2–A7).

## 5. Architecture at a glance

```
 customer ──► bank app (edge/app, Vue+Tauri) ──► embedded wallet (edge/core, Rust: TEE keys, VC store, OID4VCI client)
                │  Ask DIFME                         ▲ credential offers (in-process / openid-credential-offer://)
                ▼                                    │
         front door (ADR-038) ── in-house ──► vc-mandate-svc: open/closed mandates, status list, eSign (human-only),
                │                              OVSE (Aadhaar VC verify), OID4VCI issuer, UIDAI sandbox
                │                                      │ closed mandates checked before anything executes
                │                                      ▼
                │                              rails: Fineract / PH-EE A2A / card rails / MF simulators
                └─ market ──► spec-compiler (draft TaskSpec, translators agree, Z3 adversary) ─► customer signs+funds
                                      ▼
                              exchange-svc task/ (OPEN→FUNDED→SUBMITTED→COMPLETED|REJECTED|EXPIRED, dual lock,
                              sealed bids, nonces, hooks except expiry, registries, MCP/A2A intake)
                                      │ submit artifact                    ▲ receipt (JWS + EAT), appraised
                                      ▼                                    │
                              services/verifier (Rust; own namespace/identity; no escrow access):
                              Tier 1 Lean 4/Z3/TLC · Tier 2 sandbox · Tier 3 policy/VCs/transcripts · Tier 4 saga
                                      │ EAT appraisal
                                      ▼
                              services/attestation (RATS; reference values = kernel digests)
```

Formal models: `specs/tla/DelegatedMandateLifecycle.tla` (front half) and `TaskVerificationClearing.tla` (market half).
Every implementation step below names the invariant it must respect; add a code test that mirrors each mutant in
`specs/tla/mutants.sh` (the bug the invariant forbids must fail a unit test too).

## 6. Repository map for this work

| Path | What | State |
|---|---|---|
| `specs/tla/` | the two specs + `mutants.sh` | written |
| `api/jsonschema/` | mandate/task/receipt schemas, `check.sh`, `examples/{valid,invalid}` | written |
| `api/openapi/vc-mandate.openapi.yaml`, `taskspec.openapi.yaml` | REST contracts | written |
| `api/proto/difme/verifier/v1/verifier.proto` | verifier gRPC | written |
| `api/asyncapi/difme.asyncapi.yaml` | + `mandates.status.v1`, `kyc.stepup.v1`, `tasks.events.v1` | written |
| `edge/app/src/bank.ts`, `views/*` | demo bank app + simulation | written |
| `services/core/vc-mandate-svc/` | Quarkus service | built (1.4–1.7), OpenID4VP verifier 2026-12-11 |
| `services/hsm/` | add ES256 JWS signing + key handles for issuer/status-list keys | built (1.4); per-service key owners since |
| `edge/core/src/vc/` | wallet: store, OID4VCI client, SD-JWT+KB presentation | built (1.9), OpenID4VP and `sign_task_spec` since |
| `deploy/platform/vc/`, `deploy/profiles/vc.txt`, `ci/vc-check.py` | cluster | built (1.8); cluster run passed 2026-12-12 |
| `services/core/rails-worker`, `processes/ph-ee/DifmeOpenAccount-*.bpmn`, `saga-orchestrator/kyc/` | KYC paths; rails-worker also the bank app's delegation facade (B7b) | built (Phase 2, B7b) |
| `verticals/mf-invest/`, `services/scheme-sim/internal/mf/` | MF vertical + RTA/KRA/order-routing sims | built (Phase 2) |
| `services/core/exchange-svc/.../task/` | TaskSpec job machine | built (Phase 3); delegating buyers (B7a) |
| `services/core/spec-compiler/` | drafting + adversarial audit + front door | built (Phase 3) |
| `services/verifier/` | Rust clearinghouse | built (Phase 3: tiers 1–4, `ConfidentialEvalProvider`) |
| `services/fraud-rules/rule-d04/` | `difme-agent-integrity` | built (Phase 3) |
| `edge/app/src/delegation.ts`, `views/TaskDelegation.vue` | bank app: draft, sign on the device, award, fund, receipts | built (B7c) |
| `services/fraud-rules/rule-d05/` | `difme-intent-divergence` (ADR-040 C4) | built; configured with C3 |
| `services/core/offermate-svc/`, `edge/app/src/offermate/` | OfferMate (ADR-042) | built; cluster run open |

## 7. The steps

Each step: build → unit tests → local checks → commit → (push when allowed) → CI green → mark done. Steps marked
**cluster** also need a cluster-verify run with the named profiles.

### Phase 1 — VC and mandate stack (ADR-034, ADR-039)

**1.4 vc-mandate-svc core** (`services/core/vc-mandate-svc`, add `<module>` to `services/core/pom.xml`; follow
`exchange-svc` for Quarkus setup, health, OTel, outbox/inbox from `common`).
- `jcs/` RFC 8785 canonicalisation, written in DIFME. Tests: the RFC 8785 appendix examples (numbers, strings,
  key ordering).
- `sdjwt/` RFC 9901: issue (salted disclosures, `_sd`, `_sd_alg: sha-256`, decoys), present (choose disclosures),
  Key Binding JWT (`typ: kb+jwt`, `sd_hash`, `nonce`, `aud`, `iat`), verify. Written in DIFME on **Nimbus JOSE+JWT
  (Apache-2.0)**. Tests: RFC 9901 examples as vectors; tampered disclosure, wrong `sd_hash`, replayed nonce refused.
- `delegation/` `DelegationChain` interface; implementation per draft-ietf-oauth-delegate-sd-jwt-00 (re-read the
  current draft first; if it changed, follow it and update ADR-034). Depth limit from the open mandate
  (`BoundedDelegationChain`).
- `status/` Token Status List (draft-ietf-oauth-status-list-21 wire format: JWT `typ: statuslist+jwt`, claim
  `status_list {bits, lst}`, `lst` = ZLIB/DEFLATE + base64url, values 0 VALID / 1 INVALID / 2 SUSPENDED; referenced as
  `status.status_list.{idx,uri}`). Index allocation persisted; `GET /status/{listId}`.
- **Signing keys in the hsm:** add to `services/hsm` an ES256 key type and `/v1/jws/sign` (key handle + JWS signing
  input → signature) plus `/v1/jws/public-key`; keys generated inside, released only by attested key release (same as
  today's PS256 keys). vc-mandate-svc holds **no** private key.
- `mandate/`: `POST /v1/mandates/open` (verify the JWS with the holder key; verify the trusted-surface event JWS and
  appraise its device EAT via `services/attestation`; validate against `difme.mandate.open.v1`; allocate status idx);
  `POST /v1/mandates/{id}/closed` (cnf signature, chain depth, **live** status — never a cache
  (`NoExecutionAfterRevocation`), nonce uniqueness, per-order + cumulative cap with a reservation
  (`NoCapOverflow`), action schema); `POST /v1/mandates/{id}/revoke` (surface event only). JSON Schema validation with
  an Apache-2.0 validator (record it in ADR-034). Publish `mandates.status.v1` through the outbox.
- Tests mirror the mutants: cached status, no per-tx cap, no cumulative cap, deep chain, stranger acts → each refused.
- Done when: `mvn -o test` green; OpenAPI served routes match `api/openapi/vc-mandate.openapi.yaml`.

**1.5 UIDAI sandbox + OVSE verifier + Aadhaar guard** — done 2026-12-06 (see ADR-034 "As built (Phase 1.5)")
- **First read** UIDAI's Aadhaar SD-JWT spec, Aadhaar mDoc spec and the OVSE Playbook (URLs in §10); write down the
  claim names, `vct`, status endpoint and error codes they publish, in ADR-034.
- `uidai/` deterministic mock issuer (keys in the hsm), status endpoint, published error codes; unpublished behaviour
  marked `simulated`.
- `ovse/`: `POST /v1/ovse/presentations` for `dc+sd-jwt` and `mso_mdoc` (COSE_Sign1 MSO, value digests; Jackson CBOR
  Apache-2.0); purpose-limited claims; consent receipt; `DELETE /v1/ovse/consents/{id}` → signed deletion receipt.
- Guard: a Semgrep rule in `policies/semgrep/` for 12-digit Aadhaar patterns in code/log statements (exclude
  `api/jsonschema/examples/invalid/`, which holds made-up numbers on purpose); a unit test that logs and outbox payloads
  never match `(^|\D)[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}(\D|$)`.

**1.6 CCA eSign port + mock ESP (human-only)** — done 2026-12-06 (see ADR-034 "As built (Phase 1.6)")
- `esign/` port; InputHash = SHA-256 of the open mandate's JCS form; mock ESP returns a PKCS#7 signed by an hsm key
  (marked mock: no ESP licence). `POST /v1/mandates/{id}/esign` only with a fresh, unconsumed trusted-surface event;
  a call authenticated as an agent workload → 403 (`NoAutonomousESign`). Re-read the public CCA eSign API 3.3 /
  Remote 1.1 texts first for field names.

**1.7 Issuer (OpenID4VCI 1.0) + IssuerPort + Sunbird RC adapter** — done 2026-12-06 (see ADR-034 "As built (Phase 1.7)")
- Endpoints exactly as `vc-mandate.openapi.yaml` (field names already checked against the final spec: offer with
  `urn:ietf:params:oauth:grant-type:pre-authorized_code` + optional `tx_code`; `POST /oid4vci/nonce` → `c_nonce`,
  `Cache-Control: no-store`; credential request with exactly one of `credential_identifier` /
  `credential_configuration_id` and `proofs.jwt[]` (`typ: openid4vci-proof+jwt`); response `credentials[].credential`,
  or 202 `transaction_id` + `interval`; deferred; notification with `credential_accepted|failure|deleted`).
  Re-read Appendix F.1 (proof types) before coding the proof check — it was not read verbatim yet.
- Credential types (`format: dc+sd-jwt`): `BankAccountVC`, `MutualFundFolioVC`, `SIPMandateVC`,
  `ExecutedAgreementVC`, `DeliverableVC`, `WorkAttestationVC` (Ricardian `_sd` clauses, `relatedResource` = SHA-256 of
  the archived PDF, `evidence`, live status).
- `IssuerPort` with the built-in issuer; `SunbirdRcAdapter` behind a flag, run only in its own profile (its full stack
  does not fit beside the others on the 16 GB runner). DigiLocker push/pull is a port with a mock.

**1.8 Cluster (cluster)** — *done: image, manifests, profile, `ci/vc-check.py`, Schemathesis in `core-services.yml`, k6 closed-mandate load. Cluster run 48927188327 (2026-12-12) passed: 200 closed checks p99 22 ms, k6 900/900 at 20/s p99 48 ms, no Aadhaar-shaped value in the logs (the earlier run 48875062462 found a check-order bug, fixed).*
- Image (Dockerfile.jvm pattern), `deploy/platform/vc/` manifests (namespace, Istio ambient AuthorizationPolicy
  principals `difme.local/ns/<ns>/sa/<sa>`, Cilium fences, ConfigMaps; no key material), `deploy/profiles/vc.txt`,
  Argo app via `deploy/argocd/render.py`.
- `ci/vc-check.py` (called from `ci/verify-profile.sh` for the vc profile): issue → present with KB → verify → revoke →
  presentation refused; eSign refused without a surface event and refused for an agent identity; grep the service logs
  and `mandates.status.v1` payloads for the Aadhaar pattern (must be none).
- One cluster-verify with `core,security,vc` (only when no other run is active). Schemathesis on
  `vc-mandate.openapi.yaml` (add to `core-services.yml` next to the exchange one); k6 p99 ≤ 400 ms on closed-mandate
  check.

**1.9 Wallet + bank app wiring (ADR-039)** — *built 2026-12-06 (ADR-039 as built). Moved to Phase 2: the Fineract gateway `BankApi` (it needs the self-service user that account opening creates) and issuance in the main flow (the flows are Phase 2's).*
- `edge/core/src/vc/`: encrypted credential store under a TEE key; holder keys made in the TEE (`tee.rs`); OID4VCI
  client (offer → token → nonce → proof JWT → credential); SD-JWT+KB presentation with per-claim choice; tests against
  vc-mandate-svc's issuer in a local run.
- Tauri: a `bank_call` command like `exchange_call` with an allow-list (`/fineract-provider/api/v1/self/…`,
  `/v1/mandates…`, `/v1/ovse…`, `/oid4vci/…`, `/v1/tasks…`) and the wallet commands; `edge/app/src/bank.ts` gets a
  gateway implementation of `BankApi` (the Fineract mapping helpers are already there and tested); the simulation stays
  for browser/tests. Trusted-surface events signed by the core's TEE key (`surfaceEvent` today is simulated).
- Issuance in the main flow: account opened / mandate e-signed → offer → embedded wallet stores it → "Credentials"
  screen in the app.

### Phase 2 — regulated flows (ADR-035, ADR-039) — **own plan checkpoint with the owner first**

*Built 2026-12-11 (ADR-035 and ADR-039 "As built (Phase 2)"): KYC routes as a Temporal workflow (`saga/kyc/`,
`/v1/kyc/applications`), MF simulators (`scheme-sim/internal/mf`, `mf/mf-sim`, `ci/mf-check.py`), the `mf-invest` mandate
pack (Rego), the standalone wallet shell, and bank app sign-in, Invest and the KYC card. The RBI figures are not yet
checked against the text (primary PDF not reachable from here). Cluster check: one cluster-verify with core, security,
rails and vc.*

- Read and cite: RBI KYC Directions 2025 (paths, caps, timers), SEBI MF / execution-only circulars. Numbers not yet
  checked against the text are marked so in code.
- **Account opening** (`DifmeOpenAccount` retrofit): mandate `AccountOpenMandate`; Aadhaar VC claims + PAN/CKYCR mock
  adapter; three paths as Temporal signals in `saga-orchestrator/kyc/`: `FULL_KYC_VCIP` (eSign + V-CIP officer signal
  before activation), `CAPPED_OTP_EKYC` (ledger caps + 365-day upgrade timer, freeze on breach/expiry),
  `NON_F2F_EDD` (only after V-CIP offered; high risk; first credit from own KYC'd account). Result: `BankAccountVC`
  offered into the wallet. Events on `kyc.stepup.v1`.
- **Mutual funds** (`verticals/mf-invest`): RTA, KRA (`KYC Validated`) and MF order-routing simulators in
  `services/scheme-sim/internal/mf/` (Go); mandate bounds `allowed_categories`, `max_sebi_riskometer`,
  `max_expense_ratio_bps`, `max_order_minor`, `monthly_cap_minor`, `locked_nominee_hash` (refused without them);
  trigger = simulated account-aggregator salary/drift event; settlement = PH-EE A2A into a simulated AMC collection
  account in Fineract; SIP = simulated NACH-style debit mandate; allotment mints `MutualFundFolioVC`/`SIPMandateVC`.
- **Standalone wallet shell** (ADR-039): Tauri app with only the wallet screens, `openid-credential-offer://` deep link
  and QR intake; Android build instructions in `edge/README.md`.
- Bank app screens for each flow (KYC step-ups, MF orders/folios, SIP).

### Phase 3 — the market and the clearinghouse (ADR-036, ADR-037, ADR-038) — **own plan checkpoint first**

*Built 2026-12-11/12 (ADR-036/037/038 "As built"): the job machine, registries, `services/verifier` tiers 1–4 with
attested receipts and appraisal, the front door with the adversarial audit, rule D04. B7 (the bank app delegating
to the market) built 2026-12-13 through B7c. MCP + A2A intake built 2026-12-24. B7d built 2026-12-24. Bank app limit built
2026-12-24. Open: the `ome` cluster run (Tier 4 is schema and saga only, by ADR-037).*

- **TaskSpec job machine** in `exchange-svc` (`task/` package) per `taskspec.openapi.yaml` and
  `TaskVerificationClearing.tla`: funding pins expected budget + spec digest (drift → 409); dual lock (buyer fee +
  provider bond as two pending legs in one ledger batch, TigerBeetle linked transfers where the ledger is used:
  `EscrowConservation`); sealed bids on the kernel `BidBook`; explicit nonces; hooks on every transition **except the
  expiry refund** (`NonHookableExpiryLiveness`; expiry timer); receipts only from the verifier identity with an
  affirming EAT and the pinned kernel digest (`NoSettlementWithoutAffirmedReceipt`); counterexample → refund + bond
  forfeit in one batch (`AtomicSlashingOnCounterexample`). Events on `tasks.events.v1`.
- **Registries** (YugabyteDB, archived to Iceberg): identity (agent cards: SPIFFE ID, MCP/A2A endpoints, tiers,
  platform DID), reputation (payment-proof-gated, value-weighted EWMA, no self-feedback), validation (receipt hashes,
  appraisal logs). Optional ERC-8004/8183 mirror adapter, never in the settlement path.
- **MCP + A2A intake** for outside agents (discovery, TaskSpec submission, sealed bids, status).
- **spec-compiler** (`services/core/spec-compiler`): drafts `difme.task.spec.v1` (JCS) from intent; several
  independent translators must agree on the formal constraints; Z3 (MIT) adversary searches for a cheap/degenerate
  deliverable; counterexamples go to the customer before signing. Hosts the **front door** (ADR-038 §1: capability
  check against packs + identity registry; in-house vs market; never silently dropped) unless the checkpoint decides
  otherwise.
- **services/verifier** (Rust; `difme.verifier.v1`): deployable inside the exchange cluster or independently; own
  namespace + workload identity; no escrow/order-book access; key made in its isolated runtime; EAT on every receipt;
  multi-verifier quorum when the TaskSpec asks. Tiers built in this phase:
  - Tier 3 policy: Rego → Wasm (`opa build -t wasm`, OPA Apache-2.0, build time) run by Wasmtime; issuer VCs; signed
    API transcripts; agent-integrity score.
  - Tier 2 sandbox: Wasmtime or a rootless container; artifact digest; holdout tests decrypted inside, hash = the
    TaskSpec's `plaintext_merkle_root`; public + hidden tests; evidence bundle (build log, CycloneDX SBOM via Syft,
    summary, counterexample witness hash).
  - **Tier 1 proof checker**: Lean 4 kernel re-checks a submitted proof (no `sorry`, no new axioms), Z3 checks
    unsat proofs/models, TLC checks a pinned spec. If the Lean image is too large for the runner, it runs as its own
    verifier node, not dropped.
  - Move today's in-process `exchange-svc/fulfil/Verifiers` into Tier 3 kernels.
- `services/attestation`: appraisal of verifier EATs with kernel digests as reference values.
- Tazama `services/fraud-rules/rule-d04` `difme-agent-integrity` (wash bidding, buyer–provider links, velocity,
  evaluator anomaly rates).
- Bank app: Ask DIFME wired to the front door; task status, bids, receipts, refunds.

### Workstream C — open banking / open finance agentic layer (ADR-040) — after Phase 1.4–1.7, own plan checkpoint first

*C1–C6 built 2026-12-13/24 (ADR-040 "as built"). Open: the cluster run, and C2's conformance suite through the verifier.*

Done: the TLA+ invariants and mutants. In order:
- **C.1 `services/core/open-finance-gw`** (Quarkus):
  - FAPI 2.0: PAR, PKCE, DPoP or mTLS, RFC 9421 message signatures;
  - RAR `authorization_details` types `account_read`, `payment_initiation`, `service_initiation`;
  - Grant Management, where read→write needs a fresh trusted-surface RAR (mirror `Escalate` in the spec);
  - the canonical balance schema `api/jsonschema/difme.balance.v1.json`.

  Tests: a write on a read grant is refused; a DPoP proof replay is refused.
- **C.2 `services/core/aa-confidential-svc`** (ADR-040 §2). AA stays read-only.
  - The consent's signed `processing` section (agent classes, processing vocabulary, retained derivatives and their
    TTL, forbidden transforms), bound by a passkey assertion. Schema `difme.aa.consent.processing.v1.json`.
  - Agent class register: a manifest VC (served institutions countersign, MCP servers with image digests, model binding,
    `permitted_children`, certification status, side effects `derive_only` or `internal_action`).
  - Simulated enclave runtime: decrypt, check consent and class before every action, observe MCP calls, re-encrypt
    the retention copy.
  - Receipts `Delivery`/`Read`/`System`/`Refusal`/`Termination`/`Expiry`/`Deletion`, chained. A handle-keyed receipt
    registry and a plain-language customer receipt for the bank app.
  - Tests:
    - revoke → the next action yields a RefusalReceipt;
    - revoke mid-workflow → TerminationReceipt;
    - a class not in the consent → refused before any tool call;
    - a child outside `permitted_children` → refused;
    - a receipt chain with a gap → rejected.
- **C.3 `A2AMandateRail`**:
  - port in `exchange-rails`; cVRP limits plus `GET …/headroom`;
  - single-block multi-debit (block, partial debits, auto-release on expiry; conservation test);
  - service-initiation verb schemas `difme.service.initiation.*.v1.json`;
  - UPI recurring-mandate and single-block simulators in `services/scheme-sim/internal/upisim`, every message
    `simulated: true`.
- **C.4 `services/fraud-rules/rule-d05`** `difme-intent-divergence`:
  - signed intent vs instruction distance, velocity vs policy, payee/device/agent change → `STEP_UP_REQUIRED`;
  - the hold is released only by a trusted-surface confirmation, or refused on expiry.
- **C.5 bank app permissions dashboard** (`edge/app/src/views/PermissionsView.vue`):
  - consents, grants and mandates with mode, limits, headroom and last use;
  - one-tap revoke;
  - the receipt audit trail. Vitest tests.
- **C.6** add the new services to a profile, extend the cluster check, and run one cluster-verify.

### Phase 4 — breadth (own plan checkpoint first)

*Tier 4 schema + saga built 2026-12-12; `ConfidentialEvalProvider` built (e5cbadff); Syft SBOMs ship with every
image and Tier 2 evidence bundle. Open: task-settle time on a cluster (in `ci/ome-check.py`), the ERC-8004/8183 mirror (off by default).*

- Tier 4 physical: schema + Temporal saga (CAD tolerance → signed metrology/IoT logs → accredited inspector VC →
  bonded challenge window, slashing on counter-evidence).
- `ConfidentialEvalProvider` SPI with only the local simulated TEE implementation.
- Optional ERC-8004/8183 mirror adapter (off by default).
- Performance and supply chain: k6 p99 ≤ 400 ms on mandate verify and task settle; Syft SBOM in every image and
  evidence bundle; Playwright flows on the bank app.

## 8. How to run the checks

```bash
# TLA+ (TLC v1.8.0 jar; CI downloads it the same way)
curl -fsSL -o /tmp/tla2tools.jar https://github.com/tlaplus/tlaplus/releases/download/v1.8.0/tla2tools.jar
TLA_JAR=/tmp/tla2tools.jar bash specs/tla/check.sh && TLA_JAR=/tmp/tla2tools.jar bash specs/tla/mutants.sh
rm -rf specs/tla/states                                    # TLC leaves state dirs; they fill the disk

# Contracts
npm i --no-save --prefix /tmp/ajv ajv-cli@5.0.0 ajv-formats@3.0.1 && AJV=/tmp/ajv/node_modules/.bin/ajv bash api/jsonschema/check.sh
npx -y @stoplight/spectral-cli@6.14.2 lint --ruleset api/openapi/.spectral.yaml --fail-severity error api/openapi/*.openapi.yaml
#   AsyncAPI: CI uses asyncapi/cli in docker; locally @asyncapi/parser@3.4.0 + @asyncapi/avro-schema-parser@3.0.24
#   (register the Avro parser, or the existing Avro payloads fail to parse)

# Bank app
cd edge/app && npm test && npx vue-tsc --noEmit
#   phone screenshots: vite build to a scratch dir, serve it, Playwright with devices['Pixel 7'] (light + dark)

# Java services
cd services/core && export JAVA_HOME=/opt/jdk25 PATH=/opt/jdk25/bin:$PATH && mvn -o -q -pl vc-mandate-svc -am test

# Cluster (one at a time; never push main while it runs)
gh api -X POST repos/pratikmohanty1994-ui/difme/actions/workflows/cluster-verify.yml/dispatches \
  -f ref=main -f 'inputs[profiles]=core,security,vc'
```

## 9. Risks and open questions

- **dSD-JWT draft churn**: draft-ietf-oauth-delegate-sd-jwt is -00; keep the chain behind `DelegationChain`.
- **UIDAI specifics**: implement only what UIDAI publishes; mark the rest `simulated`.
- **eSign**: mock ESP only; real ESPs need a licence and are out of scope.
- **Lean 4 image size** on the 16 GB runner: measure; separate verifier node if needed.
- **Runner memory**: Sunbird RC never shares a cluster run with the other profiles.
- **Two wallets on one phone**: credentials are bound to the receiving wallet's TEE key; moving one = re-issuance.
- Open from earlier work (not this plan): lending penal-charge and report-502 root causes, 3DS ARes "U" root cause
  (diagnostics added, awaiting run 47627314016); deployed hub loads no WASI plug-ins (ADR-016 proven only by tests).

## 10. Sources to read before coding (pin versions in the ADRs)

- SD-JWT: RFC 9901 — https://www.rfc-editor.org/info/rfc9901
- Delegation: https://datatracker.ietf.org/doc/draft-ietf-oauth-delegate-sd-jwt/
- Token Status List: https://datatracker.ietf.org/doc/draft-ietf-oauth-status-list/ (-21 read 2026-12-06)
- OpenID4VCI 1.0 (final 2025-09-16): https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html
  (§4.1.1, 7, 8.2, 8.3, 9, 11, 12.2 read verbatim 2026-12-06; Appendix F.1 not yet)
- OpenID4VP 1.0 and HAIP 1.0 (openid.net/specs) — read before the presentation/verifier work
- JCS: RFC 8785 — https://www.rfc-editor.org/info/rfc8785
- UIDAI: Aadhaar SD-JWT spec — https://docs.uidai.gov.in/readme/verifiable-credential-specifications/aadhaar-sd-jwt-specifications ;
  Aadhaar mDoc spec — https://docs.uidai.gov.in/readme/verifiable-credential-specifications/iso-18013-5-aadhaar-mdoc-specs ;
  OVSE Playbook — https://www.uidai.gov.in/images/OVSE_Playbook.pdf
- CCA eSign API 3.3 / eSign Remote API 1.1 (cca.gov.in)
- RFC 9334 (RATS), EAT (RFC 9711)
- RBI KYC Directions 2025; SEBI MF / execution-only circulars (Phase 2)
- Mifos Mobile (MPL-2.0) for bank-app screen flows: https://github.com/openMF/mifos-mobile
