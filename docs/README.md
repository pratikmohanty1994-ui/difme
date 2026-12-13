# DIFME documentation

## Start here
- [../README.md](../README.md): what DIFME is and how to run it.
- [architecture/ARCHITECTURE.md](architecture/ARCHITECTURE.md): the system as designed and built (entities, request
  lifecycle, subsystems, status).
- [CONVENTIONS.md](CONVENTIONS.md): hard rules on licences, keys, privacy, footprint and the dev loop.
- [../CONTRIBUTING.md](../CONTRIBUTING.md): where things run, everyday commands, the change flow.

## Architecture
| Document | What it holds |
|---|---|
| [architecture/ARCHITECTURE.md](architecture/ARCHITECTURE.md) | The current architecture |
| [architecture/context-diagram.md](architecture/context-diagram.md) | The whole platform on one page: users, apps, namespaces, external parties |
| [architecture/decisions.md](architecture/decisions.md) | Every decision (ADR-001…042), with context and reasons |
| [architecture/adr-status.md](architecture/adr-status.md) | What is built and what is still open, per ADR, with evidence |
| [architecture/platform-baseline.md](architecture/platform-baseline.md) | The original 11-layer blueprint mapped to DIFME components |
| [architecture/component-reuse.md](architecture/component-reuse.md) | How vendored systems reuse DIFME's databases, caches, identity and more |
| [architecture/mifos-reuse.md](architecture/mifos-reuse.md) | Fineract/Mifos reuse for lending |
| [architecture/card-cryptography-plan.md](architecture/card-cryptography-plan.md) | Card cryptography in the security modules |
| [deployment-scenarios.md](deployment-scenarios.md) | Scenarios A–D (on-prem, cloud, hybrid, QUIC proxy chain) |
| [technology.md](technology.md) | Every technology and open-source tool, its licence and where it lives |
| [branching.md](branching.md) | Branches, what CI runs on each, how `main` reaches the cluster, code layout |

## Product and plan
| Document | What it holds |
|---|---|
| [../verticals/README.md](../verticals/README.md) | One kernel, nine vertical packs: the product model |
| [plan/delegation-platform.md](plan/delegation-platform.md) | The delegation platform plan: owner decisions, phases, checks |
| [roadmap.md](roadmap.md) | Candidates beyond the current plan |
| [status.md](status.md), [next-session.md](next-session.md) | Where things stand (2026-12-13) and the ordered remaining work |

## Formal models and contracts
- [../specs/tla/README.md](../specs/tla/README.md): the TLA+ specs, their invariants and the mutation tests.
- [../api/](../api/): OpenAPI, AsyncAPI, proto, JSON Schema and Avro contracts.

## Knowledge base
Lessons learnt the hard way, by area: [knowledge-base/](knowledge-base/README.md) (build, cluster, GitOps, security,
performance, processes, security-module key rotation).
