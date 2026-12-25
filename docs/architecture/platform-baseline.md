# Platform baseline: the 11-layer substrate

DIFME started from an 11-layer financial platform blueprint: CQRS, event sourcing, CRDTs, sagas, DDD, formal
verification, zero trust and GitOps. That blueprint is now the substrate DIFME runs on, not the description of DIFME;
the system as a whole is described in [ARCHITECTURE.md](ARCHITECTURE.md).

This page keeps the mapping from every blueprint component (by its section number, "§") to what DIFME runs instead
and where it lives, so nothing from the blueprint is lost.

## The 11 layers and their profiles

| # | Layer | Profile | Path |
|---|-------|---------|------|
| 1 | Edge | `edge` (Android emulator) | `edge/` | ✅ verified on a cluster |
| 2 | Hub / Gateway | `hub` | `services/hub/` | ✅ verified on a cluster |
| 3 | Core Platform (CQRS) | `core` | `services/core/` | ✅ verified on a cluster |
| 4 | Workflow Engine | `core` | `deploy/platform/temporal/` | ✅ verified on a cluster |
| 5 | Database Tier | `core` + `data` | `deploy/platform/database-tier/` | ✅ verified on a cluster |
| 6 | Streaming & CDC | `streaming` | `deploy/platform/streaming/` | ✅ verified on a cluster |
| 7 | Deterministic Replay | `streaming` | `services/core/replay-engine/` | ✅ verified on a cluster |
| 8 | Lakehouse & Analytics | `lakehouse` | `deploy/platform/lakehouse/`, `analytics/` | ✅ verified on a cluster |
| 9 | Observability | `observability` | `deploy/platform/observability/` | ✅ verified on a cluster |
| 10 | Cost & FinOps | `observability` | `deploy/platform/opencost/` | ✅ verified on a cluster |
| 11 | Infrastructure | always | `deploy/bootstrap/`, `policies/` | ✅ verified on a cluster |
| — | AI / ML plane | `ml` | `deploy/platform/ml-platform/`, `ml/` |
| — | Back-Office UI | `backoffice` | `backoffice/` |
| — | Forms + business processes (ADR-008) | `process` | `vendor/formio/`, `processes/`, `forms/`, `services/core/process-gateway/` |
| — | Payment rails: PSP, CBS, payment hub, card scheme (ADR-022) | `rails` | `deploy/platform/rails/`, `services/scheme-sim/`, `services/core/rails-worker/`, `processes/ph-ee/`, `vendor/` |

## Component matrix

Status: ✅ installed and healthy on a cluster · 🟡 partly done (detail in the cell) · ❌ not started · 📋 tracked, not built by design. Live list of what's pending: [../next-session.md](../next-session.md) (status updated 2026-12-13).

Strict OSI licensing applies. Where the blueprint names a non-OSI or paid component, the swap is listed with its reason (see [decisions.md](decisions.md)).

| § | Blueprint component | DIFME implementation | Path | Status |
|---|---|---|---|---|
| 4.1 | Rancher / RKE2 / Fleet | k3d (dev) · RKE2-compatible manifests · Rancher Fleet `fleet.yaml` per bundle | `deploy/bootstrap/`, `deploy/fleet/` | ✅ verified on a cluster |
| 4.1 | Rancher Backup Operator → MinIO | Velero + **SeaweedFS** S3 (ADR-005) · RKE2 etcd snapshots every 6h | `deploy/platform/backup/` | ✅ verified on a cluster |
| 4.2 | ingress-system: nginx-ingress, cert-manager, external-dns, metallb | **Envoy Gateway** replaces nginx-ingress (ADR-005); others same | `deploy/platform/ingress-system/` | ✅ verified on a cluster |
| 4.3 | NLB / ALB / QUIC paths, WAF OWASP CRS 4.0 | MetalLB + Envoy Gateway (TLS 1.3) + **Coraza** CRS 4 · UDP 4443 → Quinn via UDPRoute | `deploy/platform/ingress-system/` | ✅ verified on a cluster |
| 4.4 | Istio mTLS STRICT, VirtualService canary, circuit breaker, retries, egress allowlist | **Istio Ambient** (ztunnel + waypoints, ADR-005) with the same policies | `deploy/platform/istio-system/` | ✅ verified on a cluster |
| 4.5 | Semgrep, Trivy, TLA+/TLC, Sigstore/cosign, SLSA L3, Karate, Newman, k6, Gatling, Locust, Playwright, Cypress, TestCafe, LLM test gen, Argo CD rollback, canary SLO gate, Pyroscope CI gate | Same gates in GitHub Actions + Argo Rollouts; testing consolidated to **Playwright, k6, Schemathesis** and the scheme simulator (ADR-014, ADR-022) | `.github/workflows/`, `tests/` | ✅ verified on a cluster (canary SLO gate: p99 ≤ 400 ms) |
| 4.5 | Financial message / scenario simulators | Card scheme + ISO 8583 adapter + acquirer on **moov-io/iso8583**; PSP **Hyperswitch**; CBS **Fineract**; payment hub **Mifos PH-EE** on Fluxnova + Mojaloop switch (ADR-022) | `services/scheme-sim/`, `services/core/rails-worker/`, `processes/ph-ee/`, `deploy/platform/rails/` | ✅ verified on a cluster (2026-11-29: card checkout DifmeCardCheckout → Hyperswitch → acquirer → scheme, accounts via DifmeOpenAccount, escrow as PH-EE transfers, Mojaloop cross-bank payment; the interim payment hub is retired) |
| 4.5 | Tekton | Tekton pipelines (on-cluster mirror of GitHub Actions) | `deploy/platform/tekton-pipelines/tekton/` | ✅ verified on a cluster |
| 4.6 | Cilium eBPF kube-proxy replacement, Hubble | Same (k3d with flannel disabled) | `deploy/platform/kube-system/cilium/` | ✅ verified on a cluster |
| 5.1 | Vue 3 + Rust (uniffi) app → **Tauri 2 mobile** (ADR-005), **Wasmtime** WASI P2 components (ADR-016) + ONNX, automerge-rs CRDT, StrongBox/KeyMint/Blake3, HCE HostApduService, WorkManager | Same | `edge/` | 🟡 Rust core (automerge CRDT, simulated TEE + EAT, Wasmtime rule host, HCE responder, hub sync, holder wallet, task signing) and the Tauri 2 shell with three apps (bank app, standalone wallet, OfferMate) built and tested; OfferMate's test-signed Android APK builds in CI (`offermate-apk`, green 2026-12-13). Not yet: bank-app Android build, Kotlin HCE/WorkManager, StrongBox/KeyMint keys, release signing (edge/README.md) |
| 5.2 | Quinn hub, session manager, telemetry relay, tonic gRPC bridge, live dashboard relay, rustls+SPIRE, Pyroscope Rust | Same | `services/hub/` | 🟡 hub, session manager, telemetry and dashboard relays, gRPC bridge and QUIC relay built and tested; hub profile converges on a cluster (2026-11-23) |
| 5.3 | quarkus-cmd-svc, qry-svc, saga-orchestrator, consistency-router, rate-limiter, rehydration-svc | Same, on **Java 25 LTS** (ADR-005) | `services/core/` | ✅ verified on a cluster |
| 5.4 | Hibernate 6 + Panache, outbox, MyBatis, Caffeine L1, Redisson JCache L2 | Same (L2 on Valkey) | `services/core/` | ✅ verified on a cluster |
| 5.5 | Event broker (Kafka API) | **Apache Kafka 4 (KRaft)** via Strimzi — OSI replacement | `deploy/platform/streaming/` | ✅ verified on a cluster |
| 5.5 | Debezium (CloudEvents), Flink, Apicurio, Airbyte, KEDA | Same, with **Apache SeaTunnel** instead of Airbyte (ELv2, ADR-009) | `deploy/platform/streaming/` | ✅ verified on a cluster |
| 5.5 | Streaming SQL views | **RisingWave** — OSI replacement | `deploy/platform/streaming/` | ✅ verified on a cluster |
| 5.6 | Iceberg, MinIO, Trino, Spark, StarRocks, dbt, Superset | SeaweedFS + Polaris (ADR-005); Spark covered by Flink + dbt (ADR-015); **StarRocks dropped, Trino serves analytics** (ADR-021) | `deploy/platform/lakehouse/`, `analytics/` | ✅ verified on a cluster |
| 5.7 | Feast, Weaviate, ONNX Runtime, PostgresML, FlinkML, MLflow | **pgvector instead of Weaviate** (ADR-021); PostgresML covered by MLflow + ONNX (ADR-015); server-side ONNX scorer parked until a model exists | `deploy/platform/ml-platform/`, `ml/` | 🟡 partial (fraud scorer and Tazama built; ml profile converges on a cluster, 2026-11-23; FAIL path with the server-side scorer not yet exercised) |
| 5.7 | Fraud scoring and FRM | **Tazama** (vendored, ADR-023) on Kafka, shared Postgres/Valkey, OpenTelemetry; DIFME's ONNX model becomes a Tazama rule | `vendor/tazama/`, `deploy/platform/fraud/tazama/` | ✅ verified on a cluster (2026-11-29: payment evaluation with a verdict and the ACS's 3-D Secure pain.001 scored by difme-3ds-risk only; a gating check in every fraud run) |
| 5.8 | SPIFFE/SPIRE, Cilium, OPA Gatekeeper, Kyverno, Sigstore, OpenTelemetry, Alloy, DataHub + OpenLineage | **OpenLineage + Marquez instead of DataHub** (ADR-021), with **Kyverno as the single admission engine** (Gatekeeper and policy-controller removed, ADR-015) | `deploy/platform/security/`, `deploy/platform/governance/` | ✅ verified on a cluster |
| 5.8 | Secrets management | **OpenBao** — OSI replacement | `deploy/platform/security/` | ✅ verified on a cluster |
| 5.8 | Just-in-time access | **Warpgate** — OSI replacement | `deploy/platform/ingress-system/warpgate/` | starts on a cluster; sign-in and database access built 2026-12-24, cluster run open |
| 5.9 | React 18 shell + Module Federation, Settlements (TanStack Query), Compliance (SvelteKit), Analytics (Angular 17 + ECharts), Zustand, Turborepo + pnpm, Tailwind tokens, Storybook, Bundlesize | Same design on **React 19 / Svelte 5 / Angular 20 + Module Federation 2.0 (Rspack)** (ADR-005) | `backoffice/` | ✅ verified on a cluster |
| 5.9 | Kong + APISIX | **Envoy Gateway** routes + JWT (Keycloak) + rate limits (ADR-015) | `deploy/platform/ingress-system/gateway-config/` | ✅ verified on a cluster |
| 5.10 | OpenAPI 4.0 | **OpenAPI 3.1** — 4.0 is unreleased | `api/openapi/` | ✅ verified on a cluster |
| 5.10 | AsyncAPI 3, CloudEvents 1.0, GraphQL SDL, proto3 + Buf, Apicurio, Swagger UI, AsyncAPI Studio | Same | `api/` | ✅ verified on a cluster |
| 6.1 | Temporal OSS | Same — persistence on **YugabyteDB YSQL** | `deploy/platform/temporal/` | ✅ verified on a cluster |
| 6.2 | KEDA lag scaler (100 / 10 / 2–50) | Same, Kafka scaler | `deploy/platform/streaming/keda/` | ✅ verified on a cluster |
| 6.3 | OpenFeature + flagd | Same. Flags: `use-temporal-saga`, `kill-saga-step` (that payment step is refused and the payment refunded) and the back-office modules. What runs as its own workload is stopped by its operator, in Git: a CDC connector with `state: paused`, a Flink sink with `job.state: suspended`, replay-engine with 0 replicas | `deploy/platform/core-platform/flagd/`, `config/flags/`, `ci/flags-check.py` | ✅ verified on a cluster (`kill-saga-step`: tests only) |
| 8 | TigerBeetle | Same | `deploy/platform/database-tier/tigerbeetle/` | ✅ verified on a cluster |
| 8 | Settlements DB (serializable, multi-region) | **YugabyteDB** (serializable, geo-partitioned tablespaces) — OSI replacement | `deploy/platform/database-tier/yugabytedb/` | ✅ verified on a cluster |
| 8 | YugabyteDB | Same | `deploy/platform/database-tier/yugabytedb/` | ✅ verified on a cluster |
| 8 | Audit log store | **Iceberg Day-0 archive** + YugabyteDB outbox (ADR-015) | `deploy/platform/streaming/flink-archive/` | ✅ verified on a cluster |
| 8 | FoundationDB | **YugabyteDB** serializable unique keys (ADR-015) | `deploy/platform/database-tier/yugabytedb/` | ✅ verified on a cluster |
| 8 | L2 cache + CRDT rate limits | **Valkey** (CRDT PN-counter implemented in Lua) — OSI replacement | `deploy/platform/cache-tier/` | ✅ verified on a cluster |
| 8 | Weaviate | **pgvector** on the shared Postgres (ADR-021) | `deploy/platform/database-tier/postgres-docdb/` | ✅ verified on a cluster |
| 9 | UUIDv7 idempotency at every layer, inbox/outbox | Same | `services/core/common/` | ✅ verified on a cluster |
| 7 / 9 | Deterministic replay + Semgrep purity gate | Same | `services/core/replay-engine/`, `policies/semgrep/` | ✅ verified on a cluster |
| 10 | VictoriaMetrics, Grafana, Loki, Tempo, Pyroscope, Alloy, Alertmanager, vmalert | Same | `deploy/platform/observability/` | ✅ verified on a cluster |
| 10 | Hosted load-test execution | **k6** (a Job in our own cluster) — free replacement | `tests/perf/`, `ci/measure.sh` | ✅ verified on a cluster |
| 11.1 | RATS RFC 9334 (TEE, EAT, verifier) | **Veraison** verifier + software-simulated TEE in the emulator | `services/attestation/` | 🟡 partial: Veraison verifier; appraisal of the task verifier's EAT-bound receipts before settlement (ADR-036 B4); service keys released only to attested workloads in the emulated TEE (ADR-026/031); device TEE simulated in the edge core. Hardware TEEs not yet |
| 11.2 | Syft SBOM, Harbor, GUAC | Same | `.github/workflows/`, `deploy/platform/harbor/` | ✅ verified on a cluster |
| 13 | Scenarios A–D (on-prem, cloud, hybrid, QUIC proxy chain) | Kustomize overlays + OpenTofu modules (Terraform is BSL) + local QUIC relay | `deploy/overlays/`, `infra/`, `services/hub/quic-relay/`, `docs/deployment-scenarios.md` | 🟡 built and CI-validated (overlays build, OpenTofu validates + module test); no real site brought up yet |
| 14 | `@ConsistencyProfile` routing matrix | Same | `services/core/consistency-router/` | ✅ verified on a cluster |
| 16 | OpenCost cost-per-transaction | Same | `deploy/platform/opencost/` | ✅ verified on a cluster |
| 17 | v2.0 candidates | Tracked, not built | `docs/roadmap.md` | 📋 tracked |
