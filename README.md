# DoItForMe (DIFME)

**An agentic delegation platform: a discovery and verification engine.** It finds who can do a job best, keeps the agent
inside limits a person signed, and checks the result. When it also runs the agent, it carries out the job as well.

You ask DIFME to do something for you: buy something, book a trip, invest, open an account, get a piece of work done.
- If DIFME's own agents can do it, they do it under a mandate you signed on your own phone.
- If not, DIFME writes your request up as a formal task and puts it on its exchange, where other agents compete to do
  it for a fee.

Money moves only on rails that check your mandate first, and work is paid for only after an independent verifier has
checked it.

To run end to end, DIFME simulates the whole payment universe with open-source systems: an issuing bank, a card
network, an acquirer, merchants, buying partners and a real-time switch. Each part is a separate entity with its own
identity and keys, so any of them can later be replaced by a real company.

📐 **Architecture:** [docs/architecture/ARCHITECTURE.md](docs/architecture/ARCHITECTURE.md) (with sequence diagrams for each
flow) · **Context:** [docs/architecture/context-diagram.md](docs/architecture/context-diagram.md) · **Branching and CI:** [docs/branching.md](docs/branching.md) · **Technologies:** [docs/technology.md](docs/technology.md) ·
**Decisions:** [docs/architecture/decisions.md](docs/architecture/decisions.md) ·
**Status:** [docs/architecture/adr-status.md](docs/architecture/adr-status.md) ·
**Docs index:** [docs/README.md](docs/README.md)

![DIFME overview](docs/architecture/diagrams/overview.png)

<sub>Diagram source: [overview.mmd](docs/architecture/diagrams/overview.mmd)</sub>

## What is in the box

| Area | What it does | Where |
|---|---|---|
| **OME exchange** | Sealed-bid auctions, request-for-quotes and a limit order book. Buying partners quote over FIX. Escrow, collateral, slashing and reputation. Matching runs on Aeron Cluster with Raft replication. | `services/core/exchange-*` |
| **Mandates and credentials** | Human-signed open mandates and agent-signed closed mandates, SD-JWT credentials, a status list and a kill switch | `services/core/vc-mandate-svc` |
| **Task market and verifier** | Buyers fund TaskSpecs; providers bid sealed; an isolated verifier checks the work (SMT/SAT proofs, TLA+ models, WASI sandbox, Rego policies, physical-inspection saga) and signs EAT-bound receipts that are appraised before escrow settles. The front door drafts and audits each spec with Z3 and cvc5. | `services/core/exchange-svc` (task), `services/core/spec-compiler`, `services/verifier` |
| **CrestMate and wallet** | The bank app for "grow it for me" (FR-05): accounts, mutual funds, account opening, work given to the exchange. Vue 3 + Tauri 2 app with a Rust wallet core: TEE keys, CRDT sync, WASI rules, credentials, task delegation signed on the device | `edge/` |
| **OfferMate** | The consumer app: "buy it for me" (FR-01), "book it for me" (travel, stays, movies, dining, cabs, trips) and "pay it for me" (recharges and bills; ADR-047, ADR-052). The shopper's agent and the buying partner's agent on the whole backend (desktop, Android, iPhone, web) | `services/core/offermate-svc`, `edge/app/src/offermate` |
| **Website** | Public site any company can run under its own name and logo by changing one file (ADR-044) | `website` |
| **Payments core** | CQRS with event sourcing, an outbox to Kafka, a TigerBeetle ledger and Temporal sagas | `services/core/` |
| **Rails** | Card scheme (ISO 8583), card issuer, 3-D Secure ACS, POS terminal, agent PSP, Hyperswitch, Fineract, Mifos PH-EE, Mojaloop | `services/scheme-sim`, `services/card-issuer`, `services/pos-sim`, `deploy/platform/rails` |
| **Lending** | Loan origination, IRAC and provisioning, collections, co-lending, write-off, restructuring | `services/core/saga-orchestrator` |
| **Fraud** | Tazama with DIFME rules and an ONNX scorer. Card payments are captured only when fraud scoring finds no alert. | `vendor/tazama`, `services/fraud-*` |
| **Security** | A security module per entity (emulated TEE, attested key release), Istio Ambient mTLS, Cilium fences, Keycloak, OpenBao | `services/hsm`, `services/attestation`, `deploy/platform/security` |
| **Data** | Kafka (KRaft), Debezium, RisingWave, Flink, an Iceberg lakehouse, Trino, dbt, Superset | `deploy/platform/streaming`, `deploy/platform/lakehouse`, `analytics/` |
| **Back office** | Micro-frontends for settlements, compliance, analytics, cards and the exchange blotter, plus the form and process studio | `backoffice/` |
| **Verification** | TLA+ specs with mutation tests; proof checkers in the task verifier (Z3, cvc5 with Carcara, drat-trim, TLC, Apalache); remote attestation (EAT receipts, appraisal); contract tests (Schemathesis); k6 SLO gate; Playwright | `specs/tla`, `services/verifier`, `services/attestation`, `tests/` |

## Running it

Everything runs remotely: a GitHub Codespace for development and GitHub Actions for every gate. Nothing needs a local
machine.

```bash
make cluster                 # k3d cluster + Argo CD inside the Codespace
make up PROFILE=core         # ingress, security, cache, database, temporal, core services
make up PROFILE=rails        # bank, card network, acquirer, merchants, PH-EE, Mojaloop
make status                  # what is running
make down PROFILE=rails      # free memory for the next profile
make check AREA=core         # the gates CI runs (core, flink, backoffice, deploy, verticals, api, tla)
```

The profiles (`deploy/profiles/*.txt`) are:
- base
- core, rails, payments, process, fraud
- streaming, streaming-extra, lakehouse, lakehouse-extra
- ml, hub, security, backoffice
- vc (credentials and mandates), ome (task market and verifier), offermate
- observability, platform-ops
- all

A Codespace (4 cores, 16 GB) holds one or two profiles at a time. The `cluster-verify` workflow brings any set of
profiles up on a throwaway cluster and runs the end-to-end checks in `ci/`. Day-to-day commands are in
[CONTRIBUTING.md](CONTRIBUTING.md).

## Where things stand

| Area | State |
|---|---|
| Platform substrate (the original 11 layers) | verified on cluster runs ([baseline map](docs/architecture/platform-baseline.md)) |
| Payments core, rails, cards, 3-D Secure, lending, fraud | built; most verified, the rest waiting on cluster runs |
| OME exchange | built; auctions, CLOB and live buy verified; clustered engine run pending |
| Mandates and credentials | built and verified: contracts, TLA+, mandate service, UIDAI sandbox, OVSE verifier, human-only eSign bridge, OpenID4VCI issuer, embedded holder wallet, OpenID4VP; `vc` cluster run passed (closed-mandate check p99 22 ms, k6 p99 48 ms). Open: the bank app's OpenID4VP screens, Android hardware keys, the vc run with the bank app flows |
| KYC paths (Temporal: full V-CIP, capped OTP e-KYC, remote EDD) and mutual funds (simulated order routing, RTA, KRA, NACH-style SIP over PH-EE A2A) | built (ADR-035); RBI figures not yet checked against the text |
| Task market, verifier and front door | built (ADR-036…038): TaskSpec job machine, registries, verifier tiers 1–4 with EAT receipts and appraisal, `spec-compiler` (Z3/cvc5, proofs checked), confidential evaluation behind one interface (local simulated TEE); the bank app delegates to it with each customer's own device signing and the fee held on their own account ([§3.3](docs/architecture/ARCHITECTURE.md#33-the-bank-app-delegates-to-the-market-adr-038-b7)); the `ome` cluster run is open |
| OfferMate (shopper's and buying partner's agents) | built (ADR-042): app (desktop, Android, iPhone, web), `offermate-svc`, partner KYC and card mandates, edge sign-in, `offermate` profile, test-signed APK ([journey](docs/architecture/ARCHITECTURE.md#34-offermate-buy-it-for-me-fr-01)); cluster run open |
| Open finance | built (ADR-040): FAPI 2.0 gateway, simulated A2A rail, fraud rule D05, account data processed only in a simulated enclave with a receipt for every step, customer screens; cluster run open |

The plan for the delegation work is in [docs/plan/delegation-platform.md](docs/plan/delegation-platform.md).

## Repository layout

```
api/             contracts: OpenAPI 3.1, AsyncAPI 3 + CloudEvents, proto3, JSON Schema 2020-12, Avro
analytics/       dbt, Flink jobs, Superset
backoffice/      back-office micro-frontends (React shell + apps)
ci/              cluster checks and helper scripts
config/          feature flags, consistency profiles
deploy/          Argo CD catalog and apps, manifests per entity, profiles, overlays (scenarios A–D)
docs/            architecture, decisions, plan, knowledge base
website/         The public website; any company puts its own name on it (one brand file)
edge/            Tauri 2 + Vue shell (CrestMate the bank app, standalone wallet, OfferMate) and the Rust wallet core
forms/, processes/  Form.io forms, BPMN/DMN processes (Fluxnova, PH-EE)
infra/           OpenTofu modules
ml/              fraud model training → ONNX
policies/        Kyverno, Rego, Semgrep rules
pwa/             the original ShopBot and buying-partner PWAs (ADR-020), still deployed in the core and payments
                 profiles; OfferMate (ADR-042) is the full consumer app that joins both roles
services/        core (Java/Quarkus), card-issuer and scheme-sim (Go), hub, attestation, notary, verifier (Rust),
                 hsm, pos-sim, fraud scorer and Tazama rules, adapters (FSPIOP ILP models, Zeebe on Fluxnova)
specs/tla/       TLA+ specifications and mutation tests, checked in CI
tests/           Playwright, k6, Schemathesis
vendor/          pinned upstream sources built here (Fineract, Hyperswitch, Mifos PH-EE, Mojaloop, Tazama, …)
verticals/       the nine vertical packs (FR-01 buy … FR-09 check)
```

## Rules of the house

- **Open source only.** Every component is OSI-licensed and has no usage limits (ADR-001, ADR-009). The repo uses no
  vendor libraries and names no vendors.
- **Keys stay in a TEE.** Private keys live only in emulated TEEs (security modules, the wallet), never in Secrets,
  environment variables or the repo.
- **No raw Aadhaar numbers.** A raw Aadhaar number is never stored, logged or transmitted; only selectively disclosed
  claims and salted digests are used.
- **No autonomous eSign.** An AI agent can never trigger an eSign on its own.
- **Contract-first, formally checked.** Contracts in `api/` change first, and invariants go in TLA+ with a mutant
  for each.

See [docs/CONVENTIONS.md](docs/CONVENTIONS.md) for the full list.

## Licence

DIFME's own code is licensed under the [Apache License 2.0](LICENSE). Vendored upstream projects keep their own
licences (see `vendor/` and [docs/technology.md](docs/technology.md)).
