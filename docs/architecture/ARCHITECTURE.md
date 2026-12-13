# DIFME architecture

**DoItForMe (DIFME)** is an agentic delegation platform. A customer asks DIFME to do something for them, such as buy
something, invest, open an account or get a piece of work done.
- If DIFME's own agents can do it, they do it under a mandate the customer signed on their own device.
- If not, DIFME writes the request up as a formal task and posts it to its exchange, where other agents compete to do
  it for a fee.

Money moves only on rails that check the customer's mandate first, and work is paid for only once an independent
verifier has checked it.

This document describes the system as it is designed and built today (December 2026). It replaces the original
11-layer platform blueprint as the description of DIFME. That blueprint is still the substrate everything runs on;
how each of its components maps into the repository is in [platform-baseline.md](platform-baseline.md).

Decisions and their reasons are in [decisions.md](decisions.md) (ADR-001…040). What is built and what is still open,
ADR by ADR, is in [adr-status.md](adr-status.md). The delegation work in progress is planned in
[../plan/delegation-platform.md](../plan/delegation-platform.md).

> **Status words used below.** *Built*: code and tests in the repo. *Verified*: also passed on a cluster run.
> *Designed*: decided in an ADR, contracts and formal model written, service not built yet.

---

## 1. The idea in one picture

```mermaid
flowchart LR
    C([Customer]) -->|asks, signs mandates| APP[Bank app + wallet<br/>edge/app · edge/core]
    APP -->|intent under an open mandate| FD{Front door<br/>ADR-038}
    FD -->|DIFME can do it| IN[DIFME agents<br/>vertical packs FR-01…09]
    FD -->|DIFME can't| SC[Spec compiler<br/>drafts a TaskSpec]
    SC -->|customer signs + funds| OME[OME exchange<br/>exchange-svc]
    IN -->|closed mandates| MS[Mandate service<br/>vc-mandate-svc]
    OME -->|winning agent's work| VF[Independent verifier<br/>services/verifier]
    VF -->|attested receipt| OME
    MS -->|allowed / refused| RAILS[Rails<br/>cards · accounts · A2A · funds]
    OME -->|settle| RAILS
```

Three ideas carry the design:

1. **Mandates are signed by the human, not the agent.** Open mandates (the bounds) are signed with a key held in the
   phone's trusted execution environment, after the human sees what they sign. Closed mandates (one concrete action)
   are signed by the agent and checked against the live open mandate before anything executes.
2. **Matching and clearing are separate.** The exchange matches requests with providers and holds escrow. It does not
   judge the work it earns a fee on: an isolated verifier does that, and its receipts carry hardware-style attestation.
3. **Every part is an entity.** DIFME simulates the whole payment universe (bank, card network, acquirer, merchant,
   buying partners, real-time switch). Each part talks to the others only through its published interface, with its
   own identity and its own keys, so any part can be handed to a real company later (ADR-031).

---

## 2. The entities

DIFME hosts every party of the payment universe so it can run end to end. Each one is a separate module with its own
namespace, workload identity, mesh policy and security module.

```mermaid
flowchart TB
    subgraph DIFME_core["DIFME (operator)"]
        OME[OME exchange<br/>exchange-svc · matching engine · FIX gateway]
        MAND[Mandate & credential service<br/>vc-mandate-svc]
        CORE[Core payments<br/>cmd-svc · qry-svc · saga-orchestrator]
    end
    subgraph Bank["Issuing bank"]
        CBS[Accounts + loans<br/>Fineract]
        PHEE[Payment hub<br/>Mifos PH-EE on Fluxnova]
        CI[Card issuer host + CMS<br/>card-issuer]
        ACS[3-D Secure ACS]
        LOS[Loan origination<br/>saga-orchestrator lending]
    end
    subgraph Net["Card network"]
        SCH[Scheme switch · token service ·<br/>directory server · agent registry<br/>scheme-sim]
    end
    subgraph Acq["Acquirer / merchant PSP"]
        HS[Hyperswitch]
        ISO[ISO 8583 adapter]
    end
    subgraph Merch["Merchants"]
        SHOP[Shop]
        POS[POS terminal<br/>pos-sim]
    end
    subgraph Agents["Agents"]
        APSP[Agent PSP<br/>agent-psp]
        PART[Buying partners' agents<br/>partner-agent]
        BUY[Buyer's agent<br/>ShopBot PWA]
    end
    SW[Real-time switch<br/>Mojaloop]
    PAYEE[Other bank<br/>payee-bank]
    FRM[Fraud & risk<br/>Tazama + DIFME rules]

    BUY --> OME
    PART -->|FIX 4.4 quotes| OME
    OME --> PHEE
    SHOP --> HS --> ISO --> SCH --> CI
    POS --> ISO
    APSP --> SCH
    SCH --> ACS
    PHEE --> CBS
    PHEE --> SW --> PAYEE
    CI --> CBS
    CORE --> FRM
    PHEE --> FRM
```

| Entity in production | DIFME module | Path |
|---|---|---|
| Exchange operator (payment aggregator running OME) | `exchange-svc`, matching engine, FIX gateway, evidence chains, notary witness | `services/core/exchange-*`, `services/notary` |
| Buyer's agent app | ShopBot PWA | `pwa/discountai` |
| Buying partner's agent | partner PWA + partner agent | `pwa/discountai`, `services/scheme-sim/internal/partneragent` |
| Agent PSP (agent credential provider) | `agent-psp` | `services/scheme-sim/internal/agentpsp` |
| Acquirer / merchant PSP | Hyperswitch + ISO 8583 adapter | `vendor/hyperswitch`, `services/scheme-sim/internal/adapter` |
| Merchant | shop, POS terminal | `services/scheme-sim/internal/shop`, `services/pos-sim` |
| Card network | switch, token service, directory server, agent registry, EMV CA | `services/scheme-sim` |
| Issuer: authorisation host and card management | `card-issuer` | `services/card-issuer` |
| Issuer: 3-D Secure ACS | ACS | `services/scheme-sim/internal/acs` |
| Issuer: accounts and loans | Fineract via Mifos PH-EE | `deploy/platform/rails/fineract`, `deploy/platform/rails/ph-ee` |
| Issuer: loan origination | loan workflows | `services/core/saga-orchestrator` |
| Real-time switch | Mojaloop | `deploy/platform/mojaloop/`, `vendor/mojaloop` |
| Fraud and risk | Tazama + DIFME rules + scorer | `vendor/tazama`, `services/fraud-rules`, `services/fraud-scorer` |
| Security module per entity | `hsm` (emulated TEE, attested key release) | `services/hsm` |

Rules that follow (ADR-031):
- A module never holds another entity's credential or key.
- Modules talk only over published APIs (HTTP, ISO 8583, FSPIOP, FIX), never through a shared database or process.
- Every entity namespace has its own mesh waypoint and network fence.

---

## 3. The request lifecycle

### 3.1 In-house: a DIFME agent does it

```mermaid
sequenceDiagram
    actor H as Human (phone)
    participant W as Wallet (TEE keys)
    participant M as vc-mandate-svc
    participant A as DIFME agent
    participant R as Rail

    H->>W: review bounds (caps, counterparties, documents)
    W->>M: open mandate (JWS by holder key) + trusted-surface event + device EAT
    M->>M: schema, signature, three principals, EAT appraisal, status index
    opt step-up required (eSign, V-CIP, EDD)
        H->>M: confirm on trusted surface (human only)
    end
    A->>M: closed mandate (JWS by agent key, nonce, amount, action)
    M->>M: live status, nonce, per-order + cumulative + monthly caps, action schema
    M-->>A: allowed (amount reserved) / refused (reasons)
    A->>R: execute
    H-->>M: kill switch at any time (status list → INVALID)
```

### 3.2 Market: another agent does it

```mermaid
sequenceDiagram
    actor H as Human
    participant SC as Spec compiler
    participant X as Exchange (task machine)
    participant P as Provider agents
    participant V as Verifier (isolated)
    participant AT as Attestation

    H->>SC: request DIFME can't do in-house
    SC->>SC: draft TaskSpec, translators agree, adversarial audit
    SC->>H: show spec on trusted surface
    H->>X: sign + fund (budget pinned)
    P->>X: sealed bids + collateral bond
    X->>X: award, buyer fee and provider bond locked together
    P->>X: submit artifact
    X->>V: verify against the pinned kernel
    V-->>X: receipt (JWS + EAT)
    X->>AT: appraise EAT, kernel digest = pinned digest?
    X->>X: settle, or slash on counterexample, expiry refund can't be blocked
```

The market half is built (ADR-036…038: the TaskSpec job machine in `exchange-svc`, `services/verifier`, `spec-compiler`);
its cluster run (`ome` profile) is open. Its formal model is `specs/tla/TaskVerificationClearing.tla`. Confidential
evaluation goes through one interface, `ConfidentialEvalProvider`, whose only implementation is the local simulated
TEE (ADR-036 §6). OfferMate (ADR-042) is the consumer app on top of the FR-01 half (§3.4 and
[context-diagram.md](context-diagram.md)).

### 3.3 The bank app delegates to the market (ADR-038 B7)

The bank's accounts facade (`rails-worker`, `/bank/v1/delegation`) is the TaskSpec's buyer, but it never signs. Each
customer's own device key signs their TaskSpec, and the fee is locked on the customer's own savings account.

```mermaid
sequenceDiagram
    actor C as Customer
    participant D as Phone (wallet core, TEE key)
    participant F as Bank facade (rails-worker)
    participant SC as Front door (spec-compiler)
    participant VC as vc-mandate-svc
    participant X as Exchange (exchange-svc)
    participant CBS as Core banking (Fineract)

    D->>F: public holder key (once)
    F->>X: register the key for this customer's opaque reference
    X-->>F: kid (RFC 7638 thumbprint)
    C->>F: intent: template, parameters, bond, own open mandate
    F->>SC: draft (the facade is the buyer, the customer never names one)
    SC-->>F: audited draft: JCS bytes + digest
    F-->>C: fee ceiling, tier, findings, digest
    C->>D: tap "Sign on this device"
    D->>D: check bytes = audited digest and canonical, sign ES256 with kid
    D->>F: signed TaskSpec
    F->>VC: open mandate's holder key = kid?
    F->>X: open the task (verified under buyer#kid)
    C->>F: award, then fund from my savings account
    F->>CBS: hold the fee ceiling on the customer's account
    F->>X: fund (ceiling, digest and provider pinned)
    Note over F,CBS: a sweep every 60 s settles ended tasks
    F->>CBS: COMPLETED: release, fee to the task escrow account<br/>REJECTED: release, slashed bond to the customer<br/>EXPIRED: release only
```

Every other call checks ownership through the exchange (the task's principal must be this customer); another
customer's task answers "not found". Before an end-to-end run, the bank app needs real open mandates for this route
(today they are simulated) and the facade needs its own agent key in the emulated TEE.

### 3.4 OfferMate: buy it for me (FR-01)

```mermaid
sequenceDiagram
    actor S as Shopper
    participant OM as OfferMate app
    participant OS as offermate-svc
    participant SC as Front door
    participant X as Exchange (auction)
    participant PA as Partner agents
    participant PSP as Agent PSP + card network
    participant M as Merchant

    S->>OM: allowance (open mandate signed on the phone)
    S->>OM: ask, or paste a store link
    OM->>OS: request
    OS->>SC: route: in-house FR-01
    OS->>X: intent (no shopper card qualifies)
    PA->>X: sealed bids (yield, collateral)
    X-->>OM: ranked bids, winner, split
    S->>OM: approve on the phone (hold on the shopper's card)
    OS->>X: execute: the address goes to the winning partner only
    PA->>PSP: network credential for this purchase (partner's card mandate)
    PA->>M: buy with the partner's card
    M-->>X: order and delivery proof
    X->>X: signed evidence chain, notary-witnessed
    Note over X: after the return window: the shopper's hold is captured,<br/>the partner is repaid plus yield
```

Agents bid, buy and check; only a person approves a payment, releases an address or signs.

### 3.5 Who is calling: identity in the mesh

The task market and the front door take the caller's identity from the mesh, never from the request body.

```mermaid
flowchart LR
    RW[rails-worker<br/>bank facade] -- mTLS --> WP
    VER[verifier node] -- mTLS --> WP
    PRV[provider agents] -- mTLS --> WP
    WP[core-platform waypoint<br/>sets X-Forwarded-Client-Cert] --> EX[exchange-svc :8089]
    WP --> SCP[spec-compiler :8096]
    OTHER[direct caller] -. refused by ztunnel .-> EX
```

`exchange-svc` and `spec-compiler` admit their API ports only from the waypoint (and metrics from observability), so
no caller can forge the header. A delegating buyer (`TASKS_DELEGATING_BUYERS`, the bank facade) may register its
customers' own keys; every other buyer signs as itself.

---

## 4. Subsystems

### 4.1 OME exchange — *built, partly verified*

The exchange matches buyers' intents with buying partners and service providers. It is the core business of DIFME.

- **Kernel** (`exchange-kernel`): one pipeline for all nine verticals (ADR-020). The steps are intent, eligibility,
  ranking, collateral, a two-phase escrow hold, the rail, the fulfilment proof, the split release and reputation.
  It covers sealed-bid auctions (SBBA, 50 ms window), request-for-quotes and a central limit order book.
  - Each step appends to hash-linked, signed evidence chains.
  - The notary witnesses the chain heads.
- **Matching engine** (`exchange-matching`): Aeron Cluster with Raft replication and a deterministic log, SBE codecs,
  and an allocation-free hot path, with snapshots, replay and leader failover (ADR-032).
- **Partner access** (`exchange-fix`): buying partners quote over FIX 4.4 (Artio) through TLS on the edge gateway.
- **Rules** (`exchange-rules`): eligibility tables are authored as DMN in Fluxnova and run compiled to Java. Bid
  admission takes about 2 µs at p50 and under 50 µs at p99.
- **Durability** (`exchange-svc`): journal-first (ADR-033). Awards, fills and state go to an Aeron Archive journal;
  projectors build read models in YugabyteDB.
- **Rails** (`exchange-rails`): one port per rail, each with a simulator.
  - The escrow leg is a pre-authorisation on the buyer's card, captured at the merchant's presentment.
  - Failover to hot backups and slashing are built in.
- **Verticals** (`verticals/fr01…fr09`): buy, book, build, sell, grow, rent, run, hold, check.
  - FR-01 (buy, with buying partners) runs on the auction and CLOB.
  - FR-02…09 run on the request-for-quotes exchange.
  - FR-01 also ships as a WASI component for third parties.

### 4.2 Delegated mandates and credentials — *Phase 1.4 built*

`services/core/vc-mandate-svc` (ADR-034, ADR-039):

| Part | What it does | Status |
|---|---|---|
| JOSE | ES256 (devices) and PS256 (platform). JCS (RFC 8785) and JWK thumbprints (RFC 7638). Any other `alg` is refused. | built |
| SD-JWT | Selective disclosure (RFC 9901) with key binding. Top-level claims only. | built |
| Status list | Token Status List, 2 bits per entry (VALID, INVALID, SUSPENDED), signed `statuslist+jwt`. | built |
| Open mandates | Human-signed bounds. Three principals: human holder key, agent workload and key, platform DID. Registered only with a trusted-surface event and an affirming device EAT. | built |
| Closed mandates | Agent-signed actions. Nonce, caps and live status are decided in one transaction. Delegation chains can only narrow limits and are depth-bounded. | built |
| Kill switch | Revocation from the trusted surface; `mandates.status.v1` through the outbox. | built |
| UIDAI sandbox | Simulated issuer of Aadhaar credentials (SD-JWT and mdoc) as UIDAI publishes them, with its own issuer URL, an ES256 key in the security module, and per-credential status. | built |
| Aadhaar VC verifier (OVSE) | SD-JWT and mdoc presentations bound to this verifier and nonce, live status, purpose limits (more than the purpose needs is refused), claims sealed in the security module, signed consent and deletion receipts. | built |
| mdoc | ISO 18013-5 items, MSO and COSE_Sign1 (ES256), device signature over the OpenID4VP handover. | built |
| eSign port | Human-only, gated on a trusted-surface event; CCA eSign 3.3 XML with a mock ESP. | built |
| OpenID4VCI issuer, Sunbird RC adapter | Pre-authorized code flow, six SD-JWT VC types, Sunbird RC record keeping behind a flag. | built |

**Hard invariants**, model-checked in `specs/tla/DelegatedMandateLifecycle.tla`, with a code test mirroring each
mutant:
- **NoExecutionAfterRevocation:** nothing executes on a revoked mandate.
- **NoCapOverflow:** spending never passes the cap.
- **BoundedDelegationChain:** delegation never goes deeper than the mandate allows.
- **NoAutonomousESign:** no eSign starts without the human.
- The ADR-040 invariants: read never silently becomes write, refusals are receipted, and debits stay within headroom.

**Aadhaar rule.** A raw 12-digit Aadhaar number is never stored, logged or transmitted. The JSON Schemas refuse any
string that could carry one; only selectively disclosed claims and salted digests travel.

### 4.3 Payments core — *verified*

- **CQRS with event sourcing.**
  - `cmd-svc` takes commands with UUIDv7 idempotency and writes events plus an outbox row in one ACID transaction on
    YugabyteDB.
  - Debezium turns the outbox into CloudEvents on Kafka; `projection-svc` builds read models and `qry-svc` serves them.
- **Ledger.** TigerBeetle handles double-entry transfers with two-phase pending and post.
- **Sagas.** `saga-orchestrator` runs durable workflows on Temporal: payments, account provisioning and lending.
- **Consistency.** `consistency-router` routes reads per consistency profile; `rate-limiter` keeps CRDT counters on
  Valkey; `rehydration-svc` rebuilds caches.
- **Replay.** `replay-engine` replays deterministically, inspects and replays dead letters, and runs a Semgrep purity
  gate on command handlers.

### 4.4 Rails — *verified, some flows pending a cluster run*

| Rail | Path | Notes |
|---|---|---|
| Card-not-present | shop → Hyperswitch → ISO 8583 adapter → scheme → issuer | Tokenisation, agentic credentials, pre-auth, capture, void, extension |
| Card-present | POS terminal with chip cards (SDA/CDA, ARQC/ARPC, DUKPT PIN, P2PE) | Keys in per-entity security modules |
| 3-D Secure | Directory server, ACS, passkeys / secure payment confirmation, risk in Tazama | ADR-027 |
| Agent payments | Agent PSP, agent registry, passkey-approved mandates, RBI e-mandate rules | ADR-030 |
| Accounts | Fineract via Mifos PH-EE (BPMN on Fluxnova) | Account opening, transfers, escrow |
| Account-to-account | Mojaloop switch (FSPIOP, ILP fulfilment in security modules) | Cross-bank both ways |
| Lending | Loan origination workflows, Fineract loans | IRAC, provisioning, collections, co-lending, write-off, restructuring, reports (ADR-025) |
| Open finance (designed; rule D05 built) | FAPI 2.0 gateway, account-aggregator processing, A2A mandate rail, intent-divergence rule | ADR-040 |
| Mutual funds (built) | PH-EE A2A settlement, NACH-style SIP, RTA/KRA simulators (`mf-sim`) | ADR-035 |

Card payments are decided by fraud scoring in real time: the card is authorised only, then captured if there is no
alert, or voided on an alert or when no verdict arrives.

### 4.5 Security — *verified*

- **Keys never leave an emulated TEE.**
  - Every entity has its own security module (`services/hsm`, a jPOS-based payment HSM). Its master key is released
    only to an attested workload by a key broker (ADR-026).
  - No private key sits in a Secret, an environment variable, a disk or the repo.
- **Mesh.** Istio Ambient gives mTLS everywhere. Path rules run at waypoints, and pods admit only their waypoint.
  Cilium eBPF adds namespace fences per entity.
- **Identity.** Keycloak (OIDC) handles people and back-office users; SPIFFE IDs identify workloads.
- **Secrets and access.** OpenBao holds secrets, Warpgate gives just-in-time access, and Kyverno is the admission
  engine.
- **Supply chain.** Images are signed with cosign, with Syft SBOMs and SLSA provenance, and pulled through Harbor.
- **Attestation.** `services/attestation` is the RATS verifier: device EATs, nonce freshness and approved binaries.
  Later it will also appraise verifier nodes (kernel digests as reference values).

### 4.6 Edge: bank app and wallet — *built, Android build pending*

- **Bank app** (`edge/app`): Vue 3 on Tauri 2. It is the demo bank app, and it embeds the ShopBot and partner PWAs.
  Accounts, payees and transfers come from the bank's facade after a PKCE sign-in (the shell holds the token). Ask
  drafts market tasks at the front door, and the core signs the audited TaskSpec with the customer's key (§3.3).
- **OfferMate** (`edge/app/offermate.html`, ADR-042): the third window of the same shell (desktop, Android, web), with its
  own sign-in, `offermate_call` and the device commands an approval needs.
- **Wallet core** (`edge/core`, Rust): automerge CRDT, a simulated TEE that signs EATs, a Wasmtime rule host, an HCE
  responder and hub sync.
- **One wallet, two shells** (ADR-039): the same core runs inside the bank app and as a standalone wallet app.
  Credentials are bound to the receiving wallet's TEE key.
- **Hub** (`services/hub`, Rust/Quinn): QUIC sessions, telemetry, a gRPC bridge and a WASI plug-in host with pinned
  components.

### 4.7 Data, streaming and analytics — *verified*

- **Streaming.** Kafka 4 (KRaft, Strimzi), with Apicurio schemas, Debezium CDC, RisingWave streaming views, Flink
  jobs (fraud CEP, Iceberg archive) and KEDA lag scaling.
- **Lakehouse.** Iceberg on SeaweedFS (S3) with a Polaris catalog, Trino and dbt for analytics, Superset for
  dashboards, and OpenLineage with Marquez for lineage.
- **ML.** The fraud model is trained to ONNX, with MLflow and pgvector.

### 4.8 Back office and processes — *verified*

- **Back office** (`backoffice/`): a React shell with Module Federation, plus apps for settlements, compliance,
  analytics, cards, exchange (with a live blotter), the form builder and process studio.
- **Processes.** Forms run on Form.io, processes on Fluxnova (BPMN/DMN), and the process gateway bridges them to
  Temporal.

### 4.9 Observability and cost — *verified*

VictoriaMetrics, Grafana, Loki, Tempo, Pyroscope, Alloy and Alertmanager, with k6 for load and an SLO gate of
p99 ≤ 400 ms on canaries. OpenCost reports cost per transaction.

---

## 5. Contracts and formal verification

- **Contract-first** (`api/`): OpenAPI 3.1, AsyncAPI 3 with CloudEvents, proto3 with Buf, and JSON Schema 2020-12.
  Schemathesis runs against every OpenAPI file.
- **TLA+** (`specs/tla/`, checked in CI): Ledger, PaymentSaga, InboxOutbox, Idempotency, CrdtMerge,
  DelegatedMandateLifecycle and TaskVerificationClearing.
  - `mutants.sh` removes one guard at a time and requires TLC to find the bug.
  - Code tests mirror the same mutants.

---

## 6. Runtime and deployment

- **Everything runs remotely:** GitHub Codespaces for development, GitHub Actions for every gate, and an ephemeral
  k3d cluster for the cluster verification run.
- **GitOps.** Argo CD applications are generated from `deploy/argocd/catalog.yaml` into profiles
  (`deploy/profiles/*.txt`), so a run brings up only the layers it needs.
- **Scenarios A–D** (on-prem, cloud, hybrid, QUIC proxy chain) are generated as Kustomize overlays and OpenTofu
  modules (ADR-028). They are validated in CI but not brought up on a real site.
- **Footprint rule:** idle tools scale to zero (ADR-029), and every footprint change is measured against a recorded
  baseline.

### Licensing

Every component is OSI-licensed and free of usage limits (ADR-001, ADR-009). No vendor libraries or vendor names are
used. Where the original blueprint named a non-free component, the open replacement and its reason are recorded in
[decisions.md](decisions.md).

---

## 7. Where things stand

| Area | State |
|---|---|
| Platform substrate (11 layers) | verified on cluster runs |
| Payments core, rails, cards, 3-D Secure, lending, fraud | built; most verified, the rest waiting on cluster runs ([adr-status.md](adr-status.md)) |
| Exchange: auctions, RFQ, CLOB, FIX, clustered engine | built; CLOB and live buy verified; clustered engine run pending |
| Mandates and credentials (Phase 1) | built; `vc` cluster run open |
| Regulated flows: KYC paths, mutual funds (Phase 2) | built (ADR-035); RBI figures not yet checked against the text |
| Task market, verifier, spec compiler (Phase 3) | built (ADR-036…038), including the bank app's delegation (§3.3) and `ConfidentialEvalProvider`; `ome` cluster run open |
| OfferMate (ADR-042) | built: app, `offermate-svc`, partner side, test-signed APK; cluster run open |
| Open finance agentic layer (Workstream C) | designed; TLA+ invariants pass; fraud rule D05 built |
