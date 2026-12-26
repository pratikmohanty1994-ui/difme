# Architecture Decision Records

Status of every ADR (built vs open): [adr-status.md](adr-status.md).

**When two ADRs conflict, the newer one applies** (owner 2026-12-24): the higher number, or the later dated amendment. An
ADR that replaces part of an older one says so. Newer ADRs that change older ones:

| Newer | What it changes |
|---|---|
| 015 | 001 and 005: Kong, APISIX, FoundationDB, Cassandra, Spark and Gatekeeper are gone; Envoy Gateway, YugabyteDB, Iceberg, Flink and Kyverno do their work |
| 019 | 001: Temporal, RisingWave, Harbor and Apicurio keep their data in the shared PostgreSQL, not YugabyteDB |
| 021 | 015: Trino only, no StarRocks |
| 022 | 001: the card-scheme simulator is built on moov-io/iso8583, not jPOS |
| 026 | 024: card codes and token cryptograms come from the security module, not from keyed hashes |
| 030 (6b), 031 | 030: a buying partner's agent holds its own PSP key and mandate; the exchange holds neither |
| 032 | 018, 020: bids arrive over FIX or as resting bids, not over REST |
| 035 | 008: the bank app draws its forms itself; the form server is for the back office |
| 042 | 034: inside a budget the human approves once, not per purchase. 030: a store may ask for 3-D Secure on an agent's purchase, and the bank checks the mandate |
| 045 | 042: OfferMate compares prices on the phone |

DIFME follows Financial Platform Architecture v1.2. These records log every deviation from the PDF and the reason for it.

## ADR-001 — Strict OSI licensing
**Decision:** Every runtime component must carry an OSI-approved licence. The PDF claims "100% OSI", but several of the components it names have since changed licence.

| PDF role | Issue | Replacement | Licence | Notes |
|---|---|---|---|---|
| L2 cache + CRDT rate limits | Non-OSI licence | Valkey 8 | BSD-3 | PDF §8 already evaluates Valkey. The PN-Counter CRDT for rate limiting is a Lua script plus per-region counters (`services/core/rate-limiter`). |
| Secrets management | Non-OSI licence | OpenBao 2 | MPL-2.0 | Linux Foundation project. PKI, transit, key release. Database passwords live one hour but are changed next to the database, not by OpenBao (2026-12-24, below). |
| Just-in-time infra access | Non-OSI licence | Warpgate | Apache-2.0 | Identity-aware SSH/HTTP/DB bastion with session recording. |
| Streaming SQL views | Non-OSI licence | RisingWave | Apache-2.0 | Postgres-wire streaming SQL with incremental materialized views, Kafka source and sink. |
| Event broker (Kafka API) | Non-OSI licence | Apache Kafka 4 (KRaft) via Strimzi | Apache-2.0 | No ZooKeeper. Tiered storage: see ADR-006. Wasm transforms → Kafka Streams / Flink. |
| Settlements DB (serializable, multi-region) | Non-OSI licence | YugabyteDB 2.25 YSQL | Apache-2.0 | Serializable isolation, geo-partitioned tablespaces, Raft. Also the Temporal persistence backend. |
| Audit log store | Non-OSI licence | ~~Apache Cassandra 5~~ Iceberg archive (ADR-015) | Apache-2.0 | Append-only audit history with time travel. |

**Database passwords that live one hour (2026-12-24).** Each service signs in to YugabyteDB with a login whose password is
changed every 15 minutes and is valid for one hour (`database-tier/db-init/rotate.sh`, CronJob `db-credentials`).

- **Not OpenBao's one-hour logins.** They are dropped when they expire, and on YugabyteDB `DROP ROLE` aborts the
  transactions running at that moment: 20 payments-like transactions for 6 drops at 1,500 a second. A changed password
  aborts none (0 of 29,844).
- **Two logins per role**, `<role>_a` and `<role>_b`, that act as the role, so tables keep one owner. A change touches the
  login that the service's Secret does not name, tries it, and then points the Secret at it. The one before still works.
- **The driver reads the login file** (`PGSERVICEFILE`) for each new connection; open connections stay open.
- **Not run by OpenBao**, because the database takes only mesh traffic, and the mesh's identities come from OpenBao. It also
  keeps an OpenBao outage away from payments, and works in the core profile.
- **If the changes stop,** new connections fail one hour after the last one; an alert goes out after 40 minutes.
- **Passwords that stay the same:** Debezium, Trino, Feast, the bulk-file job and the superuser. They read theirs only
  when they start.

**Operators reach the payment database through Warpgate (2026-12-24).** Until then Warpgate ran with nothing behind it.
Now staff sign in at Keycloak and open a database session from psql, which waits until they approve it in the browser
(`ingress-system/warpgate`, `https://access.difme.local:8888`, psql on port 55432).

- **What a person reaches follows their Keycloak group**, read again at each sign-in: `ops` reads (`payments-db`),
  `db-admins` changes (`payments-db-admin`), `audit` sees the sessions and changes nothing. Others reach nothing.
- **Nobody learns a database password.** Warpgate signs in as `support` (read-only transactions, the tables qry-svc reads)
  or `dbadmin` (acts as the tables' owner). Neither is the superuser.
- **Every query is logged** with the session's person. Recordings hold terminal sessions only, so the query log is the record.
- **Roles, not groups, in the token.** Keycloak leaves an empty list out, and Warpgate then keeps the old roles: somebody
  who had left their last group kept their access. The list of roles is never empty.
- **It moved to `ingress-system`**: it is a way in, and the edge passes its TLS through.
- **Warpgate's own admin user** (password in the Secret `ingress-system/warpgate`) is for emergencies.

## ADR-002 — Non-existent or proprietary items
| PDF item | Issue | Replacement |
|---|---|---|
| OpenAPI 4.0 | Not released (the "Moonwalk" draft) | OpenAPI 3.1, with a CI gate (oasdiff) that blocks breaking changes in every contract unless its version says so (`ci/openapi-breaking.sh`; on every push since 2026-12-24) |
| Financial message / scenario simulators | Not publicly available | Card-scheme simulator on moov-io/iso8583 (Apache-2.0) plus PSP, CBS and payment hub simulators (ADR-022; replaced the jPOS plan) |
| Hosted load-test execution | Paid SaaS | k6 (AGPL-3.0, run as it is) as a Job in the cluster; results go via remote-write to VictoriaMetrics when the observability profile runs (`ci/measure.sh`). The k6 operator was removed 2026-12-24: one k6 pod makes all the load that our clusters can take, and nothing used it |
| Hardware TEE | Hardware needed | The Android emulator has no hardware-backed keystore, so a software-simulated TEE signs EAT tokens; the RATS verifier is Veraison (Apache-2.0) |
| Three active regions | Paid cloud | Three k3d clusters simulate the regions (regions-verify: ClusterMesh, one YugabyteDB universe across them, MirrorMaker 2, WAN delay); provider-neutral OpenTofu modules are in `infra/modules/rke2-node` and `infra/scenarios/{b-cloud,c-hybrid-cloud}` (ADR-028) |


**Three regions, reduced simulation (built 2026-12-12; `regions-verify`).** One 16 GB runner cannot hold a full stack
per region, so only what makes DIFME multi-region runs (`ci/regions/up.sh`):
- three k3d clusters, `region-a` (primary), `region-b` (replica), `region-c` (disaster recovery), each with Cilium,
  joined by ClusterMesh, with a global echo service whose backends are in a and b;
- one YugabyteDB 2.25.1 universe, a node per region (placement `difme.region-<r>.zone-<r>`), replication factor 3
  across the regions, plus a table partitioned by region whose partitions live in per-region tablespaces;
- Kafka (KRaft) in a and b with MirrorMaker 2 from a to b, consumer group offsets translated;
- the rate limiter's PN-counter (`pn_counter.lua`) in a Valkey per region;
- WAN delay: every container of a region delays what it sends (netem): a and b 20 ms, c 60 ms, with jitter.

The data stores run as containers beside each region's cluster rather than in it: one universe across three clusters
needs stable node addresses, which the shared Docker network gives without cross-cluster pod DNS.

`ci/regions-check.py` checks: the universe spans the three regions; concurrent serializable transfers from two regions
move a balance once; losing region c under writes keeps writes going with every acknowledged write kept (RPO 0, RTO
measured) while c's partition is refused until c returns; replicated PN-counters agree and overshoot the global limit
by exactly (regions − 1) × the headroom while partitioned; 10,000 events reach b in order per key and a consumer
group goes on in b from translated offsets after a's broker stops; region c is answered by a and b through the global
service and by b alone once a's backend is gone. Not simulated: real WAN loss and bandwidth, real sites (BGP,
WireGuard, provider networks: ADR-028 bring-up).

**Counters between regions (built 2026-12-24).** Each region's limiter tells the others its own slots, at most every 50 ms and only
for counters that changed; the receiver keeps the larger value, so a lost or repeated message does no harm. The limiters
talk to each other (`POST /v1/slots`, only from a region named in `DIFME_RATE_PEERS`), so no region's Valkey is open to
another; the caller's identity is the mesh's to prove. While regions are cut off, the limit can be exceeded by (regions − 1) ×
what was left of it. Requests admitted within the replication delay can also exceed it. `ci/rate_regions.py` checks this with real limiters.

## ADR-003 — Runtime environment
**Decision:** GitHub Codespaces (4 cores / 16 GB) is the only runtime; there is no always-on host. The platform is split into profiles that can be switched on and off. CI (GitHub Actions, which is free for public repos) runs each profile's integration tests in ephemeral k3d clusters.
**Consequence:** Throughput and latency SLAs in PDF §1.1 and §12 are design targets. They are measured by k6 in CI on shared runners, so absolute numbers will be lower than on production hardware.

## ADR-004 — Repo visibility
**Decision:** The repository is public. The PDF's "CONFIDENTIAL" marking is not carried into the repo. Secrets live only in GitHub Actions secrets, Codespaces secrets and OpenBao.

## ADR-005 — Newer free alternatives (owner-approved 2026-11-17)
The owner chose each of these when offered a newer free alternative to the PDF component.

| PDF component | Chosen | Reason |
|---|---|---|
| NGINX Ingress Controller + ModSecurity | **Envoy Gateway** (Gateway API) + **Coraza** WAF running OWASP CRS 4 | ingress-nginx was retired upstream (no fixes after March 2026). Gateway API is the Kubernetes standard and routes UDP/QUIC and HTTP/3 natively. |
| MinIO | **SeaweedFS** | MinIO community edition stopped shipping binaries and images and is in maintenance mode. SeaweedFS is Apache-2.0, S3-compatible, has erasure coding and replication, and is light enough for a Codespace. |
| Istio with sidecars | **Istio Ambient** (ztunnel + waypoints) | GA since 1.24 and much lighter (PDF §17 candidate). mTLS STRICT, L7 policy, canary and circuit breaking keep working through waypoints. |
| Java 21 | **Java 25 LTS** | Current LTS. Fixes virtual-thread pinning on `synchronized`, adds scoped values and compact object headers. |
| React 18 / Svelte 4 / Angular 17 + Webpack 5 Module Federation | **React 19 / Svelte 5 / Angular 20 + Module Federation 2.0 on Rspack** | The old majors are out of support. MF 2.0 adds manifest-based remotes and type hints, and Rspack builds faster. |
| Native Android shell + uniffi | **Tauri 2 mobile** (Vue 3 UI + Rust core; Kotlin plugins for HCE/NFC/KeyStore) | One Rust codebase shared with the hub, first-class Android and iOS. |
| Iceberg catalog (unspecified) | **Apache Polaris** (Iceberg REST) | One catalog with RBAC and credential vending for Trino and Flink (Spark dropped, ADR-015; StarRocks, ADR-021). |
| Kong + APISIX | ~~Kept as in the PDF~~ **Envoy Gateway** (ADR-015) | One gateway instead of three. |

**Amended 2026-12-24 (web application firewall).** The edge ran the OWASP rules at paranoia level 2 for every host. Tested
with the deployed plugin release's own engine and rules, that refused ordinary requests: an apostrophe in a name or a
search ("men's shoes"), `PUT` and `DELETE`, signed tokens, and signing in from an app (a loopback `redirect_uri`). The hosts
whose requests are strictly parsed JSON or OAuth messages now run at level 1, the operators' tools stay at level 2, and
`ci/waf` checks on every push what must pass and what must still be refused.

## ADR-006 — Kafka tiered storage (decided 2026-11-17)
The PDF tiers old broker segments to object storage. Apache Kafka has the KIP-405 interface but no built-in S3 RemoteStorageManager; the available Apache-2.0 plugins are published by vendors.
**Current state:** event topics keep infinite local retention, and Flink archives every event to Iceberg on SeaweedFS (Day-0 history). **Decision (owner):** no KIP-405 plugin. Infinite retention plus the Flink→Iceberg archive is the tiering mechanism, which avoids vendor-named plugins.

## ADR-007 — Backups (decided 2026-11-17)
**Decision (owner):** keep Velero for cluster backup to SeaweedFS S3. The vendor word in its S3 plugin is accepted as a technical identifier.

## ADR-008 — Dynamic forms and business-process engine (owner-approved 2026-11-17)
These are additions to the PDF requested by the owner.

| Concern | Decision | Licence | Notes |
|---|---|---|---|
| Dynamic forms with user-defined metadata | **formio** open-source server **v4.11.0** + **formio.js v5.7.0** builder/renderer, **vendored** into `vendor/formio/` at pinned tags | OSL-3.0 (server), MIT (js) | The hosted SaaS was rejected (paid after trial). The source lives in this repo, is built into our own signed images, and is updated with `ci/vendor-sync.sh`. OSL-3.0 requires publishing modifications when deployed, which this public repo satisfies. |
| formio database | **FerretDB 2.7** on **PostgreSQL + DocumentDB extension** | Apache-2.0 / PostgreSQL / MIT | MongoDB Community is SSPL (not OSI). FerretDB speaks the MongoDB wire protocol. formio's own test suite runs against it in CI to catch gaps. |
| Business processes, human tasks, business rules | **Fluxnova 3.1.1** (FINOS fork of the Camunda 7 CE engine): BPMN 2.0, DMN, CMMN 1.1 | Apache-2.0 | CMMN is deprecated upstream and kept for backward compatibility only. Persistence is on PostgreSQL (officially supported). |
| Responsibility split (owner design) | **Fluxnova** owns business configuration and rules as DMN (limits, thresholds, eligibility, routing), **form-field constraints and dependencies** (required/visible/allowed values/ranges, cross-field rules) and human-centric BPMN. **Temporal** owns all orchestration between processes and services. Technical config and kill switches stay in flagd and GitOps. | — | Each formio form's metadata pins `decisionKey` + `decisionVersion`. A `form-rules` endpoint evaluates the DMN (debounced, cached by input hash) while the user types, and the same DMN is re-evaluated authoritatively on submit. |
| Temporal vs Fluxnova | **Both, split by purpose.** Temporal runs system sagas (payments, transfers; TLA+-verified). Fluxnova runs business processes: approvals, KYC/onboarding, disputes, and DMN rules editable by operations. | — | A Fluxnova external-task worker (`TemporalBridgeWorker` in `process-gateway`) can start Temporal workflows. |
| Process UI | **Process Studio** back-office micro-frontend: in-browser BPMN/DMN modelling with the **Apache KIE standalone editors**, a Fluxnova properties panel (assignee, formKey, decisionRef, external-task topic), deploy to engine, task inbox rendering formio forms, process monitoring. Fluxnova Cockpit/Tasklist/Admin are deployed for operations. | Apache-2.0 | bpmn-js/dmn-js were rejected because their licence requires a visible watermark (rule: open source with no limitations). |

## ADR-009 — Rule: open source and free with no limitations (owner, 2026-11-17)
Every component must be OSI-approved **and** free to use with no limitations: no watermark or attribution-display duties, no BSL/SSPL/ELv2/source-available licences, no usage-capped free tiers or paid feature gates. Copyleft (GPL/AGPL/OSL/MPL) is allowed; it imposes sharing obligations, not usage limits.

Applying the rule:
| Component | Problem | Replacement |
|---|---|---|
| bpmn-js / dmn-js | Watermark required | Apache KIE BPMN/DMN standalone editors (Apache-2.0) |
| Airbyte (PDF §5.5) | Platform under Elastic License v2 | **Apache SeaTunnel** (Apache-2.0): 100+ connectors incl. CDC, Zeta engine or Flink, web UI |

Unavoidable platform quota: GitHub Codespaces' free hours (Actions is unlimited for public repositories). No free hosting removes this.

## ADR-010 — Back-office stack and identity (owner-approved 2026-11-17)
| Concern | Decision | Licence |
|---|---|---|
| Identity provider (OIDC/SAML, LDAP federation, RBAC — PDF §4.1 "LDAP/OIDC") | **Keycloak 26.8.2**, realm `difme` with groups compliance / settlements / analytics / ops / process-designers | Apache-2.0 |
| Shell + React remotes | React 19.3, Module Federation 2.9 on Rsbuild/Rspack, TanStack Query, Zustand, Tailwind CSS 4 tokens | MIT |
| Compliance remote | **Svelte 5** exposed through Module Federation as a `mount(el, props)` function. SvelteKit's SSR router is not used inside a federated remote. | MIT |
| Analytics remote | **Angular 22** (latest; the plan said 20) + ECharts 6, shipped as an Angular Elements web component `<difme-analytics>` loaded by the shell's remote registry. Angular's builder is not Rspack, so a framework-neutral custom element is the integration contract. | MIT / Apache-2.0 |
| Process Studio / form builder | Apache KIE BPMN/DMN standalone editors 10.2 (lazy-loaded); vendored formio.js builder/renderer | Apache-2.0 / MIT |
| Auth in browser | oidc-client-ts (Authorization Code + PKCE); the token is shared with remotes through the singleton `@difme/auth` store | Apache-2.0 |
| Feature flags in browser | OpenFeature web SDK + OFREP provider → flagd | Apache-2.0 |

Performance budget (PDF §5.9): each remote's **initial** JS must be ≤ 200 KB compressed (CI gate). The KIE editors and the formio builder are larger, so they load lazily on first use and are excluded from the initial budget.

## ADR-011 — Bulk file processing (owner-approved 2026-11-17)
**Requirement:** CSV, flat (fixed-width), JSON and Excel files of about 10M records, fully processed in **≤ 5 minutes** (≈ 33k records/s sustained, end to end). Every record is validated against linked records in the database and against DMN business rules.

**Decision:** an **Apache Flink batch job** (operator already deployed) with:
- **Parallel reading.** File splits for CSV/JSON-lines/fixed-width; every record id is `sha256(file):byteOffset`. Excel goes through Apache POI's streaming reader (`ExcelToCsv`, constant memory) to CSV first, because Excel can't be split.
- **Hybrid DB validation.**
  - Static reference data (account master, products, limits) is snapshotted into keyed in-memory state at job start, with one partitioned bulk scan.
  - Volatile checks (balances, duplicates, status) are **batched async lookups** (≈1,000 keys per `IN` query) against YugabyteDB follower replicas. There is never one query per record. Follower reads may be 30 s old, so a file is checked only once they are no older than its upload (2026-12-25).
- **Rules.** The Fluxnova DMN engine is embedded in the operators. The pinned decision version is compiled once per job and evaluated in-process (µs per record), using the same DMN as the forms (ADR-008).
- **Idempotency.** Record ids are derived from the file SHA-256 plus the line number (UUIDv7-compatible), so re-running a file never double-applies.
- **Outputs.**
  - Valid records → batched sinks: TigerBeetle (≤ 8,190 per batch), Kafka or Iceberg.
  - Rejected records → error file with line number + reasons.
  - Run report → back-office.

**Throughput caveat:** writing 33k rows/s *into YugabyteDB* needs a multi-node cluster. The single-node Codespace cluster can't sustain it. The 5-minute target is measured by a CI benchmark on a generated 10M-record file, and the measured figure is published rather than assumed.

**In use (2026-12-24).** Until now only the benchmark ran the job. What was built, and where it differs from the above:
- **Two people.** One member of the settlements or operations team uploads a file in the back office. It is checked, and nothing is paid until a *different* person releases it; the database refuses anything else. Tokens issued to an agent are refused, on both steps.
- **One pod per file.** KEDA starts a pod when a file waits and none runs otherwise. The pod runs the Flink job in its own JVM. A `FlinkDeployment` per file would need rights over the cluster's API for the same work.
- **Payments go through the payment API**, one call per record, not straight into the ledger or Kafka: a record in a file gets the same limits, fraud check and saga as any other payment. The idempotency key comes from the upload and the record, and a reference is reserved before it is sent, so a pod that dies half-way does not pay twice.
- **Both accounts** must be active and in the file's currency. Account opening fills the account master (`bulk_ref`).
- **The error file** is safe to open in a spreadsheet: a record that begins like a formula is written as text.
- A file is one Flink split, so reading it is not parallel. The five-minute target is met all the same.

## ADR-012 — Efficiency rule and service runtimes (owner-approved 2026-11-17)
**Rule:** everything must be extremely lightweight (low RAM/CPU/I/O) even with the whole platform running, while keeping maximum throughput and minimum latency. Numbers are measured in CI, not assumed.

**Runtimes (hybrid):**
| Services | Runtime | Why |
|---|---|---|
| rate-limiter, consistency-router, projection-svc, replay-engine, rehydration-svc | **Native image** (Mandrel, GPLv2+CE) | ~25–50 MB RSS, ~50 ms start; these are I/O-bound, so JIT peak speed matters little |
| cmd-svc, qry-svc, saga-orchestrator, process-gateway | **JVM 25 + AOT cache** (JEP 483/514/515), compact object headers, tuned GC | Hot paths keep JIT peak throughput; JNI clients (TigerBeetle, FoundationDB) and Temporal are simpler on the JVM; the AOT cache removes most warm-up |
Each service's RSS, startup and throughput are recorded by CI and compared against the previous build. (Since 2026-12-24 in the cluster runs, `ci/footprint.py`: a service needs its database and Kafka to start and to do its work.)

**Measured (CI, 2026-11-17):** native images built for rate-limiter, consistency-router, projection-svc and replay-engine. process-gateway moved to JVM + AOT cache: the Temporal SDK's shaded gRPC/Netty fails native-image analysis (`ApplicationProtocolConfig` in the image heap). Revisit once the SDK ships native-image metadata.

**Native revisit, closed 2026-12-06 (decision: process-gateway stays on JVM 25 + AOT cache).** Temporal SDK 1.41.1 now ships native-image metadata, and the Fluxnova engine is test-only (the gateway calls the Fluxnova service over REST), so this was re-tried with the `native-trial` workflow on the Mandrel jdk-25 builder:
1. As-is: the same `ApplicationProtocolConfig` found in the image heap (static ALPN config in the shaded `io.grpc.netty` package, while the SDK's metadata makes `handler.ssl` run-time initialised).
2. With `--initialize-at-run-time=io.grpc.netty.shaded.io.grpc.netty`: the heap error is gone. Analysis then fails on an optional dependency, `org.bouncycastle.openssl.PEMParser`, because Quarkus links everything at build time.
3. With BouncyCastle `bcpkix` added: it fails on the next optional dependency, Jetty NPN (`JettyNpnSslEngine` → `org.eclipse.jetty.npn.NextProtoNego$Provider`).

Finishing the native build means porting Quarkus's own Netty substitutions (about 40 `@TargetClass` classes in `quarkus-netty`) to the shaded `io.grpc.netty.shaded.io.netty` package, and keeping them in step with a third-party SDK's private internals on every Temporal upgrade. That is fragile code on a path that is not latency-critical (form rules and the BPMN↔Temporal bridge), and the AOT cache already removes most JVM warm-up. Both experimental changes were reverted. Revisit when the Temporal SDK offers an unshaded-Netty or native-tested client (then `native-trial` is one dispatch).
Bulk benchmark (ADR-011), 10M records with DB + DMN validation on a 4-vCPU runner: **855 s → 56 s (178,571 records/s)** after the JVM-shared account snapshot, memoised DMN, flat POJO records and per-partition counting.

## ADR-013 — Cilium data path in the Codespace (verified live 2026-11-17)
Inside k3d (Kubernetes-in-Docker on a Codespace), Cilium's full kube-proxy replacement left host-network pods unable to reach ClusterIP services, even with legacy host routing and cgroup-root changes. The node-agent namespaces depend on that path.
**Decision:** the Codespace cluster runs Cilium **alongside k3s kube-proxy**. eBPF networking, network policy (L3–L7), WireGuard and Hubble stay. Real clusters (RKE2 on VMs or bare metal, `deploy/fleet/rke2-config.yaml` with `disable-kube-proxy`) use `kubeProxyReplacement: true` for the full eBPF service data path (PDF §4.6), where it is supported natively.

**Live base-profile measurements (Codespace, 4 cores / 16 GB, 2026-11-17):** 13/13 apps Synced+Healthy.
Excluding high-churn objects from Argo CD (policy reports, Gatekeeper status, Cilium endpoints, leases/events), status-only update suppression, a 300 s reconcile and a 300 s Gatekeeper audit reduced Argo CD's controller from ~300–900m bursts to **4–6m** and Gatekeeper from ~120–400m to **~5m**. The node idles at **0.22–0.68 cores, ~4.9 GB**.

## ADR-014 — Testing toolset: lean 4 (owner-approved 2026-11-17)
PDF §4.5 lists nine overlapping tools. Each capability is covered once:
| Capability | Tool | Replaces |
|---|---|---|
| UI cross-browser E2E, visual regression, API functional | **Playwright** | Cypress, TestCafe, Karate, Newman |
| Load / performance (a Job in the cluster, results to VictoriaMetrics) | **k6** | Gatling, Locust |
| Contract + generated tests from OpenAPI / GraphQL specs | **Schemathesis** | LLM-based test generation (paid API; non-deterministic) |
| ISO 8583 / financial message simulation | **scheme simulator on moov-io/iso8583** (ADR-022; was jPOS) | MSGSIM / FINSIM |
**Back office in a browser (2026-12-24).** `backoffice/e2e` opens the built shell and every part of it in Chrome, as each team, before an image is made. The first run found that the back office could not open at all: its start-up called a function the flag library does not have. It also found that one failing part blanked the whole page. Both are fixed. Type checks and unit tests of all parts now run in CI too. Layout is checked by position and overflow; pictures are not compared pixel by pixel, because fonts differ between machines.

Unit tests stay in each stack's native runner (JUnit 5, Vitest, Rust `cargo test`). Fewer tools mean less CI time, fewer images and less RAM (ADR-012).

## ADR-015 — Remove redundant components (owner-approved 2026-11-17)
| Removed | Covered by | Saving |
|---|---|---|
| OPA Gatekeeper, Sigstore policy-controller | **Kyverno** (validate/mutate/generate + signed images, SLSA and SBOM attestations); the 2 Gatekeeper constraints were ported (`restrict-registries`, `no-plaintext-secrets`) | 2 controllers and their webhooks |
| Kong, APISIX | **Envoy Gateway**: Gateway API routes, URL rewrites, JWT verification against Keycloak (SecurityPolicy), rate limits and timeouts (BackendTrafficPolicy). One proxy hop instead of two. | 2 proxies; supersedes the "keep Kong + APISIX" row of ADR-005 |
| FoundationDB (+ operator) | **YugabyteDB** serializable unique-key table `core.idempotency_key` (same contract as `specs/tla/Idempotency.tla`); LINEARIZABLE → YugabyteDB | about 1 GB, plus the cluster-file plumbing |
| Cassandra (+ k8ssandra operator) | **Iceberg** Day-0 archive (audit history, time travel) + YugabyteDB outbox for recent events; APPEND_ONLY → Iceberg | about 2 GB |
| Spark operator | Flink (batch + streaming) and dbt on Trino | 1–2 GB when running |
| PostgresML | MLflow + ONNX serving | about 1 GB |
| Argo CD's bundled Dex | Keycloak | 1 pod |

**Who may use a route (fixed 2026-12-24).** Customers and staff sign in to one Keycloak realm, so a valid token says who
someone is, not what they may open. The console's API (`ops.difme.local/api`: settlements, audit, analytics, exchange, process)
and the public API (`api.difme.local`: payments, transfers, accounts) checked only the token, and the services behind them
trust the edge. A signed-in customer could have read staff data, and named any account in a payment. Found by reading; the
platform holds no real customers. Now each part of the console names its groups, and the public API admits only systems the
operator puts in the group `payments-api` (none by default); customers use `bank.difme.local`, where the account comes from
their sign-in. `ci/edge-access-check.py` fails when a route of that realm names no group, and `ci/bulk-check.py` tries the
doors as a customer on a cluster.

Kept on purpose:
- **Temporal + Fluxnova:** system orchestration vs business processes.
- **RisingWave + Flink:** serving SQL views vs CEP and sinks.
- ~~**Trino + StarRocks:** federated SQL vs OLAP.~~ Superseded by ADR-021: Trino only.
- **Loki/Tempo/Pyroscope:** logs, traces, profiles.
- **Harbor/Tekton/Fleet/external-dns:** the owner had no preference.

## ADR-016 — WASI Preview 2 plug-ins on Wasmtime; CRDT merge verified (owner-approved 2026-11-18)
- **Promoted from PDF §17 (v2.0).** Sandboxed plug-in logic (fraud rules, limit checks) ships as WASI Preview 2 components. They run on **Wasmtime** (Bytecode Alliance, Apache-2.0), embedded in Rust in the Tauri edge app and the QUIC hub.
- **Why not WasmEdge (the PDF's choice):** Wasmtime is the reference implementation of WASI Preview 2 and the component model, so it has the most complete support; WasmEdge's lags.
- **Also promoted:** `specs/tla/CrdtMerge.tla` verifies offline edge spending as an escrow ("bounded counter") CRDT. The edge's automerge document carries this counter. A mutation test confirms the spec catches overspending.
- **Built 2026-12-05.** The hub host (`services/hub/wasi-host`) loads only Blake3-pinned components, grants no capability by default and enforces fuel, deadline and memory limits. FR-01's kernel arithmetic ships as a component (`services/hub/plugins/fr01-buy`, WIT `difme:plugin@0.1.0`): parameters come from `verticals/fr01-buy/vertical.yaml` (`pack.json`, checked in CI), and results equal the Java kernel's on 162 vectors that `exchange-rails` `PluginVectorsTest` writes and the hub tests replay.
- **The hub has the device's evidence appraised (2026-12-24).** It relays the attestation verifier's nonce to the phone (a stream that starts with an empty frame) and has the evidence that comes back with a payment checked. Core gets the verdict, not the evidence. Before, the phone made its own nonce, the hub never called the verifier, and core took any non-empty token for a genuine device; no check was skipped because of it. The verifier also compares the rule component's hash with the one *signed* in the evidence. If the verifier is down the payment goes on as not attested. A score counts only from an attested device with a model, and is published on `edge-scores.events.v1` for the fraud features (ADR-021).
- **The hub's certificate** comes from the platform's CA through cert-manager and is read again when it is renewed (2026-12-24). Before, the hub made a self-signed one at every start, which no phone could have trusted. Its unused settings (Kafka, Valkey, tracing, profiling, a SPIFFE socket) are gone. The app takes the hub's address and that CA from its settings (`DIFME_HUB_ADDR`, `DIFME_HUB_CERT`), which nothing read before; without them it stays offline, as in the demo.
- **Only the account's own phone may pay through the hub (2026-12-25).** The hub answers anyone who reaches it, and until now neither it nor core checked that a phone belonged to the account it named: a payment could be sent from any account whose id was known. Now a signed-in customer links their phone in the bank app (`/bank/v1/wallet/devices`; the shell sends the phone's name and public key, the edge says who the customer is), and core takes a payment on its gRPC port only with that key's signature over the payment itself. Core rebuilds the signed bytes from the payment it is about to make (`SignedIntent`, held to the phone's own code by a shared vector), so nothing in it can be changed on the way. An unlinked, removed or unknown phone is refused; the phone keeps the payment and says why. This is separate from the evidence appraisal, whose absence stops nothing.
  - A wallet account that is opened for a phone cannot pay more than it holds; the ledger refuses.
  - The hub can reach core's gRPC port only. The HTTP port takes its caller's word for the account and is for the edge, the saga orchestrator, the bulk runner and the bank's facade.
  - Each installation now makes its own name; before, every phone was called `device-emulator`.
- **A phone hears what became of its payments (2026-12-25).** At each sync, after its waiting payments, a linked phone asks through the hub for its account's payment events (a stream that starts with two empty frames). The request is signed by the phone's key over the account, the time, its positions and its wallet changes; `rehydration-svc` has core check it against `core.payment_device` before it reads or stores anything, so the hub needs no trust and a removed phone gets nothing. A signature is good for five minutes.
  - The endings come from the read model (`read.payment_view`), by account, a page at a time from the phone's own position. A position counts only once the phone has applied the page and stored it. At first the service read every partition of the payment topic and kept positions in Valkey, so a sync read everybody's payments since the phone's last one; it no longer uses Kafka or Valkey.
  - `PaymentCompleted`, `PaymentCompensated` and `PaymentRejected` now name the accounts and the caller's key. They named neither, so no phone could have been given an ending. The payer sees every event of a payment without scores and reasons; the payee only that the money came.
  - A payment the ledger refuses after core took it is shown as refused, and its amount can be spent offline again. `OfflineReserve.tla` models that step; the amount is taken off when it is read, so it can't come back twice.
  - **Core's gRPC port did not exist.** The hub calls port 9000, but `cmd-svc` served gRPC on its HTTP port (`use-separate-server=false`), so no payment from a phone could have reached core on a cluster. Both services now listen on 9000. The cluster checks do not send a payment through the hub, which is how it stayed unseen.
- **The customer sees which phones may pay (2026-12-25).** The bank app lists them under Wallet, Offline pay, and removes one after a second tap; a removed phone can be linked again. On opening, the app tells of every link the customer has not yet said they know, one that was removed again within 90 days included. What they know is kept on their own device, so whoever links another phone can't hide it. A link they make themselves on that phone is no news.
- **Offline rights are backed by money set aside in the ledger (2026-12-25).** *This is the coordinator's default, not yet a decision of the owner, who can change it.*
  - The customer asks in the bank app for an amount, for the phone they are using. Core moves it from the wallet account into the reserve of that account and phone, a ledger account that can't go below zero and still holds the customer's money. Only when the ledger has moved it does the bank's copy of the wallet grant the phone the same rights.
  - A payment from a phone is always paid from its reserve, so it can't bounce for lack of money if it was signed while the phone was linked and arrives in time.
  - What the phone doesn't need it gives back: it gives up the rights in its own wallet first, and core returns the money when it hears of that.
  - A removed phone's payments are taken for 7 more days if they were signed before the removal; those signed after are refused. An hour after those days the rest goes back to the account. A phone that is linked again pays nothing offline until the bank has answered it.
  - Caps: INR 5,000 a phone and INR 10,000 an account (`difme.offline.*` in `cmd-svc`).
  - Every move is stored first, and its id is the ledger transfer's id, so a retry or a restart moves nothing twice; a sweep finishes what was left. `specs/tla/OfflineReserve.tla` states the rules for every order of set-aside, sync, payment, removal, refusal and retry.
- **The bank holds the hub's side of the wallet (2026-12-25).** Before, each phone made its own stand-in for the hub and granted itself rights. Now a linked wallet starts empty, and the balance and the rights come from the bank. The merge is the phone's own code (`services/hub/wallet`) in a small container next to `cmd-svc` (`services/hub/wallet-replica`, reachable from that pod only). It takes a phone's changes only for that phone's own entries, and core stores the document in PostgreSQL. All phones of an account see its payments.
  - **`crdt.deltas.v1` is gone.** Core merges in the same request, and the stored document keeps its whole history, so a topic would only be a second copy that nothing reads.
  - An unlinked phone stays a labelled demonstration with simulated amounts.
- **The app syncs while it is open (2026-12-25):** when it starts, when the network is back and when it is looked at again.
- **A further phone is linked by a linked one (owner, 2026-12-25: push, not OTP or biometrics).** The first phone rests on the bank sign-in. Any later one waits (HTTP 202) until a phone that is linked already says yes.
  - The answer is signed by that phone's hardware key over the account, the request, the new phone, its key and the yes or no. Both phones work out the same six-digit code from the request and the new key, so the customer compares what will really be linked.
  - A push is only a nudge: it names no account or amount, and nothing is decided from it. What waits is read from the bank, signed in.
  - Removing every phone and linking one's own is no way round: after a removal, a new phone with no linked phone waits 24 hours, and phones removed in that time are told and may say no. At most 5 requests a day.
  - A phone's payment that ends refused is told to the account's phones the same way.
  - Payments, eSign and KYC keep their own checks.
- **Remaining risks.** The time in a payment is the phone's own. Whoever can sign with a stolen phone after its removal can backdate a payment; the loss is limited to that phone's reserve and to the waiting time. A phone believes what the bank tells it about its balance. A wallet's document grows with its payments and one above about 12 MiB no longer syncs; nothing compacts it yet.
- **The phone's own score (2026-12-25).** The phone scores each offline payment from four things it knows: the amount against its owner's usual, payments in the last hour, a new payee, and how much of the reserve is used. The model (`ml/edge/train.py`, `edge/core/src/ml.rs`) learned from simulated customers and thieves, and is named `offline-risk-0.1-simulated`. The score reaches the fraud features, but core refuses a payment for it only when `EDGE_REFUSING_MODELS` names the model; the list is empty until a model has learned from labelled payments.
- **A linked phone's evidence (2026-12-25).** Phones aren't registered with the attestation verifier. The phone sends its public key with the evidence, the verifier checks the signature with it (a key on file goes first), and core gives the verdict weight only when that key is the one the phone was linked with.
- **The bank's app on Android, and its sync while closed (2026-12-25).** `bank-apk.yml` builds the app (`src-tauri/tauri.bank.conf.json`, shell in `edge/app/android/bank`); the demo has a simulated bank over the phone's real offline wallet. When the app is left, Android plans a job for as soon as there is a network and another about every 15 minutes, also after a restart (`SyncJob.kt`; Android may delay both to save power). The job delivers offline payments, hears what became of earlier ones and shows the push notices that wait, up to the last 10. Only one core has the wallet's files open: the job uses the open app's, and an app that starts stops the job first (`background.rs`).
- **The wallet document is started anew before it gets too large (2026-12-25).** An automerge document keeps every change, and core refuses one over 8 MiB. When the bank's copy passes 1 MiB (about two thousand payments), the replica service writes a new one: the same rights, spent and given-back totals, payments that are still under way, and those that ended in the last 90 days, at most 1,000. A phone recognises the new document by its first change, reads it whole, and writes its own entries that the bank had not seen into it; a phone that was away for months does the same (`services/hub/wallet/src/fresh.rs`). A payment is left out only after its own phone has recorded how it ended. Random histories of two phones end with the same rights as without a new document (`wallet/tests/replica.rs`).
- **Open.** The bank app shows a push while it is open (on Android also while it is closed, at the next job). The push server is open to phones since 2026-12-25: at the edge a phone can only read, on `push.difme.local`, and only its own topic of 128 random bits; only the agent PSP, the ACS, card-issuer and `cmd-svc` can publish. That has not run on a cluster yet. There is no real fraud to learn from yet, so the phone's score comes from simulated payments and only informs (below). On iPhones nothing syncs while the app is closed. A cluster check now links a phone, sets money aside, pays offline and syncs through the hub (`ci/phone-check.py`, profile `hub`); it has not run yet.

**A phone shows that its key is in its chip (built 2026-12-25):**

- An Android chip that makes a key signs a statement about it, whose certificates end at a root of Google's (Android Key
  Attestation, a public scheme). The app has the phone's key made that way and sends the certificates when the phone is linked.
- `cmd-svc` (`KeyProof`) believes them when the statement is about the key that is being linked and this phone's name; the key
  was made in the chip and only signs; the phone is locked and runs its maker's system; DIFME's app, signed by its own key,
  asked for it; no other certificate in the chain makes such a statement (a chip key can sign a certificate its owner made
  up); and none is on Google's list of leaked chips. Google's certificates for a chip live for weeks and a phone may be linked
  much later, so they must have been valid when the key was made.
- What was shown (`STRONGBOX`, `TEE`, or nothing) is kept with the phone and listed in `GET /bank/v1/wallet/devices`.
- `PHONES_KEY_PROOF=record`, the default, links a phone without a proof too: emulators and iPhones have none. `require` links
  only phones with one, and starts only when the app's package, its signer and the list of leaked chips are set. A bank in
  production sets it. The list has to be reachable or mirrored; when it can't be read for 7 days no phone is linked.
- Checked against chains of real phones that Google publishes for this, a locked and an unlocked one. *Not done:* the same for
  iPhones (Apple's App Attest); a run on a real phone. A phone that was offline when the app first started may have a key
  without a proof, and under `require` the app must then be installed anew.

## ADR-017 — Error-handling and resilience standard (owner-approved 2026-11-18)
**Distributed transactions:** Temporal sagas only, no separate LRA coordinator. Temporal provides LRA semantics (start, complete, compensate) with durability.
- Forward steps retry a bounded number of times with backoff.
- **Compensations retry until they succeed** (unlimited attempts, capped backoff), so a refund can never give up. Compensations are idempotent, and their failures are counted and alerted.

**Idempotency (three layers):**
- **Command:** the UUIDv7 `Idempotency-Key` is claimed **in the same transaction** as the payment and its outbox event. Before this, a failed write left the key claimed with no payment behind it.
- **Side effects:** step-derived ids (`StepIds`) make TigerBeetle transfers and events duplicate-safe.
- **Saga:** workflow id = payment id with `REJECT_DUPLICATE`, so no second run can start, even after the first finishes.
- **Consumers:** the inbox table.

**Transactional outbox:** payment + outbox row in one transaction; Debezium relays it to Kafka.
- The relay never skips records: `errors.tolerance: none`, retries for 10 min, idempotent producer, `acks=all`. A stopped relay is alerted.
- **Recovery sweeper:** accepted payments whose dispatch never finished (crash, timeout, open circuit) are re-dispatched every 15 s. Safe because every step is idempotent; the backlog is alerted.

**Database conflicts:** `TxRetry` re-runs the whole transaction on SQLSTATE 40001/40P01 (YugabyteDB serializable) with full-jitter backoff. Nothing else is retried.

**Synchronous calls** use SmallRye Fault Tolerance: every outbound call has a timeout, a circuit breaker and a bulkhead.
- **Retries** only for idempotent calls (ledger by transfer id, saga start), with jitter. Business rejections are neither retried nor counted as failures.
- **Rate limiter:** not retried (an acquire isn't idempotent). On failure it falls back to a conservative per-pod token bucket, so an outage degrades throughput instead of stopping payments or removing the limit.

**Throttling, layered:**
- **Gateway:** fixed per-route rate limits.
- **Service:** an adaptive concurrency limit (AIMD on latency) sheds excess with 503 + `Retry-After` instead of queueing.
- **Shared:** the per-account rate limiter.
- **Kafka consumers:** bounded polls with pause/resume (backpressure).

**Messaging failures:**
- **Transient:** a retry ladder of delay topics (1 s, 10 s, 60 s), then the DLQ.
- **Poison messages:** straight to the DLQ.
- **DLQ records** keep the original headers plus reason, cause, source topic/partition/offset and a retryable flag. The source offset commits only after the DLQ write is acknowledged.

**Observability:** every degraded path has a metric and an alert. That covers circuit opened, bulkhead rejecting, rate limiter degraded, load shedding, dispatch backlog, stuck compensation, DLQ growth and outbox relay down.

*Made true on 2026-12-24.* The alerts existed, but most had no data: nothing collected the core services' metrics, and eleven
of the metrics that alerts and dashboards read were sent by nobody. The canary gate read "no data" as "no errors" and let every version
through. Now the services' pods are scraped, payments report how they ended and how long they took (`PaymentMetrics`), Kafka
reports consumer lag and Connect its dead tasks, and costs come from OpenCost's own metrics. The gate first asks whether
the service is measured, and `MetricsMissing` fires when it isn't. `ci/alerts-check.py` fails when a metric has no sender.
Dropped: the alert on schema breaks (CI and the registry refuse them) and the one on fraud false positives (nobody labels
stopped payments).
Since 2026-12-25 three more things are measured. The hub times phones: opening a QUIC connection, the round trip, packets
sent and lost, and a payment from its stream to its answer. The archive writes when each payment event reached the
lakehouse (`marts.archive_daily`; an event can be queried up to 2 s after that). False alarms are counted where a person
decides: account openings that the fraud screen stopped and an officer cleared. The back office used to show every alert in
the review queue as a false positive, and an unmeasured cost as zero; both are corrected.
A connector whose task dies is started again by the Kafka operator (a slow database once stopped the relay for good).
Since 2026-12-25 the waypoints and the edge gateway are scraped too: requests, failures and times of every service behind
them, in any language, with nothing in its code (`ServiceFailing`, `EdgeRouteFailing`). The hub's own counters, which it
always published, are collected as well.
The card network and the acquirer passed no waypoint and were not counted. The directory server, the ISO adapter, the
3DS Server and Hyperswitch now sit behind their entity's waypoint. The network's switch and the ACS can't: ISO 8583 is not
HTTP, and ztunnel checks who calls their other ports, which a waypoint would hide. They count their own answers
(`services/scheme-sim/internal/meter`: ISO 8583 by response code, HTTP by status, with times), for `ListenerFailing` and
the same two dashboard panels. An issuer or network that can't decide (91, 96, no answer) is a failure; a decline is not.
Still not counted: other calls between two pods without a waypoint, such as to the shop, Tazama or the databases.

**Lifecycle:** 20 s graceful shutdown. Outbound HTTP clients have connect and read timeouts.

**Gateway (done 2026-12-05):** `BackendTrafficPolicy` on the three API routes (gateway-config/routes.yaml): circuit
breakers (overflow answers 503 at once instead of queueing), passive outlier ejection (5 consecutive 5xx or 3 gateway
errors in 10 s → 30 s out, at most half the replicas; one replica stays in through Envoy's panic threshold), and
retries only on `public-accounts`, whose route now matches GET only (2 retries on connect failure, reset, refused stream
or gateway error, 2 s per try, 50–500 ms backoff). No retries on payments (idempotency by key, retried by the client) or
on the back-office route (process writes and the settlements SSE stream). Validated against Envoy Gateway v1.4.0's CRD
schema with unknown fields forbidden; cluster-verify's core profile fails unless all three are Accepted.

**DLQ tooling (done 2026-12-05):** replay-engine `GET /v1/dlq` (queues, depth per partition), `GET /v1/dlq/{dlq}`
(records with their failure headers), `POST /v1/dlq/{dlq}/replay` ({partition, fromOffset, toOffset?, force?}, at most
1,000 records). A replay goes to the consumer's first retry topic (`difme.dlq.replay-to`, e.g.
`projection-svc.payments.dlq → projection-svc.payments.retry_1000`), not to the shared source topic, so no other consumer
sees a duplicate; the `dead-letter-*` / `delayed-retry-*` headers are dropped so the record starts a fresh retry ladder
(SmallRye keeps the ladder's state in them), the CloudEvents headers stay (the inbox dedupes by `ce_id`), and
`dlq-replayed-from` records where it came from. Poison records need `force`; only configured DLQs can be read or
replayed. Tests: `DeadLettersTest` (Kafka's mock clients); cluster: `ci/dlq-check.py` in the streaming profile (poison
into the retry topic → DLQ → plain replay refused → forced replay → back in the DLQ with `dlq-replayed-from`).

**Coverage audit (2026-12-06).** Kafka consumers in the repo: projection-svc (SmallRye, retry ladder + DLQ, above),
rehydration-svc (reads a topic on demand for a gRPC call: no group, nothing to dead-letter) and the Flink fraud job
`fraud-cep`. Until now a record `fraud-cep` could not decode threw in its deserializer, failing the job, which then
restarted onto the same record forever. Now it becomes a dead letter on `fraud-cep.payments.dlq` with the original
headers plus the standard `dead-letter-*` headers (`dead-letter-retryable=false`), counted (`difme_dlq`, alert
`FlinkDeadLetters`); the job reads its own replay topic `fraud-cep.payments.replay`, which replay-engine replays to, so
a replay reaches no other consumer. The job restarts with exponential backoff (1 s → 2 min) and `FlinkJobRestarting`
alerts on a restart loop; Flink metrics go to VictoriaMetrics (Prometheus reporter, `difme/metrics` pod label). Tests:
`FraudCepJobTest`; cluster: `ci/dlq-check.py` now checks both consumers. Outbound HTTP: every Java `HttpClient` call
now has a connect and a request timeout (process-gateway `Deployer`, saga-orchestrator Fineract / Keycloak / Tazama
calls, the hsm's OpenBao calls, pos-sim); the Go clients already had them. Calls made from Temporal activities rely on
Temporal's bounded retries with backoff rather than a circuit breaker.

The cluster run of both parts of `ci/dlq-check.py` passed on 2026-12-24 (run 51623725928).

## ADR-018 — DIFME product scope and DiscountAI integration choices (owner-approved 2026-11-18)
Source documents: DIFME PRD/FRD v1.0 and DiscountAI E2E Architecture v4.1. The financial platform built so far is the substrate.
- **Order of work:** platform items first (section B: hub, edge app, ML), then the DiscountAI vertical slice (FR-01).
- **External rails:** a port (interface) per rail, with an open-source simulator behind it. Covered rails: card-network agentic credentials (two networks), network tokenization services, RBI-licensed PA escrow, merchant PSP checkout (UCP/ACP), UPI. ISO 8583 0100/0110 runs through the card-scheme simulator (ADR-022). Real providers plug in later without changes elsewhere.
- **Matching engine** (SBBA auction, CLOB, 50 ms window (500 ms since ADR-049), < 5 ms p99): Java 25 with Aeron + SBE + Agrona (zero-GC hot path). Aeron Cluster provides a Raft-replicated, deterministic order book. This replaces the documents' Rust choice, because Aeron's first-class clients are Java and C.
- **Licence swaps** (hard rule, see ADR-009): the documents name CockroachDB (source-available since 2024), DragonflyDB (BSL 1.1) and Redpanda (BSL). They map to **YugabyteDB**, **Valkey** and **Apache Kafka**, all already in the platform.
- **Amendment (owner-approved 2026-12-05): the escrow leg is a pre-authorisation on the buyer's card.** Until now the
  escrow "hold" was only a booking, and the buying partner was paid its principal at execution. Now:
  - **At execution** the buyer's B is pre-authorised on the buyer's card (ISO 8583 0100 with field 25 = 06, through
    PH-EE `DifmeCardHold`, the rails worker, Hyperswitch with manual capture and extended authorisation, the acquirer
    and the scheme to the issuer). The escrow records B as `PENDING_CAPTURE`; nothing is booked on the core banking
    system and nothing is paid out. If the card declines the hold, no partner is asked to buy. If nobody can buy, the
    hold is voided (0400).
  - **Merchant dispute window:** it starts at the delivery confirmation (proof of delivery) and lasts the pack's
    `settlement.dispute_tat_days` (default 7). When it closes, the card is captured (0220 completion, at most the held
    amount), the captured amount is booked into escrow, and only then are principal A paid to the partner and fee F to
    the exchange (owner: "after capture"). Yield Y follows after the return window, as before. (Fixed 2026-12-24: the
    escrow pass releases it. Until then only a call that nobody made did, so it would have stayed in escrow.)
  - **Keeping the hold alive:** while the window is open, a hold about to lapse (the issuer keeps a pre-authorisation 30
    days on the simulated scheme, `CARD_PREAUTH_VALIDITY`) is extended with the scheme's zero-amount pre-authorisation
    naming the original (field 37 = its RRN, field 90 = its original data elements). If the issuer declines the
    extension, the hold is captured at once while still valid; the money waits in escrow and is paid out only when
    the window closes (owner: "capture early").
  - **A return or dispute decided for the buyer before the pay-out:** the buyer's share comes off what is captured (a
    full return voids the hold), and the partner keeps the merchant's refund in place of that part of A, so there is
    no clawback. After the pay-out, the earlier two-leg return applies.
  - Built in card-issuer (`preauth.go`), scheme-sim (`scheme/preauth.go`, adapter, acquirer `/capture`, `/void`,
    `/extend`), Hyperswitch vendored patch 0004 (the test connector's manual capture, capture, void and
    ExtendAuthorization), rails-worker (`hyperswitch-hold`), and exchange-rails/exchange-svc (`CardHolds`, escrow pass
    `POST /v1/exchange/escrow/run`, which also runs every minute).
- **Amendment (owner 2026-12-06): capture at the merchant's presentment, not after the dispute window.** Checked
  against the public Visa Core Rules (Visa Public, edition 24 Oct 2026): an Indian domestic card-absent authorisation
  is valid 2 days (PAN not tokenised) or 4 days (Table 5-12); extended authorisation in India is for MCC 6300 only;
  there is no zero-amount validity extension (an incremental "does not extend the processing timeframes", and an
  account verification must not initiate a purchase, §5.7.2.1); and a marketplace deposits once the goods "are shipped
  or provided" (§1.5.6.1, Table 1-10). So a hold cannot be kept until 7 days after delivery on Visa. Now:
  - **The exchange presents the buyer's card as soon as the merchant presents the buying partner's.** A merchant that
    charges the partner's card as a sale (the hub's checkout, `MerchantCheckoutPort.presentsWithAuthorisation`) presents
    it with the approval, so the buyer's card is captured at execution. A merchant that authorises at purchase and
    presents at shipment reports it on `POST /v1/exchange/auctions/{id}/presentment`, and the buyer's card is captured
    then. The captured B is booked into escrow (`HELD`).
  - **B waits in escrow until the dispute window closes** (`payoutAtMs` = delivery + `settlement.dispute_tat_days`);
    then A goes to the partner and F to the exchange, as before. A return before the pay-out is refunded out of escrow
    to the buyer's card, and the partner keeps the merchant's refund in place of that part of A (no clawback).
  - **The zero-amount extension** stays for the time between purchase and a later presentment (Mastercard's
    preauthorisation, 30 days, which a further preauthorisation for the same transaction extends; per the 2021 public
    Transaction Processing Rules, the current edition not yet checked). With an early capture on a declined extension it
    is not Visa-compliant before shipment, so a Visa card is handled apart (below).
  - **Visa: re-authorise, never capture before presentment (built 2026-12-06).** Visa has no zero-amount extension for
    this category (public Core Rules, 24 Oct 2026: extended authorisation in India is MCC 6300 only; an incremental does
    not extend the timeframe), and its India domestic card-absent authorisation holds 2 days for a PAN, 4 for a token
    (Table 5-12; `difme.exchange.card-hold.visa-validity-ms`, default 2 days). A Visa hold (BIN 4…) about to lapse
    before the merchant presents is re-authorised for the full B under a new network id (`escrow-auction-{id}~n`, a new
    DifmeCardHold preauth) and the authorisation it replaces is reversed; the renewal margin is the smaller of the
    configured margin and half the validity. A declined re-authorisation captures nothing (no deposit before the goods
    are shipped, §1.5.6.1); the old hold stands and the next pass tries again. A hold that lapsed anyway is released by
    the issuer and becomes an operator case, as before. The presentment captures whichever authorisation is live.
    **The message says what it is (built 2026-12-24).** A re-authorisation is a DifmeCardHold step of its own
    (`holdAction = reauthorise`, naming the first authorisation, the one the buyer took part in). The rails worker reads
    that payment's network transaction id from Hyperswitch and sends an off-session payment with it
    (`recurring_details` of type `network_transaction_id_and_card_details`; no patch needed) and no security code. The
    acquirer puts the original's id in field 62 and the public merchant-initiated reason code for a re-authorisation,
    3903, in field 63; the scheme refuses one that names another card's or merchant's authorisation, a captured one, or
    asks for more than the original. Without the original's network id nothing is sent: an unmarked authorisation never
    stands in for a re-authorisation, and the old hold stands as on any decline.

- **CLOB built (2026-12-06).** What it trades, per vertical pack: **funding of a purchase, priced as a yield in basis
  points of the principal A** — the PWA's "buyer intent and buying partner liquidity books". An *offer* is a buying
  partner's standing liquidity from one of its standing mandates: a yield (at or above the mandate's floor), the capital
  it commits (at most the mandate's budget left) and the largest single purchase (at most the mandate's per-order cap).
  An *intent* is a buyer's order for A at no more than its room (the same yield room as the auction: discount − fee − 1,
  as bps of A, rounded down). One purchase is bought by one partner, so an intent fills all-or-none against one offer;
  an offer fills purchase by purchase until its capital is spent. Price-time priority, the resting order's price, a
  resting order that cannot fill whole is skipped and keeps its place. IOC (default) or GTC.
  - Engine: `dev.difme.exchange.kernel.OrderBook` — preallocated struct-of-arrays, FIFO per price level indexed by
    yield, primitive order-id table; no allocation on the hot path (`OrderBookTest.steadyStateAllocatesNothing`),
    deterministic, checked against a reference model over 20,000 random orders.
  - Clustered (ADR-032): SBE schema 4 adds PlaceOrder / CancelOrder (ingress through the Raft log), BookEvent (egress:
    fills, rests, dones, rejects, in the same sequence as the auction closes, so CatchUp resends a missed fill) and
    SnapshotOrder (resting orders in priority order). The log projector writes the inputs to `exchange_book_log`.
  - exchange-svc: `POST /v1/exchange/{pack}/book/offers`, `POST /{pack}/book/intents?tif=IOC|GTC` (the intent's
    validation and evidence are the auction's), `DELETE|GET /{pack}/book/orders/{id}`, `GET /{pack}/book` (L2 depth). A
    fill is an ordinary award: the offer's partner wins at the offer's yield, the mandate's budget is drawn, and the
    order executes, escrows and pays out like an auction's; an unfilled or cancelled intent is no match. With the
    in-process transports the book lives in exchange-svc; with the cluster transport in the clustered engine.
  - Orders survive a restart of exchange-svc (offers earlier, buyers' intents 2026-12-24): each is in the StateStore, an
    intent with its terms, facts and evidence, so a fill still becomes an award. A book in the process is rebuilt from
    them, oldest first; the clustered engine keeps its own in its snapshot. Over the cluster `GET /book` shows only the
    instance's own orders.
  - Lost orders (2026-12-24, found by the cluster check): an order sent on a session that had just died with all three
    members never reached the log and stayed `PENDING`. The book answers every order it has, so one without an answer after
    `difme.exchange.cluster.lost-after-ms` (60 s, as for auctions) now ends as `LOST`: an intent is no match and the buyer
    may ask again; a cancel follows it in case it arrives late.

- **Resting bids are checked before the window opens (2026-12-24).** The first purchase after a restart of exchange-svc got
  no bids: a new process needs longer than 50 ms for its first rules, so the partners' bids reached the engine after the
  close (cluster run 13, twice in three). Their eligibility is now decided first and only the publishing spends the
  window. A partner on FIX still gets the whole window.

**Amended 2026-12-25: unknown is not declined.** A payment has three ends: paid, declined, or not known yet. Failover to the
next partner needs a decline. While an outcome is not known (a card flow still running, the payment hub unreachable, a
partner's own agent that took the order and didn't answer) nobody else may buy: the exchange answers 503 with `Retry-After`,
and the same call later finds the first attempt, because a purchase has one payment id per order and partner. A partner's own
agent outside DIFME gets two minutes from the first sending, always under the same `Idempotency-Key`; after that its order
counts as declined, and the agent must cancel whatever it could not confirm in time.
- **Amendment (built 2026-12-25): the second card network.** The product scope asks for agents' credentials on two card
  networks; only one was simulated, so nothing had ever been routed, refused or failed over between two. "DIFME Test
  Network B" is a second instance of the same simulator (`deploy/platform/card-network-b`), an entity of its own under
  ADR-031. **It is simulated and is no real network's behaviour**: its name, its ranges (from ISO/IEC 7812's range for
  national use, which no international network issues from) and the range that marks an agent's token are DIFME's own.
  - **Routing:** the acquirer's ISO adapter picks the network by the card's or token's range (`OTHER_NETWORKS`), and sends
    captures, voids and refunds to the network that authorised. It stays ready while any network answers.
  - **Agents' credentials:** the agent PSP enrols a card at its own network, and takes that network's passkey, mandate and
    credential. An agent is registered at every network; one that is away gets its registration or suspension before that
    agent's next mandate or credential there. Events are accepted only when signed by the network the mandate belongs to.
  - **Refusals:** a credential of one network presented at the other answers 14; the first network's directory server gives
    no authentication for the other's cards, which go to their own.
  - **Issuing:** card-issuer issues on it (`"network": "b"`) digital-only cards: no chip, no PIN, nothing for the card
    bureau. So no zone key is exchanged, and the issuer's CVV2 key never leaves the issuer. Its own security module
    (`hsm-network-b`, emulated TEE) holds two keys: one for token cryptograms, one that signs credentials and events.
  - **Failover** is a choice of card, not of network: a card belongs to one network, so when that one cannot reach the bank
    the payment is declined (91) and the agent pays under the mandate for the holder's other card.
  - **3-D Secure (2026-12-25):** the network has its own directory server. The 3DS Server picks the one of the card's network;
    the bank's ACS serves both and answers only addresses it was set up with. This network holds no copy of the bank's key, so
    the bank checks the proofs its ACS made, and the network only the stand-in ones of its own directory server. An app on the
    phone gets the ACS's certificate from the first network's authority for both.
  - Not on it: token provisioning for Hyperswitch, and chip cards, because its cards are digital only by design. Check: `ci/second-network-check.py`.
  - Found on the way and fixed: a hold paid with a token on one of the simulator's own test cards kept its amount after it was
    captured in part or voided, and the simulator's issuer outage switch did nothing for cards of an issuer host.

## ADR-019 — Temporal persists on the shared platform Postgres (owner-approved 2026-11-18)
- **Why:** Temporal's visibility schema creates multi-column GIN indexes. YugabyteDB's `ybgin` doesn't support them (found live), and Temporal doesn't officially support YugabyteDB.
- **Change:** the PostgreSQL 17 instance that already hosts FerretDB, Fluxnova and Keycloak moves into the core profile as the **shared platform Postgres**. It now also hosts Temporal's default and visibility stores, under a `temporal` role without CREATEDB.
- **Unchanged:** YugabyteDB remains the system of record for payments, the outbox and idempotency. One extra small instance (limit 768 Mi) serves every component that needs plain PostgreSQL semantics.
- **Amendment (owner-approved 2026-11-18):** RisingWave's meta store moves here as well. Its sea-orm migrations
  fail on YugabyteDB: DDL is slow, the init migration is re-applied after being recorded, and the process crashes.
  Apicurio stayed on YugabyteDB at first; it now has its own database here too. In the same decision, SeaweedFS (S3) moves from the
  lakehouse profile into streaming, because Flink checkpoints and the RisingWave state store need it.
- **Amendment (owner-approved 2026-11-20):** Harbor's database moves here from YugabyteDB. Harbor supports PostgreSQL
  only, and its first schema migration failed on YugabyteDB, leaving the migration "dirty" (cluster-verify). Role and
  database come from the `40-harbor.sh` init script; the password is the `harbor-db` Secret in both namespaces.

## ADR-020 — One vertical kernel, nine vertical packs; DiscountAI built in parallel (owner-approved 2026-11-18)
Source: the DiscountAI prototype (browser-only React simulation, DMN rules, evidence chains), E2E architecture v4.1 and
DIFME PRD §3–5. The prototype becomes the real system, and its pipeline is generalised for all nine verticals.
- **Order of work:** DiscountAI (FR-01) and the platform items (hub, edge app, ML) proceed **in parallel**. This updates ADR-018's ordering.
- **Kernel + packs:** `services/core/exchange-kernel` implements the shared pipeline as pure JDK code: FR-17 universal score,
  FR-14 collateral, FR-15 slashing, FR-16 value-weighted EWMA, conservation identity, and evidence chains format-compatible
  with the prototype. Each vertical is a declarative pack in `verticals/<id>/` (weights, α/γ, auction, intent schema, DMN
  rules, rails, fulfilment proof), validated by `verticals/check.py` in CI. FR-01 is live and FR-02…FR-09 are declared.
  Going live adds rules, rail adapters and one fulfilment verifier. WASI plug-ins (ADR-016) can wrap packs later for
  third-party verticals.
- **Rules:** **embedded DMN**. The pack's `.dmn` files are evaluated in-process (Fluxnova's Apache-2.0 DMN engine),
  compiled once per version and cached, with no network call in the 50 ms window. Fluxnova stays the authoring,
  versioning and approval UI.
  - **Engine** (verified 2026-11-19): `org.finos.fluxnova.bpm.dmn:fluxnova-engine-dmn:3.1.1`, with BOM `fluxnova-engine-dmn-bom:3.1.1`. Apache-2.0, usable standalone without the BPMN engine; packages `org.finos.fluxnova.bpm.dmn.engine.*`. Wrapped by `services/core/exchange-rules` (`PackRules`): each pack's `rules/*.dmn` are compiled once and evaluated in-process.
- **UI split by audience:** Exchange OME, audit and compliance become back-office micro-frontends (Rsbuild shell,
  Keycloak SSO). ShopBot (buyer) and Buying Partner become installable PWAs built from the prototype's React code, with
  the simulation replaced by real APIs, and later embedded in the Tauri edge app. Embedded 2026-12-05: the wallet
  (`edge/app`) ships both bundles and opens each in its own window; their only command is `exchange_call`, which forwards
  exchange API requests to the configured gateway, so the pages keep an IPC-only CSP.
- **Hot path:** `BidBook` is struct-of-arrays and allocates nothing (PRD NFR-02: < 100 µs per bid, < 5 ms p99 match).
  Aeron Cluster (ADR-018) wraps it for replication.
- **Vendor-hosted pieces of the prototype** (serverless functions, edge KV, card-network SDK bridge) map to ports and
  open-source simulators (ADR-018). No vendor SDK sits in the core path.

## ADR-021 — Lighter alternatives to PDF components (owner-approved 2026-11-20)
Owner rule: the stack PDF is a reference; before installing a PDF component, check for a lighter or better current free
alternative and ask. Decisions from that review:

| PDF component | Chosen | Why | Footprint (measured) |
|---|---|---|---|
| DataHub (+ OpenSearch) | **OpenLineage + Marquez 0.50** | Cross-system lineage and impact analysis without OpenSearch/GMS; emitters: Trino event listener, `dbt-ol`, Flink 2 job-status listener. Owners/PII tags live in dbt meta, Apicurio labels, Polaris table properties. | Marquez ~250 MiB vs DataHub est. 3–5 GB |
| Trino + StarRocks | **Trino only** | Both queried the same Iceberg tables; StarRocks needed ~2.5 GB requested and caused most lakehouse install failures. qry-svc analytics query runs on Trino. | −2.5 GB requests |
| Weaviate | **pgvector** on the shared Postgres (database `ml`) | No extra stateful service; SQL joins with our data. | no new pod |
| Feast | **Feast, minimal** (0.67: registry SQL, online Valkey, offline Iceberg via Trino) | Point-in-time-correct training data for the fraud model. 0.47 failed the Trivy gate (two RCE CVEs). | Feast ~150 MiB |

Also: third-party tools with their own schema migrations run on the shared Postgres, not YugabyteDB (Temporal,
RisingWave, Harbor, MLflow and Polaris all broke on YugabyteDB DDL); YugabyteDB keeps DIFME's own data.

- **Loading the online store (2026-12-24).** dbt rebuilt the feature tables every 15 minutes but nothing copied them to
  Valkey, so the fraud scorer had no account or device history for anyone. `feast-load` (`ml/feast/load.py`) now does it
  after each dbt run and reads a row back; checked here on Trino 480, Feast 0.67 and Redis. Only the scorer may call the
  feature server, which takes writes without a login.
- pgvector is installed in database `ml`; nothing uses vector search yet.


## ADR-022 — Payment-rail simulators from open-source systems (owner-approved 2026-11-21)
Owner request: connect DIFME to real payment systems by copying open-source projects onto our infrastructure. Each one
is vendored as pinned source in `vendor/` (`ci/vendor-sync.sh`, `vendor/VENDORED.json`) and built from there.

| Role | Chosen | Licence | Why / instead of |
|---|---|---|---|
| PSP (payment aggregator / gateway) for merchants and agents | **Juspay Hyperswitch** v1.129.0, test processor | Apache-2.0 | As requested. Its test processor's base URL points at DIFME's acquirer, so card payments reach the scheme (no change to Hyperswitch). |
| Core banking (CBS) | **Apache Fineract** 1.16.1 | Apache-2.0 | As requested. Escrow, merchant, partner and buyer accounts; transfers idempotent by `Idempotency-Key`. |
| Payment hub | **Mifos Payment Hub EE on Fluxnova** (vendored, MPL-2.0) | MPL-2.0 | Owner choice: keep Mifos's connectors and BPMN flows, replace only Zeebe (Camunda License 1.0, not OSI) with Fluxnova. The interim `services/core/payment-hub` on Temporal was deleted 2026-11-29 once the port passed on the cluster. |
| Settlement leg (central switch) | **Mojaloop Testing Toolkit** in hub mode + **mojaloop-simulator** with the SDK scheme adapter as the other bank; DIFME joins through PH-EE's Mojaloop connector | Apache-2.0 / MPL-2.0 | Owner choice (2026-11-21) over the full switch core (central-ledger etc., MySQL + Kafka). Routing rules generated from `deploy/platform/mojaloop/mojaloop-switch/participants.json`. |
| ISO 8583 + card network | **moov-io/iso8583** v0.26.4 in `services/scheme-sim` (scheme + issuers, ISO adapter, acquirer) | Apache-2.0 | Owner choice over jPOS (AGPL-3.0): a small Go library and a lighter service. |

Flow: exchange → payment hub → Hyperswitch → acquirer → ISO 8583 → scheme/issuer; money is booked in Fineract (card
settlement to merchants, escrow hold/release/refund).

**Progress (2026-11-24, D3/D4):** everything the interim hub did now has a PH-EE path, built and unit-tested, first
cluster run pending: escrow as on-us transfers (DifmeOnUsTransfer, channel patch 0002); card checkout and refunds as
DifmeCardCheckout / DifmeCardRefund (authorise → Tazama check → capture / hold / cancel; then an on-us transfer
card-settlement → merchant); account opening as DifmeOpenAccount. All three are answered by `services/core/rails-worker`
(one Fluxnova external-task worker; card details stay in it, flows carry only a card reference). Mojaloop switch and the
other bank deployed (Argo app `mojaloop-switch`); the payer now checks the payee's ILP fulfilment at commit (connector
patch 0004). The interim hub's deletion is prepared for after that run. Test cards only. Profile `rails`; the exchange uses these rails
when the profile's `exchange-rails` ConfigMap is present, otherwise its in-process simulators.

## ADR-023 — Fraud scoring and FRM on Tazama, on DIFME's stack (owner 2026-11-22)
**Decision (owner):** "for fraud scoring and FRM, let's use tazama-lf … clone it to our repo and use our stack for
redundant components in tazama code so that our overall code is optimized."

**Vendored** (Apache-2.0, `ci/vendor-sync.sh tazama-<repo>`, pinned v4.0.x in `vendor/VENDORED.json`, `vendor/tazama/`):
frms-coe-lib, frms-coe-startup-lib, tms-service, event-director, rule-executer, rule-901, rule-902, typology-processor,
event-adjudicator, admin-service, auth-lib, auth-lib-provider-keycloak. tms-service, event-director, typology-processor
and event-adjudicator ship no LICENSE file but declare Apache-2.0 in package.json and every SPDX header; the text is
added from `vendor/licenses/Apache-2.0.txt`. The `@tazama-lf/*` libraries are published only on GitHub's npm registry
(token required), so they are built from the vendored source.

**Pipeline:** TMS (ISO 20022 pain.001/pain.013/pacs.008/pacs.002 in) → event director → rule processors (rule-executer +
rule libraries) → typology processor → event adjudicator (alert / interdiction out). Configuration via admin-service.

**Redundant Tazama infrastructure → DIFME component:**

| Tazama | DIFME | Where the change lives |
|---|---|---|
| NATS (transaction plane) | Kafka 4 on Strimzi | a `KafkaService` implementing `IStartupService` in frms-coe-startup-lib (subject → topic, queue group → consumer group, same protobuf payloads) |
| Own PostgreSQL 18 | shared platform Postgres (ADR-019), one database per Tazama store | configuration only |
| Own Valkey | shared Valkey (cache-tier) | configuration only |
| Own Keycloak 23 | DIFME Keycloak (realm client for admin-service / TMS) | auth-lib-provider-keycloak configuration |
| Elastic APM (`elastic-apm-node` in frms-coe-lib) | OpenTelemetry → Alloy → Tempo / VictoriaMetrics | the APM wrapper in frms-coe-lib |
| ELK / lumberjack / event-sidecar logging | JSON stdout → Alloy → Loki | logger configuration |
| Hasura, pgAdmin, nats-utilities | not deployed | — |

**DIFME integration:** the payment hub and the exchange send pacs.008 before moving money and pacs.002 after; Tazama's
result (correlated by message id) gates the payment (timeout and fail-open/closed are flags). DIFME's ONNX fraud
model (`ml/fraud`, `services/fraud-scorer`) becomes a Tazama rule processor rather than a parallel scoring path, so
one engine combines it with the typologies. Hyperswitch is built without its `frm` feature (no separate FRM there).

**Not public upstream:** only rules 901 and 902 are open source; DIFME's own rules (the §7.4 business rules, the ONNX
score) are written as rule processors in the same shape.

**Licence scan (2026-11-22, ADR-001/ADR-009, owner: "only free and open source"):** all 1,134 npm packages in the 12
lockfiles. MIT 933, Apache-2.0 62, ISC 53, BSD-3 47, BlueOak-1.0.0 13 (OSI), BSD-2 12, CC0/Unlicense/0BSD, Python-2.0
(`argparse`), WTFPL-or-ISC. The three runtime packages with no lockfile licence (`json-bignum`, `busboy`,
`streamsearch`) are MIT per their registry metadata. `caniuse-lite` (CC-BY-4.0, browser-support data) is a test/build-
time dependency only and never ships in an image. Kafka client for the NATS replacement: `@confluentinc/kafka-javascript`
(MIT; librdkafka BSD-2), maintained; `kafkajs` (MIT) has been unmaintained since 2023.

**Authentication context (2026-12-01, with ADR-027 / ADR-030):** DIFME rule **D03** (`services/fraud-rules/rule-d03`)
scores the context only DIFME's own components know, sent in the pain.001's supplementary data
(`CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeCtx`): from the ACS, the 3-D Secure device signals (3DS Method ran, browser
data matching the collected device, device seen with the card before, 3RI); from the network's VIC role, the agent
purchase (attended or not, cardholder verified in this request, agent id, first purchase at this merchant). Points
(mismatching browser 300, unknown device after a method 100, no device data 50; unattended agent 100, new merchant
50, verified now −100), banded .01 < 200 ≤ .02 < 400 ≤ .03, weighted 0 / 200 / 400 in typology difme-3ds-risk next to
the fraud model (D01). Authentications stay pain.001 on that typology only, so velocity rules (pacs.002) and D02
(pacs.008) never count them as payments (the ADR-027 caveat, fixed since run 59).

**Hyperswitch FRM → Tazama (owner 2026-11-22: "make sure any rules from hyperswitch frm needs migrating"):** checked in
v1.129.0. Hyperswitch holds **no fraud rules of its own**: its `frm` feature only forwards payments to external paid FRM
services (Signifyd, Riskified, Cybersource Decision Manager, Sanlam Payshield, nSure; all excluded by ADR-001), and DIFME
never configured `frm_configs`. Nothing to port as rules. The behaviours it offers are carried over as requirements of
the Tazama integration in the payment hub:

| Hyperswitch FRM behaviour | In DIFME on Tazama |
|---|---|
| Pre-auth check (`FrmPreferredFlowTypes::Pre`): verdict before the charge | pacs.008 to TMS before the PSP charge; wait for the adjudicator's result (timeout, fail-open/closed flag) |
| Post-auth check (`Post`): verdict after authorisation, before capture | pacs.002 after the PSP's authorisation; an alert before capture triggers the action below |
| Actions `CancelTxn` / `AutoRefund` / `ManualReview` | per-typology action in the hub: cancel before capture, refund through the hub's existing refund saga, or hold for review in the back-office compliance app |
| Lifecycle events (checkout, transaction, fulfillment, record-return, payout) | sent to TMS as their ISO 20022 equivalents so rules see the history (returns and refunds included) |
| Card blocklist (`/blocklist`, not part of `frm`) | stays in Hyperswitch (built with `olap`) |

## ADR-024 — Card vault, network tokens and issuer card management (owner 2026-11-22)
**Why:** today only the PSP side tokenizes, and with Hyperswitch's built-in stand-in vault (`mock_locker = true`: card
numbers in Hyperswitch's own database). There are no network tokens and no issuer-side card management; the scheme
simulator's card ledger stands in for the issuer. jCard is excluded (source-available, not open source); no mature
open-source card-issuing system exists, so the issuer side is built on DIFME's stack. Order: after Tazama (ADR-023).

**1. Card vault — vendored `juspay/hyperswitch-card-vault` ("Tartarus", Apache-2.0, Rust, v0.9.0).**
Hyperswitch's `[locker]` points at it (`mock_locker = false`). Storage on the shared Postgres (database `locker`);
master and custodian keys and the Hyperswitch↔vault JWE/JWS key pairs in OpenBao (KV + agent injector, as for
Hyperswitch). Rails namespace, mesh mTLS, only the Hyperswitch router may call it. A second instance (own database and
keys) serves as the issuer's card-number vault for part 3.

**2. Network tokens — a token service (TSP) in `services/scheme-sim`.**
- Implements Hyperswitch's own `network_tokenization_service` contract (generate, fetch, delete, status, eligibility,
  alt-ID; JWE-encrypted payloads, API key), so Hyperswitch needs no code change: config only.
- Token vault at the scheme: token ↔ card number, token requestor (merchant/PSP), domain restrictions, status
  (active/suspended/deleted), expiry. Token ranges by BIN; the token number passes the Luhn check.
- Per-payment cryptogram: HMAC over token, amount, currency and a transaction counter with a per-token key; single use.
- On a 0100/0200 whose DE 2 is a token: check status, domain and cryptogram (failures answer with the scheme's
  decline codes), swap in the card number, route to the issuer, swap the token back in the response. Reversals and
  refunds work on the token as well.
- Lifecycle from the issuer (card replaced, blocked) updates or suspends its tokens.

**3. Issuer card management — new service on DIFME's stack (built in Go: `services/card-issuer`).**
- Card products (BIN range, credit/debit, limits, validity, fees placeholder), cards linked to a Fineract account.
- Issuance: card number generated in the product's BIN range with a Luhn check digit, stored in the issuer vault
  (the service keeps only the vault token and the masked number), expiry, CVV held as a keyed hash.
- Lifecycle: activate, block/unblock, report lost/stolen (replacement card, tokens moved or suspended), expire, close.
- Limits and controls: per-transaction, daily, per channel and merchant category.
- Authorisation: the scheme simulator's issuer leg calls the service, which checks card status and limits and places
  the hold in Fineract (available balance for debit, credit limit for credit), with Fineract releasing or settling it
  on reversal and clearing. The scheme's in-memory card ledger is retired.
- Back-office: card screens in the compliance/settlements apps; Keycloak roles.
- Moves onto jPOS (AGPL-3.0) when the switch migrates there (owner 2026-11-22).

**End-to-end flow:** cardholder account (Fineract) → card issued (number in the issuer vault) → network token for the
merchant (TSP) → token stored in Hyperswitch's vault → each payment carries the token and a cryptogram → scheme
swaps it for the card number → issuer authorises against Fineract → Tazama (ADR-023) sees each step.

**References studied for ADR-024 (2026-11-22; reading only, nothing vendored yet):**

| Repository | Licence | What we take from it |
|---|---|---|
| [srosio/card-engine](https://github.com/srosio/card-engine) | Apache-2.0 | Closest match to part 3: card orchestration over an existing core (has a Fineract adapter). Authorisation = card state → rules (per-transaction and daily limits, MCC blocking, velocity) → reserve funds → record → respond, idempotent by key; clearing and reversal services. Small (~5.6k lines, 6 tests, MVP mocks), so a design reference, not a dependency. It keeps holds in its own table and settles with a Fineract withdrawal; DIFME uses Fineract's native `holdAmount` / `releaseAmount` savings commands instead (present in the vendored 1.16.1), so the hold lives in the bank's ledger. |
| [jpos/jPOS-EE](https://github.com/jpos/jPOS-EE) | AGPL-3.0 | For the later jPOS migration: `cryptoservice` / `cryptoserver` (AES-256 card-number encryption, keys protected with PGP), `minigl` (general ledger), `saf` (store and forward), `cmf` (jPOS common message format), `txn` (transaction manager), client/server simulators. |
| [cloud-itonami/cloud-itonami-card-issuing](https://github.com/cloud-itonami/cloud-itonami-card-issuing) | AGPL-3.0 | Issuer-side scope checklist only (BIN sponsorship, cardholder provisioning, authorisation policy, lifecycle, disputes); a governance blueprint, no processing code. |
| BIAN service domains *Issued Device Administration*, *Card Authorization*, *Card Transaction Switch* | open specification | Vocabulary and boundaries for the card-issuer service's API. |

Not used: `sebastianrm/cards-service` has no licence (all rights reserved), so it isn't read for code.

**Issuer card vault (built 2026-12-05):** instead of a second Tartarus instance, the issuer's vault is a security module
of its own (`hsm-issuervault`, attested key release like every entity module, ADR-031): the card number's index (HMAC,
`card-index`) and its sealed form (AES-GCM with the card id as associated data, `card-vault`) are computed there, and
card-issuer's own database holds only those. Tartarus would keep its master key in OpenBao, outside the TEE, against
the owner's rule that keys live only in the emulated TEE. card-issuer uses it when `CARD_VAULT_URL` is set.

**Limits and controls (built 2026-12-24):** part 3's limits existed only for payments by AI agents. `PUT
/v1/cards/{id}/controls` now sets a per-purchase and a daily limit, switches a channel (terminal, contactless, online,
cash machine) off or limits it, and blocks merchant categories; the network passes the category (field 18). Amounts above
a limit answer 61, the rest 62. A reissued card keeps the controls, the agent controls included, and the day's spend;
before, a card replaced after a loss came back without the holder's agent limits. Back-office: "Card controls".

**Renewal and replacement (built 2026-12-25):** the issuer renews every active card 45 days before it expires
(`CARD_RENEWAL_LEAD_DAYS`) and lists the cards the bureau has yet to make. Operators replace a lost, damaged or expiring
card on the card screen; the answer (`POST /v1/cards/{id}/reissue`) holds neither the card number nor the CVV2. Part 2's promise
that a replaced card's tokens follow it had code that nothing called: the issuer now tells the network, on a port only it
may use, and repeats it until done, so cards on file and agents' cards keep working. A blocked card needs no call: the
issuer declines it, by number or by token. A lost card can't be opened again once replaced, and a block can no longer be
overwritten by a payment at the same moment.

**What follows a new card (built 2026-12-25):** the issuer also tells the network a kept number's new expiry. Agents'
card enrollments (ADR-030) move with the tokens, so 3-D Secure asks the issuer about the card that exists now; the token,
passkey, mandates and payment account reference stay, and a credential given out before still authenticates with the
expiry it carries. The cardholder is told where the ACS already reaches them: mail, or SMS through the gateway, and the
push topic of the card they hold (`NTFY_URL`, `CARD_SMTP_ADDR`). The message names cards by their last four digits, is
kept with the card (`noticeDue`) until it went out, and a card replaced twice before that gives one message. A payment
with a network token no longer counts as the new card's first use: it ended the old card's validity while the
cardholder was still waiting for the new one in the post.

**The card bureau (built 2026-12-25, simulated):** nobody took the file the issuer makes, so its list only grew and an
undelivered card was unknown to everybody. `bureau-sim` (`deploy/platform/card-bureau`, an entity of its own with its own
security module) stands in for the bureau. **No card is made or sent**; the file, its checks and the reports are real.
- *Taking work:* `POST /v1/perso/orders` answers with the next file, for the cards that are due and no others. The bureau can't
  name cards, so it can't ask for a number it has no business with. Naming cards (`POST /v1/perso`) stays with operators.
- *Checking:* length, digest, count, every field, check digit, issuer, expiry; then its module opens each card's keys under
  the transport key, which the issuer's module exports to the bureau module's key only. One bad card is refused by itself.
  Numbers and codes are not logged and not kept.
- *Reporting:* made, posted, returned or rejected, under the order the card was in (`PUT /v1/perso/cards/{id}`). Word of an
  older order is refused, since the card is being made again. A card whose order stays unanswered for a day is due again.
- *Operators* see cards that came back, could not be made, or were made and not posted for a day ("Cards not delivered",
  `GET /v1/cards/undelivered`, masked). Replacing or blocking the card takes it off.
- *Not modelled:* postal addresses (the issuer holds none). Activation: see below.
- The security module's RSA key export now gives out transport keys only. It would also have wrapped the issuer's CVK for a
  caller allowed to fetch the bureau key.

**Push topics (changed 2026-12-25):** a card's push topic was `difme-card-` with the BIN and last four digits, which are on
every receipt, and the push server lets anyone who knows a topic listen: a stranger could read what the cardholder buys, and
where. The topic is now a random name (130 bits) that card-issuer draws with the card and stores with it. It is no key, so
nothing new is kept in a Secret, and no derivation has to be shared. The ACS gets it with the card it looks up by number; the
cardholder's app gets it from `GET /v1/cards/{id}/push-topic`, which the back-office route and the mesh keep from operators; no
log names it. Older cards get theirs at first use. A replacement keeps the topic, so the app goes on listening where it does.
When the push can't be delivered the ACS now says so (ARes U) instead of waiting for an answer nobody was asked for. Who may
publish and read there: ADR-016 (2026-12-25). The bank's app listens there too (below).

**Activation (built 2026-12-25; replaces "a new card works before it arrives"):**

- From the moment the bureau says it posted a card, the plastic pays for nothing: response code 78, online and in shops. It
  could be in anybody's hands. Tokens of the card go on, and so does the card it replaces (its old expiry, or its old number).
- Its holder activates it in the bank's app, or by using its chip with its PIN, which never travels with the card. Staff can do
  it for a caller whose identity they checked, after a second click. Each is in the audit log.
- A card not activated for 30 days is asked about once more. A credit card not activated 10 days after that is closed, as RBI's
  card directions ask (30 days, then 7 working days). It is not closed when there was no address to ask at.
- **Virtual cards** (`virtual` when issued): a number in the app, no plastic, nothing to activate, now or when renewed.
- **The bank's app** shows the cards on the customer's own savings accounts and credit lines (`/bank/v1/cards`, rails-worker), activates one and
  stops a lost one; only staff can open it again. The full number never gets there. The app listens on its cards' topics while it
  runs and forgets them when the customer signs out. A credit card also shows what is left of its limit and, until it is due, its last
  bill; when the ledger does not answer the card is shown without them, so that a lost one can still be stopped.

## ADR-025 — Lending: Fineract as LMS, loan origination on DIFME's process stack (owner 2026-11-22)
**Survey (2026-11-22; licence files, size, activity and code checked, not READMEs):**

| System | Licence | Finding | Use |
|---|---|---|---|
| Apache Fineract 1.16.1 / Mifos X (already vendored) | Apache-2.0 | Full LMS: products, schedules, interest, accounting, delinquency buckets and actions, re-age/re-amortise, charge-off, chargebacks, application → approve → disburse lifecycle. No revolving line or card statements; `fineract-loan-origination` only records loan originators; the working-capital loan is a discount-fee, breach-based merchant product. | **The LMS** |
| [frappe/lending](https://github.com/frappe/lending) | GPL-3.0 | The most complete open-source LOS + LMS found (active; 80 data types): loan applications, line of credit with revolving limits, collections and dunning, RBI IRAC classification and provisioning, co-lending, loans against securities. Requires ERPNext + Frappe (Python, MariaDB-first, own workers and general ledger). | **Functional reference only**: a second stack and a second ledger next to Fineract; GPL code is read for design, never copied |
| [fireflysoftwaresolutions/core-lending-credit-cards](https://github.com/fireflysoftwaresolutions/core-lending-credit-cards) | Apache-2.0 | Revolving line → billing cycle → statement → transactions → payments; ~1.2k lines of CRUD services, no interest, statement or minimum-due computation, 1 test. | **Data-model reference** for the card-credit entities |
| Small GitHub "loan management system" apps | none / proprietary | Demo-level | Not used |

**Decision:**
- **LMS = Fineract (Mifos X engine).** Debit and prepaid cards on savings accounts with native `holdAmount` / `releaseAmount`.
  Credit cards on a multi-disbursement loan with a maximum outstanding balance (each clearing = a disbursement,
  repayments free the limit), Fineract keeping balance, interest, accounting, delinquency, collections and chargebacks.
- **Card-credit logic in `services/core/card-issuer` (ADR-024):** available credit = limit − outstanding − open
  authorisations (authorisation holds tracked by the issuer: Fineract has no hold on loans), billing cycle and statement
  job (statement balance, minimum due, due date), interest-free grace when paid in full (interest waived in Fineract),
  renewal of the loan before maturity so the line is open-ended. Built and tested by DIFME; Firefly's schema as the
  starting model.
- **Gate before building credit:** a live test against Fineract of the full cycle — spend, repay, re-spend within the
  limit, interest, a late payment moving into a delinquency bucket, a chargeback. If the loan model does not hold, the
  revolving module lives in card-issuer and Fineract keeps only the accounting entries.
- **Gate result (2026-11-22, `ci/fineract-credit-gate.sh`, Fineract 1.16-line image):** spend → repay → re-spend
  works on a multi-disbursement loan, and Fineract's principal outstanding follows actual repayments. **The native
  `maxOutstandingLoanBalance` is not a revolving limit:** it is checked against the *scheduled* balance (repayments not
  counted: after spend 3000 / repay 2000, a 2500 spend is refused at limit 5000) and not at all for a second tranche on
  the schedule's first day. So the limit is **enforced by card-issuer** (open-to-buy = limit − Fineract principal
  outstanding − open holds; the gate's part 2 passes: re-spend to exactly the limit, over-limit refused, cleared to 0),
  loans carry no `maxOutstandingLoanBalance`, and the approved principal is a large lifetime ceiling renewed by
  card-issuer. Fineract also caps tranches per loan (`maxTrancheCount`), so card-issuer books clearings to Fineract as
  one disbursement per day (or per statement cycle), not per purchase. **Gate complete (2026-11-22, night):** part 3
  of the same script passes too: interest charged (24% a year), an unpaid instalment classified in delinquency bucket
  D1 (1–30 days), and a chargeback of a repayment putting the amount back on the line. card-issuer
  (`services/card-issuer`) implements the credit card on this basis (`ci/card-issuer-live.sh`).
- **Built (2026-11-22, night):** loan origination = `processes/bpmn/loan-origination.bpmn` + `processes/dmn/credit-decision.dmn`
  + `forms/loan-application.json`/`loan-review.json`; Temporal `LoanScreeningWorkflow` (Tazama pain.001, typology
  difme-3ds-risk) and `LoanBookingWorkflow` (Fineract loan, approval, disbursement, idempotent on the business key) in
  saga-orchestrator; Keycloak client / Fineract user `loan-origination`, product "DIFME term loan". Tests: engine
  (decision table, approve / refer→underwriting / decline paths), Temporal, live Fineract booking. Credit cards:
  card-issuer statements (cycle, minimum due 5% ≥ INR 100, due +20 days, interest-free grace by waiving interest in
  Fineract, daily billing run).
- **LOS on the existing process stack (ADR-008):** Form.io application forms; Fluxnova BPMN for KYC → appraisal →
  approval → disbursement; DMN for credit-decision rules; Tazama (ADR-023) for fraud screening; Fineract holds the
  application, approval and disbursement records. Frappe Lending is the checklist for steps and Indian regulatory
  features (IRAC classification and provisioning, co-lending, collections and dunning).
- **Portfolio features (built 2026-12-05, `saga-orchestrator` package `lending`):** the rules are data in
  `lending-policy.json` (or `LENDING_POLICY`): SMA-0/1/2 DPD bounds, NPA after the SMA-2 bound, sub-standard /
  doubtful D1–D3 by months as an NPA, loss, and the provisioning rate of each class (secured and unsecured portions).
  `Irac` classifies (borrower-level by default; an NPA is upgraded only when all arrears are paid; no interest accrues
  on an NPA). `PortfolioWorkflow` is a long-lived Temporal workflow that runs daily at 01:00 IST: it reads the active
  book from Fineract (`FineractBook`: outstanding, DPD from the overdue-since date, collateral), classifies it, and posts
  only the provision delta as a balanced Fineract journal entry (expense / reserve GLs from the policy; reference
  `IRAC-<date>` so a retry is visible). NPA-since dates, the provision held and promises to pay are workflow state,
  carried across continue-as-new. `Collections` maps buckets to actions (reminder, tele-call, field visit, legal;
  SARFAESI for secured NPAs over the policy amount), pauses contact while a promise to pay is open, escalates a broken
  one and closes cured loans. `CoLending` validates an arrangement (originator keeps at least the policy share), splits
  disbursements and repayments, gives the blended rate and each lender's interest at its own rate. Collections queue
  screen built 2026-12-05: saga-orchestrator serves the last run's open cases most urgent first (strongest action, then
  days past due, then outstanding; `CollectionsQueue`, a Temporal query, nothing stored) and records a promise to pay
  (a signal), at `/v1/lending/collections` behind the edge route `back-office-lending` (JWT, groups `collections` /
  `ops`); the back-office shows it as a Collections tab in the settlements app. Test:
  `LendingTest.collectionsQueueIsMostUrgentFirstWithoutCuredLoans`. Co-lending partner ledger in Fineract built
  2026-12-05: a co-lent loan carries its partner's Fineract fund; the policy maps each fund to its arrangement
  (`coLending.partners`). The daily run reads each such loan's repayments and posts the partner's share (principal by
  share, interest at the partner's rate) as a journal from co-lending clearing to the partner payable, and reverses it
  when Fineract reverses the repayment (`CoLendingRun`; state: a watermark per loan, as Fineract's transaction ids only
  grow). GL accounts are found by code (`glCodes`), made with the partner fund and the journal permissions by the
  `fineract-service-users` job; a retried run checks the day's journal references first, for the provision too. Tests:
  `CoLendingRunTest`. Escrow settlement built 2026-12-06: after the day's postings the workflow pays each partner's
  payable (carried balance plus the day's net) out of escrow as a transfer through cmd-svc `POST /v1/transfers` (the
  payment saga, with its own payment record and checks; Idempotency-Key a UUIDv7 derived from the workflow clock;
  accounts per partner in `coLending.settlement`), waits for qry-svc to show it COMPLETED, then books it in Fineract
  from the payable to the escrow bank account (`DIFME-CLM-ESCROW`, reference `COLEND-SETTLE-<partner>-<date>`, checked
  before posting). A rejected or compensated transfer, a net reversal or a partner without accounts carries to the next
  day (`CoLendingRun.State.unsettled`). The change is behind a workflow version marker (`co-lending-settlement`). Tests:
  `PortfolioWorkflowTest.paysThePartnerPayableOutOfEscrowAndCarriesTheRest`,
  `CoLendingRunTest.aCompletedPayoutIsBookedOnceFromThePayableToTheEscrowBank`. Settlement accounts built 2026-12-06:
  the policy names them by business key (`difme-clm-escrow` → `bank-a-clm-settlement`, target bank `bank-a`; ids derived
  as cmd-svc's provisioning does, `LedgerAccounts`), and before paying out the run creates them in the ledger through
  cmd-svc's account activities (idempotent; workflow version `co-lending-accounts`). Not yet: the
  watermarks move to a table if the book outgrows a Temporal payload (about 2 MB, tens of thousands of co-lent loans). A review of the Mifos / Fineract repositories for reuse (`docs/architecture/mifos-reuse.md`,
  2026-12-05) found most of the remaining work already in our vendored Fineract: delinquency ranges and COB
  classification, charge-off with reasons, re-age / reschedule, loan originators and funds for co-lending partners,
  external events to Kafka, built-in portfolio reports; the suggested order is in that document. Rule: our code is
  replaced only where it is a subset of the Fineract feature. None is (DPD without pauses, borrower-level IRAC and
  provisioning, collections, the co-lending split), so Fineract features are only added where we have nothing.
  Fineract additions built 2026-12-06 (all with tests; cluster run pending):
  - **Charge-off.** Loans in the policy's `writeOff.assets` (LOSS; DOUBTFUL_3 allowed for a technical write-off) are
    charged off in Fineract (`command=chargeOff`, reason `LOSS_ASSET` of `ChargeOffReasons`, external id
    `CHARGEOFF-<loan>`), and written off against the provision used (provision reserve, shortfall as expense) into
    `DIFME-LOAN-WO`. Charged-off loans leave the book, the provision base and gross NPA; a fall in a written-off balance
    is booked as recovery income (`DIFME-WO-RECOV`). The product has no Fineract accounting, so these journals are
    ours. A loan identified as loss (officers, auditor, RBI inspection) is recorded by
    `POST /v1/lending/collections/{id}/loss` (ops only). Test: `WriteOffTest`.
  - **Penal charge.** RBI's 2023 penal charges directions: a charge on the overdue instalment (2%, once per instalment,
    after a 3-day `penalty-wait-period`), never penal interest or capitalised; applied by Loan COB's
    `APPLY_CHARGE_TO_OVERDUE_LOANS`; attached to the product, and loan origination copies the product's penalty charges
    into each loan (Fineract only applies the charges a loan application lists).
  - **Restructuring.** `POST /v1/lending/collections/{id}/restructure` (ops only) submits and approves a Fineract
    reschedule (extra instalments, principal / interest grace, new rate; reason `FINANCIAL_DIFFICULTY`), then signals
    the run: RBI's Prudential Framework (2019) rule, the loan is an NPA from its restructuring (an NPA keeps its NPA
    date and ageing) and is not upgraded before the specified period (`restructuring.specifiedPeriodMonths`, 12) ends
    with nothing overdue. Test: `RestructuringTest`.
  - **Reports.** `GET /v1/lending/reports/{portfolio-at-risk|aging-summary|aging-detail|expected-payments}` runs
    Fineract's built-in table reports with fixed parameters (head office, all currencies / funds / products; PAR type 4;
    dates only for expected payments), for collections / ops; a Portfolio reports tab in the settlements app.
  - **Loan events.** Fineract's external events go to Kafka (`fineract.loan-events.v1`; repayment, delinquency range,
    charge-off and undo, reschedule, adjustment, overdue charge). saga-orchestrator reads only the envelope's type and
    the record key (the loan id), with no Avro library, and signals the portfolio workflow, which re-reads those loans
    (batched over 30 s, at most 500 times a day, nothing posted) and replaces their rows in the collections queue
    (workflow version `loan-events-refresh`). Test: `LoanEventsTest`.
- **Order:** debit/prepaid cards first; credit after the gate above. The Mifos web app is not deployed (DIFME's
  back office covers it); it can be added later if wanted.

## ADR-026 — Payment security module and attested key release (owner 2026-11-22)
**Security module:** a DIFME `hsm` service wrapping jPOS's `JCESecurityModule` (AGPL-3.0; matches the planned jPOS
migration), reached only through jPOS's `SMAdapter` interface so a certified payment HSM (Thales payShield, Futurex,
Utimaco, a cloud payment HSM) replaces it later without caller changes. Checked in source (jPOS, 2026-11-18): it
implements ARQC verification / ARPC generation with EMV key derivation, secure-messaging session keys and MACs for
issuer scripts (incl. PIN change), CVV / CVV2 (CVD) / iCVV / dCVV / CVC3, CAVV, PIN translation and PVV, MACs, key
generation/import/export with check values, SDA/DDA/CDA. It exposes only those functions (no clear-key export), over
the mesh with mTLS. Every function is cross-checked in tests against **pyemv** and **psec** (MIT) and published test
vectors. Order: CVV2 and CAVV (network-token cryptogram) first, for today's card-not-present payments; PIN, chip
ARQC/ARPC and issuer scripts with card-present flows. This replaces two ADR-024 shortcuts: CVV as a keyed hash in
OpenBao and an HMAC token cryptogram become the standard algorithms in the security module.
**Progress (2026-11-22):** `services/hsm` — `SecurityModule` over jPOS 3.0.2's `SMAdapter` / `JCESecurityModule`:
CVK from clear components (key ceremony, returned only under the LMK), CVV2, magstripe CVV, Visa CAVV, with verify.
10 tests pass, matching the published Visa CVV vector (561) and psec 1.x for every value; reloads from the same LMK file.
pyemv 1.5 has no CVV function, so psec is the CVV/CAVV reference (pyemv stays the reference for ARQC/ARPC).
Next: the mTLS service around it, LMK from the attested key release, then card-issuer and scheme-sim calling it
(replacing the keyed-hash CVV and the HMAC token cryptogram), then PIN/PVV and ARQC/ARPC.
**Progress (2026-11-22, later):** 37 tests in `services/hsm`, every value checked against an independent
reference. Built: key ceremony/generation/KCV, ZMK exchange, TR-31 versions B and D (psec interop), AES KBPK;
CVV2/CVV/CAVV, DIFME dCVV2 profile; Visa PVV, IBM 3624 offset, ZPK translation, DUKPT TDES (X9.24 vector), ISO 9564
format 4 ↔ 0 (psec); ARQC/ARPC for Visa CVN 10/18/22 and Mastercard CVN 16/17/20/21 (pyemv); dCVV, CVC3; issuer
script MACs and the offline PIN change script byte-exact (pyemv); retail MAC (psec), AES-CMAC (NIST); EMV
personalisation certificates (verified by jPOS's Book 2 recovery). Service: labelled key store and HTTP endpoints;
image `difme-hsm`; rails app `card-security` (hsm + ACS, AuthorizationPolicy: ACS and scheme-sim only). scheme-sim's
network tokens now carry a TAVV from the hsm. Open: AES DUKPT and AES chip cryptograms (no open reference vectors
found), Mastercard AAV/SPA2 and Amex AEVV (scheme specifications not public), PIN generation/weak-PIN list, LMK
rotation drill, callers in card-issuer (not built yet).
Full scope (all card cryptography: key management, CNP, PIN, chip, issuer scripts, personalisation, terminals),
with the reference test and caller for each function and jPOS's gaps (no AES, IBM 3624 offset, TR-31, RSA signing):
[card-cryptography-plan.md](card-cryptography-plan.md).

**Progress (2026-11-23):** 64 tests in `services/hsm`, plus card-issuer callers; every value is checked against an
independent reference, with negative cases.

- **MAC verify.** `/v1/mac/retail/verify` (ISO 9797-1 alg 3) and `/v1/mac/cmac/verify` compare the MAC in the module
  in constant time (`MessageDigest.isEqual`, truncated MACs allowed). References: psec/pyemv retail MAC, NIST
  SP 800-38B.
- **App PIN reveal.** `/v1/pin/reveal` returns the PIN only as a JWE to the app's key: RSA-OAEP-256 or ECDH-ES (P-256),
  with A256GCM. Reference: jwcrypto decrypts it, and refuses another key and a tampered token. card-issuer
  `POST /v1/cards/{id}/pin/reveal` reveals once, keeping a generated PIN as an opaque ISO 4 block until then. It is
  audited and limited to 5 attempts per card per hour.
- **TC/AAC at clearing.** card-issuer parses field 55 of a presentment (Visa CVN 10/18/22, Mastercard CVN 16/17/20/21)
  and verifies the cryptogram with `/v1/arqc/verify`. An AAC, or a cryptogram that does not verify, is not posted: the
  authorisation stays held and is marked. Reference: pyemv TC/AAC vectors.
- **Renewal and reissue** in card-issuer:
  - same or new PAN by product setting, and always a new PAN for lost/stolen;
  - CVV2 from the module, the vault updated;
  - the old card or old expiry stays valid until the new card's first use or the grace date;
  - verified live through ISO adapter → scheme-sim → card-issuer (Postgres vault).
- **LMK rotation.** jPOS's software module declares `translateKeyFromOldLMK` but does not implement it; DIFME now
  implements it. `KeyRelease` rotates generation n-1 into n (`difme/hsm/lmk-gn`…). The new LMK/KBPK are created in
  the module and stored only through the create-only `hsm-bootstrap` role. Test: every key family gives the same
  psec/pyemv/NIST results after rotation. Runbook: `docs/knowledge-base/ops-hsm-lmk-rotation.md`.
- **Issuer RSA key and perso file.**
  - The issuer RSA key exists only as a TR-31 block under the KBPK (bootstrap `issuer-rsa=RSA-EMV/1408`).
  - The DIFME-PERSO/1 bureau file (`PersoFile`, `/v1/perso/batch`, card-issuer `POST /v1/perso`) holds the ICC
    master keys and the ICC RSA key as TR-31 B blocks under the bureau KEK, the ICC certificate signed in the module,
    and the iCVV.
  - Round trip: pyemv option A keys, psec TR-31 unwrap, psec iCVV, jPOS Book 2 recovery.

**Dropped** (owner rule: only where open-source implementations or reference vectors exist; re-checked 2026-12-05:
pyemv 1.5 has TDES CVNs only, OpenEMV is TDES, hsm-sim-go publishes no EMV session-key vectors): Mastercard AAV/SPA2,
Amex AEVV and AES chip cryptograms.

**Still open:**

- the KBS/OpenBao round trip of the rotation (first cluster drill);
- ~~chip ATC replay tracking at clearing~~ done 2026-11-23 (8896e03c): a TC with an ATC already cleared is not posted
  and is held for review (`chip_test.go`);
- ~~scheme-sim sending field 55 at clearing~~ done 2026-11-23 (8896e03c): the issuer gets the EMV tags at clearing
  (`issuer_test.go`);
- ~~the app moving from `appPinBlock` to the reveal endpoint~~ done: `/v1/cards/{id}/pin/generate` returns no PIN
  data and the app gets the PIN once from `/pin/reveal` as a JWE to its own key (`ci/card-issuer-live.sh` checks it,
  including 410 on a second reveal); the module's ISO 4 block under its own PIN key stays inside card-issuer until then.

**Keys only in the (emulated) TEE — enforced on the cluster (2026-11-22, later):** the security module has its own
KBS client (`KbsClient`: protocol 0.4.0, sample TEE evidence with report data = SHA-384 of the RFC 8785 runtime data,
RSA-OAEP-256 + A256GCM JWE) and starts only through `KeyRelease`: attest, fetch `difme/hsm/{lmk,kbpk,keys}` into
memory; on the very first start (resources absent, attestation affirming) generate them inside the module and store
them through OpenBao role `hsm-bootstrap` (create only). It refuses to start without HSM_KBS_URL (dev switches need
HSM_DEV_INSECURE=true and exist only for local tests). The ACS holds no keys (PS256 signing and HMAC are hsm calls).
Cluster: Trustee (KBS + AS + RVPS) as app `tee-key-release` in `security`, reading OpenBao mount `kbs` with role
`trustee-kbs` (read only), admin API only over the pod loopback, mesh access only for `rails/hsm`; no keys in
Kubernetes Secrets (`dev-secrets.sh` holds none; `ci/no-key-material.sh` in verify fails on key material in
`deploy/`). Verified against real Trustee (`ci/hsm-key-release-test.sh`): first start generates and stores; restart
gets the same keys by attestation; a changed measurement and a missing KBS both prevent start-up.

**Keys never in clear outside the module — attested key release (verified hands-on 2026-11-22):**
- The master key (LMK) lives in **OpenBao**; working keys exist only encrypted under it.
- **Trustee** (Confidential Containers; Apache-2.0) releases the LMK: its key broker reads OpenBao through its
  `vault_kv` backend with a read-only token (`kbs/difme/*`) and returns it as **JWE encrypted to the public key the
  TEE put in its attestation evidence**, so a stolen token alone gets nothing. Release only when the attestation
  result (an EAR token) is **affirming** and, **per resource**, only to the workload it belongs to
  (`resource-policy.rego`, 2026-11-29): `difme/hsm/*` only to the security module's measurement, `difme/notary/*` only
  to the notary's. This is cryptographic separation in the key broker, not a network rule, so it needs no waypoint in
  front of Trustee. The cluster report's "tee resource separation" check asks for the hsm keys with the notary's
  measurement and expects 403.
- The module runs in a TEE. Production: Confidential Containers on AMD SEV-SNP or Intel TDX nodes, appraised by
  Trustee's own verifiers with upstream's policy (a software TEE is never affirming there). Development: Trustee's
  emulated "sample" TEE with `attestation-policy.dev.rego`, where the sample `svn` stands in for the module's code
  measurement (`difme_tee_measurement` reference values: hsm 1, notary 2).
- **Verified** (`ci/tee-key-release-test.sh`, Trustee images kbs-grpc-as@sha256:c24e5fda…, coco-as-grpc@sha256:b0b86ba6…,
  rvps@sha256:16410d79…; OpenBao 2.7 dev server): no registered measurement → contraindicated, **refused** (403
  PolicyDeny); measurement registered → affirming → **released**, equal to the value in OpenBao; measurement changed
  (a modified build) → **refused**.
- Findings for production: Trustee's `vault_kv` backend defaults to `verify_ssl = false` (set it true, with DIFME's
  CA); sample reference values are stored as strings (`["1"]`), so policies compare strings; upstream's default policy
  can never affirm the sample TEE (no launch digest), which is right for production.
- **Emulation gives no protection**: in an emulated TEE the host's root can still read memory. It proves the design
  (attestation-gated, JWE-bound release, no key on disk or in operators' hands) so real hardware is a deployment
  change. The free hosts in use (GitHub runners, the free arm64 VM) have no TEE hardware; until confidential nodes or a
  certified HSM are used, keys are protected by design, not by hardware. Also in place regardless: LMK split into
  custodian components (dual control), memory locked and core dumps off in the module.
- **Considered:** OpenBao JWT login on Veraison's signed results (works, but hands the secret to any holder of the
  token; Veraison stays for device/edge attestation, §11.1); Arm CCA realms under QEMU (FEAT_RME is experimental in
  QEMU and needs the full firmware stack: not viable on a 4-core VM); SoftHSM2 (BSD; derives keys inside the token,
  but has no payment functions).

**ADR-023 progress (2026-11-22):**
- Built from source, all test suites green (libraries and services), every package's `@tazama-lf` dependency from
  `vendor/tazama` (`ci/tazama-local-deps.py`). Upstream bugs found and patched: `tslib` missing from frms-coe-lib's
  runtime dependencies; rule-executer's rule alias only resolvable with npm's install-links.
- Kafka transport verified against a real Kafka 4.1 broker (load sharing, exactly-once handling per transaction in the
  test, broadcast, runtime subscribe); OpenTelemetry swap verified for trace continuation.
- **End to end** (`ci/tazama-e2e.sh`, Docker): TMS → event director → rules 901/902 → typology processor →
  adjudicator over Kafka, schema via `deploy/platform/fraud/tazama/schema.sh` on databases `tazama_*`, the committed env
  files: a pacs.008 + pacs.002 ends as an **ALRT** evaluation (901 `.01` + 902 `.01` = 200 = alert threshold).
- Cluster manifests: profile `fraud` (`deploy/platform/fraud/tazama`); role and databases from the shared Postgres's
  init (`96-tazama.sh`, secret `tazama-db`). `NODE_ENV=dev`: in Tazama it only decides whether Redis needs a password,
  and DIFME's Valkey is reached over the mesh without one. Not yet run on a cluster; admin-service image built but not
  deployed (configuration is loaded by the schema job for now).
- Next: DIFME rules (the ONNX fraud score as a rule processor, the §7.4 business rules), the payment-hub hooks (checks
  before the charge and before capture; cancel / refund / review actions), cluster run.
- **2026-11-22, rule D01 and the full pipeline verified:** DIFME's ONNX fraud model runs as Tazama rule D01
  (`services/fraud-rules/rule-d01`, 13 tests, run in every image build): probability ×1000 banded like the scorer's
  own decision (ALLOW / REVIEW / BLOCK); a scorer that doesn't answer within 300 ms gives `.err` (no weight).
  `ci/tazama-e2e.sh` (seven images, a stand-in scorer at 0.7): **ALRT**, typology scores 901+902 = 200 and the
  fraud-model typology = 400 (interdiction threshold). Found on the way and fixed: consumers subscribing before their
  topic existed missed messages (transport now waits for topic metadata, refresh 10 s); the e2e script left containers
  behind. Images: 7 of 8 pushed and signed after moving the run stage to Debian slim with security updates (Trivy
  blocked a CRITICAL libssl3 in the distroless base); rule-d01 rebuilds after a test-timing fix.
- **2026-11-22, payment hub on Tazama (the FRM replacement):** with `TAZAMA_TMS_URL` / `TAZAMA_ADMIN_URL` set, the hub
  authorises card payments only, reports them to Tazama (pacs.008 + pacs.002, the payer as DIFME's account id, never
  the card) and reads the evaluation from Tazama's admin service (`/v1/admin/reports/getreportbymsgid`, now deployed):
  no alert → capture and settle; alert → status REVIEW (`POST /v1/card-payments/{id}/review` approves or rejects);
  a typology at its interdiction threshold → the authorisation is cancelled, DECLINED FRAUD; no verdict within
  `TAZAMA_BUDGET_MS` (3 s) → REVIEW, or capture with `TAZAMA_FAIL_OPEN=true`. These are Hyperswitch FRM's
  CancelTxn / ManualReview actions; AutoRefund isn't needed because the check runs before capture.
  **Superseded (owner 2026-11-30, confirmed 2026-12-06): no REVIEW for card payments.** A card authorisation cannot
  wait on a person: Tazama's verdict is acted on in real time by the PH-EE checkout flow — no alert → capture; alert,
  interdiction, or no verdict in time (unless fail-open) → the authorisation is voided and the payment comes back
  DECLINED 59 (suspected fraud); since 2026-12-26 no verdict in time comes back as 96 (this side's fault), so the
  partner's deposit is untouched, and the wait is 8 s. The hub's REVIEW outcome was removed 2026-12-06. Tests: 23 (fake
  Hyperswitch and Tazama on real HTTP, settlement in Temporal's test environment); `TazamaLiveTest` checks the client
  against a real Tazama: run against `ci/tazama-e2e.sh`'s stack (2026-11-22), TMS accepted the hub's messages and the
  hub read the real report as **INTERDICT** (901+902 = 200, fraud model = 400), so it would cancel the authorisation.
- **ADR-024 progress (2026-11-22): network tokens built** in `services/scheme-sim` (`internal/tokens`): tokens in their
  own range (489537…, Luhn-valid) bound to a requestor; single-use cryptograms (HMAC over token, requestor, amount,
  counter; per-token key in the TSP) carried in ISO 8583 field 48; on 0100/0200 the network checks status, requestor
  (field 42), cryptogram and counter, swaps in the card number for the issuer and keeps the token in the response
  (decline codes: unknown 14, suspended/other requestor 62, cryptogram missing/wrong/replayed 05); lifecycle
  suspend/resume/delete and card replacement. Admin API: `POST /v1/tokens`, `POST /v1/tokens/{t}/cryptogram`,
  `PUT /v1/tokens/{t}/status`. Tests: approve-and-hold, every decline, lifecycle (race detector). Remaining for ADR-024:
  Hyperswitch's network-tokenization contract (JWE) in front of this API, the card vault, the card-issuer service.
- **2026-11-22, §7.4 business rules on Tazama:** L1 "amount z-score > 3" is rule **D02**
  (`services/fraud-rules/rule-d02`, 9 tests): z-score x100 of this amount against the debtor's earlier pacs.008 in
  Tazama's event history (90 days, ≥ 5 payments; otherwise `.x01`, no weight), banded at 2 and 3 standard deviations,
  added to the fraud-model typology (.02 → 100, .03 → 200). L1 velocity = public rule 901; new device, geo jump and
  weak edge attestation are not in ISO 20022 payment messages and reach Tazama through the ONNX model (rule D01).
  Not yet re-run end to end (`ci/tazama-e2e.sh` now includes D02; a first-time debtor gives `.x01`, so its expected
  scores are unchanged).

### OpenBao's seal without a cycle (owner 2026-11-30: "avoid the circular flaw")
**Problem.**
- OpenBao auto-unseals with a static key from a Kubernetes Secret (`openbao-unseal`), against the rule that keys
  live only in the emulated TEE.
- Letting Trustee release that key is circular: Trustee's resources, and the security module's key blocks, live in
  OpenBao.

**Decision: a separate root of trust that depends on neither OpenBao nor the main Trustee.** Boot order, each step
needing only the ones before it:
1. **`trustee-root`**: a second Trustee (KBS + AS + RVPS) whose resource store is its own volume (`LocalFs`), not
   OpenBao.
   - It holds one secret, `difme/seal/key`: 32 random bytes generated inside its volume on first start.
   - The resource policy releases it only to the seal module's measurement (sample-TEE svn 3).
   - Only the seal module may reach it (NetworkPolicy).
2. **`seal-module`**: the security module image in seal mode (`HSM_MODE=seal`, `SealServer`).
   - It attests to `trustee-root`, keeps the seal key in memory only, and answers the part of OpenBao's Transit API
     the transit seal uses: `POST /v1/transit/encrypt|decrypt/openbao-seal`, `GET /v1/auth/token/lookup-self`.
   - AES-256-GCM, a fresh 96-bit nonce per wrap, the key name as additional data; no export path.
   - Only OpenBao's pods may reach it (NetworkPolicy).
3. **OpenBao**: `seal "transit"` pointing at `seal-module`; the static seal and the `openbao-unseal` Secret are
   removed. Recovery keys (`bao operator rotate-keys`), split between operators, cover losing the seal module.
4. **Main Trustee, hsm, notary**: unchanged (they depend on OpenBao).

**Built (2026-11-30)** in `deploy/platform/security/openbao-seal` (Argo app `openbao-seal`, wave -5, before OpenBao):
- `trustee-root`: the same pinned Trustee images. This KBS build keeps resources in its built-in store (`KvStorage`, in
  memory), so an init container writes the key once to the app's volume and the `configure` container loads it through
  the admin API on the pod's loopback every minute, with the policies and the reference value (svn 3). The resource
  policy releases only `difme/seal/*`, only to svn 3, and has no affirming-only fallback (fails closed).
- `seal-module`: the hsm image with `HSM_MODE=seal`. Both pods are outside the mesh; Cilium policies admit only
  OpenBao's server pods to `seal-module` and only `seal-module` to `trustee-root`.
- OpenBao: `seal "transit"` at `seal-module`; `openbao-unseal` is gone from `dev-secrets.sh`.

**Verified locally (2026-11-30)** with the pinned images and OpenBao 2.4: svn 1 refused the key and svn 3 received it.
Wrap/unwrap round-trips. OpenBao initialised on the transit seal (recovery keys) and auto-unsealed after a restart.
With `seal-module` down, OpenBao refuses to start ("Error parsing Seal configuration … connection refused"), and it
unseals again once `seal-module` is back.

**Trust anchor.** `trustee-root`'s volume is the one place the root key rests. It stands in for a hardware root: a
TPM or HSM, cloud KMS, or a KBS run by the operator outside the cluster or in a real TEE with sealed storage. In
production it is replaced by OpenBao's KMS/PKCS#11 seal, or `seal-module` and `trustee-root` move into confidential VMs.

**Card-present authorisation (done 2026-12-05).** The acquirer (`iso-adapter`) sends POS entry mode (field 22), track 2
or the chip's track 2 equivalent (field 35) and chip data (field 55); scheme-sim forwards them to card-issuer and
translates the PIN block (field 52) from the acquirer's zone key to the issuer's inside the module
(`/v1/pin/translate`, `PIN_TRANSLATE=zpk-acq:zpk`). card-issuer verifies the ARQC online (amount in 9F02 must be the
request's; an ATC at or below the card's last is a replay), and the 0110's field 55 carries tag 91 (ARPC method 1:
ARPC ‖ response code; method 2: ARPC ‖ CSU with "issuer approves" set on approval) for approvals and declines alike,
plus pending issuer scripts in tag 72 (APPLICATION BLOCK / UNBLOCK, PIN UNBLOCK, each MACed with the card's MK-SMI
session key; `POST /v1/cards/{id}/scripts`; a blocked card gets an APPLICATION BLOCK on its next online use). Track 2:
magstripe CVV, chip iCVV (service code 999), contactless dCVV (Visa-range PANs) and CVC3 (Mastercard-range PANs), the
contactless ATC also replay-checked; the discretionary-data layout is DIFME's own (`card-issuer/internal/issuer/track.go`).
The TC of a transaction approved online clears at the same ATC. Scripts carry a unique identifier (9F18) and wait for
the card's result (9F5B in a later request or presentment): performed ones are settled, failed or not performed ones
go out again; PIN CHANGE follows a PIN set or generation (the PIN kept under the issuer ZPK until the card reports it
done; Visa 16-byte PIN data, Mastercard the standard EMV PIN block), PUT DATA updates offline limits (9F14, 9F23,
9F58, 9F59, 9F54, 9F5C). Verified: the `card-present` workflow runs the real
module with dev keys and checks the ARPCs and script MACs byte for byte against pyemv, and CVV/iCVV/dCVV/CVC3 against
psec/pyemv (`ci/chip-vectors.py`); the cluster check (`ci/card-present-check.py`) proves the wiring with a foreign ARQC
and a wrong track CVV (the cluster's chip keys never leave the module, so it cannot make a genuine ARQC).

**POS simulator and terminal security (built 2026-12-05):** `services/pos-sim` (Java, jPOS via the hsm module's EMV
code) is a terminal with chip cards in it. Each party has its own security module (ADR-031): the device (`hsm-possim`:
the cards' keys from card-issuer's bureau file under the bureau KEK, and the PIN pad's AES DUKPT key, both received
RSA-OAEP wrapped), the acquirer (`hsm-acquirer`: the terminals' BDK; its copy of the zone PIN key is imported from the
network's module by iso-adapter at start) and the network/issuer module (`hsm`, now also the scheme EMV CA `emv-ca`,
which certifies the issuer key for bureau files). A payment: SDA, then GENERATE AC, then CDA (the card signs IDN, CID,
AC and the transaction data hash; the terminal verifies with the ICC key it recovered through the CA and issuer
certificates), PIN as ISO 9564 format 4 under the DUKPT PIN key, track 2 equivalent under the DUKPT data key; iso-adapter
decrypts and translates in the acquirer module and sends the 0100/0200; on the answer the card checks the ARPC and each
script MAC and applies a PIN CHANGE. DSRP: the same chip cryptogram for an in-app payment, sent as e-commerce (entry
mode 81x) with field 55 and verified by the issuer as any ARQC. The owner dropped Mastercard AAV/SPA2 and Amex AEVV
(no public specification); AES chip cryptograms follow EMV Book 2's AES option.

## ADR-027 — Lightweight 3-D Secure ACS (owner 2026-11-22)
**Survey (2026-11-22, GitHub search + web):** there is no maintained open-source EMV 3DS 2.x ACS. What exists:
EMVCo-approved ACSs named "Open ACS" (Seglan) and "open-acs" (PAYSYS Labs) are products without public code;
`rbkmoney/three-ds-server` (Apache-2.0, last push 2023) is the merchant-side 3DS Server, not an ACS, but its domain
library is a usable reference for message models; `copyleftdev/emv-3ds` (MIT, small) models AReq/ARes/CReq/CRes;
`iicuriosity/3DS_Server` (MIT) is again a 3DS Server; `cnpshield/3dslab` has no clear licence (not used). Commercial
ACSs (Netcetera, Entersekt, …) are out (owner rule: free and open source only). **Decision:** build a small DIFME
ACS, using those projects and the EMV 3DS 2.2 specification as references only (no code copied).

**Design (`services/scheme-sim/internal/acs`, binary `cmd/acs`; the shared CAVV code is `internal/threeds`):**
- **AReq → ARes:** card from card management (scheme-sim's card API today, card-issuer when it exists): unknown →
  N/08, blocked or restricted → N/12, expired or wrong expiry → N/05, CMS unreachable → U/09. Then FRM: Tazama
  through the same pacs.008 + pacs.002 + admin-report flow and verdict mapping as the payment hub (ADR-023), with an
  HMAC card reference, never the PAN. INTERDICT → R/11; NO_ALERT within the frictionless limit (default INR 5,000)
  and no mandated challenge → **Y frictionless** with a CAVV, ECI 05; otherwise → **C challenge**. Without FRM
  configured every authentication is challenged.
- **Challenge (CReq/CRes):** 6-digit one-time passcode (stored only as an HMAC), 5-minute lifetime, 3 attempts,
  cancel supported; outcome Y (CAVV, ECI 05) or N (01, 14, 19) sent to the directory server as an **RReq**.
- **CAVV:** 20 bytes, DIFME layout modelled on Visa's CVV-with-ATN method (documented in `internal/threeds/cavv.go`):
  result code, second-factor code, key indicator, CVV output **from services/hsm** (jPOS `calculateCAVV`), the ATN's
  last 4 digits as unpredictable number, ATN, ECI. It binds card, result codes and ATN; like Visa's it does not bind
  amount or merchant.
- **Authorisation switch:** CAVV travels in ISO 8583 field 48 (`CAVV:`; the ISO adapter's `cavv` field fills it).
  scheme-sim verifies it with services/hsm (format, ECI vs result code, key indicator, cryptogram), refuses a reused
  ATN (05), records ECI on the transaction; security module unreachable → 91.
- **Security module:** `services/hsm` gained its HTTP interface (`HsmServer`: `/v1/cavv`, `/v1/cavv/verify`,
  `/v1/cvv2/verify`; never returns keys; CVK provided encrypted under the LMK).

**Verified (2026-11-22):** Go tests under `-race` (ACS, CAVV layout, switch; the test stand-in reproduces the Visa
vector and psec values); `services/hsm` 13 tests; `ci/acs-e2e.sh` with all real processes — Java hsm, ACS, scheme-sim,
ISO adapter: challenge → OTP → RReq Y with CAVV → authorisation 00 verified by the hsm → same CAVV 05 (replay) →
forged CAVV 05. Tazama is exercised against a fake TMS/admin in the Go tests (the client mirrors the payment hub's,
verified live against Tazama); the live ACS-to-Tazama run comes with the cluster.

**EMV 3DS 2.3.1 alignment (2026-11-22):** message versions 2.3.1 (preferred) and 2.2.0; device channels 01 app,
02 browser, 03 3RI (non-payment only, frictionless on a clear FRM verdict, else N; payment 3RI → N/21); message
categories 01 PA and 02 NPA; acsRenderingType (native/HTML; templates text, single-select, OOB, HTML OOB).
Authentication methods: OTP text with resend; single-select (cardholder chooses SMS or email for the passcode);
out-of-band approval in the DIFME app (`POST /3ds/oob/{acsTransID}` from the app backend; CAVV second-factor 02);
decoupled authentication (transStatus D, acsDecConInd, RReq when approved/declined or at
threeDSRequestorDecMaxTime, reason 24). Browser: `POST /3ds/challenge` takes the base64url CReq + threeDSSessionData,
renders the challenge (html/template, CSP), and posts the final base64url CRes to the AReq's notificationURL. App:
ECDH-ES with the SDK's ephemeral P-256 key, ConcatKDF (PartyVInfo = SDK reference number), acsSignedContent JWS PS256
with x5c, CReq/CRes as `dir` JWE (A128CBC-HS256, A128GCM with per-direction halves); verified against an independent
SDK stand-in (jwcrypto + pyca/cryptography, `internal/acs/testdata/sdk.py`). Card management gained enrolled
`channels` (sms, email, app).

**WebAuthn / SPC (2026-11-23):** `internal/acs/fido.go`. Codes from public sources (EMVCo text is not
redistributable; each field's source is cited in the code): authenticationMethod 13 WebAuthn / 14 SPC (2.3.1; Ravelin
API reference, EMVCo "WebAuthn and SPC" article); authenticationType has no FIDO value (01–04 only), so 02 dynamic is
sent; acsInfoInd 06/07 (nsoftware 2.3.1 notes); transStatus S, threeDSReqAuthMethod 09, prior method 05 (EMVCo
article); threeDSReqAuthMethod 06/07 FIDO Authentication Data (FIDO Alliance technical note 2020); SPC client data
`payment.get` and its checks (W3C SPC §9.1). Flows: issuer-initiated, where the browser challenge page (acsUiType 05)
calls SPC or `navigator.credentials.get`, and the ACS checks challenge, origin, rpIdHash, UV, ES256/EdDSA/RS256
signature and the signature counter (compare-and-set), and for SPC the amount, currency, payee and instrument in
clientDataJSON; merchant-initiated, where ARes S carries webAuthnCredList + spcTransData and AReq #2 (method 09,
prior ref = acsTransID) is checked against AReq #1, after which the challenge is consumed. Both give Y with a CAVV
from the security module (second factor 03), ECI 05. An unknown credential, a browser decline or a card without a
credential falls back to OTP. Requestor 06/07 data is validated and logged as risk input only. The issuer app
registers credentials at
`/3ds/fido/registration/options` + `/3ds/fido/registration` (WebAuthn attestation verified, SPC payment extension;
optional `ACS_ISSUER_TOKEN` bearer, shared with `/3ds/oob`). Credentials store only id, COSE public key and counter,
filed under the HMAC card reference: in memory, or in Postgres `acs_fido_credential` sealed with the card-vault key.
Library: go-webauthn v0.18.2 (BSD-3); govulncheck shows no reachable third-party vulnerabilities (x/crypto bumped to
v0.59.0); the stdlib findings need the image built with Go ≥ 1.26.9. Unverified: the JSON keys inside spcTransData and
webAuthnCredList entries, and the encoding of the assertion in threeDSReqAuthData (WebAuthn JSON here). Not yet
tested in a real browser.
**Still open (updated 2026-11-23):** scheme-issued ACS signing certificate from OpenBao (ACS_SIGNING_CERT_CHAIN
takes the chain; the cluster still uses the module's own certificate); multi-select and information-only templates
are modelled, not used by policy; FIDO/SPC in a real browser and with a real 3DS Server; device data in Tazama's
model (the ACS uses it locally only); a 3DS Server for merchant-initiated flows; real app push (OOB is logged
in development). **Done since:** FIDO/WebAuthn and SPC (unit-tested with a software authenticator); DS simulator with
attempts CAVV stand-in; durable challenge store, sealed with the module's card-vault key; image and manifests;
passcode delivery by email and email-to-SMS (SMTPSender; Mailpit on the development cluster, the card's email/mobile
from card-issuer); 3DS Method (POST /3ds/method iframe page and /3ds/method/collect) with browser data in risk: when
the method ran, an AReq whose browser data does not match the collected device, or a device that has not passed a
challenge for the card, is challenged instead of frictionless (method.go; device data in process memory).
**Done 2026-12-01 (with ADR-030):** a **3DS Server** (`cmd/threeds-server`, the merchant side: browser and 3RI AReqs
through the DS, the RReq, the challenge framed on the merchant's checkout page with `allow="payment; publickey-credentials-get"`,
merchant-initiated SPC with AReq #2, and fallback to the ACS's own challenge when the browser has no SPC); the **directory
server** deployed (card range 437551 → ACS, RReqs relayed); card passkeys on the cluster (relying party difme.local) with
an **issuer enrolment link and page** (`POST /3ds/fido/enrolment-links`, the cardholder creates the passkey in their
browser); **out-of-band push** through a self-hosted ntfy server (the card's topic, random since 2026-12-25, ADR-024; the app answers
`POST /3ds/oob/{acsTransID}`). Verified locally in real Chromium (CDP virtual authenticator): enrolment, the ACS's
passkey challenge (Y, CAVV, method 13), merchant SPC → fallback → passkey (Y), out-of-band push → approve → Y.
Chromium on Linux has no SPC payment method (Windows, macOS, Android, ChromeOS only): there the ACS page and the
merchant page fall back to WebAuthn / the issuer's challenge, by design. Cluster check `ci/threeds-check.py`.
**Earlier "not yet" list (superseded where done above):** HTML browser challenge page and app-channel JWE (CReq/CRes are JSON today);
other challenge methods (app push / biometric via the DIFME app, out-of-band); 3RI and non-payment categories;
attempts CAVV by a scheme stand-in; directory-server simulator and a 3DS Server (Hyperswitch has 3DS connectors) for
merchant-initiated flows; persistence of pending challenges (in memory today: a restart loses open challenges);
OTP delivery through the notification service; container image and rails manifests. Known FRM caveat: the
authentication and the later payment are both reported to Tazama, so velocity rules count the purchase twice; fix
with a separate network map / transaction type for authentications.

**Done 2026-12-05 (closes the open list):** the remaining templates are used by policy. A passcode challenge above
`HighValueMinor` (default INR 1,00,000) opens with an **information** screen (template 07: merchant and amount; the
cardholder continues with `challengeNoEntry` = Y or cancels), then a card with several passcode channels gets a
**multi-select** (template 03; comma-separated answer, the same code to each chosen channel, a resend goes to the same
ones); at or below the limit the single-select stays. The scheme CA publishes its root (`GET /ca/root`), and
`ci/threeds-check.py` step 5 sends an app-channel AReq to the ACS on the cluster and verifies the acsSignedContent
`x5c` chain against that root with openssl (a self-signed module certificate fails). Already done before this audit
and confirmed in the code: scheme-issued ACS signing certificate (`ACS_SCHEME_CA_URL` on the cluster), FIDO/SPC with
the 3DS Server in a real browser, device data in Tazama's model (rule D03 reads `DifmeCtx`), real app push (ntfy).

## ADR-028 — Deployment scenarios A–D as generated overlays (2026-11-23)

**Context.** PDF §13 names four deployment scenarios: A on-premises, B cloud, C hybrid, D QUIC proxy chain. Fleet
already pointed at per-region overlays that did not exist (and from a bundle path that could not reach them).

**Decision.**
- **Overlays:** each scenario (each site of C) is a Kustomize overlay of the generated Argo CD Applications.
  `deploy/overlays/render.py` produces it from `scenarios.yaml`: profile/component selection, extra Helm value files,
  replaced source paths, and the cross-site Services. Verify checks that the overlays are current and that they build.
- **Fleet:** distributes only a root Application per cluster (`deploy/fleet/bundle`), and Argo CD syncs the overlay
  from git, so nothing outside the bundle has to be copied into it.
- **Real-cluster settings:** the full eBPF data path, MetalLB BGP on premises, external-dns through RFC 2136
  (the site's own DNS, no cloud DNS vendor).
- **Hybrid (C):**
  - All state and regulated data stay on premises; the cloud runs the stateless edge tier.
  - Three Services cross (Keycloak, attestation verifier, command service) as Cilium ClusterMesh global services:
    a `-x` ClusterIP copy on the providing side; a selector-less global stub plus an ExternalName on the using side.
  - Cilium 1.17 has no MCS-API and global services can't be headless; this pattern needs neither and leaves the
    original manifests untouched.
- **Machines:**
  - OpenTofu (MPL-2.0; Terraform is BSL): a provider-neutral RKE2 node module (cloud-init from the repo's CIS config,
    with a `tofu test`), a Hetzner Cloud root for B, and a root for C's cloud site that adds a WireGuard gateway and
    routes.
  - The gateway generates its WireGuard key at first boot; no key is in the repo.
- **D:** the local QUIC relay ships in the hub image (`services/hub/quic-relay`).

**Consequences.** Guide: `docs/deployment-scenarios.md`. Nothing has been brought up on a real site yet: BGP
peering, the ClusterMesh connection and the WireGuard routes are checked at the first real bring-up. Cross-site
authorisation relies on Keycloak tokens, because Istio ambient identities are per cluster.

**Amendment 2026-12-25 (owner: use emulators where a real site is missing).** Scenario C is brought up on one runner
(`sites-verify`, dispatched by hand): an on-premises and a cloud cluster on separate networks, an FRR router as the
site's, WireGuard between them from the repo's own cloud-init, the overlays' Cilium, MetalLB and crossing files. Found
while writing it, and fixed in `values/cilium-mesh-*.yaml`: the chart's default makes a new CA at every rendering, so the
two sites would never have trusted each other, and each Argo CD sync would have replaced the certificates; the
certificates did not name the address the other site calls; and full-size packets did not fit the tunnel. Now the
chart's job makes the certificates from one CA given to both sites, with that name, and the MTU is the tunnel's.

## ADR-029 — Scale idle tools to zero, with cold starts taken by whoever can wait (owner 2026-11-24)
**Owner:** "Idle services scaling to zero would present a cold start problem… if you feel that helps then handle the
cold start problem intelligently."

**Decision.** Scale to zero only tools that idle for long stretches and whose callers can wait; never anything on the
money path or that others depend on synchronously. KEDA (2.16, Apache-2.0) moves to the base profile (~192 Mi requested,
half on CI) so every profile can use it; it already owned rehydration-svc's replicas.

| Class | Members | Why |
|---|---|---|
| Always on | exchange, ISO switch / scheme-sim, ACS, security module (hsm), card-issuer, Fineract, Hyperswitch, PH-EE + rails-worker, Fluxnova, Tazama, Keycloak, Trustee, OpenBao, data stores, mesh, Argo CD, KEDA | latency budgets (50 ms bid window, card authorisation), synchronous dependents, or keys/state |
| Always on (event sinks) | Marquez | Flink jobs and Trino post lineage continuously; events sent while it was down would be lost |
| Scale to zero | Trino, Superset (web + worker), MLflow | ~1.4 GiB requested together; idle most of the time on a dev site |

**Cold starts, by caller type** (no request ever fails or waits blind):
1. *Batch callers wake their dependency.* Pods labelled `difme/wakes-trino=true` (the dbt and iceberg-maintenance jobs)
   scale Trino from zero through KEDA's `kubernetes-workload` trigger and wait in an init container until it answers;
   the ~60 s JVM start is absorbed by a background job. Trino scales down 10 min after the last caller pod.
2. *Dependency chains follow their head.* Superset's web pods carry the same label, so a running Superset keeps Trino
   up; the Celery worker follows the web node (`difme/superset-web=true`).
3. *People get working hours plus one-command wake.* Superset and MLflow are up 09:00–20:00 IST on weekdays (KEDA cron);
   outside that, `ci/wake.sh superset` pins a replica (KEDA paused-replicas), waits until it serves and prints how long it
   took; `--sleep` hands it back. Sites change the window in their overlay.
4. *Argo CD doesn't fight KEDA:* `/spec/replicas` of the scaled Deployments is ignored (deploy/argocd/render.py IGNORE).

Not chosen: KEDA's HTTP add-on (an interceptor that holds requests while scaling up). These tools are reached by
port-forward and by in-cluster batch jobs, not through the gateway, so an interceptor would not see most callers; it
remains the option for a future UI exposed through the gateway.

## ADR-030 — Agent payments on card rails: Hyperswitch as the agent PSP, the scheme simulator as the network (owner 2026-11-30)

**Owner, 2026-11-30.**
- "Extend our Hyperswitch to become an agent PSP like Prava … embed their functionality inside Hyperswitch, connect
  using VIC APIs to the scheme simulator (enhance it to perform the role VIC performs)."
- Support "both browser based and API based flow".
- Card rails only; UPI Reserve Pay is deferred.
- Agent purchases must not need a passkey each time.
- "Go deep in the docs … at field level", and through UCP, AP2, ACP and the other protocols, before this ADR.

### Sources

| Source | Status | Use here |
|---|---|---|
| Visa Intelligent Commerce: public developer reference (workflows, concepts, credentials-for-instruction API) | public | VIC v2 calls, limits, statuses, errors |
| `visa/ai` toolkit (owner upload; MIT): VIC/VTS clients, payload builders, MCP tools, VIC and MPP guides | open source | VIC v1 paths and shapes, MLE envelope, MPP roles |
| Visa programme documents shared by the owner (FAQ, issuer overview, technical letter, virtual cards FAQ) | **Visa Confidential** | background only; not stored, quoted or named in this repository (public) |
| Mastercard programme documents shared by the owner (Agent Pay programme guide, transaction-type, autofill, passkey-3DS and Virtual Card Token announcements) | **Mastercard Proprietary** | background only, same rule |
| AP2 v0.2 (ap2-protocol.org, google-agentic-commerce/AP2) | Apache-2.0 | checkout/payment mandates, open/closed, receipts |
| UCP (ucp.dev, Universal-Commerce-Protocol/ucp) | Apache-2.0 | discovery, checkout sessions, payment handlers, signatures |
| ACP (agenticcommerce.dev, agentic-commerce-protocol) and Stripe Shared Payment Tokens | Apache-2.0 / public docs | merchant checkout API, delegated payment, scoped tokens |
| Machine Payments Protocol card charge (mpp.dev, draft-card-charge-00) | IETF draft | HTTP 402 challenge, encrypted card credential |
| HTTP Message Signatures (RFC 9421), Web Bot Auth drafts, Cloudflare's guide | IETF | agent identity on HTTP |
| Visa Trusted Agent Protocol (developer.visa.com, visa/trusted-agent-protocol) | **Visa product terms, not OSI** | message shape only (compatibility); no Visa code is used |
| Mastercard Verifiable Intent (agent-intent/verifiable-intent) | Apache-2.0, draft v0.1 | SD-JWT intent record: open/closed mandates |
| Prava, nekuda, Rye, Browserbase, Stripe/Adyen/Worldpay agentic, Razorpay/NPCI, Pine Labs P3P, Cashfree | public pages | product patterns |

### What the networks and protocols agree on (the end-to-end model)
1. **The agent is not the merchant.**
   - The seller is merchant of record and submits the authorisation through its own acquirer.
   - The agent provider and its enabler request tokens and pass a token and dynamic data to the merchant. They never
     settle funds.
   - The model where the agent pays the merchant with its own card is out of scope for both networks.
2. **Every agent payment uses a network token** requested by a registered token requestor (Visa: requestor type
   "AI agent", 08; Mastercard: an agentic cloud token), with one-time dynamic data:
   - a **cryptogram** where the merchant interface can take it (Visa short/long-form application cryptogram;
     Mastercard DSRP);
   - a **one-time 3-digit code** where it takes only number, expiry and security code (Visa
     DYNAMIC_CARD_SECURITY_CODE; Mastercard DTVC).
3. **Intent first, bound to authentication.**
   - The cardholder states the intent. It must hold:
     - a maximum amount per order, or a min–max range;
     - the goods or service parameters;
     - one or more approved merchants or categories;
     - a validity period;
     - for repeated purchases, the frequency.
   - The cardholder affirmatively confirms it and authenticates. Visa: device binding with issuer ID&V step-up,
     then a Visa Payment Passkey. Mastercard: the Token Authentication Framework, payment passkey.
   - The intent is registered with the network. It is replaced, never edited, and every change needs fresh consent.
   - When the validity period ends unfulfilled, the agent goes back to the cardholder (extend, alter or cancel).
   - Future purchases need fresh authentication after a window (VIC: 7 days for non-recurring instructions).
4. **The network matches twice:** the purchase against the intent before releasing the credential, and the
   authorisation against the credential (amount, merchant, single use).
5. **One purchase, one transaction.**
   - No aggregation across merchants or orders.
   - Guest checkout only: the agent may not store the card on file with merchants.
   - "Repeated" agent purchases are not merchant recurring payments.
   - No P2P or funding; e-commerce only.
6. **The issuer is told.**
   - Requestor type AI agent and the token requestor's id.
   - The agent provider's identity.
   - The kind of agent transaction: human present (the cardholder confirms this purchase), human not present (within
     a mandate) or machine-to-machine.
   - The order intent or order id for servicing and disputes.
   - Acquirers need no change.
7. **The loop is closed:**
   - the agent provider confirms each outcome to the network (VIC confirmations; Mastercard commerce event
     notifications);
   - the cardholder sees the outcome;
   - disputes use the intent as evidence (verifiable intent; compelling evidence).
8. **Agent identity is verifiable on the web:**
   - the agent signs HTTP requests (RFC 9421), with keys published under Web Bot Auth;
   - Visa TAP's tags are `agent-browser-auth` and `agent-payer-auth`; Mastercard's is `Agent-pay-auth`;
   - Mastercard records each agent as a registration (name, presentation name, public domain, logo, keys at that
     domain, AI models used).
9. **The cardholder chooses the card.**
   - The agent never auto-optimises the choice.
   - Card data never goes into a chat; it goes into a dedicated, contained UI element.

### DIFME roles

| DIFME component | Visa | Mastercard | AP2 | UCP / ACP / MPP |
|---|---|---|---|---|
| Consumer device + agent-psp consent page (passkey) | VPP device | TAF authenticating entity | Trusted Surface | — |
| Agent (DIFME ShopBot, or any registered agent) | Agentic Payment Provider | Agentic Commerce Provider | Shopping Agent | UCP platform; ACP agent; MPP client |
| **agent-psp** (new, in the Hyperswitch deployment) | Agentic Payment Enabler: token requestor, VIC client | Token Aggregator: token requestor, intent as a service | Credential Provider | ACP delegate-payment vault; scoped-token issuer; MPP Client Enabler |
| scheme-sim | VTS + VIC (+ VisaNet) | MDES + Agent Pay services | Network | — |
| card-issuer | Issuer | Issuer | (Network/issuer) | — |
| Merchants (DIFME marketplace, merchant PWAs) | merchant of record | merchant | Merchant | UCP business; ACP merchant; MPP server |
| **Hyperswitch** (the merchants' PSP) + iso-adapter (acquirer) | acquirer side | PSP / acquirer | Merchant Payment Processor | UCP payment handler backend; ACP/SPT redeemer; MPP Server Enabler |

So "the agent PSP inside Hyperswitch" means two separate roles, both in the Hyperswitch deployment:
- **agent-psp** on the cardholder's side;
- **Hyperswitch** on the merchant's side.

They are kept apart as the networks require. agent-psp uses Hyperswitch's merchants, customers and API keys where
DIFME is also the merchant's PSP.

### Three checkout channels (one credential service behind them)

**A. Browser form fill (any guest checkout; the Prava/nekuda/Browserbase pattern).**
1. The agent drives a browser on the merchant site in one session, so affiliate attribution survives.
2. agent-psp requests a credential bound to the merchant (URL and name) and the amount, with
   `dynamicDataType = DYNAMIC_CARD_SECURITY_CODE`.
3. The scheme returns the token, its expiry and a **one-time 3-digit code**.
4. The agent types them into the card form; the card number is never in the agent's prompt.
5. Requests to DIFME merchant sites carry RFC 9421 signatures: Signature-Input/Signature over `@authority` and
   `@path`, with `created`, `expires`, `keyid`, `alg`, `nonce` and `tag` (`agent-browser-auth` while browsing,
   `agent-payer-auth` at checkout). The keys are published at the agent's
   `/.well-known/http-message-signatures-directory` (an Ed25519 JWKS). DIFME PWAs verify within an 8-minute window,
   with a nonce cache.
6. The merchant's PSP sends a normal card payment.
7. At authorisation the scheme checks the code against the credentials it issued:
   - **valid:** consumed, removed before the issuer sees it, and the payment marked agent-initiated;
   - **expired or unknown:** forwarded to the issuer as an ordinary CVV2, so the issuer decides.

**B. Agent-ready checkout API (UCP / ACP; merchants on DIFME's PSP).**
1. The merchant publishes `/.well-known/ucp` and checkout sessions (`POST /checkout-sessions`, update, `…/complete`,
   `…/cancel`), and/or ACP's `/checkout_sessions`.
2. The agent builds the cart and gets the merchant-signed checkout (UCP `ap2.merchant_authorization`, a detached JWS
   over the JCS-canonical checkout).
3. agent-psp returns a payment instrument in one of these forms:
   - UCP handler `dev.difme.agentpay`: instrument credential `{type: network_token, token, cryptogram}`, or `{type:
     PAYMENT_GATEWAY, token}` for a scoped token;
   - ACP delegated payment: `POST /agentic_commerce/delegate_payment` with `payment_method` (card, `card_number_type`
     network_token, number, exp_month, exp_year, cryptogram, eci_value) and an `allowance` (`reason` one_time,
     `max_amount`, `currency`, `checkout_session_id`, `merchant_id`, `expires_at`), giving a vault token;
   - a scoped payment token, Stripe-SPT style: usage limits of max amount, currency and expiry, for one seller,
     single use, revocable.
4. The merchant completes. Its Hyperswitch account charges `payment_method_data.network_token` (token, expiry,
   cryptogram), through DIFME's acquirer.
5. The merchant sends order events, which agent-psp turns into VIC confirmations.

**C. Machine payments (HTTP 402; MPP card charge).**
1. The server answers `402` with `WWW-Authenticate: Payment id, realm, method="card", intent="charge", expires,
   request`. The base64url request holds amount (minor units, string), currency (lowercase), recipient, and
   `methodDetails` (acceptedNetworks, merchantName, encryptionJwk or jwksUri + kid).
2. agent-psp, as **Client Enabler**, obtains a VIC credential and returns `Authorization: Payment <base64url
   {challenge, payload}>`. The payload holds `encryptedPayload` plus network, panLastFour, panExpirationMonth and
   panExpirationYear.
3. `encryptedPayload` is a JWE (RSA-OAEP-256 / A256GCM, kid, no zip) of:
   - `token {paymentToken, tokenExpirationMonth, tokenExpirationYear, eci}`;
   - `dynamicData {dynamicDataValue, dynamicDataType, dynamicDataExpiration}`.
4. The merchant's **Server Enabler** (a Hyperswitch-side component) decrypts it, checks the challenge (one-time, not
   expired, amount matches), charges, and answers `200` with `Payment-Receipt {challengeId, method, status, reference,
   timestamp}`.
5. Agent purchase kind: machine-to-machine.

### The mandate (one model, every vocabulary)
- agent-psp holds the cardholder's mandate:
  - merchants or categories, with a preferred merchant;
  - per-order maximum (or min–max) and total budget;
  - goods descriptor and parameters;
  - validity period;
  - recurrence, if any;
  - purchase type: human present / not present / machine.
- It maps the mandate 1:1 onto:
  - **VIC** instructions: mandates with `declineThreshold`, `effectiveUntilTime`, `preferredMerchantName`,
    `merchantCategoryCode`, `recurringFrequency`, `description`, `quantity`; `purchaseType`;
  - the **Mastercard** intent elements;
  - **AP2** open mandates: `mandate.checkout.open.1` constraints `checkout.allowed_merchants` and
    `checkout.line_items`; `mandate.payment.open.1` constraints `payment.budget`, `payment.amount_range`,
    `payment.allowed_payees`, `payment.agent_recurrence`, `payment.execution_date`, and `cnf` (the agent's key);
  - **Verifiable Intent** open/closed mandates.
- **Consent:**
  1. The consent page shows the mandate and asks for a WebAuthn passkey assertion whose challenge commits to the
     mandate's hash.
  2. The scheme verifies the assertion as the Visa Payment Passkey (already built).
  3. agent-psp issues the mandate as an SD-JWT VC (`kb+sd-jwt`, ES256), signed by a key held in the security module
     (keys only in the emulated TEE). The assertion is embedded as evidence.
- **Per purchase:**
  - Within the mandate, the agent creates the closed mandate (the final checkout and amount) signed with its own key.
    No passkey (human not present).
  - A merchant may ask for both mandates and verify them, and may ask for an out-of-band step-up when it can't.
  - When a purchase falls outside the mandate (`unresolved_constraint`), the flow returns to the cardholder.
- **Rules enforced:**
  - replace, never edit;
  - validity expiry sends the agent back to the cardholder;
  - one transaction per order;
  - the cardholder picks the card;
  - non-recurring re-authentication after 7 days;
  - a recurring order needs its own authentication and can be cancelled any time.

### The scheme as the network (field level)
- **Already built** (`services/scheme-sim/internal/vic`):
  - VTS: provisioning (`POST /vts/provisionedTokens`, panEnrollments), device binding, OTP step-up (PUT/POST),
    attestation options and result (real WebAuthn), token status, delete; 50 tokens per consumerId.
  - VIC v1: `/vacp/v1/cards`, `/instructions` (create, PUT replace, cancel), `/credentials`, `/confirmations`.
  - VIC v2: `/vacp/v2/credentials-for-instruction`, `/instructions/{id}/credentials`, `/confirmation`, `/cancel`.
  - Up to 10 mandates per instruction; one-time cryptograms valid 72 h; 15 per token per 24 h.
  - Agent signatures over `signatureInput {created, expires, keyId, alg, nonce, tag}`: registered key, single-use
    nonce.
  - Matching at issuance and at authorisation.
  - Issuer fields: `tokenRequestorType` 08, `agentTransaction`, `orderIntent`.
  - Hyperswitch's `network_token` through the test connector (patch hyperswitch/0001). The acquirer forwards the TAVV.
- **To add:**
  - **credential payload** in MPP/VIC naming: `token {paymentToken, tokenExpirationMonth, tokenExpirationYear, eci}`,
    `dynamicData {dynamicDataValue, dynamicDataType, dynamicDataExpiration}`, the whole JWE-encrypted to the
    requestor's key (`{"encData": …}`) when `encryptionOverride` is off;
  - **DYNAMIC_CARD_SECURITY_CODE:** a one-time 3-digit code bound like the cryptogram, pre-validated at authorisation
    (valid: removed from field 48 and agent-marked; otherwise forwarded as CVV2);
  - **issuer message:** the token requestor id, the agent provider id, the agent id (registration), an order id, and
    the purchase kind including machine;
  - **commerce events:** authorisation outcomes pushed to agent-psp per instruction;
  - **agent registration** (DPA-like): name, presentation name, domain, logo, key directory URL, models.

### Field by field against the networks' public pages (2026-12-24)

Every call DIFME makes in a network's shape was compared with the public developer pages: names, required fields,
lengths, enums, statuses. "Public" means readable without a project or an agreement; nothing else was used.

| Surface | Compared with | Result |
|---|---|---|
| VIC v2 instructions, credentials, confirmation, cancel (`internal/vic`, called by `internal/agentpsp`) | the public API reference | **Aligned.** Now required as published: `client.externalAppId`, `tokenId` on every credential, `appInstance` (`ipAddress`, `applicationName`, `deviceData.type`/`brand`), `mandateId` (the client's, at most 50 characters) and `effectiveUntilTime`, one `mandateReferenceData` entry per purchase. `assuranceData` carries `verificationEntity`, `verificationResults` and `methodResults {identifier, dfpSessionId, fidoAssertionData.code}`. The answer is `payload` = card metadata + `signedPayload` or `encryptedSignedPayload`; the cryptogram is in `dynamicData` with its `transactionReferenceId`. Confirmations take APPROVED, DECLINED or CANCELLED, once per reference |
| When a mandate ends | same | **Changed.** DIFME's `maxPurchases` field on the network mandate is gone: the agent confirms with the mandate's status, ACTIVE or COMPLETED. The agent PSP counts the purchases the cardholder approved and sends COMPLETED with the last one |
| Several merchants on one mandate | same | **Changed.** One comma-separated `preferredMerchantName` (at most 255 characters) instead of a mandate per merchant; a name with a comma is refused |
| Agent signature on client data | same | **Changed.** PS256 is not among the published algorithms (Ed25519, RS256, ES256): the agent PSP signs with ES256 (`agent-psp-es256`, made and kept in the security module) |
| Error codes | same | **Aligned** where published: 400 for an inactive instruction, a completed mandate, a repeated reference and too many tokens. DIFME's own reason words: risk and mandate declines, `STEP_UP_REQUIRED` |
| VIC v1 (`internal/vic/v1.go`) | the open toolkit and the reference | **Aligned**, with `consumerIdentities`, country, language, mandate `description` and `transactionType` required |
| VTS: enrolment, provisioning, device binding, passkey, step-up (`internal/vic/vts.go`) | the public workflow pages only | Paths and steps match. **Bodies not compared:** the API reference needs a project |
| Agent request signatures (`internal/webbotauth`, `AgentSignatures`) | Visa's Trusted Agent Protocol, Mastercard's agent signature page, Web Bot Auth | Tags of both networks accepted (`Agent-pay-auth` added). DIFME is stricter: 60 s validity, not 8 minutes; a body must be covered by `content-digest`. **Not built:** the `agenticConsumer` / `agenticPaymentContainer` body objects, Mastercard's signed identity and payment objects, looking keys up in a network's own directory |
| Mastercard Agent Pay credentials | public overview pages | **Not comparable:** no public API reference for agentic tokens, and the field values that mark them are not public. DIFME's scheme plays Visa's shapes only |
| Machine payments, card charge (`mpp`) | the public specification | Matches; the challenge id inside the encrypted payload is DIFME's addition |

What DIFME does not take, or adds, on the VIC surface:
- **Refused:** `encryptedInstruction`, `paymentOptions.encryptionOverride` true (credentials in clear) and
  `dynamicDataType` NONE (a token without a one-time value).
- **Accepted, not kept:** `encryptedPurchaseData`. Shipping addresses and product lists are not modelled.
- **Added:** `agentTransactionType` MACHINE, the `/vars/v1` registry, the events endpoints and `merchantId`.
- **Agent ids:** Visa's `agentId` is 11 digits. DIFME's agents have longer ids; the PSP is the one registered
  requestor. A live connection needs a mapping from DIFME's ids to the ids Visa gives out.

The PSP's mandate token is DIFME's own type (`vct` `urn:difme:agent-mandate:1`). The networks' shared draft for such
tokens (Verifiable Intent, 0.1) uses `mandate.payment.open.1`. DIFME takes over the draft's type once it is stable:
- `merchants` maps to `payment.allowed_payees` and `amount_limit` to `payment.budget`.
- **Key binding (2026-12-24):** an agent may register its own Ed25519 key (`publicKey` on `POST /v1/agents`). Its mandates
  then name the key (`cnf`), and the PSP takes its API key only on requests signed with it (RFC 9421, as at the stores):
  a copied API key or mandate is of no use. The same key again is the same agent, so one that lost its API key keeps its
  mandates. OfferMate registers this way, with the key it signs store requests with. The buying partners' agents don't yet:
  their API keys stay sealed in partner-agent.
- **Terms (2026-12-24):** a mandate may say what one purchase may cost at most (`maxPerPurchase`) and how often it may buy
  (`recurrence`: so many purchases a day, week or month). The cardholder sees both on the consent page, the token carries
  them, and the PSP refuses a purchase outside them (`purchase_limit`, `recurrence`). A cardholder's purchases are checked
  and issued one at a time, so requests at the same moment can't pass a limit together.

### Who holds the money: pass-through and merchant of record (owner 2026-11-30)
Two independent axes:
- **the credential the merchant sees:** raw card, virtual card, network agentic token;
- **who holds the funds:** pass-through vs the platform.

**Owner decision (2026-11-30): method 4, the network agentic token on the cardholder's own card (pass-through), is
DIFME's model.** agent-psp provides only the consent and credential layer: no ledger, no stored balance, no issuing of
its own cards for agents. The marketplace-as-merchant-of-record row applies only because DIFME's exchange is itself a
seller with escrow; the agent still pays it with an agentic token. Stored balance + virtual card is deferred.

The models:

| Model | Money held by DIFME? | Credential at the merchant | Merchant of record | DIFME pieces | State |
|---|---|---|---|---|---|
| **Pass-through** (agentic token on the cardholder's own card; the ChatGPT Wallet / VIC / Agent Pay model) | No: agent-psp has no ledger, BIN or MoR role | network token + one-time cryptogram or 3-digit code, with PAR | the seller | agent-psp (consent + credential), scheme VIC role, seller's PSP (Hyperswitch) | network side built; agent-psp next |
| **DIFME marketplace as merchant of record** (agent buys from DIFME's catalogue) | Yes, in escrow until fulfilment: payment aggregator | the agentic token as above, presented to DIFME's own merchant account | DIFME marketplace | exchange checkout via PH-EE (DifmeCardCheckout → Hyperswitch merchant `difme_marketplace` → card-settlement), `EscrowPort` hold/release/refund, payouts to `merchant-<m>` in Fineract | card checkout + escrow proven on the cluster; agentic credential path is step 2 |
| **Stored balance + virtual card** (the platform holds prefunded value; the agent spends it through a card issued per task) | Yes: a wallet ledger (Fineract savings) | a DIFME-issued virtual card (card-issuer, own BIN), capped to merchant, amount, expiry, single use | the seller | card-issuer (virtual card with controls), Fineract wallet as ledger | to build (card-issuer gains per-task virtual cards with controls) |

Notes:
- **Network rules.**
  - The stored-balance/virtual-card model is the "two-credential" model. For Visa and Mastercard it is not an agentic
    transaction under their programmes, because the agent spends its own credential.
  - In DIFME it is an ordinary card payment on DIFME's own BIN: the issuer is DIFME, the controls are the issuer's.
  - The marketplace-MoR model *is* an agentic transaction: the marketplace is the seller and receives the token.
- **Evidence.** In both agentic models, PAR is the stable key across one-time tokens (loyalty, velocity, returns), so
  the scheme returns it with every credential and in the issuer message.
- **Fraud signals.** These travel with the purchase:
  - RFC 9421 agent signatures;
  - the consumer's IP, ASN, locale and time zone (`Forwarded`, as Cloudflare's transitive trust and TAP's
    contextualData do);
  - Tazama scores both models.
- **Regulation (India).**
  - Escrow as a payment aggregator needs RBI PA authorisation (nodal/escrow account), as `EscrowPort` notes.
  - A stored balance is a prepaid payment instrument (PPI licence; KYC tiers, limits).
  - Pass-through needs neither, only the token requestor / enabler programme role.

### Agent identity at the merchant (Trusted Agent Protocol and Web Bot Auth)
Visa TAP (developer.visa.com/docs/trusted-agent-protocol, merchant specifications) defines three layers. Each can
be verified by the merchant or by its site-protection provider.
1. **Request signature (RFC 9421, "aligned with web-bot-auth").**
   - Headers: `Signature-Input` / `Signature`, covering `@authority` and `@path`.
   - Parameters `created`, `expires`, `keyid`, `alg` (Ed25519), `nonce` (a session id, shared by all signatures in
     the request) and `tag` (`agent-browser-auth` while browsing, `agent-payer-auth` at checkout).
   - Verification:
     - a missing field → block;
     - `expires − created` must be at most 8 minutes, `created` in the past and `expires` in the future;
     - nonces are remembered for 8 minutes and a repeat → block;
     - the key comes from a key store (`GET /keys?keyID=…`, JWK).
2. **`agenticConsumer`** (body or query): `nonce`, `idToken` (JWT; for VIC issued by the network), `contextualData`
   (`countryCode`, `zip`, `ipAddress`, `deviceData`), `kid`, `alg`, `signature`. A failed check means the data "may be
   inaccurate"; the merchant decides.
3. **`agenticPaymentContainer`:** `nonce`, `kid`, `alg`, `signature`, plus by payment type:
   - **guest-checkout key entry:** a credential hash of card number, expiry month, expiry year and security code;
   - **API / token:** a payload encrypted to the merchant (`paymentToken`, expiry, `cardholderName`, `dynamicData`,
     addresses, contact);
   - **HTTP 402:** a `browsingIOU` (`invoiceId`, `amount`, `cardAcceptorId`, `acquirerId`, `uri`, `sequenceCounter`,
     `paymentService`, signed).

   `cardMetadata` carries `lastFour`, `paymentAccountReference` and `shortDescription`. A failed check means it must
   not be used for payment.

Web Bot Auth (IETF drafts; Cloudflare) supplies the open key discovery TAP leaves unspecified: an Ed25519 JWKS at
`/.well-known/http-message-signatures-directory`, a `Signature-Agent` header, and `keyid` as the JWK thumbprint.

**Licence.**
- TAP's Product Terms (Oct 2025) grant a revocable, non-sublicensable licence to read the spec and build and
  distribute implementations.
- Conditions: strict conformance to the latest version, no modification of the spec, updates within six months of
  each Visa update. No fee seen.
- It is not an OSI licence, and DIFME's rule is open source only.
- **Owner decision (2026-11-30): the open layer only.** DIFME implements RFC 9421 request signatures and the Web Bot
  Auth key directory itself, with DIFME's own consumer and payment objects; it does not accept TAP's terms. The
  request-signature layer has the same shape as TAP's, so DIFME merchants also verify TAP agents' headers.

### Out of scope and safeguards
- UPI Reserve Pay (deferred).
- Card-present, P2P and funding.
- Aggregating several purchases into one payment.
- Merchant card-on-file for agent credentials.
- Real Visa, Mastercard, Prava or nekuda: commercial; optional adapters behind `AgentCredentialPort`, off by default.
- Visa TAP sample code (not OSI): DIFME implements RFC 9421 / Web Bot Auth itself, compatible in shape.
- Confidential and proprietary documents: never committed, quoted or named.
- Indian cards: RBI e-mandate and AFA rules (AFA at registration; transaction limits; pre-debit notice). **Built
  2026-12-05** from RBI's public "Digital Payments – E-mandate Framework, 2026" (which consolidates the 2019-2023 card
  e-mandate circulars): `internal/agentpsp/rbi.go`, on with `PSP_RBI_EMANDATE=true` for INR mandates (off on the
  simulated cluster, whose cards are not RBI-regulated; unit-tested). AFA = the cardholder's passkey: at the mandate's
  registration (covers a first purchase); afterwards an agent pays without the cardholder only a pre-notified debit
  (`POST /v1/mandates/{id}/debits`, at least 24 h ahead; the push names merchant, amount, date and time, mandate
  reference and an opt-out link `/consent/debit/{id}`), due, not opted out, at most the announced amount and within
  INR 15,000 (INR 1,00,000 for `category` insurance, mutual_fund, credit_card_bill); anything else asks the passkey
  for that purchase; the outcome reaches the cardholder from the network's commerce event.
- 3DS for agent purchases is suppressed (ECI 07) as in VIC. Human-present card purchases can use passkeys in 3DS:
  the ACS (ADR-027) gains the payment-passkey codes (authenticationMethod 85, acsInfoInd 82, transStatusReason
  94/95; ECI 02).

### Plan (each step with a cluster check)

| Step | Content | State |
|---|---|---|
| 1 | Scheme VIC/VTS role, v1 + v2, matching, issuer agent fields | **done** (unit tests) |
| 2 | Charge a VIC credential through Hyperswitch (`network_token`, patches 0001 + 0003), acquirer → scheme → issuer; cluster check with `vic-agent` | **done, verified on the cluster** (run 71: charged, replay refused, agent-marked; browser channel too) |
| 3 | Credential payload (MPP/VIC names, MLE), DYNAMIC_CARD_SECURITY_CODE with pre-validation, richer issuer fields, commerce events, agent registration | **done** (unit tests; cluster check in `ci/agent-psp-check.py`). **Rest built 2026-12-05**: the issuer message carries `tokenRequestorId`, `agentProviderId`, `agentId`, `orderId`, `agentInstructionId`, kept on card-issuer's authorisation (`agent`); `transactionData.agentTransactionType` MACHINE (DIFME extension; not for HITL) for machine payments; the agent registration record (`registration` on `POST /vars/v1/agents`, `PUT /vars/v1/agents/{id}/registration`: provider, presentation name, https domain, logo, key directory URL at `/.well-known/http-message-signatures-directory`, models); commerce events: each agent authorisation reported by the network, signed (JWS PS256, x5c, `vic-sign`, typ `commerce-event+jwt`), kept per instruction (`GET /vacp/v2/instructions/{id}/events`) and pushed (3 tries, `x-event-id`) to the endpoint the requestor filed (`PUT /vars/v1/requestors/{id}/event-endpoint`); the agent PSP files its endpoint, takes only network-signed events, drops repeats, ties each to its credential, tells the cardholder and shows them to the agent (`GET /v1/mandates/{id}/events`); agent-psp now sits behind its waypoint, where the card network may only `POST /network/events`. **One-time code** (unit tests; cluster run 71: `vic: browser channel ok`): `transactionData.paymentOptions.dynamicDataType` DYNAMIC_CARD_SECURITY_CODE asks for a 3-digit code, valid 24 h and once, bound like a cryptogram (merchant, amount, instruction); the merchant's card form sends it as CVV2 (field 48), the VIC role proves it and the token vault then checks status and requestor only; 3 wrong codes on a token void its outstanding codes. Rest: next |
| 3a | Message-level encryption of credentials | **done** (unit tests; cluster run 71: encrypted + signed, verified by the agent): `POST /vars/v1/requestors/{trid}/encryption-keys` files the agent PSP's RSA key (≥ 2048 bits); its credentials then come back only as `encryptedPayload`, a JWE (RSA-OAEP-256 + A128GCM, kid) of the payload. **Signed by the network** (unit tests): the payload is a JWS (PS256, x5c) signed in the security module with key `vic-sign`, reachable only by the scheme simulator (`POST /v1/vic/sign`; `/v1/sign/ps256` refuses `vic-*` keys); delivered in `payload` as `signedPayload`, or `encryptedSignedPayload` (the JWS inside the JWE) with MLE, beside the card's metadata; agents verify with `GET /vars/v1/signing-certificate` |
| 3b | Real-time risk per credential (with ADR-023) | **done** (unit tests; cluster run 71): the VIC role asks Tazama (pain.001, payer = PAR, typology difme-3ds-risk) before releasing each credential. NO_ALERT releases; ALERT releases only when the cardholder verified with the passkey in that same request (the step-up), otherwise STEP_UP_REQUIRED for an attended (HITL) purchase and RISK_DECLINED for an unattended one; INTERDICT and no verdict (fail closed) refuse. The cluster run needs the `fraud` profile |
| 3c | Issuer: the cardholder's agent controls (with ADR-024) | **done** (unit tests): `PUT /v1/cards/{id}/agent-controls` on card-issuer: agents off, attended only (HUMAN_PRESENT), per-purchase and daily caps, merchant allow-list; applied only to token requestor type 08, declined 62 (restricted). The network's one-time code never reaches the issuer as CVV2. Network-specific 3-D Secure passkey codes are not used: the ACS keeps EMVCo's public values (authenticationMethod 13 WebAuthn, 14 SPC) |
| 4a | Agent PSP core (`cmd/agent-psp`, `internal/agentpsp`) with passkey consent (with ADR-027) | **built** (unit test against the VIC role; local run with real Chromium): agents register (API key); a cardholder enrols a card (network token for the PSP, device binding, VIC enrolment) and creates a payment passkey on the PSP's consent page; an agent asks for a mandate, the cardholder is pushed (ntfy, self-hosted) and approves with the passkey (real WebAuthn in the browser; relying party difme.local); the mandate becomes a VIC instruction and an SD-JWT signed by the PSP; per purchase the agent gets a credential (token + cryptogram, or a one-time code), opened by the PSP (JWE to its key) and checked against the network's signature; confirmations; a Tazama ALERT pushes the cardholder for a passkey re-approval (step-up: an approval in the last 5 minutes counts). Keys agent-psp-es256 (ES256: the network's reference takes Ed25519, RS256 and ES256 for agent keys) / agent-psp-mle in the security module, reachable only by the PSP. Cluster check `ci/agent-psp-check.py` (Chromium + CDP virtual authenticator) |
| 4 | agent-psp:<br>• agent registration and signing keys (HSM);<br>• cardholder wallet (card enrolment via VTS, passkey);<br>• mandates (consent page, SD-JWT AP2/VI mandates);<br>• credentials per purchase;<br>• confirmations;<br>• UCP payment handler, ACP delegate-payment and scoped tokens;<br>• MPP Client Enabler | **done** (4a above; unit tests end to end with DIFME shop; cluster check through shop-agent). **MPP Client Enabler** (2026-12-05): `POST /v1/mandates/{id}/mpp {wwwAuthenticate}`: the PSP parses the Payment challenge (method card, intent charge), checks currency and merchant against the mandate (and the owner controls, as any purchase), gets a MACHINE credential and returns `Authorization: Payment` with `payload.encryptedPayload`, a JWE (RSA-OAEP-256) to the merchant's `methodDetails.encryptionJwk` holding the token, expiry, cryptogram, ECI and the challenge id: the agent carries it and never sees the token in clear; a challenge without an encryption key is refused. **UCP payment handler `dev.difme.agentpay`** (2026-12-05): handler spec at `GET /ucp/handlers/dev.difme.agentpay`; `POST /v1/mandates/{id}/ucp-credential {checkout}` gives a credential for exactly that checkout (merchant, total, currency) with a `reference`; `GET /v1/credentials/{ref}` lets the agent read it back (no token); order events (below) |
| 5b | DIFME shop (`cmd/shop`) and agents (`cmd/shop-agent`, `ci/browser/agent.mjs`) | **built** (local end to end; cluster check in `ci/agent-psp-check.py`): a demo merchant taking UCP checkout (`/.well-known/ucp`, checkout sessions, complete with a network-token instrument), MPP (HTTP 402 with a Payment challenge; `Authorization: Payment` credential; `Payment-Receipt`) and a card form; every agent request RFC 9421-signed and checked against the scheme's key directory (Go `internal/webbotauth`, same rules as exchange-svc's verifier; unsigned UCP/MPP refused 401); charges through Hyperswitch. The agent PSP adds ACP `POST /agentic_commerce/delegate_payment` (allowance-bound credential inside a mandate). shop-agent buys by UCP, ACP and MPP; a Chromium agent (its own Web Bot Auth key) pays on the card form with the token and the one-time code |
| 5 | Merchant side:<br>• DIFME PWAs verify RFC 9421 agent signatures and serve UCP checkout;<br>• Hyperswitch Server Enabler for MPP;<br>• order events | **agent signatures done** (unit tests; cluster run 71: 200 signed / 401 tampered): the scheme's agent registry is published as a Web Bot Auth key directory (`/.well-known/http-message-signatures-directory`, Ed25519 JWKs, kid = RFC 7638 thumbprint); exchange-svc (the PWAs' backend) verifies any request carrying Signature-Input (`AgentSignatures` in exchange-rails: `@authority` covered, tags web-bot-auth / agent-browser-auth / agent-payer-auth, created/expires within 8 min, nonce once, Ed25519) and refuses a bad one with 401; unsigned requests pass. **UCP checkout, MPP Server Enabler, order events done 2026-12-05** (unit tests; cluster check through shop-agent): DIFME shop's 402 challenge names `methodDetails.encryptionJwk` (`shop-mle`, RSA, its private half in the merchant's security module hsm-possim, only through `/v1/shop/decrypt` and only for the shop's service account; `/v1/rsa/decrypt` and `/v1/sign/ps256` refuse `shop-*`); it takes only encrypted credentials, checks they were made for that challenge and charges once. The shop lists `dev.difme.agentpay` as its UCP payment handler and posts each order paid with it to the PSP (`POST /ucp/handlers/dev.difme.agentpay/order-events`, the only path the shop reaches there); the PSP confirms to the network on the merchant's order together with the network's own signed event (completed + approved → APPROVED, canceled → CANCELLED), once, whichever arrives last: confirmation rests on the merchant and the network, not on the agent |
| 6 | Browser agent (headless Chromium) buying on a DIFME PWA with a one-time 3-digit code. ShopBot buying autonomously inside a mandate (`AgentCredentialPort` → agent-psp) | **browser agent built** (step 5b: Chromium on DIFME shop's card form, Web Bot Auth). **ShopBot wired** (unit-tested): exchange-rails `AgentPspCredential` (partner → mandate at the agent PSP; network token + cryptogram per purchase; partners without a mandate keep the simulator's credential), HubCheckout charges it as reference `nt:TOKEN:MMYY:ECI:CRYPTOGRAM`, rails-worker charges that as Hyperswitch `network_token`; exchange-svc `difme.exchange.agent-psp.url / api-key / mandates`, `POST /v1/exchange/agent-mandates`. A cluster run of ShopBot needs partner cards enrolled and mandates approved at the PSP (the exchange's partner nodes change per run): open |
| 6a | Lessons from a public agent-wallet flow (owner 2026-12-01: "adopt") | **built** (unit tests Go and Java; cluster check in `ci/agent-psp-check.py`): (1) a tighter RFC 9421 profile in Go `internal/webbotauth` and Java `AgentSignatures` alike: `@method @authority @path` always, `@query` when there is one, `content-digest` (RFC 9530, checked against the body) for a body, `signature-agent` when sent, at most 60 s, stable refusal codes (`agent_signature_*`, `agent_key_unknown`, `agent_content_digest_mismatch`, `agent_paused`, `agent_revoked`; 401, 403 for paused/revoked); (2) agent status in the network's registry (ACTIVE / PAUSED / REVOKED, revoked final; `PUT /vars/v1/agents/{id}/status`, `GET /vars/v1/agents/{id}`, per-key `GET /vars/v1/keys/{kid}`; the key directory carries the status, merchants refresh it within 10 s; VIC refuses a paused or revoked agent's credentials, it may still cancel); (3) owner controls at the agent PSP: no paying on its own by default: a mandate is attended (each purchase pushed for a passkey approval; the mandate's own approval covers the first purchase) unless the agent asks for an autonomous mandate and the cardholder approves that with the passkey (the consent page says the agent pays without asking): a buying partner's standing mandate for ShopBot is autonomous, and exchange-svc refuses to register an attended one (`POST /v1/exchange/agent-mandates` → 409); on top, an auto-pay threshold, a total per agent, a daily cap across agents, pause and revoke (revoke cancels the agent's mandates); tightening applies at once, loosening only after the cardholder's passkey (`/consent/controls/{id}`, assertion verified by the network); (4) DIFME shop publishes `/openapi.json` with `x-payment-info` on paid operations, and POSTs take `Idempotency-Key` (internal/idempotency: replay, 422 on reuse for another request, 409 while running) in the verified agent's own key space |
| 6b | Who pays, and what the mandate holds (owner 2026-12-04: ShopBot places the shopper's request; the winning buying partner's own AI agent buys with the partner's card and ships to the shopper's address) | **mandate built** (Go unit tests; cluster check in `ci/agent-psp-check.py`): checked against public sources: AP2's `IntentMandate` has `merchants: list[str] \| None` ("merchants allowed to fulfill the intent"), `user_cart_confirmation_required` (false = the agent buys once conditions are met), `intent_expiry`, and no address field; AP2 carries the shipping address in the W3C `PaymentRequest`/`PaymentResponse` (`shipping_address`, `request_shipping`) at purchase. VIC's public instruction takes `mandates[]`, each with one `preferredMerchantName`, and no address either. So the agent PSP's mandate now takes `merchants` (1–20; `merchant` kept as a one-item list), one limit across them (`mandate_limit`), and goes to the network as one VIC mandate per merchant (`mandateReferenceData` picks it per purchase); a merchant outside the list → 403 `merchant_not_in_mandate`. No address in the mandate: DIFME shop's UCP checkout takes `shipping_address` (W3C ContactAddress fields) per purchase, on the session or at complete, and stays `incomplete` (409 at complete) without one. **Domains (owner 2026-12-04)**: OME is DIFME's core; the buyer's agent (producer domain, ShopBot) and the buying partner's agent (consumer domain) are separate modules: inside DIFME today (closed loop), outside for open loop. **Built**: `PartnerAgentPort` in exchange-rails: on an award OME hands the winning partner's agent (then each backup on failover) a purchase order {instruction, auction, partner, merchant, amount, currency, shipTo}; `InDifmePartnerAgents` (closed loop: today's credential + checkout, moved out of OME's execute) and `HttpPartnerAgents` (open loop: `PUT /v1/exchange/partners/{id}/agent {url}` → OME POSTs `<url>/v1/purchases` with `Idempotency-Key`; unreachable / non-2xx = decline 91, the failover moves on). `POST /v1/exchange/auctions/{id}/execute` takes the shopper's `shipTo` from the buyer's agent and passes it only to the buying partner's agent (not kept in the execution record or the evidence). **Built (ADR-031 gap a)**: the buying partners' agents are their own module, `partner-agent` (scheme-sim image, own deployment and service account): `POST /v1/partners/{id}/agent` enrols the partner's own agent at the agent PSP (the PSP's onboarding credential passed through, not kept), its API key sealed at once by the security module (`partner-agent-vault`, AES-GCM with the partner as associated data, only through `/v1/partner-agent/seal|open`, only this service account; `/v1/data/*` refuses that key) and never answered; `POST /v1/partners/{id}/mandate` (partner app) asks for the standing autonomous mandate (merchants list, limit, no address); `POST /v1/partners/{id}/credentials` is OME's ask per awarded purchase. exchange-svc's `PartnerAgentCredential` (replacing `AgentPspCredential`: no API key, no mandate list, `POST /v1/exchange/agent-mandates` removed) asks it and charges the network token; partners without an agent or mandate there (404 / 409 no_mandate, or the module absent) keep the card on file. **Built (2026-12-05)**: (b) repeat purchases: a VIC mandate may carry `maxPurchases` (DIFME extension, 0..1000; how Visa lets one non-recurring mandate cover many purchases is not public): it is fulfilled by that many APPROVED purchases instead of the first, still within its expiry and declineThreshold (the sum of its purchases); the agent PSP sends 100 by default (`maxPurchases` on the mandate request), and OME now confirms every charged purchase back through the partner's agent (`AgentCredentials.confirm` → `POST /v1/partners/{id}/credentials/{ref}/confirmation` → PSP → network), so the standing mandate counts each one; (c) ShopBot (`pwa/discountai`) sends the shopper's address as `shipTo` on execute; a cluster check (`partner_buy_stage` in `ci/agent-psp-check.py`) registers a partner at OME, gives it its own agent and approved mandate, has ShopBot's intent awarded and executed with the shopper's address, and checks the winner's agent supplied the credential |
| 7 | Stored balance + virtual card (card-issuer per-task virtual cards funded from a wallet) | deferred (owner: method 4 is DIFME's model) |

**A partner's own agent has its own key (2026-12-25).** A partner that runs its agent outside DIFME registers its address and
its Ed25519 public key (`PUT /v1/exchange/partners/{id}/agent`; `DELETE` ends it). Until then any 200 from that address
counted as "bought", and the address was forgotten when the exchange restarted.

- **The exchange signs each order** with its operator key, over the address, the body and the Idempotency-Key, so that the
  agent buys for nobody else. RFC 9421 signatures, RFC 9530 digests.
- **The agent signs its answer**, over the order's own body and key as well: an answer counts for that order only.
- **An answer that does not verify is no answer**, neither "bought" nor a decline: the order is asked for again for two
  minutes, then the next partner buys.
- **If the operator key can't sign**, nothing is sent and the partner is not blamed.
- **https only**, except where the simulated parties are.
- **A partner's side in Go.** `services/scheme-sim/internal/purchaseorder` checks orders and signs answers; it and the
  exchange are tested on one signed vector. `cmd/own-agent` is a simulated partner's agent for `ci/own-agent-check.py`; it pays no shop.
- **Kept and shared.** The registration survives a restart and reaches the exchange's other replicas; the newest one counts.

## ADR-031 — Every module is an entity: DIFME is the universe, each part can be run by someone else (owner 2026-12-04)

**Decision.** DIFME hosts the whole payment universe today, but each component is a module that production can hand to
a different entity. OME (DIFME's exchange, as payment aggregator / gateway) is DIFME's core business and stays DIFME's.
The buyer's agent app (producer domain) and the investor / buying partner's agent app (consumer domain) stay inside
DIFME for closed loop and move outside for open loop. So a module talks to another module only the way two companies
would: over its published API (HTTP, ISO 8583, FSPIOP), with its own identity and its own keys, never by sharing a
process, a database, a secret or another module's key.

| Entity in production | DIFME module today |
|---|---|
| PA / PG running OME (DIFME) | `exchange-svc` (+ exchange-rails, exchange-evidence, notary as its witness) |
| Buyer's agent app | ShopBot PWA (`pwa/discountai`), via its proxy to OME |
| Investor / buying partner's agent app | investor PWA + the buying partner's agent (`PartnerAgentPort`: inside DIFME, or the partner's URL) |
| Agent PSP (agent's credential provider) | `agent-psp` (scheme-sim image, own deployment) |
| Merchant PSP / acquirer | Hyperswitch (+ `iso-adapter` to the network) |
| Merchant | DIFME shop (`shop`), DIFME marketplace |
| Card network | `scheme-sim` (switch, VTS / VIC, DS, agent registry, token service) |
| Issuer: switch / authorisation host | `card-issuer` host behind the network; Mojaloop payee FSP for account-to-account |
| Issuer: card management (CMS) | `card-issuer` (cards, limits, card-credit logic) + ACS (`threeds`) |
| Issuer: accounts (CASA / CBS) | Fineract (via Mifos PH-EE) |
| Issuer: lending (LOS / LMS) | `loan-origination` + Fineract loans |
| Real-time switch (account-to-account) | Mojaloop |
| Fraud / risk service | Tazama (+ fraud-scorer) |
| Security module per entity | `hsm` + Trustee KBS (emulated TEE) |

**Rules that follow.**
1. A module never holds another entity's credential. OME does not hold a buying partner agent's PSP key; the partner's
   agent does (ADR-030 6b).
2. Personal data crosses a boundary only to the entity that needs it for that step (the shopper's address goes from the
   buyer's agent through OME to the buying partner's agent that buys, and is not kept by OME).
3. Each entity has its own key domain. Today one `hsm` instance serves the network (vic-sign, scheme-ca, CAVV/TAVV keys),
   the issuer (card-security, ACS), the agent PSP and the Mojaloop payee FSP; the Trustee KBS already releases keys per
   resource and measurement (run 51: the notary cannot get the hsm's keys). Target: one key domain per entity (a
   separate hsm deployment, or at least a separate KBS resource path and LMK per entity), so no entity can use another's
   keys even inside DIFME.
4. Each entity reaches the others only through their published endpoints; namespaces and network policies follow the
   entity map (today most of the payment entities share the `rails` namespace).

**Known gaps (to close in this order).** (a) ~~inside DIFME the partners' agents share one agent PSP identity held by
exchange-svc~~ closed: `partner-agent` module, one PSP identity and mandate per partner, keys sealed by the security
module (ADR-030 6b); (b) one hsm for many
entities (rule 3): **partly closed (2026-12-05)**: the agent PSP, the buying partners' agents and the other bank's
Mojaloop connector each have their own security module (`hsm-agentpsp`, `hsm-partneragent`, `hsm-payeefsp`;
deploy/platform/rails/card-security/hsm-entities.yaml): same image, own measurement (sample TEE svn 3, 4, 5), own KBS
resources `difme/hsm-<entity>/*` released only to that measurement (resource-policy.rego), own create-only OpenBao
bootstrap role, own caller policy at the waypoint; their keys left the shared hsm. **Network/issuer split (built
2026-12-05):** the card network (scheme-sim, the 3DS directory server, iso-adapter's key exchange, pos-sim's EMV CA
lookup) now has its own module, `hsm-network` (sample TEE svn 9, `difme/hsm-network/*`): VIC signing, NTS JWE, the
scheme CA, the EMV CA, the acquirer zone keys and a zone master key for the issuer (`zmk-iss`). The issuer keeps the
shared hsm (card management, ACS, authorisation host): CVK, issuer ZPK, IMKs, perso KEK, and a new `kex-rsa`. Keys the
network needs from the issuer cross under a ZMK, never in clear: scheme-sim (`ISSUER_KEY_EXCHANGE`) fetches the
issuer's `kex-rsa` certificate (`GET /v1/keys/kex`, card-issuer), has its module export `zmk-iss` RSA-OAEP to it, hands
the blob to card-issuer (`POST /v1/keys/exchange`), whose module imports the ZMK and exports CVK and issuer ZPK under it
(`/v1/keys/export-under-zmk`, only keys listed in `HSM_EXPORTABLE`), and the network module imports them
(`/v1/keys/import-under-zmk`, check values compared, create-only for non-generation labels). The network then verifies
the issuer's CAVVs and translates PINs to `zpk-iss` without the issuer's module. The issuer's EMV certificate is signed
by the network's EMV CA over the issuer's public key only (`/v1/emv-ca/issuer-cert` with `issuerPublicKey`); the issuer's
RSA private key never leaves its module. The shared hsm no longer serves the network (its caller policy drops
scheme-sim, ds, iso-adapter), and the card-issuer's key-exchange paths are closed to everyone except scheme-sim. Tests:
`NetworkIssuerSplitTest` (two modules end to end), `keyexchange_test.go` (card-issuer), `issuerkeys_test.go`
(scheme-sim). DIFME's own Mojaloop connector has its own module too (`hsm-difmefsp`, sample TEE svn 10, key
`ilp-difme`, callable only by `ph-ee-connector-mojaloop` on `/v1/ilp/difme/hmac`), so the shared hsm is now the issuer's
module alone and rule 3 holds for every entity in DIFME. **Dynamic key exchange for transport keys (built 2026-12-05, owner approved):** the
acquirer ↔ network ISO 8583 link no longer copies a fixed zone PIN key between modules. The network's module sends the
acquirer's module a zone master key (`zmk-acq`) once, RSA-OAEP to its `kex-rsa` key; after that, iso-adapter asks for
a new zone PIN key with 0800, field 70 = 161 (at sign-on and every `KEY_CHANGE_MINUTES`, 60). scheme-sim has its
module generate it (`/v1/keys/generate-under-zmk`, label `zpk-acq-g<generation>`) and answers 0810 with the key under
the ZMK and its check value (field 48) and the generation (field 53). The acquirer's module imports it
(`/v1/keys/import-under-zmk`, check value compared in the module), and every later PIN transaction names its
generation in field 53, which the network translates from. Only labels ending in a generation can be made or
replaced this way, only ZPK/TAK, only under a ZMK; working keys live in module memory (a restart means a new
exchange), the ZMK is stored. The network/issuer split above uses the same ZMK mechanism for the CVK and the issuer
ZPK. Tests: `DynamicKeyExchangeTest` (two modules), `TestDynamicKeyExchangeOverISO8583` (the 0800/0810 exchange and
field 53 on the link). Found on the way: field 52 never crossed the ISO link whole (moov's binary-as-hex field unpacks
half the PIN block); the shared wire spec now carries it as 16 hex characters and adds field 70; (c) one `rails` namespace for many entities (rule 4): **partly closed (2026-12-05)**: the
agent PSP and the partner agents now take mesh calls only from their one caller each (`agent-psp-callers`: partner-agent;
`partner-agent-callers`: exchange-svc), like card-issuer and the security modules; **namespaces per entity built (2026-12-05):**
each entity outside DIFME's bank has its own namespace, Argo CD app and (where it has a security module) its own
waypoint: `card-network` (scheme-sim, DS, hsm-network), `acquirer` (iso-adapter, the merchant-side 3DS Server,
hsm-acquirer), `merchant` (shop, pos-sim, hsm-possim), `agent-psp` (agent-psp, hsm-agentpsp), `partner-agent`
(partner-agent, hsm-partneragent), `payee-bank` (the other bank's SDK adapter, its core banking simulator,
hsm-payeefsp) and `mojaloop` (the switch). `rails` keeps DIFME as bank and issuer (card-issuer, ACS, the issuer's
hsm and card vault, hsm-difmefsp, Fineract, PH-EE, rails-worker) plus Hyperswitch and ntfy. Every reference moved with
them: service DNS names, mesh principals in the AuthorizationPolicies, OpenBao bootstrap roles (bound namespace),
Trustee's KBS callers, dev secrets (an entity holds its own copy of what it shares with another: `card-network/nts`,
`merchant/shop`, `acquirer/iso-adapter`, each read back from `acquirer/hyperswitch`) and the cluster checks. Under the mesh
rules each entity namespace has a Cilium fence (`entity-callers`, `ingressDeny`): every DIFME namespace other than its
callers is refused at the network layer (deny wins over the Kyverno default-deny's DIFME-wide allow; SNAT-ed ambient
probes carry no namespace label and pass). Hyperswitch (the acquirer's PSP) moved to `acquirer` the same day: its
OpenBao role and seeder are bound to that namespace and its KV path is `secret/acquirer/hyperswitch`; the bootstrap
Secret is `acquirer/hyperswitch`, and the rails-worker (the issuer side's checkout) gets its own copy of the two keys it
uses (`rails/rails-worker-psp`). First cluster run pending. `rails` (the issuer bank and the hub) has its
own fence too (2026-12-05, in `card-security`): agent-psp, card-network, core-platform, merchant, mojaloop and the edge
(`ingress-system`, the back-office card route) may call it. Drawing it found the card-network fence missing acquirer
(ISO 8583, 3DS DS, zone key), merchant (EMV CA certificate, agent key directory) and core-platform (exchange-svc reads
the agent key directory, whose default still named `scheme-sim.rails`); all fixed.

## ADR-032 — Buying partners bid over FIX, OME's matching runs on Aeron (owner 2026-12-05)
ADR-018 chose Aeron for the SBBA matching engine, but only Agrona's in-process ring was built, and buying partners bid
over HTTP/JSON (`POST /v1/exchange/auctions/{id}/bids`). Owner: buying partners and OME talk over Aeron and FIX.

**Steps** (in this order):
1. **Aeron into the matching engine (built 2026-12-05).** exchange-svc embeds an Aeron media driver (Aeron 1.54.0,
   Apache-2.0; shared threading, 128 KiB IPC terms) and publishes every auction open and bid on one Aeron stream per
   vertical pack (`aeron:ipc`, stream 1001 + pack index). `AeronIntake` writes each message in place (claim/commit: no
   copy, no lock, no garbage); `AeronBridge` runs on the engine's own thread (`CompositeAgent`) and moves the messages
   onto the engine's ring, so the engine still has a single writer, and a full ring holds the message back (Aeron flow
   control reaches the publisher) instead of dropping a bid. Malformed messages are counted
   (`difme_exchange_aeron_malformed`) and skipped. `difme.exchange.transport=ring` keeps the old in-process path. The
   message layout is the existing fixed record with a type in front; an SBE schema replaces it when the stream leaves
   the process (step 3). Tests: `AeronTransportTest` (real embedded driver: best score wins, 4 threads × 100 bids all
   reach the book through a ring smaller than they are, malformed messages skipped) and the whole exchange-svc suite
   (31 tests) now on Aeron.
2. **FIX gateway for buying partners (built 2026-12-05).** Artio 0.187 (Apache-2.0, FIX engine on Aeron, same Aeron
   1.54.0) runs inside exchange-svc on TCP 9878 (`tcp-fix` on the Service; TLS at the edge is still open). Its engine
   and OME's library talk over Aeron IPC through exchange-svc's media driver. DIFME's FIX 4.4 dictionary
   (`services/core/exchange-fix/src/main/resources/fix/difme-fix44.xml`: Artio's Apache-2.0 session dictionary plus the
   quote messages; codecs generated at build time into `dev.difme.fix`). One session per buying partner: SenderCompID =
   its `partnerRef`, logon password issued by `POST /v1/exchange/partners/{partnerRef}/fix` (operator API, answered
   once, only a salted SHA-256 kept, persisted as state-store kind `fix-credential`, so it survives a restart), so the session decides the bidding node.
   - OME → partner: **QuoteRequest (35=R)** to every logged-on partner with a standing mandate in the vertical when an
     auction opens: 131 = auction id, 55 = vertical, 15 = INR, 5102 CardPrice (A), 5101 MaxYieldAmt (the yield room),
     126 ExpireTime (the window's end), 60, and the order facts 5104-5106 (merchant, category, city) for the partner's
     own rules.
   - partner → OME: one **Quote (35=S)** = its sealed bid: 131, 117 QuoteID, 133 OfferPx (the yield it asks), 5110
     MandateID (LONG; must be the session's own partner's mandate), optional 5111/5112 (merchant approved, goods in
     scope). It goes through `BidAdmission`, the same checks as REST (pack DMN `investor_eligibility` on the mandate's
     own records, the partner's custom rules, tracked reputation), then over Aeron to the engine. The latency the
     auction scores is OME's own measure: QuoteRequest sent to Quote received (no longer the bidder's claim).
   - OME → partner: **QuoteStatusReport (35=AI)**: 297=0 accepted, or 297=5 with 300 (2 auction closed, 6 second quote,
     8 bad price, 9 not this partner's mandate or not asked, 99 with the findings in 58); at close 297=7 with 5120
     AuctionOutcome (1 won, 2 backup, 3 lost) and 5121 rank. The purchase order to the winner stays on the
     partner-agent API (ADR-031), with the shopper's address, never on FIX.
   - **Choices** (owner may revisit): a sealed bid is final, so no QuoteCancel or replacement (the engine's book has no
     withdrawal); while a partner is logged on, OME places no resting bid for its mandates (2026-11-20 decision) and
     sends it a QuoteRequest instead, its resting orders resume when it logs off; FIX messages are not yet kept (Artio
     message logging needs Aeron Archive: open, as is TLS; the credential hashes are persisted since 2026-12-05, `FixCredentialsTest`).
   - **TLS** (built 2026-12-05): Artio has no TLS of its own, so partners connect to `fix.difme.local:9878` on the edge
     Gateway (listener `fix`, protocol TLS, mode Terminate, the edge's `difme-wildcard-tls` certificate) and a TCPRoute
     (`fix-gateway`, core-platform) forwards the plain FIX stream to exchange-svc:9878. `ci/fix-check.py --tls-ca`
     runs the same partner flow through it in cluster-verify (informational until its first pass). The edge proxy
     pods are enrolled in the ambient mesh at pod level (2026-12-05: EnvoyProxy `difme-proxy` pod label
     `istio.io/dataplane-mode: ambient`; PeerAuthentication `edge-proxy-permissive` keeps their listeners open to
     clients outside the mesh), so the hop edge → exchange-svc is HBONE with the proxy's identity and passes
     core-platform's STRICT mTLS (confirmed by the next cluster run). Superseded 2026-12-11: the edge key is in the emulated TEE (below).
   **FIX edge key in the emulated TEE (2026-12-11).** Envoy cannot complete a handshake with a key it does not hold,
   so the listener `fix` now passes TLS through by server name (TLSRoute `fix-gateway`, core-platform) to `fix-edge`,
   the security module image in TLS edge mode (`HSM_MODE=tls-edge`, `TlsEdge`). It attests to Trustee and is released
   `difme/fix-edge/key` (PKCS#8, EC P-256) and `difme/fix-edge/cert` only for its own measurement (svn 12,
   `resource-policy.rego`); on the first start it generates both inside the module and stores them through the
   create-only role `fix-edge-bootstrap`; one present without the other is refused, so a key never silently replaces
   a pinned certificate. The key store is built in memory, never on disk; TLS 1.3 only; at most 256 sessions, 10 s
   handshake, 300 s idle; plain FIX goes to exchange-svc:9878 over ztunnel mTLS. The certificate is self-signed
   (subjectAltName fix.difme.local, serverAuth, not a CA) and public: partners pin it from
   `GET /v1/tls-edge/certificate` (with its SHA-256 in `X-Certificate-Sha256`). ztunnel admits the TLS port only from
   envoy-gateway-system. Tests: `TlsEdgeTest` (TLS 1.3 round trip through to a stand-in acceptor; TLS 1.2, another
   server name and another pinned certificate refused; key/certificate mismatch refused; no key endpoint). The cluster
   check moved to the security profile (`fix-check.py --tls-ca` with the pinned certificate; informational until its
   first pass).
   **Certificate renewal (2026-12-25).** 30 days before the certificate expires the module generates the next key pair,
   issues its certificate and stores both create-only as the next generation (`key-g2`, `cert-g2`, …), as the LMK
   rotation does; the key is made and used inside the module only. Both certificates are published together, with the
   moment of the change (`X-Next-Certificate-From`), and new handshakes get the next one 7 days before the old one
   expires, so partners have 23 days to pin it. No restart and no session is closed: TLS looks at the certificate in the
   handshake only. Two instances, or a renewal cut short, end up with one certificate. Partners had no way to fetch the
   certificate from outside; it is now at `https://fix.difme.local/v1/tls-edge/certificate` (route
   `fix-edge-certificate`, that path only). A renewal that keeps failing raises `FixEdgeCertificateNotRenewed` at 25 days.
   Tests: `TlsEdgeTest` (an open session goes on through the change).
   Tests: `QuoteCodecTest`; `FixGatewayTest` (a real Artio initiator over TCP: wrong password refused, QuoteRequest with
   A, another partner's mandate refused, quote accepted, second quote refused, WON at close, resting bids again after
   logout); `ci/fix-check.py` (stdlib FIX client) passed against the production jar and runs in cluster-verify's core
   profile.
3. **Aeron Cluster (after 2).** The engine becomes a clustered service (Raft-replicated log, three members), the FIX
   gateway and exchange-svc its clients over UDP; for a deterministic replay the engine takes the cluster's time instead
   of the host clock, and the window close becomes a cluster timer. The auction state outside the engine (terms,
   contexts, mandates, evidence) stays in exchange-svc's state store until it moves into the clustered service.
   **Built 2026-12-05** (code and tests; first cluster run pending). `ClusteredMatching` (exchange-matching) is the
   engine as a clustered service: opens, bids and retunes arrive through the Raft log (SBE v2 adds the pack index, so
   one service ranks every pack with its own weights), the window runs on cluster time and closes on a cluster timer
   (correlation id = auction id), and the full ranking leaves as SBE `AuctionClosed` on egress. Snapshots hold each
   pack's weights and every open auction with its bids in arrival order (the timers are in the consensus module's
   snapshot), so state = snapshot + replay. exchange-svc is a client (`difme.exchange.transport=cluster`): one
   AeronCluster client with a shared ingress, `ClusterIntake` per pack (written in place after the session header,
   safe from many request threads, FIX quotes included since they pass the same `BidAdmission`), `ClusterEgress`
   (polls the egress, keeps the session alive, hands each close to the same handler the in-process engine uses), and
   every pack retuned through the log on connect. `EngineNode` runs a member (driver, archive, consensus module,
   service; snapshot every 10 minutes); deployed as the `exchange-engine` StatefulSet (1 member in dev, 3 in
   production) from the exchange-svc image. Tests: `ClusteredMatchingTest` (a real member on disk: the close equals
   the kernel's ranking; after a restart the book comes back from the log alone, and from a snapshot plus the log after
   it; two packs and four publishing threads through ClusterIntake / ClusterEgress), `ClusterFailoverTest` (three
   members, the leader killed mid-auction, the elected follower closes it with the same ranking), and
   `ClusterTransportTest` (exchange-svc's auction on a real member: the in-process engine's award and evidence).
   **Log retention (built 2026-12-05):** after each snapshot every member purges the whole 16 MiB archive segments of
   its log recording that lie before its second-newest consensus-module snapshot (`LogRetention`,
   `DIFME_ENGINE_KEEP_SNAPSHOTS`, default 2): recovery needs only the newest snapshot and the log after it, the second
   leaves a fallback and catch-up room for a lagging follower; snapshot recordings (small) are kept.
   `LogRetentionTest`: two snapshots, the purge moves the recording's start to a segment boundary before the older
   one, and the restarted member recovers its open auctions from what is left.
   Open: the first cluster run with `exchange-engine`.
   **FIX message log (built 2026-12-05).** With `difme.exchange.fix.archive-dir` set, exchange-svc starts an Aeron
   Archive on its own media driver (control over IPC only) and Artio records every inbound and outbound FIX message
   into it; the deployment keeps it on a 2 GiB claim (`exchange-svc-fix-log`), so it survives restarts. Read back with
   Artio's `FixArchiveScanner` / `FixArchivePrinter`. `FixGatewayTest` reads the QuoteRequest sent, the partner's Quote
   and the status reports back from the archive. **Retention (built 2026-12-05):** the log is the audit trail, so it
   is time-based, not Artio's default (prune all a resend no longer needs): hourly, `FixLogRetention` samples each
   recording's position (kept in `retention-marks.json` on the same volume) and caps Artio's `pruneArchive` at the
   position each recording had `difme.exchange.fix.log-retention-hours` (720) ago; a recording without a sample that
   old is capped at 0, so nothing is pruned uncapped. `FixLogRetentionTest`; `FixGatewayTest` prunes inside the
   retention and reads the log back whole. Shutdown order fixed: the FIX engine and its archive now stop before
   exchange-svc's media driver (`Exchange.beforeStop`); before, the JVM could crash in `FixEngine.close`.

**Not changed:** the auction itself (`BidBook` scoring, 50 ms window, hot backups), the evidence chain, payments.

**No REST in the window (owner 2026-12-05).** `POST /v1/exchange/auctions/{id}/bids` is removed: bids arrive only as
OME's resting bids or FIX quotes, both through `BidAdmission`. NFR-02 now covers admission too: the investor
eligibility table runs compiled to Java (`CompiledTable`, engine fallback, checked against the engine on random inputs),
taking admission + publish from p99 1.9 ms to 27 µs; partners' custom rules run compiled as well (`FeelExpr`, checked
against the engine on random tables). `BidLatencyGateTest` (a mandate with custom rules on every bid) fails the build
above 100 µs p99, best of three rounds.

## ADR-033 — Exchange state: L1 in the engine, L2 read models off the output stream, journal-first durability (owner 2026-12-05)

**Context.** The owner asked for the exchange's caches and backend database to be designed for HFT-grade performance.
Today exchange-svc keeps state in heap maps and `StateStore` writes the latest JSON of each record to YugabyteDB
in the background (write-behind, batched). Reads never touch the database, which is right, but durability is
"whatever was flushed": a crash loses up to one flush interval of awards, mandates and settings. An exchange cannot
lose an acknowledged award, and a database round trip on the matching path would cost 100–1,000× the bid budget
(p99 < 100 µs, ADR-032).

**Decision.** Three tiers, each with one job; the database is never on the matching path.

1. **L1, the engine's own state (system of record while running).** The order book / auction state machine lives in
   the matching process: single writer, pre-sized primitive collections (Agrona `Long2ObjectHashMap`,
   `Int2ObjectHashMap`), no locks, no allocation per message, inputs and outputs as SBE (ADR-018). Nothing else
   writes it; nothing reads it across threads.
2. **Durability = the log, not a table.** Every input reaches the engine as an SBE message on Aeron; **Aeron Cluster**
   (ADR-032 step 3) replicates that log to a Raft quorum of three before the engine acts, and **Aeron Archive** keeps
   it on disk (sequential appends, page cache, fsync policy per deployment). An acknowledged bid or award is therefore
   on a majority of nodes before anyone sees it. The engine is deterministic (time comes from the log, not the clock),
   so state = snapshot + replay. Snapshots every N messages / T seconds (SBE, written by the service at a log
   position), so recovery replays seconds, not days. Leader failover keeps the book (Cluster test, ADR-032).
3. **L2, read models.** Each read-side instance (exchange-svc's REST / ops stream, the FIX drop-copy, the
   back-office) subscribes to the engine's **output** stream (Aeron, or Archive replay from a position to catch up)
   and builds its own in-memory view: auctions, mandates, partner state, settings, counters. Reads are a local map
   lookup (no network cache hop, no Redis/Valkey: a remote cache would add 100–500 µs and a second source of truth).
   Each view stores the last log position it applied, so a restart resumes from that position, exactly once.
   The back-office gets these views pushed (`OpsStream`, one WebSocket, 50 ms conflation, ADR-020); slow consumers
   only lag their own view and never back-pressure the engine (bounded queue, dropped + counted).
4. **Backend database (YugabyteDB, unchanged choice) = the queryable archive, not the source of truth.** A projector
   reads the Archive and writes rows (orders, awards, fills, mandates, settings changes, evidence references) in
   batches, idempotent on the log position (`INSERT … ON CONFLICT (position) DO NOTHING`), hash-partitioned by
   auction id, with range-partitioned day tables for reports. It serves reports, regulators, analytics (Iceberg via
   the existing CDC) and the signed evidence chain. If the database is slow or down, trading continues and the
   projector catches up from the Archive. `StateStore` (latest-JSON write-behind) stays only for settings and mandates
   until the projector replaces it (done 2026-12-06: journal-first, below).

**Consequences.** The matching path has no database, network cache or lock; durability costs one Raft round trip
inside the cluster (tens of µs on a local network), paid by the sequencer, not by the bid admission check. Three
engine nodes are needed in production (one in dev). Build order: Aeron Cluster service + snapshot/replay test
(ADR-032 step 3), then L2 views fed from the cluster's egress, then the Archive → YugabyteDB projector, then retire
`StateStore`'s write-behind for exchange records.

**L2 resume built (2026-12-05).** Every close the clustered engine sends carries a sequence number (SBE schema
version 3, `AuctionClosed.seq`), and the engine keeps the last 1,024 closes in a preallocated ring that is also written
into its snapshot (so a restarted member or a new leader has them, and the sequence continues). A read view remembers
the highest sequence it saw; on a gap, or when a new leader takes over, `ClusterEgress` sends `CatchUp{afterSeq}` and
the engine resends the retained closes after it to that session only (no state change, so members stay identical).
exchange-svc applies a close only for an auction it still has open, so a resent close, or one for another replica's
auction, changes nothing; it exports `difme_exchange_engine_close_seq`, `…_close_gaps` and `…_catchups`. Tests:
`ClusteredMatchingTest.catchUpResendsRetainedClosesAcrossASnapshot`, `egressCountsGapsInTheCloseSequence`. Mandates,
settings and partners' own agents travel through the same log (`onState`). After an outage longer than the 1,024 closes, an
auction whose close is gone ends without an award and the buyer may ask again (`LostOpens`).

**Archive → YugabyteDB projector built (2026-12-05).** A sidecar in each engine pod (`ProjectorMain`, same image)
talks to its member's media driver and archive over IPC. `LogProjector` replays the member's log recording (following
it live) and writes every input the engine applied (open, bid, retune) and every close timer to `exchange_log`, keyed
by log position; a restart resumes from the highest stored position. The closes come from the cluster's egress
(`ClusterEgress`, `CatchUp` from the highest stored sequence) into `exchange_close` and `exchange_close_rank`, keyed by
close sequence. All writes are batched and `ON CONFLICT DO NOTHING` (`JdbcProjection`), so a replay after a crash, or
every member's projector writing the same rows, changes nothing. A refused batch sends the feed back to what the
tables hold. The matching path never touches it: a slow database only lags the projector; the member's log purge keeps
two snapshots' worth (about 20 minutes at the default interval), and a projector further behind than that counts a gap.
Test: `ClusteredMatchingTest.projectsTheLogAndTheClosesIntoTheDatabase` (a real cluster and archive, H2 in PostgreSQL
mode; a second projector on the same tables writes only the new rows).
Fixed 2026-12-24: the members answered the projector on `localhost`, which reaches it only when its own member leads and is
asked first, so in some runs no projector was connected and no close was stored. It now gives its pod's address, refuses
`localhost` with several members, and the cluster check asks for a connected projector on every member.

**Awards and fills journaled (2026-12-05).** What exchange-svc decides after a close depends on the rails (escrow,
card checkout), so it is not an engine input: exchange-svc writes each award (or no-match), execution (the fill),
fulfilment and return to its own Aeron Archive recording first (`TradeJournal`, on the FIX log volume, one recording
extended across restarts; each record once per version), and `TradeProjector` replays it into `exchange_trade`, keyed
by (recording, position), batched and `ON CONFLICT DO NOTHING` (`JdbcTradeProjection`); a finished recording is
replayed to its end, then the next. Test: `TradeJournalTest` (two records, a restart that extends the recording, a
fresh projector writing only the new one); exchange-svc's suite runs with the journal on. Retention (built the same day):
every 10 minutes exchange-svc purges the journal's 16 MiB segment files below what the table has committed, keeping a
256 MiB tail (`difme.exchange.journal.keep-mb`), and deletes older recordings once projected to their end; nothing not
yet in the database is purged (`TradeJournalTest.purgesOnlyWhatTheDatabaseHolds`). Report tables built the same day:
on PostgreSQL/YugabyteDB the projections also write `exchange_report_trade` (every journal record) and
`exchange_report_close` (every close with its best bid), each range-partitioned by IST day (`ReportDays`: a day's
partition is made on first use, on its own autocommit connection; `dropBefore` drops whole days, wired in exchange-svc
as `difme.exchange.report.keep-days`, 0 = keep every day). On H2 they are skipped. Test: `ReportDaysTest` against a real
PostgreSQL 16 (`DIFME_TEST_PG_URL`; skipped without it): rows land in their day's partition once, a replay adds
nothing, an old day drops while the keyed tables keep every row. StateStore write-behind retired 2026-12-06 (below).

**Mandates and settings through the log (L2, built 2026-12-06).** A partner's mandate and a pack's settings are now
engine inputs: exchange-svc sends each change as a `StateRecord` (SBE schema version 4, template 11: kind, key and a
JSON body as var-data, at most 64 KiB) through the cluster's ingress. The engine keeps the newest record per
(kind, key) in its state, writes them into its snapshot, echoes each record to every client session and resends all of
them on `CatchUp`. Every exchange-svc replica applies what comes back (`Exchange.onState`), so a mandate created or
drawn down on one replica is seen by the others in log order; a replica skips the echo of its own records (each
process tags its records with an origin id). On start, after loading its packs, exchange-svc asks for a catch-up, so a
new replica gets every mandate and setting from the engine, not from a database. Metrics:
`difme_exchange_state_published`, `…_applied`, `…_refused`. Tests:
`ClusteredMatchingTest.stateRecordsAreKeptNewestPerKeyAndResentOnCatchUp` (across a snapshot and restart),
`ClusterTransportTest.mandatesTravelThroughTheLogBetweenReplicas` (two exchange-svc on one cluster).

**StateStore journal-first (2026-12-06), write-behind retired.** With the trade journal on (every cluster profile),
`StateStore.put` appends a `s.<kind>` record (`{"key","v"}`) to the same Aeron Archive recording as awards and fills,
synchronously, once per changed version, and does not write the database. `TradeProjector` puts it into
`exchange_trade` like any journal record (the report table skips `s.*`). On start, exchange-svc waits until the
projector holds the whole journal (`TradeProjector.awaitCaughtUp`, `difme.exchange.state.catch-up-ms`, 2 minutes),
then loads the newest version of each key from `exchange_trade`; a record appended just before a crash is in the
recording and so is loaded too. Rows in the old `exchange.state` table are moved into the journal once
(`migrateLegacy`, only when no state records exist yet). Without the journal (tests, the in-process dev profile) the
old write-behind store is kept. Test: `StateStoreJournalTest` (records put and changed, a stop before any projector,
a restart that projects and loads the newest per key, an unchanged record not journaled twice).

**Cluster-verify 2026-12-05 (run on 268e6cae)**: exchange-svc crash-looped with SIGBUS in the media driver: its
cluster ingress and egress used Aeron's default 16 MiB network terms (96 MiB of log buffers in a 64 MiB /dev/shm),
and each restart's embedded driver took a new directory while the old one stayed. Fixed: 1 MiB terms on the cluster
channels (exchange-svc and the projector), and a fixed driver directory wiped on start (`DIFME_EXCHANGE_AERON_DIR`).

## ADR-034 — Verifiable credentials and delegated intent mandates (owner 2026-12-06)
**Context.** The owner's master brief (2026-12-06, "Symmetric Agentic Delegation Platform") asks DIFME to act for a
principal only under a mandate the principal signed on a trusted, non-LLM surface, and to hand results back as
credentials the principal holds. DIFME already has card-agent mandates (ADR-030: SD-JWT, passkey approval, RBI
e-mandate rules in agent-psp) and device attestation (EAT, `services/attestation`). It has no general mandate model, no
identity credentials, no status lists and no statutory e-signature. The brief's ADR numbers 024–027 were already taken,
so its four decisions are ADR-034 to ADR-037.

**Standards (pinned; each is read in full before its code is written).**
| Area | Standard | Version used |
|---|---|---|
| Selective disclosure | SD-JWT and SD-JWT+KB, [RFC 9901](https://www.rfc-editor.org/info/rfc9901) | Proposed Standard, Nov 2025 |
| Delegation to an agent | Delegate SD-JWT (dSD-JWT), [draft-ietf-oauth-delegate-sd-jwt](https://datatracker.ietf.org/doc/draft-ietf-oauth-delegate-sd-jwt/) (replaces draft-gco-oauth-delegate-sd-jwt) | -00, tracked; the draft may change, so the chain code sits behind one interface |
| Proximity / offline | ISO/IEC 18013-5 `mso_mdoc` (COSE_Sign1 MSO, value digests) | public parts and UIDAI's profile |
| Issuance / presentation | OpenID4VCI 1.0, OpenID4VP 1.0, HAIP 1.0 (`transaction_data`, `transaction_data_hashes`) | final specifications |
| Status | Token Status List (IETF OAuth) | current draft, behind the same status interface as UIDAI's status endpoint |
| Aadhaar VC | UIDAI [Aadhaar SD-JWT spec](https://docs.uidai.gov.in/readme/verifiable-credential-specifications/aadhaar-sd-jwt-specifications), [Aadhaar mDoc spec](https://docs.uidai.gov.in/readme/verifiable-credential-specifications/iso-18013-5-aadhaar-mdoc-specs), [OVSE Playbook](https://www.uidai.gov.in/images/OVSE_Playbook.pdf); Aadhaar (Authentication and Offline Verification) Amendment Regulations, 2025 | as published by UIDAI |
| Canonical form | JCS, RFC 8785 | — |
| Statutory e-signature | CCA eSign API 3.3 (public-key auth), eSign Remote API 1.1 | mock ESP only (no ESP licence) |

**Decision.**
1. **`services/core/vc-mandate-svc`** (Quarkus): SD-JWT issue/verify/KB, dSD-JWT chains, mdoc MSO verification, a
   status list, the mandate model below, an OVSE verifier for Aadhaar VCs, a CCA eSign port, and a thin OpenID4VCI
   issuer behind `IssuerPort`.
2. **Three-principal binding.** Every mandate names the authorising human (holder key `cnf.jwk` of a foundational VC),
   the agent workload (its SPIFFE ID from the mesh plus an ephemeral agent key) and the operating platform (`did:web`).
   A presentation missing any of the three is refused.
3. **Open → Closed.** `difme.mandate.open.v1` is signed by the human on the edge trusted surface (ADR-034 §5). It pins
   the delegated agent key (`cnf`), `action_schema`, deterministic `policy_constraints`, `disclosure_hashes` (KFS, SID,
   riskometer, T&Cs), `step_up_triggers`, `exp` and a `status_list_index`. `difme.mandate.closed.v1` is assembled and
   signed by the agent: the exact product, counterparty, fee and document hashes, with a reference to the open mandate
   and a nonce. A closed mandate outside the open one's constraints is refused before anything executes.
4. **CCA eSign is human-only.** The open mandate is canonicalised (JCS) and its SHA-256 becomes the eSign `InputHash`.
   The eSign port starts only on a trusted-surface event signed by the device key and appraised by the attestation
   service; an agent key can never start it (enforced in code, and as `NoAutonomousESign` in
   `specs/tla/DelegatedMandateLifecycle.tla`). The returned PKCS#7 goes into the mandate's `evidence`.
5. **Edge trusted surface.** The Rust core of `edge/` renders the requested disclosures (per-claim toggles, the
   verifier's identity), the mandate's bounds and pinned document hashes, and signs the KB-JWT /
   `transaction_data_hashes` with its key (simulated TEE until hardware, as today). A kill-switch flips the mandate's
   status-list entry; every rail checks status before acting.
6. **Issuer.** A thin OpenID4VCI issuer in vc-mandate-svc mints relationship credentials (`BankAccountVC`,
   `MutualFundFolioVC`, `SIPMandateVC`, `ExecutedAgreementVC`, `DeliverableVC`, `WorkAttestationVC`): Ricardian pattern,
   `_sd` clauses, `relatedResource` = SHA-256 of the archived signed PDF, `evidence`, live `credentialStatus`.
   **Sunbird RC** (MIT) is an adapter behind `IssuerPort`, run only in a separate profile: its full stack does not fit
   beside the other profiles on a 16 GB runner (owner 2026-12-06). DigiLocker push/pull is a port with a mock.
7. **UIDAI sandbox.** A deterministic mock issuer for CI and the cluster, following UIDAI's published SD-JWT and mDoc
   schemas, status endpoint and error codes. Anything UIDAI does not publish is marked `simulated` in the sandbox and
   never presented as UIDAI's behaviour. Its signing keys live in the security module (ADR-026), not in env or on disk.
8. **Aadhaar-number invariant.** No DIFME service, topic, table, log or agent prompt holds a 12-digit Aadhaar number.
   Only selectively disclosed claims (`MaskedUID`, `AgeAbove18`, …) and salted digests. Enforced by a Semgrep rule over
   code and by a test that greps logs and Kafka payloads of the cluster check for the pattern.
9. **Consent.** OVSE consent receipts (DPDP-aligned), onward-sharing guards, and on revocation a deletion with a signed
   deletion receipt.

**Dependencies (all OSI).** JOSE on the JDK alone (no JOSE library: ES256 and PS256 only, every other `alg` refused),
with SD-JWT/KB, the status list and the delegation chain written in DIFME; networknt json-schema-validator 2.0
(Apache-2.0) for the api/jsonschema contracts at runtime; Jackson CBOR (Apache-2.0) for mdoc; JCS written in DIFME
(RFC 8785); Sunbird RC (MIT, adapter only). No vendor libraries or vendor names.

**As built (Phase 1.4, services/core/vc-mandate-svc).**
- The platform signs with PS256 inside the security module (`/v1/sign/ps256`, key `vc-issuer`, generated there and
  never released); the service reads only the certificate. Holders, agents and sub-agents sign ES256 on their own
  devices. The security module gained an EC P-256 signing key type in Phase 1.5 (`EC`, `/v1/sign/es256`); the
  platform key stays PS256.
- SD-JWT discloses top-level claims only; array-element and nested disclosures are refused.
- Token Status List with 2 bits per entry (VALID, INVALID, SUSPENDED). Rails never read the token; they ask
  `/v1/mandates/{id}/closed`, which reads the live row. The wallet chooses a random index on the list (unlinkable).
  The registration claims that index, unique per list.
- Delegation: no IETF delegation format is final, so each link is a JWS of `typ delegation+jwt`. A link is signed by
  the key it delegates from and names the next key in `cnf.jwk`. A link can lower the per-order limit, never raise it.
  Depth is at most `max_delegation_depth`.
- A trusted-surface event is a single-use JWS of `typ surface-event+jwt`, signed by the holder key. It names the
  action, the mandate, the digest of what the human saw, and the device EAT by its digest. The attestation verifier
  must appraise that EAT as affirming. This is the only way to register, revoke or start an eSign.
- Nonce, cap, monthly cap and live status are decided in one transaction (conditional updates), so a closed mandate
  is never accepted twice, past the cap, or after a revoke.
- Status changes go to `mandates.status.v1` through the service's outbox table. Until 2026-12-24 nothing sent that table
  on and the topic did not exist. The service now sends it itself (`StatusRelay`, at least once, in order), and the Flink
  archive keeps it, with the KYC steps, in `events.audit_events`. `ci/topics-check.py` fails on a topic that nobody
  creates, writes or reads.

**UIDAI as published (read 2026-12-06; neither page carries a version or a date).**
- *Aadhaar SD-JWT page:*
  - Header: `alg ES256`, `typ vc+sd-jwt`, and a `kid` for a key "in the JWKS endpoint". No JWKS URL is given.
  - Payload: `iss https://uidai.gov.in`, `id` (UUID v4), `iat`, `exp`, `status` (a URL), `_sd_alg "SHA-256"`, `_sd`.
  - `cnf.jwk`: EC P-256 only.
  - All claims selectively disclosable: `MaskedUID`, `ResidentName`, `Dob`, `Gender`, `ResidentImage`, `AgeAbove18/50/60/75`,
    address parts and their `Local*` forms, `Pincode`, `Address`, and the others listed in `uidai/AadhaarVc.java`.
  - Status: `https://pehchaan.uidai.gov.in/credentials/status/<id>`, values `active`, `suspended`, `revoked`; the
    answer is "digitally signed".
- *Aadhaar mDoc page:* namespace and docType both `in.gov.uidai.aadhaar.1`; per-item salts; MSO with SHA-256 digests,
  device key and validity info; COSE_Sign1; default validity one year.
- *OVSE Playbook:*
  - Informed consent before any data is shared or verified; selective disclosure of only what the purpose needs.
  - Offline verification neither transmits nor stores the Aadhaar number.
  - OVSEs using Aadhaar VCs register with UIDAI under the 2025 amendment regulations.
- *Not published:*
  - A `vct`, the JWKS location, key-binding (KB-JWT) rules, claim value formats, the signed status answer's format.
  - A status mechanism for mdoc, an IACA, and any error codes.
- *Two places where DIFME follows the base standard rather than the page's wording:*
  - SD-JWT digests follow RFC 9901, over the encoded disclosure. The page writes `SHA-256(salt‖name‖value)`.
  - mdoc digests follow ISO 18013-5, over the Tag 24 IssuerSignedItemBytes. The page writes `hash(random‖CBOR(value))`.

**As built (Phase 1.5).**
- *UIDAI sandbox* (`uidai/`, `difme.uidai.sandbox.enabled`):
  - Issues both formats to three made-up residents. No resident has an Aadhaar number; `MaskedUID` keeps four digits.
  - Uses its own issuer URL and refuses UIDAI's.
  - Keys and status: an ES256 key generated in the security module (`uidai-sandbox`, type `EC`), a JWKS, the per-credential
    status URL shape, and `revoked` as final.
  - Simulated:
    - issuance on request (UIDAI issues through its Aadhaar App);
    - the status answer, an ES256 JWS of `typ uidai-status+jwt`;
    - one-year validity for both formats;
    - every error. Problems say "(simulated)".
- *OVSE* (`ovse/`, `POST /v1/ovse/presentations`, `DELETE /v1/ovse/consents/{id}`):
  - Checks:
    - the issuer's signature against the trust list (the in-process sandbox and issuers given as `iss=jwksUrl`);
    - holder binding to this verifier and nonce (SD-JWT KB-JWT; for mdoc the device signature over the OpenID4VP 1.0
      `OpenID4VPHandover` SessionTranscript);
    - single-use nonces;
    - live status on every SD-JWT presentation. mdoc gets only its validity window, as UIDAI publishes no status for it.
  - Purposes `age_check`, `account_opening` and `mf_kyc` each list required and optional claims. Disclosing more than
    the purpose uses is refused, not trimmed.
  - Kept claims are sealed by the security module (`ovse-claims`, AES-GCM, the consent id as AAD).
  - The subject is an HMAC in the security module (`ovse-subject`) over the holder key's thumbprint, so it is stable at
    this OVSE only.
  - Receipts are PS256 JWS (`consent-receipt+jwt`, `deletion-receipt+jwt`). They name claims, never values.
  - The idempotency store keeps a verification's answer without its claims.
- *Aadhaar guard:*
  - `AadhaarGuard` (`trust-kit`) refuses any value shaped like an Aadhaar number.
  - `policies/semgrep/aadhaar.yaml` blocks separated 12-digit literals, 12 digits next to "aadhaar", and log calls that
    pass a value named like an Aadhaar number.
  - A unit test scans every table the flows write, and the captured logs.
- *Dependency:* Jackson CBOR (Apache-2.0) decodes. The CBOR encoder, which needs tags and integer keys, is written in DIFME.

**As built (Phase 1.6).** The CCA eSign bridge (`esign/`), DIFME as the ASP. Read against the public *eSign API
Specifications 3.3* (CCA, 09.12.2020) and *eSign Remote API Specifications 1.1* (09.09.2026); both use the same
`Esign` / `EsignResp` / `EsignStatus` structures.
- *Request and response as published:*
  - `<Esign ver="3.3" ts txn maxWaitPeriod aspId responseUrl signingAlgorithm="ECDSA">`, one
    `<Docs><InputHash id="1" hashAlgorithm="SHA256" docInfo docUrl responseSigType="pkcs7">`. The InputHash is the hex
    SHA-256 of the open mandate's JCS form; `docUrl` is `GET /v1/mandates/{id}/document`, which serves exactly those bytes.
  - `ts` in IST, accepted within 30 minutes. `signerid` is not sent (it is optional and the mock ESP has no accounts).
  - `<EsignResp ver status ts txn resCode error>` with status 2 (pending, the acknowledgement), 1 or 0;
    `UserX509Certificate`; `Signatures/DocSignature id sigHashAlgorithm="SHA256" error`. `EsignStatus` asks again.
  - Error codes 101–114, 199, 201–206, 299, 301–303 and 399 as published; `error_code` in the API carries them.
  - Both directions carry an enveloped W3C XML Signature (ECDSA P-256, SHA-256, inclusive C14N). DIFME writes the XML
    directly in canonical form, so the security module signs it; the JDK's XMLDSig verifies it, using the counterparty's
    pinned key and never the KeyInfo.
- *NoAutonomousESign, in code:*
  - A call whose mesh identity (`X-Forwarded-Client-Cert` URI) is an agent workload (`difme.esign.agent-workloads`) or
    the mandate's own agent principal is refused with 403.
  - Otherwise a fresh trusted-surface event is required: action `esign`, this mandate, this digest, signed by the holder
    key, with an affirming device EAT.
  - Its jti is spent in the transaction that records the eSign transaction, so one event starts one eSign at most, even
    when the ESP then refuses.
- *Signed only when it verifies:* the ESP's XML signature; a PKCS#7 (detached CMS SignedData, RFC 5652) whose
  messageDigest is exactly the InputHash, whose signer is the `UserX509Certificate`, and whose certificate the ESP
  issues. Then the mandate becomes `signed` and records `esign_txn`. The PKCS#7 is kept with the transaction (`vc_esign`).
- *Mock ESP (`esp: "mock"`):* checks the request as the specification lays out and answers with its error codes.
  - Simulated: the signer's authentication at the ESP completes at once (DIFME's gate is the trusted-surface event
    before submission).
  - Simulated: the "user certificate" is the mock ESP's own self-signed certificate from the security module, not a
    per-signer certificate from a licensed CA.
  - Real: the CMS signature. `openssl cms -verify` accepts it over the JCS document and rejects a changed one.
- *Keys:* `esign-asp` and `esign-mock-esp`, ECDSA P-256 (type `EC`), generated in the security module.

**As built (Phase 1.7).** A thin OpenID4VCI issuer (`issuer/`), read against *OpenID for Verifiable Credential
Issuance 1.0* (Final, 16 September 2025).
- *Flow:* pre-authorized code only, with DIFME as its own authorization server:
  - `/.well-known/openid-credential-issuer`, and RFC 8414 metadata at `/.well-known/oauth-authorization-server` with
    anonymous access.
  - A DIFME flow makes the offer (`POST /v1/issuer/offers`) and hands the human the `openid-credential-offer://` link
    and, by default, a 6-digit `tx_code`.
  - The offer by reference is answered only while unredeemed, with a code minted for that fetch. The code is single
    use. Three wrong `tx_code`s withdraw the offer.
  - `POST /oid4vci/token`, `POST /oid4vci/nonce` (`no-store`), `POST /oid4vci/credential`, `/deferred` and
    `/notification`, each with the published error codes. The spec has no `issuance_pending`: a pending deferred
    request answers 202 again with the same `transaction_id`.
- *Key proof (Appendix F.1):* exactly one `jwt` proof (no batch), with `typ openid4vci-proof+jwt`, ES256 and the key
  in `jwk` (`kid` and `x5c` refused). `aud` must be the issuer, `iss` must be absent (anonymous access), `iat` fresh,
  and the `c_nonce` is spent once.
- *Credentials:* `BankAccountVC`, `MutualFundFolioVC`, `SIPMandateVC`, `ExecutedAgreementVC`, `DeliverableVC` and
  `WorkAttestationVC`.
  - Each is `dc+sd-jwt` with `vct` `<issuer>/vct/<type>`, checked claims and every subject claim a disclosure.
  - `cnf` is the proof key. `status` is a random index in status list 2, served at `/status/2` and settable via
    `POST /v1/issuer/credentials/{id}/status` (`revoked` is final). Signed PS256 by `vc-issuer` in the security module.
  - `ExecutedAgreementVC.relatedResource` uses the W3C VC Data Model 2.0 `{id, digestSRI}` shape. Its `clauses`
    are disclosed as one claim; per-clause nesting waits for nested disclosures.
- *Data handling:* claims are held only until issuance, then cleared. A value shaped like an Aadhaar number is refused
  at the offer. Deferred offers become issuable through `POST /v1/issuer/offers/{id}/ready` (the KYC paths of ADR-035).
- *`IssuerPort`:* `BuiltinIssuer` signs.
  - `SunbirdRcAdapter` (MIT, `difme.issuer.sunbird-rc.enabled`) wraps it and records each credential (id, type, status
    index, digest; no claims) through the registry API Sunbird RC documents (`POST /api/v1/{Entity}/invite`,
    `result.{Entity}.osid`).
  - Issuance is not routed through Sunbird RC's credentials service: its published pages describe W3C VCs and say
    nothing of SD-JWT VC, and its request schema was not confirmed.
- *DigiLocker:* `DigiLockerPort` with a mock only (DIFME is not a registered issuer). It pushes a pointer (type, URI,
  digest) and returns a `simulated-dl-` reference.

**As built (Phase 1.8).** The `vc` profile (`deploy/platform/vc/vc/`, Argo app `vc`, wave 1):
- *Namespace `vc`:* `vc-mandate-svc` and its own security module `hsm-vc`.
  - The security module makes `vc-issuer=RSA`, `uidai-sandbox=EC`, `esign-asp=EC`, `esign-mock-esp=EC`,
    `ovse-subject=AES/M7` and `ovse-claims=AES/D0` at first start, through the create-only OpenBao role
    `hsm-vc-bootstrap`, unwrapped under the Trustee measurement for svn 11.
  - No key material is in a ConfigMap, Secret, environment variable or the image.
- *Waypoint (Istio ambient) and Cilium fence:*
  - Anyone may GET `/status/*`, `/.well-known/*` and the sandbox JWKS/status.
  - From the edge gateway (`ingress-system`): `/oid4vci/*`, the sandbox's credential calls, and open, revoke and eSign
    of mandates.
  - From `core-platform` and `rails`: closed-mandate checks, `/v1/issuer/*`, OVSE presentations and consent deletion.
  - `/v1/esign/response` is closed, because the only ESP is the in-process mock. A licensed ESP would get its own
    allow rule.
  - The security module answers only `vc-mandate-svc`.
- *Database:* `vc` in YugabyteDB (role and database from `db-init`). Running against PostgreSQL showed that the
  service's base tables were created on a non-autocommit connection and never committed. H2 in the unit tests commits
  DDL by itself, which is why the tests missed it. Fixed in `Db`.
- *Issuer key:* `GET /.well-known/jwt-vc-issuer` (SD-JWT VC issuer metadata) publishes the PS256 key, so status
  lists and credentials can be checked without calling the security module.
- *Checks:*
  - `ci/vc-check.py` covers issuer metadata and both signed status lists, then the OpenID4VCI flow:
    offer → token (single-use code) → `c_nonce` → proof → credential (verified, key-bound, one disclosure per claim)
    → notification → revoke → status bit set.
  - It then covers UIDAI sandbox → OVSE `age_check`: only `AgeAbove18` disclosed, single-use nonce, over-disclosure
    refused, refusal after revocation, and a signed consent deletion receipt.
  - It also checks NoAutonomousESign for an agent workload, and that no Aadhaar-shaped value appears in the service
    log.
  - It runs in CI (`core-services`, against PostgreSQL and the security module in dev mode, followed by Schemathesis
    on `vc-mandate.openapi.yaml`) and on the cluster from `ci/verify-profile.sh` (gating for the `vc` profile).

**As built (2026-12-11).**
- *Consent purge.* `ConsentPurge` runs every `difme.ovse.purge-interval-seconds` (default 900; 0 turns it off). It
  deletes consents past `retain_until`, at most 500 per run and one transaction per consent, through the same path as a
  withdrawal. Each deletion leaves a signed receipt with a `reason` claim (`withdrawn` or `retention_expired`) in
  `vc_ovse_deletion`, served at `GET /v1/ovse/consents/{id}/deletion`.
- *Verifier challenge.* A device EAT is only fresh if its nonce was issued by the attestation verifier to that device
  (single use, 60 s). The edge used to put a local random nonce in it, which can never pass. `POST
  /v1/surface/challenges {device_id}` now relays the verifier's `Challenge` (503 if the verifier is down). The bank
  app takes one before each human action, and the edge core puts it in the EAT and the surface event.
- *Device registration for CI.* The verifier reads device keys from a comma-separated list of files
  (`VERIFIER_DEVICE_KEYS_FILE`; a missing file is skipped) and reads them again every 10 s, so a device added or
  removed takes effect without a restart. A restart would drop the issued nonces. The deployment mounts the optional
  ConfigMap `attestation-devices-ci`, which Argo CD does not manage. `ci/vc-check.py --register-device` creates it
  with a throwaway P-256 key held only in the check's memory, and deletes it in a `finally` block. It then builds real
  COSE_Sign1 EATs over verifier challenges, with the pinned rule hash that the verifier's `VERIFIER_APPROVED_WASM`
  now approves. The steps are:
  1. Open a mandate (201). The first open is retried for up to 150 s while the ConfigMap reaches the pod.
  2. Replay the same event; it is refused.
  3. Run 200 closed-mandate checks.
  4. Start an eSign as the human (202, then signed).
  5. Revoke the mandate, after which a closed mandate is refused.
- *Closed-mandate latency.* The 400 ms p99 budget is measured by `ci/vc-check.py`, which times 200 sequential checks
  through the port-forward and reports p50 and p99. This is a functional latency check, not a k6 load test.

**Open.**
- ~~A k6 load profile (concurrent closed-mandate checks) if the 400 ms budget needs to be shown under load~~ built
  2026-12-11: `tests/perf/closed-mandates.js` (k6 1.8.2, open model: 5 s warm-up, then `RATE` checks/s for
  `SECONDS`; thresholds p99 < 400 ms and every check allowed). `ci/vc-check.py --k6 RATE:SECONDS` runs it after the
  sequential checks and before the revoke. The cluster profile uses 20/s for 45 s (`VC_K6`). The closed mandates
  are signed in vc-check's memory with the agent key, and k6 gets only single-use tokens (one mandate id, nonce and
  Idempotency-Key each), so no key reaches k6 or the disk. It runs through the port-forward, so the p99 is an
  upper bound for a caller inside the mesh. k6 runs locally if installed, else as the `grafana/k6` image on the
  runner. Checked locally against a stand-in server: 175 requests, every token used once, none dropped.
  Amended 2026-12-26 after run 36 (895 of 896 allowed, p50 29 ms, p99 1,164 ms): the one refusal was the script using a
  token twice, and all the load was on one person's mandate, whose purchases wait for each other to keep its cap. The
  load is now spread over 8 mandates; plain reads run beside it to tell a stalled machine from a slow check. Many
  purchases of one mandate at once stay covered by `MandatesAtOnceTest` on YugabyteDB (caps exact).

## ADR-035 — Regulated step-ups: RBI KYC paths and SEBI execution-only investing (owner 2026-12-06)
**Decision.**
1. **Account opening (`DifmeOpenAccount`, retrofit).** An agent prepares under an `AccountOpenMandate`: product match
   against `min_interest_bps`, `max_amb_minor`, `upi_required`; Aadhaar VC claims plus a PAN/CKYCR check (mock CKYCR
   adapter); name match; the Form.io application; a closed mandate. Rules over `policy_constraints` and a Tazama score
   gate it. Then one of three paths, as Temporal signals (texts pinned from the RBI KYC Directions, 2025, when built):
   - `FULL_KYC_VCIP`: waits for a CCA eSign of KFS/FATCA/T&Cs and a live V-CIP officer's signal; the account is
     activated in Fineract only after both verify.
   - `CAPPED_OTP_EKYC`: activates at once with ledger caps (balance and annual credits per the Direction) and a 365-day
     timer to upgrade by V-CIP; on breach or expiry the account is frozen.
   - `NON_F2F_EDD`: only if V-CIP was offered first; the account is tagged high risk, the first credit must come from
     the customer's own KYC'd account, and EDD clears only after address confirmation.
   The created account is minted back to the wallet as a `BankAccountVC` (ADR-034).
2. **Mutual funds (`verticals/mf-invest`).** Zero-video, execution-only: simulators for RTA, KRA (`KYC Validated`) and
   an MF order-routing platform (scheme ISIN, Direct/Regular, riskometer, TER, NAV cut-off, SID hash). A mandate must carry
   user-authored bounds (`allowed_categories`, `max_sebi_riskometer`, `max_expense_ratio_bps`, `max_order_minor`,
   `monthly_cap_minor`, `locked_nominee_hash`); without them it is refused, so the agent cannot act as an unlicensed
   PMS/RIA. Trigger: a simulated account-aggregator salary/drift event. Settlement: **PH-EE account-to-account
   transfer into a simulated AMC collection account in Fineract; SIPs as a simulated NACH-style debit mandate. No UPI,
   no card** (owner 2026-12-06: mutual-fund purchases are not card payments). Allotment from the RTA mints
   `MutualFundFolioVC` / `SIPMandateVC`.
3. Regulatory texts (RBI KYC Directions 2025, SEBI circulars) are read and cited per rule when each path is built;
   numbers in this ADR that are not yet checked against the text are marked so in code.

**As built (Phase 2, 2026-12-11).**
- *Sources.* RBI KYC Directions, 2025 (RBI/DOR/2025-26/169, 28 November 2025) for the three routes: balance ₹1,00,000
  and credits ₹2,00,000 a financial year on the capped route, 365 days to upgrade. Checked against the text on
  2026-12-24 (below). The 30 days to finish a V-CIP opening are DIFME's own.
  SEBI's execution-only framework (circular SEBI/HO/IMD/IMD-PoD-1/P/CIR/2023/86, 13 June 2023) is cited in
  `verticals/mf-invest/vertical.yaml`.
- *KYC routes as a Temporal workflow* (`saga-orchestrator/.../saga/kyc/`, task queue `kyc-onboarding`, workflow id
  `kyc-<application>`), not a BPMN retrofit. `DifmeOpenAccount`'s account task now refuses a task that names a KYC
  route, so customer accounts open only through `/v1/kyc/applications`.
  - `FULL_KYC_VCIP`: waits for the eSign digest and the V-CIP officer's decision. A refusal or a 30-day lapse rejects
    the application. Only after both does it open the Fineract savings account (`ACTIVE`).
  - `CAPPED_OTP_EKYC`: opens at once with the caps. A credit that would breach a cap is refused and freezes the
    account. The upgrade timer's expiry freezes it too. eSign plus V-CIP lifts the caps (`FULL_KYC_VCIP`, `ACTIVE`).
  - `NON_F2F_EDD`: rejected unless V-CIP was offered. Otherwise it opens frozen and tagged high risk
    (`AWAITING_FIRST_CREDIT`); only a first credit from the customer's own KYC'd account releases it.
  - Credits are de-duplicated by source reference. Freeze and release are Fineract `block`/`unblock`.
  - The CKYCR lookup is a simulated adapter. A reference that looks like an Aadhaar number is refused (ADR-034 §8).
  - Every step goes to `kyc.stepup.v1` with a salted subject digest, never an identifier.
  - The account is offered to the wallet as a `BankAccountVC`. On the capped route its claims add
    `balance_cap_minor` and `kyc_upgrade_due`, from which the bank app's KYC card reads the customer's standing.
  - Staff reach the routes through `back-office-kyc` on `ops.difme.local` (groups `kyc-officers`, `ops`). Seven
    workflow tests cover the routes, the refusals and the financial year.
- *Mutual funds* (`services/scheme-sim/internal/mf`, deployment `mf/mf-sim`; every answer says `simulated`):
  - Simulators: six direct-plan schemes with riskometer, TER and NAV; KRA (about one investor in eight is ON_HOLD);
    RTA folios, one per fund house.
  - Orders by the investor or by an agent. An agent's order needs the bounds the investor set, and the closed mandate
    checked at vc-mandate-svc.
  - Payment: PH-EE account-to-account into the fund house's collection account (on-us, client `difme-mf` with role
    `ph-ee-transfer`).
  - SIPs debited NACH-style on their day each month; three returns pause one.
  - Account-aggregator signals, simulated.
  - The first folio offers a `MutualFundFolioVC`; each SIP offers an `SIPMandateVC`.
  - `verticals/mf-invest` is a `kind: mandate` pack with the bounds as Rego (`opa test` in verify).
  - Through the gateway (route `bank-app` on `bank.difme.local`), the investor and account come from the customer's
    token (`sub` and `difme_account` claims, set as headers by the edge). A body naming another investor is refused.
    Reads show only the investor's own orders and folios, and a SIP needs a folio the investor owns.
  - `ci/mf-check.py` runs it on the cluster (rails profile).
- *Bank app* (ADR-039): sign-in, an Invest screen and the KYC card. Fineract self-service runs through the gateway
  when built for it.

**As built (2026-12-11, later).**
- *Identity headers.* The edge's `ClientTrafficPolicy` removes `X-Difme-Investor` and `X-Difme-Account` with early
  header mutation (Envoy Gateway v1.4.0 `headers.earlyRequestHeaders`), which runs before the JWT filter copies the
  claims in. A client can no longer set them itself. mf-sim also refuses an identity with only one of the two.
- *Reservation release.* `POST /v1/mandates/{id}/release` in vc-mandate-svc gives back what an allowed closed mandate
  reserved, against both the cumulative and the monthly cap. It works once per closed mandate, and the nonce stays
  spent. mf-sim calls it when an agent order's payment fails.
- *Allot on completion.* mf-sim reads the `DifmeOnUsTransfer` outcome from Fluxnova's history, as exchange-svc does,
  and allots units only when the transfer ended at `done`. A request waits up to 20 s; after that the order answers
  202 `pending_settlement` and settles in the background. A failed transfer fails the order, gives back the monthly
  bound and releases the mandate reservation. NACH debits follow the same rule.
- *NAV cut-off, ISIN, SID.*
  - The cut-offs are read from SEBI's FAQs for Mutual Fund Investors (September 2024, Q5):
    - Liquid and overnight funds: cut-off 1.30 pm. The closing NAV of the day before receipt applies; after the
      cut-off, that of the day before the next business day.
    - Other schemes: cut-off 3.00 pm. The same day's closing NAV applies; after the cut-off, the next business day's.
    - The later of receipt and funds availability decides.
  - Simulated: business days are Monday to Friday (no holiday calendar), and the NAV does not change from date to date.
  - Each order records `nav_date`.
  - Schemes carry an ISIN-shaped code (fictitious, with the ISO 6166 check digit).
  - Each scheme carries the SHA-256 of a simulated scheme information document, served at
    `/mf/v1/schemes/{code}/sid`. An agent order must name it, and an outdated one is refused.
- *KYC gates.*
  - Before any route, the name on the application must match the name in the verified Aadhaar VC claims. This is
    DIFME's rule: case, order, honorifics and initials are ignored.
  - The opening is then screened on Tazama, using the loan application's evaluation with a zero-value pain.001 (DIFME's
    mapping). An interdiction refuses the opening. An alert waits up to 30 days for a fraud analyst's decision
    (`POST .../review`).
  - A non-face-to-face EDD account opens for use only after the first credit from the customer's own account and an
    officer's address confirmation (`POST .../address`; the list of methods is DIFME's and not checked against the text).
  - The new steps sit behind Temporal version markers.
- *Fineract self-service does not exist in 1.16.1.* The vendored Fineract (tag 1.16.1) has no `/v1/self` resources;
  only its legacy static API docs mention them. The bank app's gateway mode for accounts, transactions and transfers
  (`edge/app/src/gateway.ts`) therefore has no backend to call, and "create the self-service user" cannot be built as
  planned. The fix is a DIFME customer facade: it maps the token to the customer's own Fineract client and accounts and
  calls Fineract with its own staff credentials. The owner decides that design.

**Customer accounts facade (owner 2026-12-11, built 2026-12-11).** The owner approved the facade in the ADR-035…040 plan.
- It is served by `rails-worker` at `/bank/v1` (`CustomerBank`, `BankResource`; contract `api/openapi/bank.openapi.yaml`):
  `me`, `accounts`, `accounts/{id}/transactions`, `payees` and `transfers`. It lives in the worker, not in a new
  service, because the worker already holds the Fineract client, and the cluster runner has no memory to spare.
- *Identity.* The edge route `bank-app` checks the customer's token and copies its `difme_account` claim into
  `X-Difme-Account`, after removing any copy the client sent. That name is the external id of the customer's savings
  account, and its Fineract client is the customer. Settlement accounts are nobody's login.
- *Scoping.* Another customer's account, transactions or payee answers 404, never 403, so ids cannot be probed.
- *Mesh.* Only the gateway's namespace may call the worker's `/bank/v1` paths. The rule is enforced at the rails
  waypoint, and ztunnel admits the port only from the waypoint and vmagent.
- *Least privilege.* The facade uses its own Keycloak client `customer-bank`, mapped to Fineract user `customer-bank`
  with role "Customer bank": reads of clients, savings and loans, account transfers, and rows of the payee datatable.
  It does not reuse the account-opening worker's identity, which moves no money.
- *Payees.* They are kept in Fineract, in the multi-row client datatable `difme_payee` (label, account, limit). The
  provisioning Job creates the datatable, so the facade needs no schema rights. Rules:
  - a payee is an existing customer account, registered once;
  - at most 20 payees;
  - each payee's limit is capped by the bank (default 1,00,000.00 INR).
  The cap, the count and any cooling period are DIFME's choices, not regulatory figures.
- *Transfers.* A transfer goes from one of the customer's savings accounts to a registered payee, within the payee's
  limit and the available balance. The `Idempotency-Key` is scoped to the customer, and Fineract answers a retry from
  the first booking.
- *Balances.* Balances use the canonical `difme.balance.v1` (`api/jsonschema`): ledger, available-to-spend, held, and
  overdraft headroom, in minor units. Workstream C (ADR-040) uses the same model.
- *Bank app.* The app's gateway mode calls `/bank/v1`; the shell's allow-list replaces the Fineract self-service prefix.
- *Checks.* Unit tests: `CustomerBankTest` (6) and the Vitest gateway tests. On the cluster, `ci/bank-check.py`
  (rails profile, informational until it has passed) covers:
  - two fresh customers, with cross-customer reads giving 404;
  - payee rules, transfer limits and idempotency;
  - the edge refusing a forged identity header without a token.

**Sign-in linked by the KYC workflow (2026-12-11).** An application may name the applicant's bank sign-in
(`loginSubject`, the Keycloak user id).
- *When.* The workflow links it when the account becomes usable (V-CIP done, capped account opened, or EDD released),
  behind version marker `kyc-link-sign-in`.
- *What.* `SignInLink` sets the user's `difme_account` to the account's name (`kyc-<application>`) and adds the user to
  group `customers`. It calls Keycloak's admin API as client `kyc-onboarding`.
- *The attribute.* The realm's user profile declares `difme_account` as admin-only, so a customer cannot change it.
  The bank app's token then carries it, and the edge passes it to the accounts facade and mf-sim.
- *Refusals.* Keycloak's `manage-users` role can change any user, so the code refuses:
  - a user in any group other than `customers` (staff are never linked);
  - a user already linked to another account.

  Linking again to the same account changes nothing.
- *Failure.* A failed link is reported as `sign_in_link:failed` on `kyc.stepup.v1`. The account stays open.
- *Checked on Keycloak 26.8.2* (local import of the realm):
  - link, re-link, both refusals, and an unknown user;
  - the bank-app token carrying `difme_account` and `customers`;
  - the realm import itself.

  That check found two Keycloak behaviours:
  - the admin API admits only tokens with the `kc-admin-api` scope; the realm now declares that scope, because
    otherwise clients cannot reference it at import;
  - client descriptions are limited to 255 characters.

**Open.**
- Keycloak's `manage-users` is wider than linking needs. The narrowing is in code; fine-grained admin permissions are
  not set up.
- The customer's own KYC view is the `BankAccountVC`; `/v1/kyc` is routed for staff only.
- ~~The bank sign-in is a demo password grant.~~ Done 2026-12-11: authorization code + PKCE (ADR-039).
- ~~Not built from §1: `AccountOpenMandate` product matching and the Form.io application~~ (both built 2026-12-11, below).
- ~~The RBI figures in `KycPolicy` are not checked against the text.~~ Done 2026-12-24, next paragraph.

**Read against the RBI text (2026-12-24).** The Directions as updated on 1 October 2026, paragraphs 25, 27 and 44. The
figures were right; five rules around them were not kept, and are now:
- *The end of the year (25(7)).* A capped account without full KYC after a year is closed; it was only frozen. One that
  still holds money is blocked (`CLOSING`) until staff have paid it out, and closed then. Full KYC no longer revives it.
- *Consent and declaration (25(1) and (8)).* OTP e-KYC needs the customer's agreement and their declaration that no other
  account is opened that way (`otpDeclaration`, in the form and in the staff API).
- *Fresh identity data (27(2)(viii) and (ix)).* The officer's approval says on which day the identity data was obtained;
  more than three working days before the call is refused. Only Sundays are left out of the count, which can only make
  the time shorter than the rule allows.
- *Confirming the address (44(3)).* A letter, a visit or a delivery. A document is proof of the address, not its
  confirmation, so the two document methods are gone.
- *Not modelled then, built 2026-12-25 (below):* term loans on such accounts (25(5)). Not modelled: the limits across several accounts of one person, since each
  application opens one account; the flag for OTP accounts in a real CKYCR upload (25(8)); PAN verification at the issuing
  authority and the lock to the mobile number used at opening (44(2) and (4)). A bank going live needs all of them.
  *(All but the term loans are built against simulators since 2026-12-25; see "The outside checks" below.)*

**Officers, the customer's signature, and the limits (built 2026-12-24).** Reading the code against this ADR found four
claims that were not true: the officer had no screen and nothing listed who was waiting; the officer's name was whatever
the request said; staff could record a customer's eSign by typing a digest, and the customer had no way to sign; and
nothing told the workflow about credits, so the OTP e-KYC limits were never applied.
- *Officers.* "Account openings" in the back office (`AccountOpenings.svelte`, groups `kyc-officers` and `ops`) lists what
  waits for a video call, a fraud decision or an address, and records the decision. The service takes the officer from the
  sign-in, refuses a delegated one, and names them in `kyc.stepup.v1` (`officer`). The list looks at the newest 200 open
  applications and says when there are more; those open by their id.
- *The signature.* The bank app shows the documents (key facts, terms, tax declaration: demo wording, `AccountDocuments`),
  computes the digest of the text on the screen itself, and has the phone's trusted surface confirm it. vc-mandate-svc
  checks that confirmation against the text the bank sent and asks the eSign provider (`POST /v1/esign/documents`, no agent
  may call it). Only a finished signature is passed to the workflow; the staff route for it is gone (API 3.0.0).
- *What ties the signature to the person.* The bank sign-in, the attested phone and its human key, and the eSign
  provider's certificate. The wallet's credentials each have their own key, so the identity shown at application is not
  tied to the signing key by cryptography. With the simulated provider, the certificate proves nothing about the person.
- *The limits.* Fineract's deposit events reach the workflow (within about a minute), which then reads the account's own
  books: balance, and credits since 1 April, interest included. The books are also read once a day. A deposit is therefore
  not refused at the counter: the account is blocked after one that takes it over a limit.

**AccountOpenMandate product match (built 2026-12-11).** An agent can only open a product that the customer's signed
bounds allow and that the bank actually offers.
- *Pack `verticals/account-open`* (kind `mandate`):
  - `mandate_bounds`: `min_interest_bps`, `max_amb_minor`, `upi_required`.
  - `catalogue.json`: four DIFME savings products, marked `simulated`. They are the platform's demo products, not any
    bank's published terms.
  - `rules/product.rego` with tests (`opa test` in CI against the same catalogue file).
- *Contract `difme.action.account-open.v1`*: `product_code`, `interest_bps`, `amb_minor`, `upi` and the KYC
  `application_id`. Integer terms only; a float rate is refused (invalid example).
- *vc-mandate-svc*:
  - Registering an open mandate whose `action_schema` is this contract needs all three bounds (422 otherwise).
  - `Mandates.check` adds `ProductMatch` (the catalogue is copied onto the classpath from the pack at build) and
    refuses with these reasons:
    - `product_not_in_catalogue`: an unknown code, or terms that differ from the catalogue, so the agent cannot claim
      a better rate;
    - `product_interest_below_mandate`;
    - `product_amb_above_mandate`;
    - `product_upi_missing`.
  - Everything else in the closed-mandate check (signature, caps, status, nonce) still applies.
- *KYC workflow*:
  - `/v1/kyc/applications` takes `openMandateId` with `closedMandate`, always both or neither.
  - Before the name match and the Tazama screen (both kept), the activity `checkMandate` posts the closed mandate to
    vc-mandate-svc with an Idempotency-Key derived from the application. A refusal ends the application as REJECTED
    with the reasons (`kyc.stepup.v1` step `mandate_check`).
  - A closed mandate naming another application is refused without being sent.
  - The account opens with the chosen product: a Fineract savings product per catalogue code, at the catalogue's
    rate. This is behind `Workflow.getVersion("kyc-account-open-mandate")`.
- *Tests*:
  - `AccountOpenMandateTest` (4);
  - workflow tests: inside, outside, own opening, key;
  - `CheckMandateTest` against an HTTP stub: allowed, reasons, other application, 404, 503 retried;
  - Rego 4/4.
- *Open*:
  - The minimum-balance requirement is checked against the mandate but not set on the Fineract product (the
    average-monthly-balance charge is not modelled).
  - The bank app has no screen for an agent's opening yet; only the customer's own application below has one.

**The customer's own application, Form.io (built 2026-12-11).**
- *Form.* `verticals/account-open/forms/application.form.json` is a static file in Form.io's JSON form-definition
  format; there is no Form.io server. It holds:
  - the name on the account;
  - a product from the catalogue (`verticals/check.py` keeps the select equal to the catalogue);
  - the KYC route the customer may choose themselves: `CAPPED_OTP_EKYC` or `FULL_KYC_VCIP`. `NON_F2F_EDD` stays
    staff-started;
  - a FATCA/CRS self-declaration and three acceptances.

  It never asks for an Aadhaar number.
- *Renderer (deviation from the plan, 2026-12-11).* Form.io's renderer `@formio/js` is MIT, but some of its
  dependencies are not under OSI licences: `dom-set` and `spark-md5` (WTFPL) and `browser-cookies` ("Public Domain").
  `@formio/core` also pulls in `browser-cookies`. The app's CSP also forbids `eval`. So the bank app renders the
  definitions itself (`edge/app/src/forms`):
  - only the components the packs use (content, textfield, select, radio, checkbox, button);
  - validation follows Form.io's rules (required, maxLength, pattern);
  - a definition with any other component is not shown;
  - content HTML is shown as text.
- *Identity from the wallet, not the form.* The flow runs in two steps through saga-orchestrator's
  `CustomerKycResource`:
  - The bank app asks for an OpenID4VP request with purpose `account_opening`. Its redirect is
    `https://bank.difme.local/kyc/presented`, so the response code reaches only the customer's own app.
  - The wallet answers the request, and the app submits the form with the request id and the response code.
  - The saga collects the verified claims once. The verified name is the `ResidentName` claim and the customer
    reference is the verifier's salted subject digest. The applicant is the edge's `X-Difme-Investor`.
  - The form is checked again, key by key: unknown keys and Aadhaar-like values are refused. A test keeps the
    accepted keys equal to the form's.
  - The KYC workflow then starts with the chosen product.
  - Only the applicant can read the application (workflow query `applicant()`); for anyone else it reads as not found.
- *Edge.* Route `bank-app-apply` takes `/bank/v1/kyc/*` and rewrites it to `/v1/kyc/customer/*`. It admits any
  signed-in bank-app user, because an applicant is not yet in the `customers` group.
- *Tests:*
  - `CustomerApplicationsTest` (5);
  - vitest: renderer, definition, Apply flow, gateway calls (7);
  - the bank app's Apply screen (`ApplyView.vue`, "Open an account" on Home).
- *Open.* The wallet's own OpenID4VP consent screen in the bank app is A6 (ADR-039). Until then the bank app answers
  from the simulation.

**The outside checks, simulated (built 2026-12-25).** Account opening now asks the three outside parties a live bank asks:
the authority that issues PANs, the phone network, and the central KYC registry. DIFME has only a simulator of them
(`kyc-sim`, `services/scheme-sim/internal/kycsim`): every answer says `simulated: true`, and its messages are DIFME's own,
not any authority's API. A bank puts its connections behind the port `OutsideChecks`. This replaces the made-up CKYCR
answer of 2026-12-11.
- *Order.* Name match, mobile number, PAN, registry, fraud screen, then the route. The gates are behind the Temporal
  version `kyc-outside-checks`, so openings that already run finish as they began.
- *Mobile number (44(4)).* The applicant's phone sends a message the bank chose, and the network says which SIM sent it. A
  message from another number proves nothing; no message in a day, or a SIM changed in the last three days (DIFME's
  figure), refuses the opening. The SIM is compared again when the account becomes usable. If it changed, the signature,
  the video call and the address confirmation are asked for again. There is no way to change the number of an account.
- *PAN (44(2)).* Unknown, inactive, or issued with another date of birth: refused. Another name: an officer decides.
- *Registry.* Searched and read with the consent the form takes. An entry that differs in name or date of birth goes to an
  officer. One that shows an OTP e-KYC account refuses a second one, which keeps the limits per person and not per account
  (25(8)). After opening, the customer is filed, flagged as OTP e-KYC until fully verified. Once a day
  (`kyc-registry-updates`) the entries another institution changed are read; a difference is reported on `kyc.stepup.v1`.
- *No answer is never a yes.* A party that is down is asked again for a week, then the opening is refused with that reason.
- *Where the details live.* PAN, date of birth and number go into the core (Fineract datatable `difme_kyc_identity` on the
  pending client) and nowhere else: the workflow, its events and the logs carry the application id. A refused applicant's
  row and client are deleted.
- *Contract.* `pan`, `dateOfBirth` and `mobile` are required to start an application, so the API is version 4.0.0.
- *Checks.* `KycOnboardingWorkflowTest`, `OutsideChecksTest`, the simulator's tests, and `ci/bank-check.py` on the cluster.
- *Then still missing, built 2026-12-25 (below):* the ceiling on term loans to OTP e-KYC customers (25(5)). The rule names and paragraph numbers are
  those read on 2026-12-24; the real interfaces of the three parties were not available to check against.

**Loans to customers known by OTP e-KYC (25(5); built 2026-12-25):**

- They get term loans only, at most ₹60,000 sanctioned in a year. The bank sells no other kind of loan in this process.
- Whether a customer is on the capped route is asked of their KYC workflow, which runs for as long as they are, through the
  `kyc-` external id of their Fineract client. Someone the KYC routes did not open is known in full or not DIFME's to judge.
- Counted: this loan, those approved in the last 365 days, and those that still wait for a decision. The rule's year is read as
  any 365 days, which is stricter than a financial year.
- Checked twice. While screening: `credit-decision` declines it before anything else but fraud, so no underwriter can approve
  it. And at booking, between the loan's record and its approval: two applications at once can't both slip under the ceiling.
  The later one is rejected in Fineract and the process ends declined. If both are recorded at the same moment both may be
  refused, never both approved.
- When the KYC workflow or Fineract doesn't answer, the step is retried and nothing is lent meanwhile.

## ADR-036 — TaskSpec market and an independent verification clearinghouse (owner 2026-12-06)
**Context.** The exchange (ADR-018/020/032) already matches, holds escrow, takes collateral, slashes and learns
reputation, but its fulfilment verifiers (`exchange-svc/fulfil/Verifiers`) run inside the exchange, which earns the
fee. The brief separates matching from clearing.

**Decision.**
1. **No new ome-svc** (owner 2026-12-06): the TaskSpec job machine is added to exchange-svc beside `ServiceExchange`,
   reusing the kernel, rails and evidence chains. States `OPEN → FUNDED → SUBMITTED → COMPLETED | REJECTED | EXPIRED`.
   Guards: funding names the expected budget and fails if the terms drifted; a ceiling fee with metered settlement up
   to it; explicit nonces so one open mandate fans out parallel sub-tasks that settle in any order without replay;
   hooks (reputation, compliance) on every transition **except the expiry refund, which no hook can block**.
2. **Dual lock.** The buyer's `max_fee_minor` and the provider's `collateral_bond_minor` are two pending transfers of
   one job, committed or voided together (the existing escrow rails; TigerBeetle two-phase where the ledger is used).
3. **Registries** (YugabyteDB, archived to Iceberg): identity (SPIFFE ID + agent card: MCP/A2A endpoints, tiers,
   platform DID), reputation (payment-proof-gated, value-weighted EWMA, no self-feedback, reviewer trust weighting),
   validation (receipt hashes and appraisal logs). An ERC-8004/ERC-8183 mirror is an optional adapter, never in the
   settlement path.
4. **Intake for outside agents**: discovery, TaskSpec submission, sealed bids and status as MCP tools and A2A endpoints.
5. **`services/verifier`** (Rust), its own namespace and identity, no access to the exchange's escrow: each node makes
   its signing key inside its isolated runtime and attaches an EAT (RFC 9334) to every
   `difme.verification.receipt.v1`. Settlement accepts a receipt only if the attestation service appraises the EAT as
   affirming **and** the kernel digest equals the one pinned in the TaskSpec (`NoSettlementWithoutAffirmedReceipt` in
   `specs/tla/TaskVerificationClearing.tla`). The current in-process `Verifiers` become Tier-3 kernels there.
6. **Confidential evaluation**: a `ConfidentialEvalProvider` SPI. Its only implementation is a local simulated TEE
   (open source, like the rest of DIFME; ADR-001). No proprietary provider is named or bundled.

**Job machine (B1, built 2026-12-11).** `exchange-svc` package `task`: `TaskMarket` (the machine), `TaskSpecs`
(reading a signed TaskSpec), `TaskResource` (`/v1/tasks`, api/openapi/taskspec.openapi.yaml). The machine follows
specs/tla/TaskVerificationClearing.tla:
- *Open.* A `difme.task.spec.v1` compact JWS (EdDSA or ES256) that verifies under the key registered for its
  `buyer`. The fields are checked as the schema states them, and the spec compiler's audit is required: at least two
  translators agreed, plus the caveat (ADR-038). The spec digest is the base64url SHA-256 of the JCS form. The same
  spec again is the same task; another spec under the same `task_id` is a 409.
- *Sealed bids.* A provider commits `b64u(SHA-256(JCS{bond_minor, fee_minor, salt}))` while the bid window is open
  (`difme.tasks.bid-window-ms`) and reveals after it. A reveal that does not hash to the commitment is refused. The
  award ranks revealed bids with the kernel's `BidBook` (fee against the ceiling 0.6, reputation 0.4). A bid over
  `max_fee_minor` or short of `collateral_bond_minor` never ranks. The buyer cannot bid on its own task. The contract
  gained `POST /v1/tasks/{id}/bids/reveal` and `/award`.
- *Fund (dual lock).* The buyer names the budget, spec digest and provider it expects; drift is a 409. The fee is
  held from the buyer and the bond from the provider. If the bond cannot be held, the fee hold is refunded, so both
  legs are held or neither. On the in-process escrow rails this is a hold plus compensation, not a ledger batch. A
  TigerBeetle linked batch comes with the ledger-backed escrow.
- *Submit.* Only the funded provider. The nonce is used once per open mandate, so parallel sub-tasks of one mandate
  settle in any order without replay. Hooks may veto; the veto is recorded on the task and in its event.
- *Receipt.* Only through a `ReceiptCheck` that verifies the verifier node's signature and finds its EAT affirming.
  The receipt must name this task, its spec digest, the kernel digest the TaskSpec pins (else 403) and the submitted
  artifact. Each receipt is used once.
  - Affirmed: hooks may veto; otherwise the provider gets the fee it bid, or `metered_minor` when that is
    lower; the rest goes back and the bond returns (COMPLETED). Until 2026-12-24 a receipt without `metered_minor`
    paid the ceiling, which no bid could change.
  - Counterexample (a witness digest is required): the fee back and the whole bond to the buyer in one step, with no
    hook asked (REJECTED).
  - Inconclusive: nothing moves.
  Until the verifier (B3) and its appraisal (B4) are wired, the service uses `ReceiptCheck.NONE`: every receipt is
  refused, so nothing can settle.
- *Expiry.* After `expires_at`, `POST /refund` (anyone) or the expiry timer (`difme.tasks.expiry-tick-ms`) returns
  both legs. No hook is asked.
- *Who calls.* With `difme.tasks.require-identity` (the default), commit, reveal and submit act as the caller's SPIFFE
  ID from the mesh's `X-Forwarded-Client-Cert`. Award and fund are the task's buyer's alone (2026-12-24), and the award
  answers the provider and its price, which funding must name. Receipts come only from `difme.tasks.verifier-identity`. Every
  mutating call needs a UUIDv7 `Idempotency-Key`: the same key and body is answered from the first call, a different
  body is a 409.
- *Hooks here.* `compliance` (deny list `difme.tasks.denied-providers`) and `reputation` (below
  `difme.tasks.min-reputation`, scored by the reputation registry).
- *Kept.* Tasks and their escrow legs go to the StateStore (kind `task`) and are restored at start.
- *Checked.* `TaskMarketTest` has one test per TLA+ property:
  - EscrowConservation, with a ledger of every party's balance;
  - NoSettlementWithoutAffirmedReceipt: a non-affirming EAT, an unpinned kernel, another artifact, a meter over the
    ceiling, inconclusive, and no verifier configured;
  - AtomicSlashingOnCounterexample, with a hook that would veto settle;
  - NonHookableExpiryLiveness, with a hook that vetoes everything.
  Plus the guards: drift, dual-lock failure voiding the fee hold, the nonce once per mandate, the sealed-bid rules,
  the buyer's signature and the audit. `TaskResourceTest` covers HTTP, workload identity, idempotency, and receipts
  from the verifier only.

**Registries and events (B2, built 2026-12-12).** `exchange-svc` package `task`: `Registries`, `RegistryResource`,
`TaskEvents`. All three registries are kept in the StateStore (YugabyteDB) and restored at start.
- *Identity.* `PUT /v1/registry/agents/{agentId}`: an agent registers only its own workload. The card's `spiffe_id`
  must be the caller's mesh identity. One agent id per workload. Other rules: `platform` is a did:web; MCP and/or A2A
  endpoints, https only; `tiers` are distinct values 1–4. A provider bids only with a card that takes on the TaskSpec's
  verification tier (`difme.tasks.require-agent-card`). Discovery: `GET /v1/registry/agents?tier=`.
- *Reputation.* The kernel's value-weighted asymmetric EWMA (α 0.2, V_ref `difme.tasks.reputation-reference-minor`).
  It moves only when escrow moved:
  - a settlement: score 100, weighted by what was paid;
  - a slash: score 0, weighted by fee + bond;
  - a funded task the provider let expire: score 0. An expiry after a submission does not count, since the verifier
    may not have answered.

  `POST /v1/tasks/{id}/feedback` adds the buyer's one review of a settled or slashed task. It is weighted by the
  task's value and by the reviewer's own standing (reviewer trust). Nobody else may review, never about oneself, and
  only once per task. The score feeds the auction's ranking and the `reputation` hook. The prior (80) holds until money
  has moved. `GET …/reputation` gives basis points.
- *Validation.* Every receipt presented for a task, logged under the task's lock, whatever became of it:
  - its SHA-256, receipt id and verdict;
  - whether the EAT appraisal affirmed it;
  - the outcome: `accepted`, `replayed`, `vetoed`, `held` or `refused`, with the reason.

  `GET /v1/tasks/{id}/validations`.
- *Events.* `tasks.events.v1`, one CloudEvent per transition (open, moves, hook vetoes), keyed by task id. The
  AsyncAPI `from` became optional, since an open has none. Delivery uses an outbox: a task's unsent events are kept in
  one StateStore record (kind `taskevents`) before they are queued, and removed once Kafka acknowledged them
  (idempotent producer, acks=all). So an outage or a restart delays events but loses none. Order per task is kept, and
  the outbox grows with tasks, not events. The producer is made on first use, so the core profile starts without
  Kafka and sends once the streaming profile is up. Topic in `deploy/platform/streaming/kafka/topics.yaml`.
- *Archive.* The lakehouse `event-archive` Flink job writes `tasks.events.v1` to Iceberg `lake.events.task_events`.
  Reputation and validation can be recomputed from it; the registry rows themselves stay in YugabyteDB.
- *Checked.* `RegistriesTest`:
  - own card only, one card per workload, the shape rules;
  - reputation fed by the job machine: settle, slash, abandoned funding, and an auction loser untouched;
  - reviews: buyer only, once, never about oneself, trust-weighted;
  - the validation log: refused, accepted, replayed.

  `TaskEventsTest`: kept before sending; in order through a broker outage; ids kept; the cloudEvent trait's headers;
  only pending events resent after a restart. `TaskResourceTest`: card registration as the caller, the tier rule, no
  bid without a card, the validation log and reviews over HTTP. verify.yml also checks every HTTPRoute's prefix
  rewrites (a cluster run found one invalid).

**Confidential evaluation (built 2026-12-13).** `services/verifier/src/confidential.rs`: the
`ConfidentialEvalProvider` trait (an identifier and `open_holdout_key`, inside the provider's boundary) and its only
implementation, `LocalSimulatedTee` (the verifier's isolated runtime plus the security module, whose keys are released
after attestation). Tier 2 opens every holdout key through it, and the receipt's evidence names the boundary that saw
the plaintext (`confidential_eval: difme.confidential-eval.local-simulated-tee.v1`). Another provider is another
implementation of the trait; none is named or bundled.

**Intake for outside agents (built 2026-12-24).** `exchange-svc` package `task`: `OutsideDesk` holds the operations and
`IntakeResource` offers them over MCP (`POST /mcp`) and A2A 1.0 (`POST /a2a/v1`, card at
`/.well-known/agent-card.json`). At the edge they are `market.difme.local`, on those exact paths and no other
(`gateway-config/market.yaml`). Contract: `api/openapi/task-market.openapi.yaml`.
- *Operations.* `task_search`, `task_get`, `agent_register`, `verifier_info` (the kernels a TaskSpec may pin, and the
  holdout key), `task_open`, `task_award`, `task_fund`, `bid_commit`, `bid_reveal`, `work_submit`.
- *A buyer's money.* A buyer awards its own task, which moves nothing. It funds a task by itself only within a budget
  that a person at the operator granted it once, in configuration (`difme.tasks.outside.budgets`, entries
  `<agent id>=<total>:<currency>:<last day>`; empty by default, so nobody). The total is for everything the agent has
  ever had funded: a held task counts with its ceiling, a paid one with what was paid, a refunded one not at all. It is
  read from the tasks, so there is no second count. A larger total tops a budget up; a wrong entry stops the start.
  Without a budget, funding is still a call from inside. (Until 2026-12-24 all awards and funding were.)
- *Who calls.* The request must be signed (RFC 9421, Web Bot Auth) by an agent of the card network's registry. The same
  filter as for shopping agents checks it; the signature covers the body and is accepted once. The agent acts in the
  market as `spiffe://agents.difme.local/ns/web/sa/<agent id>` and registers as `web.<agent id>`, so it cannot take the
  name of a workload of the platform. A mesh identity header does not count here.
- *Offering a task.* The TaskSpec must name the caller as buyer and be signed by the key that signed the request. At
  most `difme.tasks.outside.max-live` (20) live tasks per agent.
- *What is seen.* The buyer, its mandate and the holdout are not shown. Tasks a bank customer asked for are neither
  shown nor open to bids; asking for one gets the same answer as asking for one that does not exist. Once a task is
  funded, only its parties see it.
- *A2A.* A message carries one data part `{"operation", "arguments"}` and is answered with a message. The job is
  followed with `GetTask` and `ListTasks`: OPEN is submitted, FUNDED and SUBMITTED are working, COMPLETED is completed,
  REJECTED is failed, EXPIRED is canceled. No streaming, push notifications or cancelling.
- *Limits.* How the agent's company pays the budget in is outside the platform: the escrow holds against the buyer's
  account there. The key directory is the card network's simulator (profile `rails`). Bank customers
  cannot yet opt in to outside bidders.
- *Checked.* `IntakeResourceTest` (6) with real signatures: a job between two outside agents from offer over award and
  funding to its submission, no funding without or over a budget, who is
  answered at all, customers' tasks, offering only as oneself, protocol errors. `ci/waf`: the market's real requests
  pass the edge's firewall. `ci/market_flow.py` (in the `openfinance` check): offer, find and bid through the edge;
  not yet run on a cluster.

**Open.** The cluster run. ERC-8004 and ERC-8183 mirrors are not built (Phase 4, off by default). (B3 and B4 are built,
above.)

## ADR-037 — Verifier kernel tiers and the spec compiler's adversarial audit (owner 2026-12-06)
**Decision.**
1. **Tiers**, each kernel pinned by OCI/Wasm digest in the TaskSpec:
   - **Tier 3, regulated/API/policy (first):** policy constraints, issuer VCs and receipts (`BankAccountVC`, RTA
     allotment), signed API transcripts, and a Tazama rule `difme-agent-integrity` (wash bidding, buyer–provider
     collusion, velocity, evaluator anomaly rates).
   - **Tier 2, sealed software sandbox (first):** Wasmtime or a rootless container; checks `artifact_digest`, checks
     that the decrypted holdout tests hash to `plaintext_merkle_root`, runs public and hidden tests without showing the
     holdout to the provider or the code to the buyer before escrow clears, and emits an evidence bundle: build log,
     CycloneDX SBOM (Syft, as in CI), pass/fail summary with a counterexample witness hash, signed receipt.
   - **Tier 1, formal proof (first-class, owner 2026-12-06):** the model is a proof checker. The provider hands in a
     certificate and a small checker, independent of the tool that produced it, re-checks it; nothing the provider
     says is trusted:
     - an SMT model: evaluated by Z3 (MIT) in strict SMT-LIB mode against the TaskSpec's `formal_constraints`;
     - an SMT unsatisfiability proof from cvc5 (BSD-3-Clause): in Alethe, checked by Carcara (Apache-2.0), or in CPC,
       checked by Ethos (BSD-3-Clause, from the cvc5 project) against the constraints themselves. Both, because
       cvc5's own rewrite rules are published only in CPC syntax: theory steps Carcara cannot check make the proof
       `holey` (inconclusive), which Ethos can check;
     - a SAT refutation in DRAT, checked by drat-trim (MIT) against the CNF the TaskSpec pins;
     - a TLA+ module, model-checked by TLC (MIT) and bounded-checked by Apalache (Apache-2.0) against the properties
       module and configuration the TaskSpec pins.
     *Owner 2026-12-11: Lean 4 is dropped from Tier 1 for now* (it was listed here and in the dependencies); the other
     open-source checkers above take its place under the same "check a certificate" rule. All of them ship in the
     verifier image; its size is measured, and a heavier checker gets its own verifier node rather than being dropped.
   The common rule for every tier: **check a certificate, do not redo the work**. Each kernel is small, pinned by
   digest, and its verdict is reproducible by anyone holding the TaskSpec, the artifact and the kernel.
   - **Tier 4, physical oracle (schema + Temporal saga only):** CAD tolerance → signed metrology/IoT logs → accredited
     inspector VC → bonded challenge window with slashing on counter-evidence.
2. **Policy language: Rego compiled to Wasm** (`opa build -t wasm`, OPA Apache-2.0, build time only), run in-process
   by Chicory (Apache-2.0) in Java and Wasmtime in Rust. No OPA server to run. DMN stays for vertical eligibility
   (ADR-020).
3. **`services/core/spec-compiler`**: drafts `difme.task.spec.v1` (JCS) from the principal's intent; several
   independent translators must agree on the formal constraints; an adversary step searches (Z3) for a cheap or
   degenerate deliverable that satisfies the draft. Counterexamples go back to the edge surface so the principal
   tightens the spec **before** signing and funding. Formal checks show consistency with the encoded spec, not that the
   spec is complete; the surface says so.

**Dependencies (all OSI).** OPA (Apache-2.0), Chicory (Apache-2.0), Wasmtime (Apache-2.0), Z3 (MIT), cvc5
(BSD-3-Clause, proofs only, never run by the verifier), Carcara (Apache-2.0), Ethos (BSD-3-Clause), drat-trim (MIT),
TLC (MIT), Apalache (Apache-2.0), Syft (Apache-2.0).

**As built (2026-12-12): Tier 1.** `services/verifier` (Rust, `difme.verifier.v1`) serves six kernels: `smt-model`,
`smt-unsat-alethe`, `smt-unsat-cpc`, `sat-drat`, `tla-tlc`, `tla-apalache`. A kernel's digest is the sha256 of the JCS
description of its name, the verifier version and the sha256 of every file that decides its answers (checker binary,
JDK module image, jar, CPC signature), so the digest a TaskSpec pins names exact bytes. Verdicts: *affirmed* only when
the checker accepts the certificate; *counterexample* (which slashes the bond) only when the provider's artifact is at
fault; *inconclusive* for everything else, including a defect in the buyer's pinned problem (checkers name the file at
fault), a timeout, a `holey` or `incomplete` proof, and TLC/Apalache parse errors, which cannot be told apart by module.
The buyer's constraints may use only `set-logic`, sort/const/fun declarations, `define-fun` and `assert`; proofs only
their format's step commands, so nothing that reads files or consults an oracle reaches a checker. Each checker runs in
its own scratch directory with an empty environment, its own process group, CPU/file/address-space limits and a wall
timeout. A problem other than SMT constraints (a CNF, or a TLA+ properties module and configuration) is pinned by the new
optional `verification.problem_digest` (base64url sha256 of its JCS). Receipts are compact JWS (ES256, `x5c`) and each
carries the node's EAT (COSE_Sign1: nonce from Challenge, kernel digest, and the hash of the receipt itself), both
signed through the security module (emulated TEE); the evidence bundle (checker exit and output tail) is hashed into
the receipt. The image builds every checker from a pinned commit or a checksum-checked release and runs all kernel
tests with every checker present; the image is not built if one fails. The node runs as its own entity (namespace
`verifier`, profile `ome`): its own security module `hsm-verifier` (keys `verifier-receipt`, `verifier-eat` created
inside it, create-only, released only to measurement 13), a waypoint that lets only the node sign and read those two
certificates, gRPC callable only by exchange-svc, and a network fence both ways (in from and out to only its own
namespace, the exchange, the mesh and metrics), so a checker run on a hostile certificate reaches nothing else.

**As built (2026-12-12): appraisal (B4).** The exchange is the relying party and appraises each receipt itself
(`ReceiptAppraiser`), not through `services/attestation`. That service appraises device EATs against approved binary
hashes; a verifier receipt is a different evidence shape, and putting a second hop in the settlement path would add a
place to fail without adding a check. Affirming means all of: the JWS is ES256 with `typ
difme.verification.receipt.v1+jws`, `kid verifier-receipt`, and an `x5c` leaf equal to the certificate the node's own
security module publishes. That certificate is fetched by the exchange over the mesh, never taken from the receipt, and
fetched again at most every 30 s. Header and payload are each in their JCS form. The EAT presented is the one the
receipt carries: a tagged COSE_Sign1, protected header exactly `{alg: ES256, kid: verifier-eat}`, nothing unprotected,
read by a strict CBOR reader (definite lengths, no repeated keys, valid UTF-8) and signed with the module's EAT key. Its
claims must hold too:
- `ueid` is `0x01 ‖ SHA-256(EAT certificate)[0..16]`.
- The kernel claim is the receipt's `kernel_digest`.
- The receipt claim is `SHA-256(JCS(receipt without eat))`.
- `iat` is not in the future.
- The image and kernel claims match the reference values, where they are configured (`difme.tasks.verifier.image`,
  `difme.tasks.verifier.kernels`).

Freshness ties the receipt to the submission. On submit the exchange asks the node for a challenge, records the nonce on
the task, and only then sends the run (`VerifierDispatch`, gRPC). A receipt settles only if its EAT nonce is the
challenge recorded for the current run. A repeated submission does not start a second run. A run the node could not
take is sent again by the expiry sweep. A run the node refused outright is not sent again, and the task ends at its
expiry with both legs refunded. An unreachable security module answers 503, so the node delivers the receipt again
later. The wire format is pinned once for both sides: `services/verifier` `tests/golden.rs` issues a receipt and EAT
with a fixed key, nonce and time (RFC 6979 makes the bytes stable), and the exchange's `ReceiptAppraiserTest` appraises
that same file and every tampered form of it. The ome profile turns this on (ConfigMap `exchange-verifier`, which also
restarts exchange-svc). The waypoint lets exchange-svc read the two certificates and nothing else.

**As built (2026-12-12): Tier 3, fulfilment policies.** Each vertical's fulfilment rules (ADR-020, packs FR-02 to
FR-09) are now Rego (`services/verifier/policies/fulfil`). They are compiled to one Wasm module by OPA 1.4.2 at image
build time (reproducible: the same bytes wherever it is built) and run by the node in Wasmtime through the opa-wasm SDK
(Apache-2.0). OPA itself is not in the image. Each evaluation runs in a fresh store with a fuel budget, a 256 MiB memory
cap and the kernel's wall timeout. There is one kernel per pack, `fulfil-<pack>`, and its digest covers the module's
bytes and its entrypoint. A TaskSpec may also pin the module itself (`verification.policy_wasm_digest`); the node
refuses a run whose kernel does not run that module. The artifact is the set of signed attestations; the buyer's
pinned problem gives the request's terms and the issuers' Ed25519 keys. Before any rule runs, the node checks each
attestation itself: it is for this auction, not dated in the future, from an issuer the buyer pinned, and its
signature verifies over the JCS of everything but the signature. A failed check or a broken rule is a counterexample.
A malformed problem, or a policy that runs out of fuel, memory or time, is inconclusive.

*Deviation from the plan.* The plan was to move the logic out of the exchange's `fulfil/Verifiers` and have the
exchange call the node instead. The auction service exchange (ADR-020, core profile) keeps its in-process rules. It
settles inside the exchange, with no TaskSpec for a receipt to name, and it runs where no verifier node is deployed.
Instead the two implementations are held to one set of vectors: 45 cases in `policies/vectors.json`, covering every
pack's passing proof and its failure modes. Both the node's Wasm (`tests/policy.rs`) and the exchange's rules
(`FulfilVectorsTest`) must give the same answer on every case.

**As built (2026-12-12): Tier 2, sealed sandbox.** Kernel `sandbox-wasi`. The artifact is a WebAssembly module for
WASI preview 1 (a command exporting `_start`), run by Wasmtime 50.0.4 inside the node. Each test case is
`{input, output}` text: the input is the whole of stdin, and stdout must equal the output exactly, with exit status 0.
Each case gets a fresh instance and nothing but stdin and stdout: no arguments, environment, files or sockets, and stderr
is discarded. Clocks are fixed at the epoch and "random" bytes are a fixed sequence. The engine runs without threads,
with NaNs canonicalised and relaxed SIMD deterministic, so every node gives the same result. Limits apply per case:
fuel (2·10⁹), WASI calls (10⁶; fuel counts only Wasm instructions, so a loop on host calls is stopped by count, not by
the clock), memory (256 MiB) and stdout (1 MiB). The kernel's description names the runtime and every limit, so its
digest changes when any of them does.
The buyer's pinned problem carries `public_tests` and the sealed `holdout`. The holdout is the cases as JSON, sealed with
AES-256-GCM with the task id as additional data. Its key is wrapped with RSA-OAEP-256 to `verifier-holdout`, a key
created inside the node's own security module (`hsm-verifier`); only the node may unwrap with it (waypoint rule), and the
exchange publishes its public half at `GET /v1/tasks/holdout-key`. The node checks `ciphertext_digest`, unwraps the key
through the module, opens the holdout, and checks the cases against `plaintext_merkle_root` (RFC 6962: leaf
`SHA-256(0x00 ‖ JCS(case))`, node `SHA-256(0x01 ‖ left ‖ right)`).
Verdicts: a pin that does not match, or a holdout that does not open, is the buyer's defect (inconclusive). A key the
module will not unwrap gives no verdict at all, because the module's answer does not say whose fault it is. An invalid
module, a missing import, a trap, a non-zero exit, exhausted fuel or WASI calls, too much output, or a wrong answer is
the provider's (counterexample). Neither the reasons nor the evidence ever contain a holdout case: a failing case is
named by its position and leaf hash, which the buyer can match against its own copy. The evidence bundle adds the
test summary and a CycloneDX 1.6 record of the module (its SHA-256 and the WASI functions it imports).

*Deviations from the decision text.* (1) The wrapped key travels inside the pinned problem rather than in
`SubmitRequest.holdout_key_wrapped`, so the TaskSpec binds it; the node refuses a non-empty field. (2) The record of the
artifact is written by the node, not by Syft. Syft catalogues packages from an image or a file tree, and a single Wasm
binary carries no package metadata for it to read. The verifier image's own SBOM is still Syft's, attested in CI.
(3) There is no build step: the provider submits the compiled module, so the "build log" is the compilation result
(an invalid module is a counterexample). Building from source would need the toolchain inside the node and is not done.

**As built (2026-12-12): Tier 4, schema and saga.** As the decision says, only the schema and the saga.
`difme.verification.physical.v1` is the provider's evidence package:
- the tolerances, as the CAD model's digest and its toleranced features;
- each measurement, with its instrument, the digest of the instrument's calibration certificate and the date it runs
  out, and the instrument's or IoT gateway's signed log entry;
- the accredited inspector's SD-JWT VC.
Quantities are decimal strings, and a float is refused.

`PhysicalVerificationWorkflow` (Temporal, `saga-orchestrator`, id `tier4-<task id>`) works on digests only. It waits
for the evidence and the inspection until the deadline, and refunds the buyer when either is missing. Then it appraises
them. A part out of tolerance is slashed, with the evidence as witness. A conforming part waits out the TaskSpec's
`challenge_window_s`. The first well-formed, bonded challenge inside the window goes to an adjudicator; upheld
counter-evidence slashes the provider, with the counter-evidence as witness, and otherwise the escrow settles. A challenge
before the window opens or after it closes does not count. The activities behind the saga (metrology appraisal,
adjudication, the escrow calls) are not built. The worker registers a stand-in that fails each one without retrying, so a
Tier 4 task stops visibly instead of settling or slashing on nothing.

**As built (2026-12-12): the spec compiler.** `services/core/spec-compiler` (Quarkus, :8096), with the front door of
ADR-038.
- *Templates, not prose.* A pack's market template (`verticals/<pack>/templates/*.json`, listed in its `vertical.yaml`)
  states, in a small JSON language of linear integer arithmetic (QF_LIA), the principal's parameters with ranges, the
  deliverables a provider's answer gives (integers with bounds), the constraints, the budget parameter, the fee
  deliverable and the degenerate answers to look for. Two are built: `fr05-grow/allocation-3` (split an amount across
  three asset classes) and `fr07-run/schedule-4` (four jobs on two machines, no overlap, a deadline). Products of two
  variables are refused at load, so every template stays decidable. The objective text is shown and signed, never
  interpreted: no LLM is in the trust path.
- *Two translators.* `Direct` writes each constraint operator for operator (its output is what the TaskSpec carries in
  `formal_constraints`); `Normal` writes negation normal form over linear atoms (`Σ cᵢxᵢ ≤ k`, `Σ cᵢxᵢ = k`, strict
  and negated comparisons rewritten over the integers, cancelled comparisons decided). They share no code. Overflow
  past 64 bits is refused, never wrapped.
- *The audit.* Every "no" is an unsat answer from Z3 confirmed by a cvc5 1.5.0 CPC proof that Ethos checks against
  the script itself; every "yes" is a Z3 model shown to the principal.
  1. The translators agree: no assignment makes any pair of their terms differ.
  2. The draft is satisfiable; the model is an example answer.
  3. No answer charges above the mandate's headroom, min(max order, cap − spent), and the budget is within it.
  4. For each degenerate answer the template names, no valid answer is one; otherwise the model is a counterexample.
- *Deviation:* the proofs are checked by Ethos (CPC), not Carcara (Alethe). Carcara reports cvc5's Alethe proofs of
  linear arithmetic as holey, as this ADR's Tier 1 notes; Ethos checks every step. A CPC proof must not declare the
  constants again (the reference file declares them; a second declaration makes new symbols), so the compiler drops
  those lines before checking.
- *Deviation:* both translators read the same template AST, so their agreement guards the translation, not the
  template's authorship; the adversary and the human reading the counterexamples cover the latter, and the caveat
  stays on the surface.
- *Image.* `deploy/images/spec-compiler/Dockerfile`: Z3 4.15.4 and cvc5 1.5.0 (release binaries checked by sha256)
  and Ethos at the commit cvc5 1.5.0 names; the build runs the module's tests with all three present.

**As built (2026-12-12): agent integrity.** Tazama rule D04 `difme-agent-integrity` (`services/fraud-rules/rule-d04`).
- *Message.* When it awards a task, exchange-svc (`task/TazamaIntegrity`) sends a creditor payment activation request,
  pain.013.001.09: debtor the buyer, creditor the winner, amount the winning fee, and the facts only the exchange knows
  in `CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeAgentCtx`. The parties are workloads named by SPIFFE ID; the personal
  fields the TMS schema requires carry fixed placeholders. The network map routes pain.013 to typology
  `difme-agent-integrity` with D04 alone, so no payment rule counts an award. Sending is fire and forget (at most 32
  in flight; failures are logged and counted): an award never waits for Tazama and is never changed by it.
- *Signals* (`task/Integrity`, points): the winner is in the buyer's own namespace, 150; otherwise in the buyer's
  federated trust domain (not the market's own, which every operator shares), 100; each other bid from the winner's
  or the buyer's namespace (wash bidding), 100 for the first and 50 more each, at most 300; the buyer's 30-day awards
  are at least 5 and at least 80 % went to this winner, 100; the winner's awards in 24 hours reach 10, 100, or 30,
  200; the winner's affirm rate (completed against rejected tasks) is at least 3 standard deviations above the market's
  over providers with 5 outcomes or more (at least 5 such providers), 150. Banded .01 below 200, .02 from 200 (alert),
  .03 from 400 (interdict, for review).
- *Deviation:* award time is taken as the bid-close time, which the market keeps for every task. The evaluator anomaly
  is per provider, not per verifier operator: there is one verifier operator today, so a per-operator rate says nothing
  yet.

**Open.** Tiers 1, 2 and 3: the cluster check. Tier 4 is schema and saga by this decision, so its activities are out of
scope until physical work is offered. The spec compiler: the cluster
check (profile `ome`, step B7). Agent integrity: the cluster check (`ci/tazama-cluster-check.py` part 4, fraud profile).

## ADR-038 — The delegation front door: do it ourselves, else draft a TaskSpec for the market (owner 2026-12-06)
**Context.** The owner's aim is a truly agentic delegation platform: a customer asks DIFME to do something for them.
If DIFME's own agents can do it, they do it under the customer's mandate. If not, DIFME drafts a formal requirement
and puts it on the exchange (OME, ADR-036), where other agents fulfil it for a fee. Over time the requests grow to
custom software and custom physical products, and any agent, including the customer's own, may bid. What makes this
trustworthy is proof of work checked the way a proof assistant checks a proof (ADR-037).

**Decision.**
1. **One intake, two routes.** A request arrives as an intent under an open mandate (ADR-034). A capability check
   matches it against DIFME's own verticals and agents (packs, ADR-020; agent cards in the identity registry,
   ADR-036 §3).
   - **In-house:** a DIFME agent executes it as closed mandates on the rails, as today.
   - **Market:** the spec compiler (ADR-037 §3) drafts a `difme.task.spec.v1` with acceptance criteria a verifier
     tier can check, runs the adversarial audit, and shows it to the customer on the trusted surface. Only after the
     customer signs and funds it does it go to the exchange.
   - The route chosen and why are recorded in the request's evidence. A request is never silently dropped: if no
     route fits, the customer is told what is missing.
2. **Anyone may bid, including the customer's own agent.** The customer's agent and DIFME's agents bid under the
   same rules as outside agents (sealed bids, bond, reputation). Self-dealing is visible: the agent-integrity rule
   (ADR-037, Tier 3) flags buyer–provider links, and a job won by the buyer's own agent still needs a receipt from
   the verifier.
3. **The verifier is an exchange component, structurally independent.** It ships with the exchange, as the matching
   engine does, and can be deployed inside the exchange's cluster or run independently by a third party, using the
   same image and contract (`difme.verifier.v1`). Either way: its own namespace and workload identity, no access to
   escrow or the order book, keys made inside its isolated runtime, and every receipt carries an EAT that the
   exchange appraises before settling (ADR-036 §5). Several verifier operators can serve one TaskSpec; the spec
   names which kernel digest and how many concurring receipts it needs. (2026-12-24: the count is not built. There is one
   verifier operator, and a second receipt from the same one proves nothing more.)
4. **Everything open source, no vendor references** (owner 2026-12-06): every component, kernel and dependency is
   OSI-licensed and named as a project, never as a vendor's product.

**As built (2026-12-12): the front door.** `POST /v1/intents` on `spec-compiler`
(`api/openapi/spec-compiler.openapi.yaml`).
- *Intake.* An intent names its open mandate, pack, optional template and parameters; the buyer is the caller's mesh
  identity. The mandate is read from vc-mandate-svc, whose mandate view now also gives currency, max order, action
  schema, eSign need and expiry.
- *In-house.* A live mandate pack (`kind: mandate`) whose `action_schema` is the mandate's: the answer points the
  agent at the closed-mandate path with the headroom. `account-open` declares its action schema; `mf-invest` has
  none yet (its orders are checked by the MF simulator), so it is not offered through the front door.
- *Market.* A live pack's template, under an open mandate for task funding (new contract
  `difme.action.task.v1`: task id, spec digest, max fee, currency), with the verifier's `smt-model` kernel digest
  pinned and at least one provider serving Tier 1 in the exchange's identity registry. A clean audit returns the
  draft `difme.task.spec.v1` (checked against its JSON Schema), its JCS bytes (the payload the principal signs) and
  digest; findings return `needs_changes` with the counterexamples.
- *Recorded, never dropped.* Every submission is a round of its intent (table `spec_intent_round`) with route, status,
  reason and the full answer; `none` and `refused` say what is missing, a dependency that does not answer is a
  `deferred` round. The same body again is the recorded answer; an intent stays bound to its mandate, buyer and pack.
  Counterexamples of earlier rounds that the final draft no longer has are counted in `counterexamples_resolved`.

**The customer's limit (built 2026-12-24).** The bank app's exchange route used to name a simulated mandate, so the
front door could never draft under it, and funding checked no mandate at all. Now:

- *One limit, signed once.* The customer sets the most for one task, the most in total and an end date. The bank's
  facade (rails-worker, `/bank/v1/delegation/limits`) drafts an open mandate for `difme.action.task.v1`; the phone shows
  it, signs it with the holder key and confirms it on the trusted surface; vc-mandate-svc checks both. The facade
  registers only exactly what it drafted (by digest). The app shows what is left and revokes in one tap.
- *Every funding is a closed mandate* for the task's fee ceiling, bound to the TaskSpec's digest, signed with the bank's
  agent key (`bank-agent`, in the bank's own security module `hsm-difmefsp`) and reserved at vc-mandate-svc before the
  exchange is asked. Over the limit, revoked or expired: nothing is funded and the held money is free again.
- *Interrupted fundings go on from where they were.* The hold's row (`difme_task_hold`) says how far it got: HELD,
  OPEN, PAYING, SETTLED, or RELEASING and RELEASED for a refusal. A refused, expired or rejected task gives its amount
  back to the limit. Paid work counts its fee ceiling, not the lower fee paid: the contract's closed-mandate amount.
- *Found on the way.* Istio takes a `*` in the middle of a policy path literally, so 17 mesh paths (among them
  OfferMate's card credentials, revocations and the bank app's award and fund) allowed nothing; they are `{*}` now and
  `ci/mesh-paths-check.py` keeps it so. The phone's attestation challenge was routed only on vc.difme.local: the bank's
  and OfferMate's API hosts route it too, and OfferMate's window asks its own host once signed in.

**The cluster check (written 2026-12-25, step B7).** `ci/delegation-check.py`, run by `ci/verify-profile.sh` for the
profile `ome` when `rails` and `vc` are deployed. A signed-in customer goes through the edge: the limit (altered,
confirmed for something else, in force, revoked), offering, award and funding, the hold and the limit's count, right work
paid from the account, wrong work paid for by the provider's bond, and what another customer or an agent outside gets to
see. It passed locally with the real bank facade, exchange, mandate service, verifier node, attestation verifier and
security modules; Fineract, the edge with its sign-in and the mesh identities were stand-ins.

**Open.** Its run on a cluster.

**The bond's way to the customer (2026-12-25).** A slashed bond was credited from an account of the bank, "DIFME task escrow",
that only ever received paid fees, so on a fresh cluster the credit waited for money that never came. The exchange paid the
bond, and every provider's fee, to accounts named after mesh identities, which the core bank cannot open. Now:
- The bank has a settlement account with the exchange, `bank-tasks-settlement` (it may go below zero: it is what the bank and
  the exchange owe each other). The exchange takes a task's fee from it at funding and pays into it what comes back and a
  slashed bond; the customer's fee goes in, the customer's bond goes out. Each ended task leaves it as it found it.
- Order: a task says `slash_paid_out` once the bond is in that account, in the core bank's books and at the payment
  aggregator (ADR-042). The bank credits the customer only then; until then the hold stays `PAYING` and is tried every
  60 s. A bond that was refused on the way is never credited, and `EscrowMismatch` or the exchange's log shows it.
- Any other workload or outside agent is paid on an account of its own, `agent-<name>-<digest of its identity>`.
- Tested against fakes. `ci/ome-check.py` now waits for a slashed bond to reach an outside buyer's account; no check follows a
  bank customer's task to the credit on a cluster yet.

## ADR-039 — One holder wallet: embedded in the bank app, also a standalone app (owner 2026-12-06)
**Context.** Credentials (ADR-034 §6: `BankAccountVC`, `MutualFundFolioVC`, `SIPMandateVC`, …) are issued inside the
mobile bank app's main flows, for example when an account is opened, and must land in the customer's edge wallet. The
owner: the wallet is embedded in the mobile app but also ships as a standalone APK.

**Decision.**
1. **One wallet core, two shells.** The holder wallet is the Rust core in `edge/core` (credential store, holder keys,
   OpenID4VCI client, SD-JWT+KB presentation, trusted-surface signing). Two Tauri shells use it: the **bank app**
   (`edge/app`, wallet module embedded) and a **standalone wallet app** (same core, wallet screens only). Same code,
   same checks; no second wallet implementation.
2. **Issuance in the main flow.** When a bank flow finishes (account opened, MF allotment, SIP registered, mandate
   e-signed), the issuer creates an OpenID4VCI Credential Offer (pre-authorized code grant). The embedded wallet takes it
   in-process. The standalone wallet takes it by the `openid-credential-offer://` link or a QR code. Both run the same
   OpenID4VCI steps: token (pre-authorized code), nonce, proof JWT (`typ: openid4vci-proof+jwt`) signed by a holder key
   made in the TEE, then the credential.
3. **A credential is bound to the key of the wallet that received it.** Keys never leave the TEE, so a credential is
   not copied between the embedded and standalone wallets; moving it means the issuer re-issues it to the other wallet's
   key (a new offer), and the old one can be revoked through its status-list entry.
4. **Storage.** Credentials are stored encrypted under a TEE-held key (the simulated TEE until hardware, as today).
   Disclosures are kept so the holder can choose per claim at presentation time; nothing is shared without a
   trusted-surface confirmation.
5. The Android builds of both shells follow `edge/README.md` (Tauri Android); they are not built in this environment
   (no Android SDK).

**As built (Phase 2, 2026-12-11).**
- *Standalone wallet.* `edge/app/wallet.html` with `src/wallet/` and its own Tauri config (`tauri.wallet.conf.json`,
  identifier `dev.difme.wallet`, window `wallet`).
  - Offers come in by `openid-credential-offer://` deep link, a QR code, or paste. The shell accepts only that scheme,
    up to 4096 characters.
  - The window is granted only the credential commands (`capabilities/wallet.json`).
- *Bank app.*
  - The customer signs in (`bank_sign_in`, public client `difme-bank-app`). The shell keeps the token and `bank_call`
    sends it, so the page never holds it.
  - Fineract self-service for accounts, loans, transactions, beneficiaries and transfers (`src/gateway.ts`).
  - Invest: mutual fund orders, folios and SIPs. Their credential offers are handed to the wallet screen with the
    link filled in.
  - A KYC card read from the `BankAccountVC`.
- *The standalone wallet on Android (2026-12-25).* `bank-apk.yml` (`app: wallet`) builds it with the bank app's activity,
  without the sync (`scripts/wallet-android.mjs`); its addresses come from the build. QR codes are read in the page from a
  photo (jsQR), because Android's web view has no reader. The demo build holds a simulated bank account and says so; an
  emulator walk (`ci/wallet-apk-walk.py`) answers a request and takes an offer, both also as links from another app.
- *Open.* ~~OpenID4VP requests~~ (screens built 2026-12-11, below); ~~the Android builds~~ (above); and routing the delegation
  flows (Ask, Mandates) for customers through the gateway (Ask's exchange route and its limit: built, ADR-038). In
  gateway mode the Mandates screen and the in-house route still answer from the simulation:
  the platform registers and revokes open mandates (`/v1/mandates/open`, `/revoke`, signed in the core), but a
  mandate to sign is drafted by the front door (ADR-038), which is not built yet. They move to the gateway with it
  (plan step B7).

**PKCE sign-in (built 2026-12-11).** The demo password grant is gone. The bank app signs in the way RFC 8252 asks of
native apps, and the app never sees the customer's password.
- *Flow (`edge/app/src-tauri/src/signin.rs`, command `bank_sign_in`).*
  - The shell binds `127.0.0.1` on a port the OS picks and opens the realm's authorization endpoint in the system
    browser, not a webview (RFC 8252 §7.3, loopback redirect `http://127.0.0.1:{port}/callback`).
  - Authorization code with PKCE (RFC 7636): the verifier is 32 random bytes as base64url (43 characters); only the S256
    challenge leaves the process. A random `state` must come back unchanged, and is compared before anything else in
    the answer is believed (an `error=` for another attempt is ignored too).
  - The listener answers stray requests (404) and non-loopback peers are dropped. It takes one callback, replies with a
    static page that echoes nothing back, and closes. The attempt is dropped after five minutes.
  - The code is redeemed with the verifier. The token stays in `BankSession`; the page learns only that it is signed in.
- *Realm.* Client `difme-bank-app` is public, has `pkce.code.challenge.method: S256` and
  `directAccessGrantsEnabled: false`.
- *Page.* `App.vue` shows one "Sign in" button and no password field; the Tauri permission is now
  `allow-bank-sign-in`.
- *Checked.*
  - Shell tests: the RFC 7636 Appendix B S256 vector; state, repeated parameters, wrong path and `error=` handling; the
    token form; a loopback round trip with a stray request first.
  - Against Keycloak 26.8.2 with this realm:
    - the password grant is refused (`unauthorized_client`);
    - an authorization request without a challenge, or with `plain`, is refused (`invalid_request`);
    - with S256 the login redirects to the loopback with the same `state`;
    - redeeming without the verifier, or with a wrong one, gives 400;
    - with the verifier, 200 (azp and aud `difme-bank-app`);
    - replaying the code gives 400.
- *Open.*
  - Mobile: the claimed-scheme redirect `dev.difme.edge:/oauth/callback` is registered in the realm, but the Android
    path (deep link → `bank_sign_in`) is not built, because there is no Android SDK here.
  - ~~There are no refresh tokens: the customer signs in again when the 300-second access token ends.~~ Built
    2026-12-24, next paragraph.

**Staying signed in, request links, the real mandate (built 2026-12-24).**
- *Staying signed in.* Keycloak always gave a refresh token; the shell threw it away, so the bank app and OfferMate signed
  customers out after five minutes. The shell now holds it in memory (`session.rs`) and renews the access token shortly
  before it ends. Each refresh token works once (both realms: `revokeRefreshToken`), the session ends after 30 minutes
  unused or 10 hours in all, and closing the app ends it on the device. Signing out ends it at Keycloak too; before, it
  only forgot the token. Checked on Keycloak 26.8.2 with this realm, with two back-office tabs of one sign-in as well.
- *Request links.* The standalone wallet opens `openid4vp://` links from the OS and QR codes. Nothing is sent before the
  holder answers, a second link does not replace the request on the screen, and after sharing the browser goes to the
  verifier's page (OpenID4VP 8.2, https only).
- *The real mandate.* In gateway mode the Mandates screen showed a sample mandate. It shows the customer's limit for tasks
  (ADR-038), the one mandate this app lets them give, and stops it. Mandates given elsewhere (an outside agent's
  registration at vc-mandate-svc) are listed since 2026-12-25 (below).
- *A transfer that got no answer* is asked about again under the same idempotency key. Tapping again used to send a new
  transfer.

**As built (Phase 1.9, embedded wallet).**
- *Keys (`edge/core/src/tee.rs`):* the `Tee` trait gains holder keys (`holder_key`/`holder_sign` by alias) and
  sealing (`seal`/`unseal`, AES-256-GCM).
  - On a phone each alias is its own key in the hardware (since 2026-12-24). The software store derives them inside itself from its root key
    (Blake3 key derivation), so the sealed export format is unchanged.
  - Holder keys are distinct from the device key, which signs only EATs and payment intents. Each credential gets its
    own key (`cred-<uuid>`), and the human's mandate signatures and confirmations use `human`.
- *Store (`vc/store.rs`):* one JSON document sealed under the store's sealing key (`credentials.sealed`). It opens only
  under the same key store. A credential with any value matching the platform's Aadhaar pattern is refused before it
  is stored.
- *OpenID4VCI client (`vc/oid4vci.rs`):*
  - `openid-credential-offer://` by value or by reference, then issuer, authorization-server and `jwt-vc-issuer`
    metadata (each must name the offer's issuer).
  - Token with the `tx_code` the human types; per configuration a fresh holder key, `c_nonce` and F.1 proof; then the
    credential, the 202 deferred path (`poll_deferred`), and a best-effort notification.
  - Every issued credential is checked before it is kept: issuer signature (PS256 or ES256, key by `kid`), every
    disclosure digest in `_sd`, `cnf` equal to the key just proved, `iss` the offering issuer, `vct` the offered one,
    not expired.
  - `_sd_alg` is accepted as `sha-256` or `SHA-256`, as the UIDAI profile writes it.
  - The transport is the caller's. The app routes the issuer's identifier onto its gateway; the test uses loopback.
- *Presentations (`vc/sdjwt.rs`):* only the claims the human chose, with a KB-JWT (`aud`, `nonce`, `iat`, `sd_hash`)
  signed by the credential's holder key.
- *Trusted surface (`vc/surface.rs`):*
  - `surface-event+jwt` signed by `human`, carrying a fresh device EAT bound by its digest, its nonce,
    `device_id` and the rule component's SHA-256, as `SurfaceEvents.verify` reads them.
  - Open mandates are signed (`mandate+jwt`) only if they name this device's human key. The digest is SHA-256 over
    JCS (RFC 8785, integers only).
- *Tauri shell:*
  - `bank_call`: an allow-list of Fineract self-service, `/v1/mandates/`, `/v1/ovse/`, `/v1/tasks`, `/oid4vci/`,
    `/.well-known/`, `/status/` and `/uidai-sandbox/`, with methods GET, POST, PUT and DELETE and an optional
    Idempotency-Key.
  - Wallet commands: `holder_identity`, `credentials_list`, `credential_offer`, `credential_accept`,
    `credentials_poll`, `credential_delete`, `surface_confirm` and `mandate_sign` (`credential_present`, which shared
    without asking, was removed on 2026-12-25: sharing goes through OpenID4VP's consent page). Only the
    wallet window is granted them; the role apps still get only `exchange_call`.
- *Bank app:*
  - The Wallet tab has *Credentials* (list, details, add from a link with the code, deferred "on its way", remove)
    and *Offline pay*.
  - Confirmations on the Mandates and Ask screens are signed by the core inside the app (`trusted.ts`). In a
    browser they are simulated and labelled. Funding a task stays simulated until Phase 3 gives it an endpoint.
- *Gateway:* the HTTPRoute `vc-wallet` on `vc.difme.local` routes only what a wallet calls: OpenID4VCI, metadata,
  status lists, the UIDAI sandbox and mandates.
- *Tests:*
  - Unit: JCS, ES256 round trip and RFC 7638 vector, sealed store, the Aadhaar shape, offer links, surface events and
    mandate signing.
  - `edge/core/tests/vc_wallet.rs` runs against the real vc-mandate-svc (CI `core-services`, on PostgreSQL):
    - OpenID4VCI with and without the code, the code single use, a deferred offer issued after `ready` with updated
      claims;
    - UIDAI sandbox → OVSE with only `AgeAbove18`;
    - a mandate registration refused only at the EAT step. This shows that the holder signature, digest and event
      format are the platform's.
  - The Tauri shell tests the allow-lists; the Vue tests cover the credential flows and the TEE confirmations. A new
    `edge` workflow runs the core, shell and app suites (the edge had no CI before).
- *Dependencies (OSI):* `rsa` 0.9 (MIT/Apache-2.0), used only to verify PS256 issuer signatures. RUSTSEC-2023-0071
  concerns private-key operations, which the wallet never does. Also `aes-gcm` 0.10, `serde_json` and `base64`.

**Open.**
- ~~The gateway `BankApi` over Fineract self-service (login, accounts, transfers)~~ built in Phase 2 (above). Still
  open: the KYC workflow does not yet create the Fineract self-service user the bank sign-in needs.
- ~~The standalone shell with deep-link and QR intake~~ built in Phase 2 (above).
- ~~Presenting to a relying party's OpenID4VP request~~ built 2026-12-11 (below), with the bank app's screens
  (below); signed requests built 2026-12-25 (below). Still open: the other client identifier prefixes, `credential_sets`,
  `transaction_data`, `direct_post.jwt` (encrypted responses), and `openid4vp://` deep links from the OS (the
  standalone wallet still takes only credential offers that way).

**OpenID4VP 1.0 (2026-12-11).** Read first: OpenID for Verifiable Presentations 1.0, final, 9 July 2025 (sections
5.1-5.3, 5.9, 6, 7, 8.1, 8.2, 8.5, 8.6, 14.1-14.3, B.3); 8.3.1, 8.4, 9 and Appendix A were not read and are not used.
- *Verifier (vc-mandate-svc, `Oid4vp`, tag `oid4vp`).* A relying party inside DIFME (mesh-internal, as OVSE) creates a
  request for an OVSE purpose: `POST /v1/oid4vp/requests` gives an `openid4vp://` link with `client_id` =
  `redirect_uri:` + the Response URI (5.9.3; such requests cannot be signed, so none is), `response_type=vp_token`,
  `response_mode=direct_post`, `response_uri`, a fresh `nonce` and `state`, and a DCQL query: one `dc+sd-jwt`
  credential query `aadhaar` with the purpose's claims by `path` and `claim_sets` (required + optional first, required
  alone second). The wallet posts form-encoded `vp_token` (JSON object keyed by query id, one presentation) and `state`
  to `/oid4vp/response/{id}` (routed on vc.difme.local); the presentation goes through the OVSE checks with the Key
  Binding JWT's `aud` = the full Client Identifier and `nonce` = the request's (B.3.6, 14.1.2), so over-disclosure,
  status, Aadhaar-shaped values and nonce reuse are refused as before. One answer per request, 300 s; the verifier
  answers 200 JSON, with `redirect_uri` + `#response_code=` when the relying party gave one, and then requires that
  code to read the result (14.2). `GET /v1/oid4vp/requests/{id}` hands the verified claims over once, then deletes them.
- *Wallet (edge/core `vc/oid4vp.rs`).* `parse_request` accepts only the `redirect_uri` prefix with `client_id` equal to
  the Response URI, `vp_token`, `direct_post`, https, URL-safe `nonce`/`state`, a `dcql_query`; signed requests,
  `scope`, `transaction_data` and repeated parameters are refused with a reason. `select` matches each credential query
  (`dc+sd-jwt`, `meta.vct_values`, top-level claim paths, the first satisfiable claim set) against the sealed store;
  the human approves; `answer` builds SD-JWT+KB presentations bound to the Client Identifier and nonce in the TEE;
  `decline` sends `access_denied`.
- *DIFME's mapping (not from the specification or UIDAI):* UIDAI's published Aadhaar SD-JWT has no `vct`, so the
  query names it `in.gov.uidai.aadhaar.1` (the docType UIDAI publishes for mdoc) and the wallet maps a `vc+sd-jwt`
  credential carrying `MaskedUID` to it.
- Tests: `Oid4vpTest` (request shape, verified once, response code, prefix-less `aud` and wrong nonce refused, wrong
  state not consuming the request, over-disclosure, expiry, decline), `Oid4vpFormTest` (a malformed body is a 400:
  Schemathesis found the framework's form parser answering 500), `oid4vp` unit tests in edge/core, and `vc_wallet`
  (wallet against the running service on PostgreSQL: request → DCQL match → direct_post → result; a second answer
  refused). Schemathesis on the whole contract: no server errors.
- Hardware keys: built 2026-12-24 (ADR-042, "Open"); a verifier does not see their attestation certificates yet.

**Signed OpenID4VP requests (built 2026-12-25; replaces the unsigned request and the `redirect_uri` prefix above).**
Read first: sections 5, 5.8 and 5.9.3 of the same specification, and RFC 9101 for `request_uri`. Until now nobody
could tell who had made a request: the consent screen showed the host the answer would go to, and that was all.
- *Verifier.* The Client Identifier is `decentralized_identifier:did:web:vc.difme.local`, the DID mandates already name
  as the platform. The link carries `client_id` and `request_uri` only. `GET /oid4vp/request/{id}` gives a JWT
  (`typ` `oauth-authz-req+jwt`, ES256, `aud` `https://self-issued.me/v2`, `iat`, `exp`) with the parameters the link used
  to carry; it is served until the request is answered, declined or 300 s old. `GET /.well-known/did.json` publishes
  the key. The key (`vp-request`) is made in the entity's security module and signs nothing else. The request is signed
  once, when the relying party creates it, so the public address never reaches the security module; without the module
  there is no request (503), never an unsigned one. The Key Binding JWT's `aud` is the new Client Identifier.
- *Wallet.* `resolve` fetches the request and the DID document and checks: the `typ`; that `kid` is a key the DID itself
  controls and lists for `authentication`; the signature; that the signed `client_id` is the link's; `aud`, `iat`, `exp`;
  and that both the request and the Response URI are on the DID's own host. Anything else in the link is ignored, as it
  is not signed. Unsigned requests are refused: this is DIFME's rule, stricter than the specification, and possible
  because the wallet answers only the platform's verifier. A `did:web` with a path and other DID methods are refused.
- *Why this prefix.* It needs no certificate authority: whoever controls the host's TLS controls its DID document, and
  that host is the name the human sees. `x509_san_dns` would need a CA the wallet trusts for one verifier.
- *Also fixed.* The wallet took any address that began with `http://localhost` as this machine, so also
  `http://localhost.example`; the host is now compared whole (credential offers and the verifier's redirect).
- *Checked.* `Oid4vpTest`, `Oid4vpResourceTest`; core: changed after signing, `alg` none, another DID's key or document,
  a key not listed for authentication, another token type by the same key, each signed parameter. `ci/vc-check.py`
  verifies a request as an independent wallet does and answers it; with `vc_wallet` it was run against the service on
  PostgreSQL with the development security module.

**Mandates given outside the app (built 2026-12-25).** The Mandates screen used to show only the limit the customer set
in the bank app, so an agent with a mandate from elsewhere (another app on the phone, or its own registration at
vc-mandate-svc) could not be seen there, or stopped.
- *Registry.* `POST /v1/mandates/held` lists every mandate one holder key signed, newest first (at most 100, and it says
  when there are more), with the agent, the bounds, what is spent and the live state. The caller proves the key: a JWT of
  its own type (`mandate-list+jwt`) with the public key in its header, this service as `aud`, and `iat` within a minute.
  No account or name is asked for, so the registry learns nothing it did not have, and nobody can list by guessing. It
  is routed with the other wallet calls on `vc.difme.local`.
- *App.* The core signs the proof and the shell sends it to the issuer's host itself (`mandates_held`, `mandate_stop`;
  bank window only), so the bank's servers do not learn what its customer agreed elsewhere. The screen lists these under
  "Given outside this app" and stops one with the same confirmation as any mandate. If the registry or the bank cannot be
  reached the screen says that it could not look; it used to show nothing.
- *Limit.* A holder key belongs to one device. A mandate signed on another phone is listed and stopped on that phone.
- *Checked.* `MandatesTest`, `gateway.test.ts`, `App.test.ts`; `vc_wallet` against the running service. `ci/vc-check.py`
  lists a registered mandate when it runs on the cluster with a test device.

**OpenID4VP screens in the bank app (built 2026-12-11).**
- *Core (`EdgeCore`).* `open_presentation` parses the request and runs `select`, and keeps the request. A request the
  store cannot answer fails there, before the human is asked anything. It returns what the consent screen shows: the
  verifier's host, the Client Identifier, and per query the credential type, the claim names and whether the
  credential is `simulated`. `answer_presentation` or `decline_presentation` then uses that request once. Opening
  another request, or failing to, drops the one that was open.
- *Shell.* `presentation_open` (links up to 8 KiB), `presentation_answer` and `presentation_decline` are granted to the
  bank app and to the standalone wallet. They return the verifier's redirect and the `response_code` taken from its
  fragment or query (URL-safe characters only). The page never sees the presentation itself. The wallet core reaches
  the verifier's Response URI (`/oid4vp/response/…`) only on the issuer's host. Fixed while doing this: the core's
  issuer and verifier requests used to go to the `DIFME_GATEWAY` base. The edge routes `vc.difme.local` by host
  name, so they now go to the issuer's own origin (`DIFME_VC_ISSUER`, https, or http to loopback).
- *Page.* `PresentationConsent.vue` says who asks and which details leave the device, with "Share" and "Don't share".
  Nothing is sent before one of the two. The account application (ADR-035) asks the bank for its request, shows this
  screen, and goes on to the form only with the response code. Declining shares nothing and returns to the first
  step. On the Credentials screen, pasting an `openid4vp://` link opens the same screen.
- *Checked.* Core: a request the store cannot answer fails before anything is sent; open, show, decline (with
  `access_denied` and the `state` posted to the Response URI) and single use (`presentation_tests`, `presentation`).
  Shell: response-code parsing, and the Response URI allowed only on the issuer's origin. Vitest: consent then form,
  decline shares nothing, Credentials screen approve and decline. The live answer to the running verifier is
  `vc_wallet`.


## ADR-040 — Open banking and open finance agentic profile (owner 2026-12-06)
**Context.** Agents acting for a customer need three things from banks: read data (balances, statements, holdings)
under consent, move money under a mandate the customer can see and stop, and start non-payment services (open a
deposit, change a nominee, raise a dispute). The delegation model already in ADR-034 is the base: the customer grants
an **agency** (who may act), the agency names an **agent** (which software acts), and the mandate bounds the
**action** (what it may do). Every grant runs in one of three modes:
- **authorised:** each action is confirmed on the trusted surface;
- **user-consented:** actions within a signed intent run without a new prompt;
- **autonomous:** actions run within the mandate policy alone.

The policy carries per-transaction, daily and monthly limits, allowed actions, merchant categories and a time window.
The customer can see, change or revoke it at any time, and every use leaves an audit record. The ADR number asked for
in the brief (028) is taken, so this is ADR-040.

**Decision.**
1. **C1 — `open-finance-gw`** (Quarkus, behind the existing gateway). It follows the FAPI 2.0 security profile (OpenID
   Foundation, final):
   - PAR, PKCE, and sender-constrained tokens (DPoP, RFC 9449, or mTLS, RFC 8705).
   - Rich Authorization Requests (RFC 9396) with typed `authorization_details`: `account_read`, `payment_initiation`,
     `service_initiation`.
   - Grant Management: a write is never folded into a read grant. Going from read to write needs a fresh RAR on the
     trusted surface (an upgrade of the grant), recorded with the grant id.
   - HTTP Message Signatures (RFC 9421) on requests and responses.

   Balances use one canonical model in minor units (`available_spendable_minor`, `ledger_minor`, `held_minor`,
   `overdraft_headroom_minor`), mapped from Fineract and the simulators. The field names are our own, documented in
   `api/jsonschema`.
2. **C2 — `aa-confidential-svc`**: agent processing of consented account-aggregator data. It builds on the RBI
   Account Aggregator framework and its public ReBIT API specs. The AA path stays **read-only**: there is no write
   path back to the data provider. What an agent may do with data it read is governed here. Writes to accounts go
   through C1/C3, never here.
   - **Processing grant in the consent.** On top of the standard consent artefact (purpose, data range, frequency, data
     life), a signed `processing` section names:
     - the agent classes allowed to act on the data;
     - the kinds of processing allowed, from a fixed, versioned vocabulary;
     - which derived outputs may be kept, and for how long;
     - the transformations that are forbidden.

     It can never extend the consent's data life. Granting any AI processing, even derive-only, needs a passkey
     (WebAuthn) assertion bound to the whole consent payload, made on the trusted surface (ADR-039). After that the
     customer is prompted only at policy boundaries, or for irreversible actions, not on every action.
   - **Agent class register.** Every agent class that touches this data registers a signed manifest, identified by
     its hash. The manifest names:
     - the class and its deployment fingerprint;
     - the institutions it serves, each of which countersigns before the binding is live;
     - the data scopes it may read, its processing kinds, and its side effects (`derive_only` or `internal_action`);
     - the MCP servers it may call, each registered with its tools, their side-effect class and an image digest;
     - its model binding (name and version, or a weight digest when the model runs inside the enclave);
     - `permitted_children`;
     - its certification status.

     The manifest is issued as a verifiable credential (ADR-034 stack). Three operator shapes are supported:
     - the institution runs its own agents;
     - a service provider runs them, and the institution countersigns;
     - the model itself runs inside the enclave, bound by its weight digest.
   - **Enclave runtime run by an independent operator.** The provider encrypts the data to the enclave key, and the
     AA routes ciphertext plus the signed consent to the enclave. Inside the (simulated) enclave:
     - all agent processing runs there, derive-only included;
     - the retention copy is re-encrypted to the institution's key;
     - the consent and the agent class are checked before every action;
     - MCP calls are observed on the wire, so the agent cannot suppress a record.
   - **Receipts**, each signed by the enclave key and chained back to the read that started them:
     - `DeliveryReceipt` (dataset digest);
     - `ReadReceipt` (first access, digest matched);
     - `SystemReceipt` (each action: agent class, tool calls as argument and result digests, output class);
     - `RefusalReceipt` (action blocked before it ran);
     - `TerminationReceipt` (revoked mid-workflow);
     - `ExpiryReceipt`;
     - `DeletionReceipt`.

     A **receipt registry** keyed only by the pseudonymous consent handle holds no personal data and runs in the
     enclave. It composes a plain-language **customer receipt** per consent, released only to the AA that issued the
     consent, and the bank app shows it.
   - **Revocation** reaches the enclave before the next action, and any new attempt yields a `RefusalReceipt`: the TLA+
     invariant `RevocationForcesRefusalReceipt` in `specs/tla/DelegatedMandateLifecycle.tla`.
   - **Parent and child agents:** a parent may start only the classes in its `permitted_children`. A child's scope is
     never wider than its parent's, and the child's receipts point at the parent's spawn receipt. This is the same
     rule as `BoundedDelegationChain`.
   - **Conformance:** before production, a class passes a versioned conformance suite: schema, behaviour under
     revocation and scope change, and robustness. Classes that act (`internal_action`) face a harder suite than
     derive-only ones. Certification status lives in the manifest and is checked against every `SystemReceipt`. This
     runs through the ADR-037 verifier.
   - No raw Aadhaar number ever enters a consent, manifest or receipt (ADR-034 invariant).
3. **C3 — `A2AMandateRail`**, one port for agent-initiated account-to-account mandates.
   - **cVRP-style** variable recurring payments: limits per payment, per period and in total, plus a
     **headroom endpoint**. The agent asks how much it may still spend before it plans, and never learns why a payment
     was refused beyond the limit name.
   - **Single-block multi-debit**: one amount is blocked once, then debited in parts. Its total is conserved:
     `settled + released + remaining = blocked` (TLA+ `ReserveBlockConservation`). An expired block releases the
     remainder automatically, so funds are never stranded.
   - **Service initiation** as typed verbs with JSON Schemas (`open_deposit`, `close_deposit`, `update_nominee`,
     `raise_dispute`, `stop_cheque`, `update_contact`). Each verb is bound to a write grant and, where the law
     requires a human, to the trusted surface. eSign stays human-only (ADR-034).
   - **UPI as labelled simulators (owner 2026-12-06).** The UPI exclusion is lifted **only for agentic A2A mandates**,
     and only as simulators in `scheme-sim` behind `A2AMandateRail`: a recurring-mandate simulator and a
     single-block-multi-debit simulator. Every response and event carries `simulated: true`; nothing claims to be NPCI
     behaviour. Card flows stay on card rails, and mutual funds stay on PH-EE A2A plus the NACH-style SIP debit
     (ADR-035).
4. **C4 — fraud rule `rule-d05` `difme-intent-divergence`** (Tazama, next to d01–d04). It scores the distance between
   the signed intent (amount, payee, category, time window) and the actual instruction. It also weighs velocity against
   the mandate policy and changes of payee, device or agent. Above the threshold it returns `STEP_UP_REQUIRED`: the
   rail holds the instruction until a trusted-surface confirmation arrives, or the hold expires and the instruction is
   refused. The rule never approves on its own.
5. **Bank app.** `edge/app` gains a **permissions dashboard**:
   - every consent, grant and mandate, with its mode, limits, headroom and last use;
   - one-tap revoke, which issues the status-list update and the consent revocation;
   - the audit trail of receipts.
6. **Proof.** Three new TLA+ invariants with their mutants in `specs/tla/mutants.sh`:
   - `RevocationForcesRefusalReceipt` (mutant: lazy consent propagation);
   - `ReserveBlockConservation` (mutants: over-debit, stranded funds);
   - `ReadToWriteRequiresEscalation` (mutants: silent escalation, a write on a read grant).

   TLC: 2.6M distinct states, no error; all five mutants are caught.

**Open.** The cluster runs. C1 to C5 are built, as the next paragraphs and `adr-status.md` say. Service requests
have a bank side since 2026-12-25 (last paragraph of this ADR).

**C5, the permissions screen (2026-12-24).** The bank app's Mandates tab has "Connected apps": what an agent asks for in
plain words, payments and service requests that wait for the customer, what is left under each permission, what happened,
and ending one. The gateway sends the customer's browser to the app's own link (`dev.difme.bank:/permissions/approve`), and
the app opens on the request after sign-in. A yes is signed by `permission_confirm` in the edge core, which takes the action,
the subject and the digest from the statement shown, so the page cannot show one thing and have another confirmed; only the
bank's window has that command. A no, or ending a permission, needs only the sign-in.

**Deployment, profile `openfinance` (2026-12-24).** Two entities with their own namespace, waypoint, fence and security
module: `open-finance` (gateway, `hsm-openfinance` svn 15, the simulated rail) and `commerce` (ADR-043, `hsm-commerce` svn
16). The profile also brings the verifier node of ADR-037, which judges the conformance suite below. Agents reach the gateway at `openfinance.difme.local`, path by path: the customer's side and agent registration have
no route there. The customer's side is on `bank.difme.local` behind the bank app's sign-in. `ci/openfinance-check.py` walks
both services as one story (an agent reads a balance, buys at two sellers, the customer pays from their account and then
ends the grant). It passed locally with the real gateway, engine, rail, key directory and security module; the bank,
Hyperswitch, sign-in and attestation were stand-ins. Not yet run on a cluster.

**C2, the confidential runtime, as built (2026-12-24).** `aa-confidential-svc` with its own security module (`hsm-aa`, svn 17:
`aa-receipts` signs, `aa-data` opens what providers encrypt), and `aa-sim`, a labelled simulator of the aggregator, one bank
and two tools. Contract: `api/openapi/aa-confidential.openapi.yaml` and the `difme.aa.*` schemas.
- *Who may ask.* Every request is a JWS under the party's registered key: aggregator, provider, institution, agent operator or
  certifier, each with one role. It names its path and is accepted once.
- *Consent.* The customer's device key confirms the digest of the whole consent, processing section included, with a fresh
  attestation (ADR-039); this takes the place of the separate WebAuthn assertion above. A consent without a processing
  section allows no agent at all. Vocabulary `aa-processing/1`: income summary, cash-flow summary, spending categories,
  affordability band.
- *Agent class.* The manifest's hash is its identity, so the certification is kept beside it, signed by the certifier over that
  hash, not inside it. A class acts only while the institution's countersignature and the certificate stand; both are checked
  before every action.
- *Data.* Stored only as the provider encrypted it, opened in memory for one action, deleted when the consent ends. A kept
  output is encrypted to the institution's key and deleted on its own date.
- *Tool calls* are made by the runtime, so it records them itself: once before the call and once with the outcome. If the
  consent ends while a tool is answering, the answer is discarded and a TerminationReceipt written.
- *Receipts* form one signed chain per consent. The aggregator checks the chain before the bank app shows it in plain words
  ("Shared data", next to "Connected apps").
- *Checked:* the five cases of the plan as tests on PostgreSQL; `ci/aa_flow.py` with the real security module and simulator
  (the device check was a stand-in); the contract fuzzed. Not yet run on a cluster.
- *Limits.* The enclave is simulated, and receipts say so (`simulated_tee`). The agent's own reasoning runs outside it and gets
  derived outputs only, never the data; a model inside the enclave, bound by its weights, is not built. The certificate is
  taken from the certifier's word only where the enclave knows no verifier (next point); as deployed it knows one.
- *Conformance through the verifier (2026-12-24).* Suite `aa-conformance/1`, Tier 3 kernel `conformance-aa` in
  `services/verifier`. The certifier names *trial* consents of its own made-up customers, on which a class may work before
  it is certified. It changes the world around the agent: all allowed, a narrower scope, the consent ended during the run,
  tools that fail and give instructions, and for acting classes the consent ended during an acting call. The enclave's
  signed receipt chains are the artifact, so what the agent did is read from there and not from its operator. The task
  pins the consents and the time the scenarios were over; a failed or unfinished attempt cannot be left out. With
  `VERIFIER_HSM_URL` set the enclave certifies only on the node's receipt, for this class, this enclave and the
  certifier's own trials; withdrawal ends the trials too. The enclave checks the receipt's signature; the node's EAT is
  appraised by the exchange when the task settles. The suite sees what an agent asks for, not what it says to its
  operator. `ci/aa_conformance.py` plays the scenarios on any agent given as a function; its reference agent passed on a
  real enclave, security module and PostgreSQL, judged by the kernel.
- *Conformance as part of the profile (2026-12-25).* The profile `openfinance` deploys the verifier node and sets
  `VERIFIER_HSM_URL`, so no class is certified there without the node's receipt. `ci/aa_flow.py`, part of
  `ci/openfinance-check.py`, takes a deriving and an acting class through the suite: the certifier's word alone is
  refused, mixed-up receipt chains are judged a counterexample, the real ones are affirmed and then certified. It passed
  locally with the real enclave, node and security modules (the device check was a stand-in). The check asks the node
  directly through a port-forward; the mesh lets only the exchange ask it, so a certifier in production goes through a
  task on the market. Open: a cluster run.
- *Institutions at the edge (2026-12-24).* `aa-enclave.difme.local`, the audience their requests are signed for: keys, agent
  classes, runs and retained copies. Registering a party, consents and the banks' data have no route there. The firewall
  takes a body of type `application/jose` on that host only, and only if it is made of token characters. Not yet run on a
  cluster.

**Service requests at the bank, as built (2026-12-25).** The gateway keeps what it had: the grant, the customer's yes and the
audit. A request that passed goes to the bank (`PUT /internal/bank/service-requests/{id}` at rails-worker, which only the
gateway may call and the edge does not route), and its answer is the request's outcome.
- *States.* `HELD` (waits for the customer), `ACCEPTED` (allowed, no answer from the bank yet; HTTP 202), `DONE`, `REFUSED`
  with a reason. Every 30 seconds the gateway asks again about what is `ACCEPTED`. The bank carries a request id out once: it
  writes the request down in core banking first and goes on from there when asked again.
- *The bank checks for itself* the verb's schema, that the account, deposit or transaction is this customer's, and that a verb
  other than `raise_dispute` and `stop_cheque` names the customer's confirmation.
- *What each does.* `open_deposit`: a term deposit in Fineract, paid from the customer's account. `close_deposit`: paid back to
  it, early with the product's penalty. `update_contact`: the client's mobile number or email. `raise_dispute`: a case for the
  bank's staff (`dispute-case`), once per request. `update_nominee` and `stop_cheque`: the record itself, because Fineract has
  neither a nominee nor a cheque book.
- *Shown to the customer.* The bank app lists deposits apart from the savings and says what the bank answered to a yes. Only
  `stop_cheque` still says `simulated: true`: no cheque clearing exists here that would present the cheque.
- *Limits.* Ending a permission does not call back a request that is already `ACCEPTED`. The app does not show the nominee.
  The deposit's rate is made up. rails-worker keeps requests of one customer apart in memory, so it stays at one replica.
- *Checked:* tests of both services against stand-ins for each other and for core banking; request shapes compared with
  Fineract 1.16.1's source. `ci/openfinance-check.py` has the steps for a cluster; not yet run on one.

## ADR-042 — OfferMate: the consumer face of the FR-01 exchange (owner 2026-12-12)
ADR-041 is reserved for Workstream D (Hyperswitch patch 0005).

**Context.** The owner: OfferMate is the shopper's agent and the buying partner's agent combined, and it must run on
the whole DIFME backend, not on samples; its front end may differ from the reference app completely. The first pack is
Buy It For Me (FR-01); other packs are routed by the front door and shown as coming.

**Decision.**
1. **One app, three transports.** The Vue app (`edge/app/src/offermate`) runs in the Tauri edge shell
   (`tauri.offermate.conf.json`, package `com.kaveq.offermate`; desktop and Android) and as a web build
   (`deploy/images/offermate-web`). Only `/v1/offermate/` is reached: the shell forwards allow-listed calls with the
   token it keeps (`offermate_call`); the web page uses the edge's cookie session. No page holds a token.
2. **`offermate-svc` is a customer-scoped facade** (Quarkus, OpenAPI first, `api/openapi/offermate.openapi.yaml`).
   The customer is the token subject, set by the edge in `X-Difme-Customer` after the client's copy is removed. It owns
   the customer ↔ run, order, mandate and address mapping, since exchange records carry no customer; every object of
   another customer is 404. It calls the front door (`spec-compiler`), exchange-svc, agent-psp, the partner agents and
   vc-mandate-svc; the exchange stays internal.
3. **Humans approve a budget once; agents act inside it** (amended 2026-12-24, below). The shopper's agent finds offers,
   ranks routes and asks the exchange; the partner's agent bids under its mandate. Outside a budget, paying and releasing
   an address stay human acts on the trusted surface. eSign and identity checks are human acts always. The address goes
   only to the winning partner at execute.
4. **Keys in the emulated TEE.** `hsm-offermate` (svn 14) makes the agent's request-signing key (ES256), its web key
   (Ed25519), the address key and the subject key inside itself; they are released only to its measurement (Trustee,
   OpenBao create-only). Addresses are sealed and bound to the shopper; partner KYC keeps only the verifier's subject
   digest, never a claim value and never an Aadhaar number.
5. **Partners** present a KYC credential (OpenID4VP, `partner_kyc`: `AgeAbove18`, `MaskedUID`), enrol a card at the
   agent PSP (its consent page, passkey), and register one mandate: PAUSED at the exchange until the card mandate is
   approved on the card, then ACTIVE; a lapsed card mandate pauses it.
6. **Edge.** Keycloak realm `offermate`: public client `offermate` (PKCE S256; loopback redirect on desktop,
   `com.kaveq.offermate:/oauth/callback` on Android) and confidential `offermate-web` (the edge's OIDC filter).
   Host `offermate-api.difme.local` takes bearer tokens; host `offermate.difme.local` serves the web build behind the
   OIDC cookie session, with a strict CSP and Trusted Types. Agent PSP consent pages are published at
   `agent-psp.difme.local/consent/` only.

**As built (2026-12-12/13).** N1 front end, N2 buyer side, N3 partner side, N4 edge, N5 deploy: profile `offermate`
(`spec-compiler`, `offermate` in core-platform; needs core, security, vc, rails), `ci/offermate-check.py` (gating in
`ci/verify-profile.sh`), the web image, and `offermate-apk.yml` (arm64 APK signed with a key made and discarded in the
run).

**Amended 2026-12-24: buying inside a budget (human not present).** The owner: the shopper is not there to approve each
request, so an agent that asks each time is not agentic. This is ADR-034's open and closed mandate, applied to OfferMate.
1. **One approval.** The shopper signs one open mandate with the phone's key and approves one standing card mandate with
   the card's passkey. It fixes the most per order and per month, the least a purchase must save, the card, one delivery
   address and the end date (30, 90 or 180 days).
2. **Inside it the agent finishes the job.** It takes the cheapest route the budget covers, waits for the auction and
   buys, also while the app is closed (a leased worker). It signs a closed mandate for each purchase; `vc-mandate-svc`
   checks amount, total, end date, revocation and the address (`ship_to`, a keyed digest) before anything is bought.
   The shopper gets a notice of each purchase.
3. **Outside it the agent stops** and the shopper decides. Revoking the budget ends the card mandate too.
4. **Waiting for a price.** The shopper may say the most they want to pay. The agent looks again every 30 minutes, up to
   30 days and never past the budget, and buys when the full price fits. If the budget does not cover it, it tells them.
   A shopper can leave at most ten requests with the agent, and can stop each one until it is bought.
5. **The discount is shared fairly.** The shopper keeps at least half of it; the partner's yield is capped at the rest
   after the fee.
6. **Partners are told first.** Before a mandate they accept a versioned notice: many banks issue cards for personal use
   only, the bill is in their name, earnings may be taxable, and when they are repaid.
7. **Terms and complaints** have a page in the app. Its links and the grievance officer are build inputs; until they are
   given, the page says they are not published.
8. **Demo APK.** A push builds an APK with its own app id (`com.kaveq.offermate.demo`) that needs no server, so it runs on
   any phone and installs beside the real app. Bank offers in it are live (ADR-045); cards, partners, orders and money are
   simulated, products marked "Example" are made up, and its account page says so.
9. **Five tabs:** Agents (ask, see each agent's step, pick how to pay), Stores, Orders, Earn, Account. The budget is asked
   for right after sign-in. A purchase inside the budget starts with a visible 15-second countdown and a Stop button. The
   service holds the purchase back too (2026-12-24, `goesAtMs` on the run), also when the app is closed meanwhile; a price
   the shopper was waiting for is taken at once. If the shopper picks another way, the agent buys it only when the budget
   covers it; otherwise it waits for their approval. Each price says what it is made of and why it was picked.
10. **The Android shell** (`edge/app/android/offermate`, put into the generated project by `scripts/offermate-android.mjs`)
   adds Back, the system bars, links shared from other apps, and stores opened inside the app (ADR-045, decision 6).
    **The iPhone shell** (2026-12-24, `edge/app/ios/offermate`, `scripts/offermate-ios.mjs`, workflow `offermate-ios`) opens
    stores inside the app the same way and runs the same `reader.js` and `otp.js`, apart from the store page's own scripts.
    iOS lets no app make machine code at run time, so the offline rules run in Wasmtime's interpreter there; a test holds
    both ways to the same decisions. Not on iPhone yet: receiving a link from another app's share sheet (paste it instead).
11. **A return refunds when the store confirms, not when the shopper asks** (2026-12-24; before, asking was enough to be
   refunded). Asking inside the return window (`POST /v1/exchange/auctions/{id}/returns`) moves no money; the partner's
   pay-out and yield wait. The refund runs on the store's credit note, signed with its registered key, for exactly the
   returned share of what it was paid (`.../returns/credit-note`), even if the window has closed since. The shopper may
   cancel until then. A request nobody confirms in 14 days (`difme.exchange.return-confirm-days`) lapses and the partner
   is paid. The partner notice says so.
12. **A partner's deposit is held, not just written down (2026-12-24).** It goes into escrow when the mandate first
    becomes active (after the card's passkey, never before), and a bid counts only what is still there. A decline the
    partner answers for (FR-15) is paid from it and noted in the evidence, owed and taken. What is left goes back when the
    mandate has ended and no order it won waits to be bought (24 hours at most). A mandate bids only for its own partner,
    and a partner counts once in an auction, by its best bid: it can't be its own backup, or be slashed twice.
    What a partner loses goes to whoever lost by it, never to the exchange, which must not gain by a decline: to the backup
    that bought instead, at a price it did not bid, or to the shopper when nobody could buy. The evidence names the payee.
13. **A return the store never confirms is settled by a person (2026-12-24).** While a return is open the shopper can say it
    was sent back, with the courier and tracking number. It then no longer lapses, and the money stays in escrow until the
    store's credit note arrives or the operator decides in the console (name and reason recorded; the shopper sees the
    reason). No agent decides it. A refund comes out of escrow, and the store still owes the partner's card: the evidence
    says how much, and the partner claims it from the store or its bank (credit not processed). The partner notice says so.
    *The console* (2026-12-24). Until then only the demo's own console had this, with a typed name. The back office has a part
    "Decisions & stores" for the ops group: returns that wait, orders reported at the commerce engine (ADR-043), OfferMate's
    catalogue, and what affiliate networks reported with their statements (ADR-046). None of these had a screen or a way in
    from outside the cluster before. The name comes from the sign-in (`X-Difme-Operator`, set by the edge), never from the
    request; something acting for a member of staff is refused; every decision needs a reason and a second look.
14. **Inside a budget, the exchange's hold is on the card that approved it (2026-12-24).** The agent asks its PSP for one
    single-use credential under the budget's card mandate, bound to OfferMate, to this purchase and to its exact amount, and
    gives it to the exchange with the order; the exchange places the hold with it and keeps none of it. The card's limit,
    pause and revoke therefore apply on the exchange as they do in a store. The order's id is the credential's reference, so
    a retry gets the same credential and the budget is counted once; a purchase that fails gives the amount back, and the
    order is not closed until the PSP has taken that. If the PSP wants the cardholder (RBI rules, their own controls), the
    order waits for the passkey and nothing is bought meanwhile.
15. **Outside a budget, the hold is on the shopper's card too (2026-12-24).** After the phone's approval the agent asks its
    PSP for a mandate of one purchase, for OfferMate and exactly the approved amount, on the card the shopper chose; its
    holder approves it with the card's passkey, and only then is the hold placed (as in decision 14) and the address given
    to the partner. No passkey within 15 minutes, or no partner able to buy: the mandate is cancelled and the allowance has
    its amount back. A purchase with no card chosen is refused, except on a development cluster.
16. **The bank checks a purchase against the approved mandate, so nobody needs to be there for a passcode (2026-12-24).**
    When a store has no agent protocol, the agent pays on its card form, and the store may ask for 3-D Secure. There are
    four routes, in this order:

    | Route | When | Who authenticates |
    |---|---|---|
    | 1. Protocol (UCP, MPP, agent PSP) | the store has one | the passkey approval of the mandate; no 3-D Secure |
    | 2. Card form, purchase inside the mandate | the card's bank accepts agent mandates | the same approval, checked by the bank for this very purchase |
    | 3. Card form on the cardholder's own phone (a buying partner's) | the bank wants its cardholder | the cardholder, with the code their phone suggests |
    | 4. Nobody answers in time | after 1 to 3 | nobody: the next partner, or the hold is released |

    *Route 2 as built* (`services/scheme-sim`). The store asks for 3-D Secure with the agent's token. The directory server asks
    the network's token service, which gives the card behind the token and says whether the purchase is covered: an unused,
    unexpired credential issued for this store, exactly this amount and currency, an active instruction approved with the
    cardholder's passkey, an agent in good standing. A credential vouches for one authentication; the charge still spends it.
    The bank (`ACS_ACCEPT_AGENT_MANDATES`) runs its fraud check on it as an agent's purchase and, with no alert, answers `Y`
    with its authentication value: no passcode is made or sent. An alert, an uncovered purchase of any amount, or a bank that
    does not opt in brings the cardholder back. What a store writes about a mandate is removed by the directory server, and
    the bank believes that field only on a port open to the directory server alone (8094); the network's answer, which holds a
    card number, has a port of its own too (8092). The demo store charges only after `Y`.

    **The agent never reads or enters a passcode.** The code proves the cardholder is there; an agent that reads messages to
    enter it proves nothing, and the cardholder may lose the bank's protection. RBI's directions (2025) define authentication
    as confirming "the customer who is originating the payment instruction" and ask for two factors, one of them made for the
    transaction, but do not ask for SMS: the passkey and the single-purchase credential are meant to be those two. App stores
    also refuse reading messages for this. Public documents of agent wallets and checkout services read on 2026-12-24 do the
    same: a bank's challenge always goes to the buyer, and buying while the buyer is away rests on a standing approval with caps.

    *What this does not claim.* The field between directory server and bank is DIFME's own; EMV 3-D Secure has none yet (EMVCo
    is drafting a framework for agentic payments). Visa's public documents say 3-D Secure on agentic transactions is not
    supported in the US and has "region-specific treatment" elsewhere, without saying which for India; Mastercard's advise
    stores not to start a challenge for an agent. So with real cards route 2 needs the network's and the bank's agreement,
    and whether RBI accepts the passkey approval as the factor for a later purchase must be confirmed with them. A cardholder's
    approval is good for seven days here (as Visa's documents ask), then the passkey is asked again.

    *Route 2 in OfferMate* (`services/checkout-browser`, `offermate-svc`; 2026-12-24). For a store without an agent protocol the
    operator writes a `cardForm` in the catalogue: the checkout page of a product, the further hosts it needs, and where the
    total, the button, the order number, a failure and the bank's challenge are. The shopper's own card can then buy there as
    at a store with UCP: a mandate for this purchase or a standing one inside a budget, and a single-use credential with a
    one-time code. A browser with no other host in reach fills the form by its standard `autocomplete` names, signs its
    requests as the agent, and presses the button once, only if the page asks exactly what was approved. That a payment is
    about to be made is stored before the browser is asked, and it is never asked twice; if it cannot say how it ended, the
    card network's record decides, for up to ten minutes. A bank's challenge ends the purchase and nothing is charged. The
    sample catalogue has no such store, a real one needs its rules read, a tested `cardForm` and a declared host, and stores
    that refuse automated visitors are not worked around.

    *Routes 3 and 4 as built* (`exchange-svc`, `offermate-svc`, the app). The operator marks a store whose checkout wants the
    cardholder and that has no agent protocol (`phoneCheckout` in the catalogue; the sample marks none). An award there is
    executed `inPerson`: the exchange holds the shopper's money once, then names one partner at a time, the winner first, and
    waits for `POST /v1/exchange/auctions/{id}/purchases`. That partner has 30 minutes to start and 20 more to buy; then the
    next one is asked, and when nobody is left the hold is released. "My bank declined it" (05), "I can't buy it" (05) and no answer in time (68)
    cost part of the deposit under the same rule as before (0.5 % of the order times 1.2); "the store changed the price or
    stock" (91) costs nothing. The address goes to nobody but the partner who started, and only while they buy. When they
    enter the store's order number the shopper's hold is captured into escrow; the partner is paid out of it after the proof
    of delivery and the dispute window, never on their word.
    On the phone the store opens inside the app under a line that says exactly what to pay. On a bank's page (`.bank.in`, and
    the hosts the build adds with `DIFME_OFFERMATE_OTP_HOSTS`) `otp.js` compares the amount shown with the order's and warns
    when it differs, marks the code field so that the keyboard offers the code that arrived, and once the partner has filled
    in a complete code for the right amount it presses the page's confirm button, one time per order. The code is not
    returned to the app, sent or kept, the app has no permission to read messages, and a page it does not understand (a
    challenge in another site's frame, split boxes, no amount) is left to the partner.
    *Limits.* A partner's word on "the store changed it" is not checked. Stores whose rules refuse in-app pages open in the
    browser, without this help. Nothing here has run against a real bank's page, and this part has not been tried on a real phone.

What public reports on shopping agents say, and what follows here:

| Observed | Here |
|---|---|
| Shoppers name spending limits and approval points as what makes them comfortable | Limits per order and month, least saving, one address |
| Agents that buy at a target price are in use | Decision 4 |
| A purchase is only made at or below the total confirmed | The closed mandate carries the exact amount; a higher price stops |
| People want to see what an agent did and why | Each step is shown with the service that did it, and kept |
| Checkout inside a chat was withdrawn for lack of use and of merchants | The product is the saving, not the chat; stores need no integration on the exchange route |
| Undo and easy returns matter to buyers | Stop before purchase; escrow and a 7-day dispute window after; a return is asked for in the app (decision 11) |

**Amended 2026-12-25: a budget in plain words.** The owner: the intent page takes natural language and shows what it
understood, limit by limit.
- The shopper writes or dictates a sentence. The phone reads it with fixed rules (`intent.ts`); no model and no server sees it.
- Next they see each limit on its own, with the words it came from, or that it is our suggestion. They sign those limits, never
  the sentence.
- It does not guess. An amount without "an order" or "a month", two different amounts for one limit, or a wish the mandate can't
  hold (a store, a brand, a percentage, a date) is shown as a note. A budget can't be limited to a store yet.
- The same page says what keeps the agents inside it, one line for each check that runs: the phone's signature, the card's passkey,
  the network's two checks, the agent's registration (Know Your Agent) and the bank.
- English, with a few Hindi amount words. The form stays for whoever prefers it.

**Amended 2026-12-25: the agent's browser at more kinds of checkout (route 2).** An operator's card form for a store can now also
name the guest choice and the field and button for a code. What only the person can do is left to them: where the
page asks to sign in or for a one-time code, the browser stops before the order and answers `needs: sign-in` or
`one-time-code`. It neither reads nor fills such a field, and the app tells the shopper why their agent didn't buy.
Tried against four simulated shops (ADR-045 amendment 2026-12-25): guest checkout; a field for a code, a split name and a list of
states; a sign-in wall; a one-time code. The shops check only a card number's form and charge nothing, so what a real payment
page does with the browser isn't covered. `ci/offermate-check.py` buys at each on a cluster; not yet run.

**Open, stated rather than hidden.**
- A hold on a credential cannot be re-authorised by the exchange, which keeps no credential: that matters only for a partner
  whose store presents later than it authorises.
- RBI's e-mandate rules limit debits without the cardholder (24-hour notice, ₹15,000); with
  `PSP_RBI_EMANDATE=true` the PSP asks the cardholder instead. After seven days the
  simulated network asks for a new authentication (decision 16). The budget and waiting flows have not run on a cluster. A lawyer or licensed partner must confirm the model.
- A real store must confirm a return with a signed credit note, as it signs its invoice; no store is connected yet, so only
  the simulated one does. Nor is a courier's own tracking service connected: the operator checks the number by hand, and the partner's claim
  against the store or its bank is made outside the platform.
  A price is watched in the operator's catalogue, not at the store itself.
- The escrow's money is at a simulated payment aggregator ("The payment aggregator, simulated", below); no licensed one is
  contracted.
- The partner agents are kept in the database `partneragent` (2026-12-24), their keys only as their security module sealed
  them. The agent PSP is a simulator and forgets at a restart; a partner that enrols again then gets a new agent and
  approves a new mandate.
- A buyer whose request finds no partner mandate (`no_mandate`) falls back to the exchange's simulated partner.
- Sign-in is email and password, with a passkey offered; the SMS one-time code of the reference app is not built, and
  the realm gives no phone claim, so the courier phone is entered with the address.
- Envoy Gateway 1.4 cannot take a bearer token and an OIDC session on one route, hence two hosts.
- The edge routes to pod addresses, bypassing waypoints, so `offermate-svc` and `offermate-web` admit the edge
  namespace at L4; their own checks (token at the edge, customer scoping in the service) carry the rest.
- Android: the app trusts only a CA given to the build (`DIFME_OFFERMATE_CA_PEM`); the platform verifier needs its Java
  side wired, which is not done; release signing is the owner's.
- Keys in the phone's hardware (built 2026-12-24, `edge/core/src/hardware.rs`; the other apps on the same core get them
  too): Android Keystore, StrongBox first and else the TEE; Apple's Secure Enclave. The app stores only their names, and
  the key that seals its files wrapped by one of them. An installation that began with the software store keeps it, since
  its credentials are bound to those keys. A phone that refuses (an unsigned iPhone build has no keychain) gets the
  software store, and the attestation says so. If the keys are gone, as when the files were copied to another phone, the
  old wallet's files are set aside and a new one starts. Tested against a stand-in chip and type-checked for both phones;
  CI's Android emulator checks that they are used, but its own key store is software: **no real chip has run it**. The
  keys' attestation certificates are not sent to a verifier.
- iPhone: CI's builds are unsigned: one runs on Apple's simulator only,
  and the `.ipa` needs the owner's Apple Developer certificate and profile before any iPhone installs it.

**The payment aggregator, simulated (built 2026-12-25).** `pa-sim` (services/scheme-sim, namespace `rails`) stands in for the
licensed payment aggregator that keeps the escrow. Its messages are DIFME's own, every answer says `simulated: true`, and
the exchange accepts no answer that does not.
- *Movements.* The exchange's escrow ledger still decides. Each movement it decides (a partner's deposit, a buyer's captured
  money, a task's fee or bond) is then collected into the aggregator's escrow, paid out of it or refunded from it, under
  the same id as the booking at the core bank, so a repeat moves nothing twice. The aggregator lets nothing out beyond
  what that collection brought in. An unreachable aggregator is asked again, also after a restart.
- *A deposit the partner's bank refuses* counts for nothing: the mandate has nothing to answer with, so it cannot win on it.
- *Reconciliation.* Every five minutes (every minute on our clusters) the exchange reads the settlement reports of
  yesterday, today and any day with something open, and compares each line and the balance with its own journal. A movement
  missing, unknown, different, reported twice or refused is a mismatch, kept through a restart until a later report puts it
  right. Alerts: `EscrowMismatch` (P1), and `EscrowNotCompared` when no report could be read for half an hour.
- *Still to do with a real one.* Its API, credentials and signed notices, the settlement delay of its bank, its fees and tax
  lines, and a person's screen for mismatches (today the exchange's log names them). `ci/live-buy.py` follows a purchase
  through the report and has the simulator misreport one amount; it has not run on a cluster yet.

**Amended 2026-12-25: the whole budget, two books, and a mandate's whole life.** The owner: every limit ADR-030 agreed and
every parameter the public Visa and Mastercard documents allow must be shown; what a person buys for themselves is managed
apart from what they buy as a partner; and a mandate can be followed and controlled from its signing to its end.

- *Limits.* The budget now also names stores, kinds of product, products, the least per order, the lowest rating, how
  often (a day, week or month) and a start date. Items in one order are always one. Each is in the signed
  `policy_constraints`; offermate-svc offers only what fits, and vc-mandate-svc compares the purchase with it again.
  Outside a limit the purchase needs the human's own approval. "Card network details" lists each limit
  by the networks' public names and says who checks it. Kind, product, rating and least saving are ours: no network
  checks them.
- *Names.* This replaces ADR-030's list where they differ. Mastercard's public draft 0.1 puts `mandate.` before its
  constraint names, has no constraint for a category and advises at most 30 days; our default stays 90. `recurringFrequency` isn't
  sent, because a budget allows no subscriptions. A "preferred" store was dropped: nothing could enforce it. These are not Mastercard's
  live agentic-token fields, which aren't public.
- *Two books.* "For myself" is the open mandate that the phone signs. "For other shoppers" is one mandate per
  partner card at the exchange. They are separate records with separate limits, so neither can use up the other.
- *Life.* Signed, approved with the card, paused, resumed, reminded three days before the end, ended or expired. Pausing and resuming are new
  signed surface actions (`pause`, `resume`): only the person's phone key can do either. While paused, vc-mandate-svc refuses every
  purchase with `paused`, the status list says SUSPENDED, and requests already waiting go on waiting without buying. Changing or renewing means signing a
  new mandate; a signed one is never edited. `GET /allowances` returns each one with its events and purchases.
- *Said plainly in the app.* A request lists the store's coupons and why each was or wasn't used. An order bought through the agent's
  browser says so (`browserCheckout`). One the agent had to leave to the person names what is needed (`needsYou`: sign-in, one-time
  code or bank) and opens the store. A visit through our link shows its way: opened, reported, confirmed.
- *Not covered.* The card's own mandate at the agent PSP stands while ours is paused; no payment starts because ours is
  checked first. The TLA+ model has no pause; a pause only takes permissions away. A partner's pause is a call from their signed-in session,
  not a signature by the phone. A partner's mandate shows its state, limits and results, but no dated history. No cluster run yet.

**What the aggregator's books and ours differ on (built 2026-12-25):** the operator console's Decisions page has an Escrow
tab (`GET /v1/exchange/escrow`): when the books were last compared, how many movements are on their way, and each difference
with whom it concerns and how much.

- A payout or refund the aggregator refused can be sent again once a person saw to why (`POST /v1/exchange/escrow/retries`):
  staff of the ops group, with a reason, after a second look; who and why is kept. It goes out under its own id, so it is paid
  once however often it is sent. Until now a refused payout stayed unpaid with nothing anyone could do in DIFME.
- A refused collection is not sent again: whoever was to pay was told that it failed, and pays anew.
- Every other difference closes by itself when a later report agrees. Nothing lets a person declare the books equal.

## ADR-043 — Agentic commerce engine on Hyperswitch: one integration, many sellers, one approval (owner 2026-12-24)

**Context.** The owner asked for an agentic commerce engine on our own Hyperswitch, after what Indian payment
aggregators published in 2026. Their public pages agree on the shape: a seller integrates once, its catalogue, price
and stock become reachable for shopping agents, an agent builds one basket across brands, and the customer approves the
payment on their own device. None of those pages says how one payment is divided among sellers. ADR-030 already gives us
the agent's credentials, `shop` one merchant's agent checkout, and ADR-040 the customer-approved account-to-account
payment. What is missing is the layer between many sellers and many agents.

**Decision.** `commerce-engine` (Go, `services/scheme-sim/cmd/commerce-engine`, `internal/commerce`; state in
PostgreSQL protocol).
1. **Sellers.** An operator registers a seller once. The engine makes the seller's own Hyperswitch merchant account and
   card connector, so the seller stays merchant of record. The seller pushes a numbered catalogue feed (full or delta)
   and works its orders over the same API. Product text is data from a third party: bounded, stripped of control
   characters, and labelled so for agents.
2. **Agents** use an MCP server (Streamable HTTP, JSON-RPC 2.0, no session): `catalog_search`, `product_get`,
   `basket_quote`, `basket_place`, `order_status`, `order_cancel`, `order_report`. Reading the catalogue is open; everything else needs a
   request signed by a registered agent (RFC 9421, Web Bot Auth), and an agent sees only its own baskets.
3. **One basket, one approval.** A quote fixes prices and reserves stock for 15 minutes. Then either:
   - **Card:** the customer approves one agent-PSP mandate that names every seller of the basket; the agent presents one
     single-use network credential per seller. The card schemes do not allow one transaction for several merchants
     (ADR-030), so there is **one Hyperswitch payment per seller**, authorised together and captured together: all
     sellers are authorised or every authorisation is voided.
     Each seller pays under an acquirer key of its own, derived from the platform's and bound to the seller's name; the
     acquirer sends that name to the network (ISO 8583 field 43), which refuses a credential made for another seller.
   - **Account to account (simulated rail):** one payment for the whole basket, to a payee made for that basket alone.
     The payee is new to the customer's intent, so ADR-040 holds it for their confirmation. The engine checks payee,
     amount, currency and state with the rail, takes a payment once, and divides it in a ledger whose entries always sum
     to zero: to each seller its part less the fee.
4. **Failure.** Payment and refund ids are chosen before the PSP is asked. The basket's state is the commit point
   (`PLACING → CAPTURING`, or `PLACING → VOIDING`); a sweep finishes what a crash interrupted. An answer that never came
   counts as unknown, not as a decline: the payment is looked up, and voided if it exists.
5. **What it never does.** It does not approve, ask for or store a PIN, passcode or card number; credentials pass
   through and are not logged. The delivery address is sealed by the security module and given only to the seller of a
   paid order.

6. **Paying the sellers** (account to account; a card sale is settled to the seller by its own acquirer). Customers'
   money waits in one escrow, the pooled account of a payment aggregator. A seller is paid its part of an order 7 days
   after delivery, once a day, to a reference the aggregator gave for its bank account: the engine takes no account
   numbers. In those 7 days the customer can report a problem through their agent; the order's money then waits until an
   operator has decided what goes back (in the back office, "Decisions & stores"; name and reason stay with the order). A payout is in the ledger under its own id before the rail is asked, so a lost
   answer is asked again and never paid twice; a refused payout returns to the balance. A refund after the payout makes the
   balance negative, and later sales make up for it first. The seller sees its balance, what of it is payable, and its payouts.

7. **Assistants that cannot sign.** A chat assistant that speaks MCP's sign-in (OAuth 2.1, PKCE, a resource indicator) has
   no key to register. An operator registers it with a name, redirect addresses and a budget. On a 401 it sends the
   customer to ADR-040's gateway, whose second authorization server is for such public clients; the customer approves the
   budget in the bank app. The bearer token lasts 5 minutes and opens this engine only, and a refresh token works once. The
   customer confirms **every** payment in the bank app, because a bearer token proves less than a signature. The
   engine asks for the payment itself and places the order as soon as it is confirmed, even if the assistant never comes
   back; a payment confirmed after the quote ended goes back. A customer's baskets are theirs and that assistant's alone.

**Rejected.** One card payment split by the processor: against the scheme rule above, and Hyperswitch supports split
payments only through some third-party processors. The engine as merchant of record: it would make DIFME the seller.

**Checked 2026-12-24** (local, PostgreSQL 16, race detector): 14 tests against the real Hyperswitch client with a fake PSP
and the real rail simulator: all or none, lost answers, a crash at each side of the commit point, late authorisations,
parallel quotes and placements, exact fee return, payouts by six sweeps at once, a payout refused or without an answer, and 40 random histories that must end with nothing held and a ledger
that sums to zero. Deployed by the profile `openfinance` (ADR-040, deployment); not yet run against a live Hyperswitch or
on a cluster, and `ci/openfinance-check.py` pays from the account only: a card credential needs a cardholder's passkey.

**Every seller has its own name at the network** (2026-12-25). The demo shop has its own merchant account (`difme_shop`)
and, like the marketplace's card checkout, holds only its own acquirer key: its name, bound to the acquirer's key. No
payment goes out under the platform's unnamed key, except the cluster checks' own probes. Local tests only, not yet run on a cluster.

**The shop's page has tools for a browser's agent** (WebMCP, a W3C community group draft, read 2026-12-25; our own
script, no library). `find_products`, `view_checkout` and `fill_delivery` are registered with the draft's
`window.toolManager`, or with `document.modelContext`, an earlier draft that Chromium has behind a flag. No tool pays or
touches a card field: a person presses Pay, or an agent pays inside its approved budget at the signed UCP endpoint. The
page can't be framed and runs only the shop's own script. Browsers offer the interface only on secure pages (https or
localhost), so the demo's plain-http address shows no tools. Checked in Chromium 159 through its own API and a stand-in
for `window.toolManager` (`ci/browser/shop-tools.mjs`); no browser we have implements the current draft yet.

**Bills** (2026-12-25, simulated billers). `biller_list`, `bill_fetch`, `bill_pay` and `bill_status` pay a biller from the
customer's account over the simulated rail. The billers (`internal/billsim`, served by `upi-sim`) are DIFME's own: every
answer says `simulated: true` and none of it is NPCI's or Bharat Connect's behaviour. The payee is the same every month for
one agent and one account with a biller, so the customer approves one monthly limit and the rail holds the agent to it;
the engine takes exactly the bill's amount. The payment is claimed before the biller is asked, under an id that follows
from it: a lost answer is asked again, and a refused, wrong or second payment goes back. The biller's money leaves the
escrow after its receipt. The account number is passed on and not kept, and one with 12 digits in a row is refused.
An assistant that cannot sign pays bills too (2026-12-25), but without a monthly limit: its customer confirms each payment in
the bank app, and the bill is then paid even if the assistant never comes back. The gateway makes one payment per payee for an
assistant's session, so every attempt has a payee of its own; one that was declined, or not answered, can be asked for again.
Tested locally with PostgreSQL and the race detector; `ci/openfinance-check.py` has the steps for a cluster, not yet run.

**Bills in OfferMate** (2026-12-25, simulated billers and rail, labelled so on the screen). The shopper names a biller and their
account with it, sees this month's bill and sets a monthly limit. They agree to it once, in their bank's app; from then on the agent
pays each month's bill for a year.
- *One permission per account,* because a permission on the rail names one payee: one payment a month, never above the limit. A
  bill above it isn't paid and the shopper is told. A new limit replaces the permission, and removing the account ends it at the bank.
- *`offermate-svc` is an ordinary client of the open-finance gateway* (ADR-040): the gateway's operator registers its public key
  (`GET /v1/operator/offermate/bank-client` tells it), requests are pushed, signed and DPoP-bound with the key in
  `hsm-offermate`. It can neither approve a limit nor answer the bank for the shopper.
- *Only who asked can finish.* The bank's app returns to `offermate.difme.local/bills`, where the shopper is signed in. The
  answer counts once and only for the shopper whose request it was, so nobody can be sent a link that makes them pay another
  person's bills.
- *Paid once.* What is about to be paid is written down before any money moves, and the bank's idempotency key follows from it.
  The account number and the bank's refresh token are kept sealed; a number with 12 digits in a row is refused.
- *Off by default.* Profile `offermate-sim` names the two services; the app shows bills once profile `openfinance` is there too.

Checked: the service's own tests, and one run of its client against the real gateway's classes in a test (request, approval,
payment, repeat, end). `ci/offermate-check.py` has the cluster step; not yet run. The simulated bank app must be
on a device that can open the web page it returns to.

**Open.** The network compares the name only for a credential that carries no merchant id. The shop's and the
marketplace's credentials carry the platform's id (`HYPERSWITCH`), which is the same for both, so between those two the name
is recorded with each payment but does not yet stop a credential of one at the other. Assistants register through an operator; client
metadata documents are not taken, because the gateway would have to fetch an address that a stranger names. An assistant on the
customer's computer may listen on 127.0.0.1, `[::1]` or localhost, on any port (RFC 8252), but the bank app must be on that same computer: an approval on
the phone can't return to it.
The engine's sellers have no pages of their own here, so only the shop's page has browser tools. Real billers need a licence and a member of the bill
payment network. Real payouts need a licensed payment aggregator, whose escrow rules
(settlement times, who may hold the money) then decide instead of our 7 days.

## ADR-044 — A website any company can put its name on (owner 2026-12-24)

**Context.** The platform is open source, so another company should be able to run it under its own name. The apps had a
place for that; there was no public website.

**Decision.** `website/` is a static site built by one script with no packages. One file, `brand.json`, holds the names,
logo, colours, links and legal details; the questions and services are in `website/content/`. The default brand is DIFME.
- The build refuses colours that are hard to read (WCAG 2.2, 4.5:1), links that are not `https:` or `mailto:`, and
  missing names. All text is escaped.
- The pages set no cookies, have no forms and load nothing from other sites; a Content Security Policy enforces it.
- A preview banner stays on until the operator removes it, and the legal page says what is not published yet.
- The savings example must follow the app's money rule; the test fails when they differ.

**As built (2026-12-24).** Six pages, `website/test.mjs`, and the `website` workflow, which keeps the built site as an
artifact. **Open.** It is not hosted anywhere; the operator publishes `website/dist`. English only.

**Amended 2026-12-26.** The site opens with the platform as a discovery and verification engine, which is also the execution
engine when it runs the agent itself. `solutions.html` lists the platform's own packs (`verticals/`) by where they are
offered: OfferMate has buy, book (with trip plans) and pay (recharges and bills, ADR-052); the others run on the exchange. Investing
and account opening are part of grow, in CrestMate (owner 2026-12-26, ADR-051). Before, grow, hold, check and others were described as something the packs don't do.
The consumer app has its own page (`app.html`). Eight pages.

## ADR-045 — The best price for a good product, worked out on the phone (owner 2026-12-24)

**Context.** The owner: the goal is the best price for a product at any store after discounts, coupons and promo codes,
with the shopper's own conditions (rating, how many people rated it), without a complex integration for each store. The
question was also whether a PWA inside the app's web view is the right architecture.

**Decision.**
1. **One web UI, a native shell.** The screens stay web code (Vue), used by the Tauri app and by the web build. A PWA
   alone is not enough: a browser does not let a page read another site, and it has no key in the device's TEE. The
   shell's Rust core does both. This keeps one code base and needs no store integration to compare prices.
2. **The comparison runs on the device** (`best.ts`). For each listing it tries every coupon and bank offer the store
   allows together and keeps the cheapest; the same product at different stores is matched by `model`. What the shopper
   searches and compares is not sent anywhere.
3. **A good product, not only a cheap one.** The shopper can set a least rating, a least number of ratings and a price
   limit. A rating from few people is pulled towards an ordinary 3.8, so 5.0 from three people does not beat 4.4 from
   thousands. There is no hidden score: the list is ordered by price or by rating.
4. **Prices come from, in this order:** the operator's catalogue (store and affiliate feeds under their terms); a store's
   own agent interface (UCP) where it has one; a page the shopper opens by its link.
5. **Reading a page is the shopper's act, on the shopper's phone** (`page.rs`). One page for each tap, only at stores the
   build names, only what `robots.txt` allows, a truthful User-Agent, no cookies or sign-in. Only the data the store
   publishes for search engines (schema.org JSON-LD) is used. There is no scraping from our servers, no crawling, no
   getting around a block, and no trying of coupon codes at a store's checkout.

**Amended 2026-12-24: live offers, stores inside the app.** The owner: finding the best price must be production ready, also
in the demo. Where these differ from the decisions above, these apply.
6. **A store can be opened inside the app** as a convenience. The page gets no bridge to the app. The shell looks at pages of
   that store's own hosts only: on a product's page it reads the name, price, rating, maker's code (GTIN, or brand and model
   number) and the bank offers printed there; on sign-in, address, checkout and payment pages it reads nothing. It never
   reads a form field, clicks or types. The one exception is a partner's own order on a bank's page (`otp.js`, ADR-042
   decision 16). A store whose rules do not allow this opens in the shopper's browser.
7. **Bank offers are read from the banks' own public offer pages** (`offers.ts`; SBI Card, Axis, Kotak, RBL and HSBC today),
   once when the app is built and then on the phone, at most once a day or when the shopper asks. `robots.txt` is obeyed;
   `DIFME_OFFERMATE_BANKS` names the hosts, and an empty value turns it off.
8. **An offer is counted only when it surely applies:** the discount, its cap and the least order are all stated, the dates
   fit, and it is not for selected products, one co-branded card, new customers, certain days or later cashback. Any other
   offer is shown with the reason, and lowers no price. Offers for instalments count only when the shopper says they would pay
   that way, and only with their own card. A selected-products offer counts once the store's page of that product shows the
   same bank.
9. **Each product the shopper opens is followed** on the phone: its price each time it was seen, and the same product at
   other stores, matched by GTIN with a right check digit, by brand and model number, or because the shopper says so.
   Another size or model is never matched by its name alone.
10. **Made-up and live data never mix.** A product marked "Example" uses example offers only; a real one uses live offers only.
11. **The same reader serves the backend** (`offer-feed`): one small service reads the banks' offer pages (decision 7, not the
    stores') once a day and `offermate-svc` fetches the result, so nothing new may call `offermate-svc` and no shopper's data
    reaches the feed. The agent counts only offers without any condition; the operator's own word on a bank at a store wins
    over the bank's page; an offer ends on its date, and three days after it was last read. Never with the sample catalogue.
    Off by default: the operator checks the banks' terms, names the banks (`OFFER_BANKS`) and sets `OFFERMATE_OFFERS_URL`.

12. **Delivery counts** (2026-12-24). What a store charges to deliver is read from the shipping data on its product page
    (schema.org `shippingDetails`: rates for India, the highest of them, as the shopper's place isn't known). Stores are
    ranked, and the shopper's price limit is kept, by price plus delivery. When the page doesn't say, the app says so and adds
    nothing.
13. **The agent pays the total the app shows** (2026-12-24). The operator's catalogue carries each store's coupons (code,
    amount or percentage with a cap, minimum, category, and whether the store takes it together with a card offer) and each
    product's delivery charge; a shopper's link carries the delivery charge its page states. `offermate-svc` tries every
    coupon with the ways the shopper could buy and uses the one that makes the cheapest way cheaper. A bank offer is worked
    out on the price after the coupon, never on delivery.
    - **Own card**: the approved amount is price − coupon − bank offer + delivery. The code goes in the store's UCP checkout
      (`discounts.codes`). The agent still pays only when the store's total equals the approved amount, so a code the store
      doesn't take, or a delivery charge the catalogue missed, ends the purchase unpaid.
    - **Exchange**: the intent's list price is what the store asks for the order (price after the coupon, plus delivery), so
      the card hold, the partner's payment and the shopper's price all include both. The discount in basis points is worked
      out against that amount. The partner's agent gets the items (the store's product id, or the page of a shopper's
      link) and the code with the purchase order (`items`, `discountCodes`), since without the code the store would ask for
      more than the order's amount. The exchange passes them on and keeps neither. Agents hosted by DIFME charge the
      simulated store by amount and don't use them.
    - A coupon that can't be used with a card offer is shown in the comparison but not bought with: every way the agent buys
      rests on a card offer. Coupons on a shopper's own link aren't applied, as nobody has confirmed them.

**Amended 2026-12-25: simulated stores and banks; stores' own feeds.** Profile `offermate-sim` (namespace `sample-market`, one small
binary) serves made-up stores and banks, each labelled simulated, so that offers and prices can be tried where they change:

| Simulated | How it publishes |
|---|---|
| Maple Sample Store | a JSON product feed, and structured data in its pages; guest checkout |
| Harbour Sample Store | CSV feeds of products and codes; a checkout with a field for a code |
| Cedar Sample Store | plain pages, and a `robots.txt` that refuses; a sign-in wall |
| Quartz Sample Store | a JSON feed; its checkout asks for a one-time code |
| Sample Bank North, South, West | offers on linked pages; on one plain page; behind a `robots.txt` that refuses |

- Prices change every hour of the market's clock, which an operator inside the cluster can move (its control port has no Service).
- *Decision 11 changes:* the backend's reader now also reads products and codes, but only from a feed a store publishes for that
  purpose, never from its product pages. A feed's price and codes win over the operator's catalogue while they are fresh. A
  `robots.txt` that refuses is obeyed.
- The reader takes either live banks (`OFFER_BANKS`) or the simulated market (`OFFER_SAMPLES`) and refuses to start with
  both. Outside the simulator the live sources stay the default, as they were.
- An operator loads the simulated stores: the catalogue at the control port (`GET /v1/catalogue`) goes to
  `PUT /v1/operator/offermate/catalog`. The profile is not part of the overlays for real sites.

Checked by reading the running simulator with the built feed; `ci/offermate-check.py` has the cluster steps, not yet run.

**Why not scrape stores from a server.** Large stores forbid it in their terms and block it. Courts have looked at who is
accessing the store: public reports on a 2026 US case say an appeals court lifted an order against a shopping agent
because the user directed it. That is one case, in another country, and not finished; decision 5 stays on the careful side
of it.

**As built (2026-12-24).** Decisions 6–10 in the demo app: 21 live offers were read from the five banks on that day. The engine (checked against a try-everything search on 400 random cases), the compare screen,
the page reader (its rules tested; one store page read live from a development machine), ratings and `model` in the
catalogue and API. When a shopper asks in words, `offermate-svc` takes the store where the product costs least. The demo
APK runs all of it without a server.

**Open.** Feeds from real stores need the operator's affiliate accounts. A product is compared only with stores
where the shopper has opened it. The backend knows no categories or selected
products, so few live offers count there (3 of the 21 read on 2026-12-24). The feed has not run on a cluster yet. Several large banks' offer pages could not be read and are missing; the store's own page
often shows their offers. A bank can change its page, and then its offers drop out rather than being guessed. Store terms differ, so the operator should review
`DIFME_OFFERMATE_STORES` and `DIFME_OFFERMATE_BANKS` with a lawyer; an empty value turns reading off.

## ADR-046 — Being paid by stores: a click id, not a web view (owner 2026-12-24)

**Context.** The owner: OfferMate should also be able to act as an affiliate of stores and marketplaces, and a store must
be able to know that a purchase came from OfferMate. Is a PWA in a web view needed for that?

**What the survey found.** Cashback and affiliate apps all rest on the same thing: the app sends the shopper to the store
with a *click id*, and the store (or its affiliate network) later reports the order for that id, server to server. It is
pending first, and confirmed after the return period or rejected if the order is returned. The browser's cookie only
carries the id between the landing page and the order. Two things are new with agents: an agent that checks out by API
leaves no click, and some programmes forbid what an agent does. Both open checkout protocols now have a field for the first:
UCP `attribution` ("the same parameters platforms communicate via URL query parameters") and ACP `affiliate_attribution`.

**Decision.**
1. **No web view for tracked visits.** A web view has its own cookies, so the shopper is not signed in there and the store's visit can be
   lost; it also has the shopper type a store password inside our app, and some programmes forbid it. The app opens the
   tracked link in the shopper's own browser (`open_store`), only to the stores and link hosts the build names.
   Stores opened inside the app (ADR-045, decision 6) are for looking and comparing, and carry no tracked link.
2. **Two ways a purchase is attributed**, with the same random 128-bit click id, which says nothing about the shopper:
   the shopper buys at the store (`POST /v1/offermate/referrals` makes the tracked link); or the agent buys at a store with
   UCP, and the id is in the checkout's `attribution`. The second only where the operator's agreement covers orders an agent
   places (`agentOrders`). What a checkout says is fixed when the order is made, so a retry is the same request.
3. **The store's side** reports to `GET /v1/referrals/{network}/postback` with its own key. A report is tied to a click sent
   to that network, is idempotent, and only moves pending → confirmed → rejected. It moves no money: the operator checks
   `GET /v1/operator/offermate/referrals` against the network's statement.
4. **The shopper is told** which stores pay, that they pay the same, and that it never changes the order of the list. The
   comparison does not read `earns`. What an agreement pays is not in the shopper's catalogue.
5. **Off by default.** The sample catalogue has no agreements. An operator adds one for each store only after reading its terms.

**Terms that matter.** One large marketplace's Indian programme, read on 2026-12-24, does not allow its links in mobile apps,
any rebate or cashback to buyers, orders placed on behalf of someone else, or price tracking. So for such a store there is no
affiliate income in this app, neither for the shopper's visits nor for the agent's purchases, without a separate written
agreement. Purchases on the exchange route (a partner's card) are not attributed at all: the partner's agent places them for
another person.

**As built (2026-12-24).** `Referrals`, two tables, the postback route at the edge, the demo shop keeping the attribution it
is given, the app's "Buy it at …" and its list of visits. `ReferralsTest` covers tracking, forged and repeated reports, and an
agreement that ends between an approval and the payment.

**Amended 2026-12-24: signed reports, each network's own words, statements.**
6. **A network is configuration** (`Networks`, `AFFILIATE_NETWORKS`): the names of its parameters, of its statement's columns
   and of its states. A profile that is incomplete or has no key stops the service at start.
7. **Reports can be signed:** an HMAC-SHA256 with the network's key over the query as sent. Then the key never travels, so it
   is in no URL and no access log, and a key sent in place of a signature is refused. A replay changes nothing.
8. **The operator can load a network's statement** (CSV, `POST /v1/operator/offermate/referrals/{network}/statement`): for
   networks that send no reports, and to find what a report missed. It lists the lines that don't agree. No money moves.

**Amended 2026-12-25: cashback, partners' purchases, a simulated network.**
9. **The shopper's share** (`cashbackPct` in the operator's agreement with a store; none by default, as some programmes forbid it). It
   comes only from a commission the network has confirmed, in a ledger of its own (`om_cashback`), written in the same
   transaction as the report: `EARNED` on confirmation, `REVERSED` when the order is returned, `ADJUSTED` when the commission
   changes. Entries are only added. The share is fixed when the visit starts. The app shows the balance and its entries;
   before the confirmation it shows none.
10. **Purchases on the exchange route can be attributed** (`exchangeOrders`, off by default), which replaces the last sentence under
    "Terms that matter": only where the operator's agreement covers an order that another person places. The partner opens the
    tracked page; the click id names the order to nobody but us.
11. **A simulated network** in profile `offermate-sim` (ADR-045, amendment 2026-12-25): it gives tracked links, records the
    click, learns of the order from the simulated store and sends signed reports (tracked, validated, declined after a return) in
    its own words, and a monthly statement, which can be made to disagree. `ci/offermate-check.py` follows one purchase from the
    visit to the return, with a forged and a repeated report; not yet run on a cluster.

12. **Cashback is paid out, on the simulated rail** (`Cashbacks`, `OFFERMATE_PAYOUT_URL`, off by default). The shopper gives their own
    UPI ID, which is kept sealed and shown masked; one that could be an identity number is refused. The withdrawal is written
    down, and off the balance, before the rail is asked, and its id is the rail's idempotency key: a payment whose answer is lost
    is asked for again and paid once. Only the rail's own refusal gives the money back. One is on its way at a time, from ₹10,
    and at most ₹20,000 from 1 April to 31 March (`OFFERMATE_CASHBACK_YEAR_MAX_MINOR`) until the operator's tax adviser has said how
    larger amounts are treated. An order returned after its cashback was paid leaves the balance below zero, and later cashback
    makes up for it first. OfferMate reaches one port of the rail, which pays from OfferMate's own account and does nothing else.
    `GET /v1/operator/offermate/cashback` gives the operator what is owed, on its way and paid.

**Open.** Paying real cashback needs a payout partner behind the same port, tax advice and the programme's consent. No real network or store has been connected: each needs the operator's account, its link format and its key. A
network that signs in another way than decision 7 needs a small addition. Where a network can neither sign nor send a header,
its key is in the URL and so in the access logs. If the store's own app opens instead of the browser, tracking depends on
the store.
Consumer-protection wording for the disclosure needs a lawyer's look.

## ADR-047 — One concierge for every payment, and partners who earn in the areas they choose (owner 2026-12-25)

**Context.** The owner: the shopper's agent should find the best offer across shopping, groceries and medicines, tickets,
dining, trips, rides, recharges and bills, with the four ways to pay ADR-042 has (own card, a buying partner's card, a card
to add, a price to wait for) wherever they fit; and a buying partner should be able to earn from the same areas.

**Decision.** Everything stays one purchase: a catalogue product, offers, the budget, the exchange, escrow, a signed proof.
What differs is what the shopper adds and which ways fit. Where an older decision says OfferMate only buys goods from
stores, this one replaces it.
1. **Bookings** (flight, train, bus, stay, movie, dining, ride). A product with `booking`; the request adds the day, the
   people and, for a stay, the nights, and the whole price is worked out before offers are compared.
   - A buying partner books only when the money can still be held at the end of it: it starts at least 3 hours and at
     most 6 days from now, and the store can take the booking on the partner's phone. The partner sees the name and phone
     number, never the home address.
   - **Trains are compared only.** Railway rules don't let one person's account sell to others, so the shopper books.
   - The proof is the site's signed record that it took place, through the same signed event port as a delivery.
   - A trip plan is several purchases, each inside the budget by itself. If one can't be booked, the others stay.
2. **Recharges and bills** (mobile, DTH, broadband; electricity, gas, water). A product with `bill`; the request adds the
   number and, for a bill, its amount. There are three ways to pay: a bill has one price, so the agent refuses to wait.
   - The number is sealed for its shopper and request. Runs, orders and notices show its last four characters. The buying partner who
     has started the payment sees it, and the agent's browser when it pays; the exchange never does.
   - A 12-digit number is refused, so that nobody can leave an Aadhaar number here.
   - Card bills, loans and rent are left out. Monthly bills from the bank account stay with the open finance rail (ADR-040).
3. **Medicines** are health goods anyone may buy. Prescription medicines are never in the catalogue.
4. **Areas.** Eight: `shopping`, `quick` (groceries, medicines), `travel`, `stay`, `outing` (movies, dining), `ride`,
   `recharge`, `bill`. A partner's card budget may name the ones it earns in. OfferMate puts them in front of the
   partner's own rules as one more rule on the new order attribute `area`, so the exchange holds it at every bid. An
   auction that doesn't say its area is refused for such a partner. The partner's card mandate names the areas
   too (`merchantCategory`), with the most one order may cost and one item an order, so the card's approval page, the
   agent's payment service and the network all have the same limits; the app lists each by the networks' own names.
5. **Reports.** What was spent, saved and earned a day, by store and by mandate, with a statement to download, worked out on
   the phone from the person's own orders. Every mandate shows its life: signed, card approved, in use, end.

The FR-02 "book it for me" pack stays: it asks providers for quotes, while this buys a published price.

**Open.** The sites in the app are examples: a booking, recharge, bill or pharmacy site needs an agreement, and its checkout or
API set up by the operator. Rides and food over ONDC need the operator to join the network as a buyer app. The cluster
check does not cover bookings and bills yet.

---

## ADR-048 — Talking to OfferMate, heard on the phone (owner 2026-12-25)

A person can speak to the app instead of typing. Their phone does all the listening: no server hears them, and no licence
beyond the OSI ones is needed.

**Decision.**

1. **The engine is whisper.cpp (MIT), compiled from source into the Tauri shell** through `whisper-rs` (Unlicense), behind the
   Cargo feature `voice`. OfferMate's Android build turns it on; every other build answers that it can't hear, and the app
   then shows no microphone. A hosted speech service, or a kit made for another app framework, would send the voice away or not fit the shell.
2. **One download, when the person turns voice on**, from a fixed revision, kept only if its SHA-256 is the one in the code, and
   checked again each time it is loaded. English uses the `base` model (57 MB). Hindi, and Hindi mixed with English, uses `small`
   (181 MB) and is written down in English. The person can remove it.
3. **The sound stays in memory** until it is words, 15 seconds at most, and is never written to storage or sent. The page can
   only hand over a recording and get text back.
4. **Words become one of a fixed list of steps** (`commands.ts`), by rules, not by a model: open a store or a page, a booking, a
   recharge or a bill, the budget with the limits as said, reports, or a product to look for.
5. **Voice never approves.** Approving, paying, signing, codes, sharing an ID and raising a limit aren't in the list; asked for one,
   the app says it needs their finger. Spoken limits fill the same page to check as typed ones, and are signed there.
6. **It shows what it heard.** Going to a page happens by itself after a moment, and the person can change the words first. A
   request the agents could buy waits for a tap, since inside a budget they may then buy without asking.
7. The microphone is asked for the first time the person taps it, and only OfferMate's own page gets it: a store's or bank's page
   opened in the app is refused.

8. **It answers aloud (2026-12-25),** in the voice the phone already has, since the good open voices we found bring in a GPL
   library. Only a voice that is installed and needs no network is used, so the answer stays on the phone; an Indian English one
   when there is one. It says the line that is on the screen, to somebody who spoke, never into its own microphone, and not on
   silent or over a screen reader. The person can turn it off.

**Open.** The answers haven't been heard on a phone yet. Listening is tested so far on clear synthetic speech; real voices, street
noise and slower phones are still to be measured. iPhone builds don't have either yet.

**Android wake-up (2026-12-25).** The window library's Android event loop (tao 0.35) loses a wake-up that arrives together
with a phone event, so the answer to "can this phone listen?" could wait for the next native call and the microphone stayed
hidden. After each turn of the loop that took in no message of ours, a helper thread now sends one (`nudge` in
`edge/app/src-tauri/src/lib.rs`, Android only). The emulator walk opens the voice sheet right after sign-in to hold this.

## ADR-049 — Partners get half a second to bid (owner 2026-12-25)

The sealed-bid auction for a purchase was open for 50 ms, a number from the product document. The owner asked what is
realistic. A bid has to cross the internet, be priced by the partner's agent and come back. In 50 ms only a program next to
the exchange manages that, so partners' own agents would lose to the bids the exchange places for them.

**What others give.**

| Who has to answer | Time | Source |
|---|---|---|
| Options price auctions (US exchanges) | 100 ms to 1 s | exchange rules filed with the SEC |
| Auctions for retail share orders (SEC proposal, 2022) | 100 to 300 ms | SEC fact sheet, release 34-96495 |
| Periodic share auctions in Europe | up to 100 ms, random end | Cboe Europe |
| Advertising auctions | 80 ms to 1 s, network time included | Google Authorized Buyers |
| Digital-asset quote networks, over the internet | 250 to 500 ms | published maker rules |
| Cab drivers, who are people | 10 to 20 s (Uber); 22 to 60 s a batch in Namma Yatri's test settings | their own pages and code |
| ONDC ride messages | 30 s in the examples; 120 s where drivers bid | TRV10 2.1.0 draft |

The first five are auctions or quotes between programs, as ours is. The last two wait for a person.

**Decision.**

1. **The window is 500 ms** for "Buy it for me" and "Run it for me". The settings take 100 to 1,000 ms; less was
   allowed before, so the API is version 5.0.0. The buyer doesn't notice it, and an agent anywhere in India
   has time for the network and its own pricing. An operator can set 100 to 1,000 ms; less isn't accepted any more.
2. **Speed is scored over the same 500 ms**, so a partner a few milliseconds nearer gains next to nothing.
3. **No person is asked inside the window.** Partners approve a budget beforehand and their agent bids within it. Asking people to
   accept each order, as cab apps do, would be a separate round of 15 to 30 seconds; it isn't built.
4. Areas where outside companies quote (bookings, rent, checks) keep their 1 to 5 seconds. Tasks keep their minute.

**What it costs.** Each area holds 4,096 open auctions at a time, so it can start about 8,000 a second, a tenth of before.

## ADR-050 — OfferMate asks for taps, not typing (owner 2026-12-25)

The owner found the Android app looking like a school project: boxes out of line, web form fields, and a demo that made
people type an address and a number. We looked at how leading money apps lay out their screens. Tested at the larger text many
phones use, our tiles and buttons ran out of their cards.

**Decision.**

1. **Everything starts chosen.** The budget opens as finished limits (₹25,000 an order, ₹75,000 a month, 90 days), with the card
   and address picked; one tap raises, lowers or changes each. Days, cities, people and spending caps are tapped, not typed.
2. **The demo is filled in** for a made-up person, from the phone number to a bill. In the real app a second address starts from
   the first, and a recharge from the phone number on it.
3. **Consent is never pre-chosen.** Signing a budget, the card's passkey, sharing an ID and accepting the partner's notice still
   take the person's own tap.
4. **One look:** one typeface, white cards on soft grey, black pill actions, orange for accents, the money left on top.
   Explanations sit behind a tap.
5. **It holds at larger text.** No row may run out of its card at 125 % on a 360-pixel phone; the emulator walk also takes a
   picture at 130 %.

## ADR-051 — The bank app is called CrestMate (owner 2026-12-26)

Renamed the same day: it was first called GrowMate, which others already use and have registered.

The app that carries out "grow it for me" (FR-05) needed a name of its own beside OfferMate. The bank app has accounts,
mutual funds, account opening and work given to the exchange.

**Decision.**

1. **CrestMate is the product name** a person sees: the app's label, window, home and sign-in screens, and the website. Older
   ADRs say "the bank app"; that is CrestMate.
2. **Nothing technical changes.** The app ids (`dev.difme.edge`), the sign-in client `difme-bank-app`, its redirect, `/bank/v1`
   and the `bank-apk` workflow keep their names, so installed apps update and sign-in still works.
3. **The bank is not the app.** The simulated bank that holds the accounts stays "DIFME Bank", and the engine stays DIFME ("Ask DIFME").
4. The website takes the name from `brand.json` (`growProduct`), so another company sets its own.

**Checked.** No CrestMate in a public copy of the Indian trademark listing, the Indian app stores or a web search. The word
"Crest" alone is used by several firms, some in investment.

**Open.** A lawyer's clearance of both names, OfferMate and CrestMate, and their filing (classes 9, 35, 36, 42), before
either is used in public.

## ADR-052 — "Pay it for me" is a solution of its own (owner 2026-12-26)

Recharges and household bills were counted under "buy it for me". They differ where it matters:

| | Buy | Pay |
|---|---|---|
| What the person gets | An item, delivered | A debt or a plan settled |
| Price | Compared, and worth waiting for | One price, often with a due date |
| Proof | Delivery | The biller's confirmation |
| Afterwards | It can be returned | Nothing to return |
| Repeats | Seldom | Every month, inside a limit agreed once |

**Decision.** "Pay it for me" is the tenth solution, solved by OfferMate: mobile, DTH and broadband recharges; electricity,
gas and water bills; monthly bills from the bank account (ADR-040, ADR-043). Card bills, loans and rent stay out (ADR-047).
The run's own steps, the app and the website name it so. This replaces ADR-044's amendment where that put them under buy.

**Its own waits (owner 2026-12-26).** A buying partner is repaid, and their earning released, one day after the biller
confirms the payment. `verticals/fr01-buy/vertical.yaml` states it under `settlement.areas` for `recharge` and `bill`. The
exchange takes the area from the intent recorded when the auction opened, so nobody can change it later and it survives a
restart. The day starts at a signed proof, as a delivery does. Everything bought keeps 7 days for a dispute and 10 for a
return, and the operator's return-window setting applies to those only. The partner notice says so (a new version, so it is
accepted again).

**Not a separate pack.** A partner approves one card budget for every area they choose. A second pack would ask for a
second budget and deposit, for the sake of two numbers.
