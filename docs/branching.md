# Branching and CI

How the DIFME code is branched, what runs on each branch, and where each part of the code lives.

![Branching and CI](architecture/diagrams/branching.png)

<sub>Diagram source: [branching.mmd](architecture/diagrams/branching.mmd)</sub>

## Branches

| Branch | Role | What runs on a push |
|---|---|---|
| `main` | The trunk and the only source of truth. Argo CD syncs every cluster application from `deploy/` on `main` (`targetRevision: main`). | `verify`, the component workflows whose paths changed, `images` (container images), `offermate-apk` (edge paths only) |
| `wip-*` | Short-lived work branches for one change or one cluster experiment. | `verify` and the component workflows whose paths changed. No images and no APK, so nothing deploys from them. |
| `claude/*` | Branches written by the coding agent. `claude/repo-migration-image-registry-adadro` is kept equal to `main`. | Same as any branch outside `main` and `wip-*`: CI runs only through a pull request. |
| `wip` | Historical branch (last commit 2026-11-18). Not used for new work. | None |

There is one trunk and no release branches. The many older `wip-*` branches on the remote are finished experiments
(memory tuning, Form.io, the lakehouse and so on). What they produced is on `main`; they are kept only as history.

Pull requests run `verify` and the component workflows whose paths the pull request changes.

## Workflows

**Repository-wide**
- `verify`: TLA+ specs and mutants (`tla`), API governance: Spectral, schemas, contracts (`api-governance`), and GitOps
  render and manifest checks plus `ci/no-key-material.sh` (`gitops`). Runs on every push to `main` and `wip-*` and on
  every pull request.

**Per component** (each runs only when its paths change)
- `core-services` (Quarkus services under `services/core`)
- `edge` (Tauri shell, `edge/core`, bank app, OfferMate)
- `verifier`, `attestation`, `notary`, `hub`
- `scheme-sim`, `card-present`
- `fraud-scorer`, `fraud-rules`
- `flink-jobs`, `dbt`
- `pwa`, `backoffice`

**From `main` only**
- `images` builds the groups changed since each group's last green build and publishes them to
  `ghcr.io/<owner>/difme-*:0.1.0`. It can also be started by hand for chosen groups.
- `offermate-apk` builds a test-signed Android package; the signing key is made in the run and thrown away.
- `bank-apk` does the same for the bank's app and the standalone wallet, and walks through both demos on an emulator.
- `offermate-ios` builds the iPhone app unsigned, also on `claude/**` branches, and walks through the demo on a simulator.
- `bulk-benchmark` runs when the Flink jobs change.

**By hand**
- `cluster-verify` brings up a kind cluster with the chosen profiles and runs their checks. Only one run at a time
  repository-wide, because each run holds a 16 GB runner.
- `regions-verify` simulates three regions; it shares the `cluster-verify` lock.
- `native-trial` is a GraalVM native-image trial for one module.

## Where the code lives

| Folder | Contents |
|---|---|
| `api/` | Contracts: OpenAPI, AsyncAPI, protobuf, JSON Schema |
| `services/` | Back-end services: `core/` (Quarkus), `verifier`, `attestation`, `hsm`, `hub`, `scheme-sim`, card issuer, fraud and others |
| `edge/` | Tauri edge shell, shared Rust core (keys, wallet, signing), bank app, standalone wallet, OfferMate |
| `pwa/`, `backoffice/` | Web front ends |
| `processes/`, `forms/`, `policies/` | BPMN and DMN processes, Form.io definitions, Rego and Semgrep policies |
| `analytics/`, `ml/` | Flink jobs, dbt models, fraud models and the feature store |
| `verticals/` | Packs per use case, such as `fr01-buy` |
| `deploy/`, `infra/`, `config/`, `observability/` | Kubernetes manifests, Argo CD apps, image Dockerfiles, platform configuration, dashboards |
| `specs/` | TLA+ specifications and mutants |
| `ci/`, `tests/` | Check scripts and cluster checks, end-to-end and load tests |
| `vendor/` | Upstream open-source code DIFME builds on, with its patches |
| `docs/` | Architecture, ADRs, plans and status |

## Rules for a change

1. Work on a `wip-*` branch, or straight on `main` for a small change that is already checked locally.
2. Run the checks for the part you changed before pushing, for example `mvn -o test`, `npx vitest run` or
   `ci/check.sh deploy`.
3. A change to `deploy/` reaches the cluster only through `main` and Argo CD. Nothing is applied by hand.
4. Never commit key material. `ci/no-key-material.sh` fails the build if a private key appears.
