# Technologies and open-source tools

Every technology DIFME is built with, what it does here, its licence and where it lives in the repository.
The rule is **OSI-approved open source only**. Where an often-used product is not open source, DIFME runs an open
replacement, with the reason recorded in [decisions.md](architecture/decisions.md).

The licences listed are the upstream projects' published licences. The checked record is the package-level scan in
[licence-scan.md](knowledge-base/licence-scan.md) (`make licence-scan`, about 4,600 packages, none denied). How each
copied-in system reuses DIFME's own database, cache, broker and secrets store is in
[component-reuse.md](architecture/component-reuse.md).

![Technology stack](architecture/diagrams/tech-stack.png)

<sub>Diagram source: [tech-stack.mmd](architecture/diagrams/tech-stack.mmd)</sub>

## Languages and frameworks

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Java 25 (Eclipse Temurin) | GPL-2.0 with Classpath Exception | Core services | `services/core/` |
| Quarkus 3.40 | Apache-2.0 | Framework of every Java service (REST, gRPC, Kafka, Hibernate, OIDC) | `services/core/` |
| Hibernate ORM + Panache, MyBatis | LGPL-2.1 / Apache-2.0 | Persistence, outbox | `services/core/` |
| Caffeine, Redisson | Apache-2.0 | L1 cache, L2 cache on Valkey | `services/core/` |
| Rust | MIT / Apache-2.0 | Edge core, hub, verifier, attestation, notary | `edge/`, `services/hub`, `services/verifier`, `services/attestation`, `services/notary` |
| Tokio, tonic, Quinn, rustls | MIT / Apache-2.0 / ISC | Async runtime, gRPC, QUIC, TLS | Rust services |
| Go 1.26 | BSD-3-Clause | Card scheme and network simulators | `services/scheme-sim/` and other simulators |
| TypeScript, Node.js | Apache-2.0 / MIT | Front ends, Tazama rules | `edge/app/`, `pwa/`, `backoffice/`, `services/fraud-rules/` |
| Python | PSF-2.0 | Cluster checks, scripts, ML training | `ci/`, `ml/` |

## Edge and front ends

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Tauri 2 | MIT / Apache-2.0 | Bank app, standalone wallet and OfferMate shell (desktop, Android and iPhone) | `edge/app/src-tauri/` |
| Vue 3, Vite, Vitest, vue-tsc | MIT | Bank app, wallet and OfferMate UI, unit tests, type checks | `edge/app/` |
| Wasmtime | Apache-2.0 with LLVM exception | WASI components on the edge, sandbox in the verifier | `edge/`, `services/verifier/` |
| automerge | MIT | Offline CRDT state on the device | `edge/core/` |
| ONNX Runtime | MIT | On-device and server model scoring | `edge/`, `ml/` |
| whisper.cpp and its speech models, through whisper-rs | MIT; whisper-rs Unlicense | OfferMate hears spoken requests on the phone (ADR-048) | `edge/app/src-tauri/src/voice.rs` |
| three.js, Chatterbox, Kokoro, Whisper base (faster-whisper) | MIT; MIT; Apache-2.0; MIT | The film only: animation, synthetic voices, checking that every line is understood. Not in any app | `docs/film/` |
| React, ECharts, Storybook, Turborepo, pnpm | MIT / Apache-2.0 / MIT / MIT / MIT | Back office (module federation, monorepo build) | `backoffice/` |
| Svelte, Angular | MIT | Back-office compliance and analytics modules | `backoffice/` |
| Form.io renderer (formio.js 5.7) | MIT | Dynamic forms in the bank app and back office | `vendor/formio/js`, `forms/` |
| Quill, ACE | BSD-3-Clause | Rich-text and code fields in forms (CKEditor is not used); served by the back office itself, not a CDN | `backoffice/packages/formio-assets` |
| Form.io server 4.11 | OSL-3.0 | Form definitions and submissions | `vendor/formio/server` |
| Inter, Playfair Display, Lucide icons | OFL-1.1 / ISC | OfferMate typefaces and icons, self-hosted | `edge/app/` |

## Ingress, mesh and identity

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Envoy Gateway | Apache-2.0 | Ingress, routes, JWT checks, rate limits, OIDC sessions | `deploy/platform/ingress-system/` |
| Coraza (OWASP CRS 4) | Apache-2.0 | Web application firewall | `deploy/platform/ingress-system/` |
| MetalLB, cert-manager, external-dns | Apache-2.0 | Load-balancer addresses, certificates, DNS | `deploy/platform/ingress-system/` |
| Istio ambient (ztunnel, waypoints) | Apache-2.0 | mTLS everywhere, workload identity, authorisation policies | `deploy/platform/istio-system/` |
| Cilium + Hubble | Apache-2.0 | eBPF networking, network policy, flow visibility | `deploy/platform/kube-system/cilium/` |
| SPIFFE / SPIRE | Apache-2.0 | Workload identities for non-mesh workloads | `deploy/platform/security/` |
| Keycloak | Apache-2.0 | Sign-in (PKCE), realms for the bank app, OfferMate and staff | `deploy/platform/security/` |
| OpenBao | MPL-2.0 | Secrets, key-release path for the emulated TEE | `deploy/platform/security/` |
| Warpgate | Apache-2.0 | Just-in-time operator access | `deploy/platform/ingress-system/warpgate/` |
| Kyverno | Apache-2.0 | The single admission policy engine | `policies/`, `deploy/platform/security/` |

## Services, workflow and configuration

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Temporal | MIT | Sagas and long-running workflows | `deploy/platform/temporal/` |
| Fluxnova | Apache-2.0 | BPMN and DMN engine for payment-hub flows and processes | `processes/`, `deploy/platform/rails/` |
| OpenFeature + flagd | Apache-2.0 | Feature flags | `config/flags/`, `deploy/platform/core-platform/flagd/` |
| Aeron, Aeron Cluster, SBE | Apache-2.0 | Replicated order-book engine and its message encoding | `services/core/` |
| ntfy | Apache-2.0 / GPL-2.0 | Push notifications | `deploy/platform/rails/` |
| Mailpit | MIT | Test mail sink | `deploy/platform/rails/` |

## Payment rails and simulators

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Hyperswitch 1.129 | Apache-2.0 | Payment service provider (with DIFME patches) | `vendor/hyperswitch/`, `vendor/patches/` |
| Apache Fineract 1.16.1 | Apache-2.0 | Core banking: accounts, holds, loans | `vendor/fineract/` |
| Mifos Payment Hub EE | MPL-2.0 | Payment hub connectors and flows | `vendor/mifos-ph-ee/` |
| Mojaloop (simulator, SDK scheme adapter, testing toolkit) | Apache-2.0 | Interbank switch and payee bank | `vendor/mojaloop/` |
| Interledger java-ilp-core | Apache-2.0 | ILP packets for the Mojaloop connector | `vendor/interledger/` |
| moov-io iso8583 0.26 | Apache-2.0 | ISO 8583 card messages for the scheme simulator and acquirer | `vendor/moov-iso8583/`, `services/scheme-sim/` |
| Tazama 4.0 | Apache-2.0 | Real-time fraud monitoring and DIFME's own rules | `vendor/tazama/`, `services/fraud-rules/` |

## Trust, attestation and verification

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Veraison | Apache-2.0 | Remote attestation verifier (RATS, RFC 9334); deployed, but device evidence goes to our own verifier (`services/attestation/`) | `deploy/platform/security/attestation/` |
| Sunbird RC | MIT | Credential registry behind the issuer port | `services/core/vc-mandate-svc/` |
| TLA+ tools (TLC) | MIT | Model checking the specifications and their mutants | `specs/tla/`, verifier image |
| Apalache 0.63 | Apache-2.0 | Bounded symbolic model checking | verifier image |
| Z3 | MIT | SMT solving and model re-checking | `services/verifier/`, spec compiler |
| cvc5 | BSD-3-Clause | SMT proofs in the Alethe format | `services/verifier/` |
| Carcara | Apache-2.0 | Independent checker for cvc5 proofs | `services/verifier/` |
| drat-trim | MIT | Checker for SAT unsatisfiability certificates | `services/verifier/` |
| Open Policy Agent (Rego to Wasm) | Apache-2.0 | Tier-3 policy kernels run by the verifier | `services/verifier/policies/` |

## Data, streaming and analytics

| Technology | Licence | Used for | Where |
|---|---|---|---|
| YugabyteDB | Apache-2.0 | Serializable, geo-partitioned system of record | `deploy/platform/database-tier/yugabytedb/` |
| TigerBeetle | Apache-2.0 | Double-entry ledger | `deploy/platform/database-tier/tigerbeetle/` |
| PostgreSQL + pgvector | PostgreSQL | Shared database for platform tools, vector search | `deploy/platform/database-tier/postgres-docdb/` |
| DocumentDB (Postgres extension), FerretDB | MIT / Apache-2.0 | MongoDB-compatible store for Form.io | `deploy/platform/database-tier/postgres-docdb/` |
| Valkey | BSD-3-Clause | Cache and CRDT rate limits | `deploy/platform/cache-tier/` |
| Apache Kafka 4 (KRaft) via Strimzi | Apache-2.0 | Event backbone | `deploy/platform/streaming/` |
| Debezium | Apache-2.0 | Change data capture as CloudEvents | `deploy/platform/streaming/` |
| Apache Flink | Apache-2.0 | Stream processing, fraud CEP, Iceberg archive | `analytics/flink-jobs/`, `deploy/platform/streaming/` |
| RisingWave | Apache-2.0 | Streaming SQL views | `deploy/platform/streaming/` |
| Apicurio Registry | Apache-2.0 | Schema registry | `deploy/platform/streaming/` |
| Apache SeaTunnel | Apache-2.0 | Batch and stream data integration (optional; no pipeline uses it yet) | `deploy/platform/streaming/` |
| KEDA | Apache-2.0 | Scaling on Kafka lag | `deploy/platform/streaming/keda/` |
| Apache Iceberg + Apache Polaris | Apache-2.0 | Lakehouse tables and catalogue | `deploy/platform/lakehouse/` |
| SeaweedFS | Apache-2.0 | S3-compatible object storage | `deploy/platform/lakehouse/` |
| Trino | Apache-2.0 | SQL analytics over the lakehouse | `deploy/platform/lakehouse/` |
| dbt-core | Apache-2.0 | Analytics models | `analytics/dbt/` |
| Apache Superset | Apache-2.0 | Dashboards | `deploy/platform/lakehouse/` |
| MLflow, Feast | Apache-2.0 | Model registry, feature store | `ml/`, `deploy/platform/ml-platform/` |

## Operations and observability

| Technology | Licence | Used for | Where |
|---|---|---|---|
| Kubernetes (k3s / k3d, kind) | Apache-2.0 / MIT | Development and CI clusters | `deploy/bootstrap/`, `ci/` |
| Argo CD | Apache-2.0 | GitOps from `main` | `deploy/` |
| Rancher Fleet | Apache-2.0 | Multi-cluster bundles | `deploy/fleet/` |
| Kustomize, Helm | Apache-2.0 | Manifests and charts | `deploy/` |
| Tekton | Apache-2.0 | In-cluster mirror of the CI pipelines | `deploy/platform/tekton-pipelines/` |
| Velero | Apache-2.0 | Backups to SeaweedFS | `deploy/platform/backup/` |
| Harbor | Apache-2.0 | In-cluster image registry | `deploy/platform/harbor/` |
| OpenTofu | MPL-2.0 | Infrastructure for the cloud scenarios | `infra/` |
| VictoriaMetrics, vmalert, Alertmanager | Apache-2.0 | Metrics and alerting | `deploy/platform/observability/` |
| Grafana, Loki, Tempo, Pyroscope | AGPL-3.0 | Dashboards, logs, traces, profiles | `deploy/platform/observability/` |
| Grafana Alloy, OpenTelemetry | Apache-2.0 | Telemetry collection (OTLP) | `deploy/platform/observability/` |
| OpenCost | Apache-2.0 | Cost per transaction | `deploy/platform/opencost/` |
| OpenLineage + Marquez | Apache-2.0 | Data lineage | `deploy/platform/` |

## Build, test and supply chain

| Technology | Licence | Used for | Where |
|---|---|---|---|
| GitHub Actions | (service) | CI workflows, see [branching.md](branching.md) | `.github/workflows/` |
| Maven, Cargo, npm, Go modules | Apache-2.0 / MIT / Artistic-2.0 / BSD-3-Clause | Builds | per module |
| Spectral, Buf, ajv | Apache-2.0 / Apache-2.0 / MIT | OpenAPI, protobuf and JSON Schema checks | `api/`, `ci/` |
| Schemathesis | MIT | Property-based API tests | `ci/` |
| Playwright | Apache-2.0 | End-to-end browser tests; drives the agent's browser at stores without an agent protocol | `tests/`, `ci/`, `services/checkout-browser/` |
| Chromium (Debian's headless shell) | BSD-3-Clause | The agent's browser | `deploy/images/checkout-browser/` |
| k6 | AGPL-3.0 | Load tests (for example p99 targets) | `tests/perf/`, `ci/measure.sh` |
| Semgrep (open-source engine, DIFME rules only) | LGPL-2.1 | Static analysis, replay-purity gate | `policies/semgrep/` |
| Trivy | Apache-2.0 | Image vulnerability scans | `.github/workflows/` |
| Syft | Apache-2.0 | CycloneDX SBOMs | `.github/workflows/`, verifier |
| Sigstore cosign | Apache-2.0 | Image signing and attestations | `.github/workflows/` |
| Mermaid | MIT | Architecture diagrams, rendered to PNG | `docs/architecture/diagrams/` |

## Standards implemented

OpenAPI 3.1, AsyncAPI 3, CloudEvents 1.0, protobuf 3, JSON Schema, ISO 8583, ISO 20022 and FSPIOP (through the
payment hub and Mojaloop), FIX 4.4, OAuth 2.0 with PKCE, OpenID Connect, OpenID4VCI and OpenID4VP, SD-JWT
verifiable credentials, JOSE and JCS (RFC 8785), JWK thumbprints (RFC 7638), RATS and EAT (RFC 9334), COSE,
SPIFFE, UUIDv7, WebAuthn passkeys and EMV 3-D Secure (simulated).
