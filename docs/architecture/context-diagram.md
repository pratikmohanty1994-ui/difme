# DIFME context diagram

The whole platform on one page: who uses it, what it is made of, and what it talks to. Boxes are Kubernetes
namespaces (one per entity or tier, `deploy/platform/<namespace>`); the profile that deploys each is in
`deploy/argocd/catalog.yaml`. Decisions behind each part are in [decisions.md](decisions.md), their state in
[adr-status.md](adr-status.md). Diagrams are Mermaid (rendered by GitHub).

## 1. System context

![System context](diagrams/system-context.png)

<sub>Diagram source: [system-context.mmd](diagrams/system-context.mmd)</sub>

## 2. Containers inside the platform

![Containers inside the platform](diagrams/containers.png)

<sub>Diagram source: [containers.mmd](diagrams/containers.mmd)</sub>

## 3. Rules the diagram does not show

- **Keys:** every private key is made inside an emulated-TEE security module (`hsm-*`, svn per entity) and released
  only to its attested measurement; no key in a Secret, an environment variable, disk or the repository.
- **Mesh:** each entity namespace has a waypoint that enforces L7 caller paths (`AuthorizationPolicy` with
  `targetRefs`); pods admit only their waypoint, or the edge where it routes to pods directly (ADR-042).
- **Humans approve:** agents bid, buy and check; paying, releasing an address and signing (eSign included) are
  trusted-surface acts of a person.
- **Identity data:** no raw Aadhaar number anywhere; only selectively disclosed claims (`MaskedUID`, `AgeAbove18`)
  and salted digests.
- **Simulators:** card networks, banks, UPI and MF parties run as simulators; whatever is not published is marked
  `simulated`.
