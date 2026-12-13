# DIFME context diagram

The whole platform on one page: who uses it, what it is made of, and what it talks to. Boxes are Kubernetes
namespaces (one per entity or tier, `deploy/platform/<namespace>`); the profile that deploys each is in
`deploy/argocd/catalog.yaml`. Decisions behind each part are in [decisions.md](decisions.md), their state in
[adr-status.md](adr-status.md). Diagrams are Mermaid (rendered by GitHub).

## 1. System context

```mermaid
flowchart LR
  subgraph people[People and their devices]
    shopper([Shopper])
    partner([Buying partner])
    customer([Bank customer / investor])
    staff([Bank and operations staff])
    fixp([Institutional partner, FIX 4.4])
  end

  subgraph apps[Edge apps]
    offermate[OfferMate<br/>Tauri shell, Android, web<br/>ADR-042]
    bankapp[Bank app + holder wallet<br/>Tauri, edge/core TEE keys<br/>ADR-005, 039]
    wallet[Standalone wallet<br/>ADR-039]
    pwa[DiscountAI PWAs<br/>ShopBot, Buying Partner<br/>ADR-020]
    backoffice[Back office web]
  end

  difme{{DIFME platform<br/>Kubernetes, Argo CD, Istio ambient, Cilium}}

  subgraph external[External parties: simulated in-cluster unless stated]
    networks[Card networks<br/>scheme-sim, 3DS directory]
    banks[Issuing / acquiring banks<br/>card-issuer, ACS, Hyperswitch]
    merchants[Merchants and stores<br/>shop simulator]
    switch[Interbank switch<br/>Mojaloop, payee bank]
    mfparties[MF house, RTA, KRA, AA<br/>mf-sim]
    uidai[Aadhaar e-KYC, CCA eSign<br/>sandbox and mock ESP]
    ntfy[Push notifications<br/>ntfy]
  end

  shopper --> offermate
  partner --> offermate
  customer --> bankapp
  customer --> wallet
  shopper --> pwa
  partner --> pwa
  staff --> backoffice
  offermate -- "HTTPS, OIDC / PKCE" --> difme
  bankapp -- "HTTPS, PKCE, OpenID4VCI / VP" --> difme
  wallet -- "OpenID4VCI / VP" --> difme
  pwa --> difme
  backoffice --> difme
  fixp -- "FIX/TLS, key in emulated TEE" --> difme
  difme --> networks
  difme --> banks
  difme --> merchants
  difme --> switch
  difme --> mfparties
  difme --> uidai
  difme --> ntfy
```

## 2. Containers inside the platform

```mermaid
flowchart TB
  edge[ingress-system<br/>Envoy Gateway: JWT, OIDC session, header stripping,<br/>CSP, rate limits; cert-manager CA]

  subgraph sec[security]
    keycloak[Keycloak<br/>realms difme, offermate]
    openbao[OpenBao<br/>create-only key bootstrap]
    trustee[Trustee KBS<br/>attested key release]
    spire[SPIRE, Kyverno, Warpgate]
  end

  subgraph core[core-platform]
    exchange[exchange-svc<br/>auctions, escrow, FIX gateway,<br/>TaskSpec market ADR-036]
    engine[exchange-engine<br/>Aeron cluster x3, ADR-018]
    frontdoor[spec-compiler<br/>front door, Z3 / cvc5, ADR-038]
    offermatesvc[offermate-svc + hsm-offermate<br/>ADR-042]
    cqrs[cmd / qry / saga / router<br/>rate-limiter, rehydration]
    fixedge[fix-edge<br/>TLS edge in emulated TEE]
  end

  subgraph ent[Entity namespaces, each with its own HSM and waypoint]
    vc[vc<br/>vc-mandate-svc: SD-JWT VC, mandates,<br/>OVSE, eSign bridge, ADR-034]
    agentpsp[agent-psp<br/>agents' credential provider, ADR-030/031]
    partneragent[partner-agent<br/>partners' agents]
    verifier[verifier<br/>Tier 1-4 receipts, ADR-037]
    mf[mf<br/>MF simulators, ADR-035]
    cardnet[card-network / acquirer / merchant<br/>payee-bank / rails card-security]
  end

  subgraph rails[rails]
    hub[quinn-hub<br/>QUIC payment hub, WASI plug-ins]
    fineract[Fineract<br/>core banking]
    phee[PH-EE / Fluxnova<br/>payment orchestration]
    mojaloop[mojaloop<br/>interbank switch]
  end

  subgraph proc[process + temporal + forms]
    temporal[Temporal workflows<br/>KYC, loans, settlement]
    formio[Form.io definitions]
  end

  subgraph fraud[fraud]
    tazama[Tazama rules d01-d04<br/>risk verdicts]
  end

  subgraph data[Data tiers]
    yb[(YugabyteDB / Postgres<br/>database-tier)]
    valkey[(Valkey<br/>cache-tier)]
    kafka[[Kafka, Debezium, Flink,<br/>RisingWave: streaming]]
    lake[(Iceberg on SeaweedFS,<br/>Polaris, Trino, Superset: lakehouse)]
    ml[ml-platform<br/>Feast, MLflow, ONNX]
  end

  obs[observability<br/>VictoriaMetrics, Loki, Tempo, Pyroscope, OpenCost]

  edge --> keycloak
  edge --> offermatesvc
  edge --> cqrs
  edge --> vc
  edge --> agentpsp
  edge --> fixedge --> exchange
  offermatesvc --> frontdoor
  offermatesvc --> exchange
  offermatesvc --> agentpsp
  offermatesvc --> partneragent
  offermatesvc --> vc
  frontdoor --> vc
  frontdoor --> exchange
  exchange --> engine
  exchange --> verifier
  exchange --> partneragent
  exchange --> phee
  partneragent --> agentpsp
  agentpsp --> cardnet
  cqrs --> temporal
  temporal --> fineract
  phee --> fineract
  phee --> mojaloop
  hub --> cardnet
  mf --> phee
  mf --> vc
  cardnet --> tazama
  exchange --> tazama
  core --> yb
  core --> valkey
  core --> kafka
  kafka --> lake
  lake --> ml
  trustee -. "releases keys to attested HSMs" .-> ent
  openbao -. "create-only bootstrap" .-> ent
  core --> obs
```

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
