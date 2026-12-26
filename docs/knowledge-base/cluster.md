# Cluster: k3d in Codespaces

### Pods can't reach the API service (`10.43.0.1`), CoreDNS / local-path / metrics-server crash
- **Root cause:** Cilium's full eBPF kube-proxy replacement doesn't work reliably inside Kubernetes-in-Docker. Host-network pods in particular can't reach ClusterIPs.
- **Fix:** Codespace runs Cilium **alongside k3s kube-proxy** with iptables masquerade (`deploy/platform/kube-system/cilium/values.yaml`, ADR-013). RKE2 clusters keep full kube-proxy replacement.
- **Prevention:** don't re-enable `kubeProxyReplacement` in k3d. Four variants were tried: legacy host routing, cgroup root, node entrypoint mounts, BPF masquerade. All failed or regressed.

### `BPF masquerade requires NodePort`
- **Root cause:** `bpf.masquerade: true` needs kube-proxy replacement's NodePort support.
- **Fix:** `bpf.masquerade: false` whenever kube-proxy replacement is off.

### Pods can't resolve DNS (CoreDNS → `172.18.0.1:53` i/o timeout)
- **Root cause:** k3d points nodes at the Docker gateway and relies on an iptables redirect that only covers node-originated traffic, not pod traffic.
- **Fix:** `K3D_FIX_DNS=0` plus k3s `--resolv-conf=/etc/difme/resolv.conf` (`deploy/bootstrap/k3s-resolv.conf`, mounted by `make cluster`).

### YugabyteDB crash loop: `Required ulimit values too low … open files 1024`
- **Root cause:** k3d node containers inherit Docker's default nofile limit.
- **Fix:** `options.runtime.ulimits` nofile 1048576 in `deploy/bootstrap/k3d.yaml`. Kafka and Cassandra need it too.

### Pods sit in `ContainerCreating` for 10+ minutes; dependants crash-loop meanwhile
- **Root cause:** large images (YugabyteDB ~2 GB, Temporal, FoundationDB) were downloaded serially, and again after every cluster rebuild.
- **Fix:**
  - Persistent pull-through caches (`make registries`) for docker.io, ghcr.io, quay.io and registry.k8s.io survive `make destroy`.
  - `make prefetch PROFILE=…` (run by `make up`) pre-pulls images 3 at a time with retry and exponential backoff.
  - The kubelet runs up to 3 parallel pulls.
- **Prevention:** add new images to manifests normally; prefetch discovers them from the rendered manifests.

### Node load average 38 on 4 cores, SSH timeouts, everything `Progressing` at once
- **Root cause:** `make up PROFILE=core` ran while the base profile was still converging, so 23 apps synced simultaneously (a thundering herd of image pulls, CRD installs, webhooks and Argo CD diffs).
- **Fix:**
  - `ci/up.sh`, run by `make up`, waits for already-deployed apps, then applies a profile **wave by wave**, waiting for each wave to be healthy.
  - Argo CD concurrency is sized for a small node (`controller.status.processors=6`, `operation.processors=3`, `kubectl.parallelism.limit=4`).
- **Prevention:** never apply several profiles back-to-back without waiting; `make up` enforces it.

### `gh codespace ssh` fails: no SSH server
- **Fix:** the `ghcr.io/devcontainers/features/sshd:1` feature in `.devcontainer/devcontainer.json`.
- **Note:** a rebuild uses the repo copy already inside the Codespace, so a devcontainer change needs a new Codespace (or `git pull` first).

### Post-create stopped half-way; several CLIs missing
- **Root cause:** `set -e` plus one failed download (the pinned Trivy release asset).
- **Fix:** every tool installs independently (`step` wrapper), and Trivy runs from its pinned image.

### TigerBeetle OOM-killed at 1.5 GiB
- **Measured:** about 2.1–2.3 GiB RSS at 0.16.78 regardless of cache flags. It allocates statically, and its 1 GiB journal dominates.
- **Fix:** lean caches (`--experimental --cache-grid=128MiB --cache-accounts/transfers=32MiB --cache-transfers-pending=16MiB`, saves ~200 MB) and a 2.5 GiB limit.
- **Also:** no `IPC_LOCK` capability; it violates baseline Pod Security and isn't needed.

### Default-deny blocked operators and cross-namespace flows
- **Root cause:** the generated CiliumNetworkPolicy allowed only same-namespace traffic and DNS.
- **Fix:** also allow the kube-apiserver and traffic between DIFME namespaces (`difme/workload-type` label). The mesh adds per-identity rules on top.

### Kong pod stuck at 1/2 Ready
- **Root cause:** Kong's ingress controller lacked RBAC for the Gateway API resources it auto-watches.
- **Fix:** Kong runs DB-less from its static config, so the controller is disabled (lighter too).

### db-init: `/sql/init.sql: No such file`
- **Root cause:** the Job never mounted its ConfigMap. Caught only at runtime, because a dry run doesn't execute containers.
- **Prevention:** check `volumes`/`volumeMounts` whenever a configMapGenerator is added.

### YugabyteDB: "Write to tablet rejected … insufficient disk space"
- **Symptom:** db-init failed, and so did every role/database creation behind it (Temporal: `role "temporal" does not exist`).
- **Root cause:** the Codespace's 32 GB persistent disk was 92% full. 14 GB of it was container image layers inside the k3d node, which are re-fetchable and already stored a second time in the registry caches. Real volume data was 1.2 GB.
- **Fix:** `make cluster` bind-mounts the node's containerd store on the large ephemeral disk (`/tmp`, 118 GB). PVs and registry caches stay persistent; after a Codespace stop, layers re-pull from the local caches.
- **Prevention:** `df -h /` belongs in every "why is X failing" check; databases refuse writes well before 100%.

### k3d create hung at "Starting node server-0"
- **Symptom:** kubelet exited with `unknown flag: --max-parallel-image-pulls`.
- **Root cause:** `maxParallelImagePulls` is a KubeletConfiguration field, not a flag. The setting was added after the last cluster creation, so it was never exercised.
- **Fix:** a kubelet drop-in, `deploy/bootstrap/kubelet-difme.conf`, mounted into `/var/lib/rancher/k3s/agent/etc/kubelet.conf.d/` (k3s ≥ 1.32).
- **Prevention:** bootstrap changes aren't validated until a cluster is created; recreate after changing them.

### Long jobs died with the SSH session
- **Root cause:** `gh codespace ssh` drops after long idle periods, killing foreground `make` runs.
- **Fix:** start long jobs with `nohup … &` in the Codespace and poll the log instead.

### Non-root pods: `exec: "/coredns": stat /coredns: permission denied`
- **Symptom:** CoreDNS and Hubble crash-looped, while root pods (Cilium) ran fine. This appeared after moving the containerd store to `/tmp`.
- **Root cause:** Codespaces' `/tmp` carries a default ACL, so new directories come out `drwxr-xrw-+` (no traverse for others), and non-root containers can't reach their image layers.
- **Fix:** `make cluster` recreates the image directory, clears ACLs (`setfacl -R -b -k`) and sets `chmod 755` before k3d starts.
- **Prevention:** a `+` in `ls -ld` means an ACL is in play; check it whenever a bind mount comes from a new host path.

### Containerd store on `/tmp`: abandoned after 2 attempts (time-box)
- **What happened:** moving image layers to the 118 GB ephemeral disk broke every non-root pod (`stat /coredns: permission denied`). `setfacl` isn't installed in the Codespace, and `|| true` hid that, so the inherited default ACL was never cleared.
- **Decision:** revert to the persistent disk and bound usage with kubelet image GC (70% → 60%) plus eviction thresholds instead. It's simpler, with no special host setup.
- **Lesson:** never `|| true` a step the fix depends on. Fail loudly, or check the result (`ls -ld` shows `+` while an ACL remains).

### Core profile, first live run: four failures found together
- **Quarkus services crash:** `/tmp/vertx-cache: Read-only file system`. Our mutate policy sets `readOnlyRootFilesystem`. **Fix:** a 64 Mi disk-backed `emptyDir` at `/tmp` in the service template.
- **Temporal schema:** `permission denied to create database`. db-init owns database creation and the role has no CREATEDB. **Fix:** `schema.createDatabase.enabled: false`.
- **flagd blocked by `restrict-registries`:** the rule ported from Gatekeeper (ADR-015) lacked the upstream allowlist. **Fix:** explicitly allow pinned upstream images, plus `docker.io/library/*` as before.
- **Kyverno reports controller OOMKilled at 128 Mi:** **fix:** limit 320 Mi, to be refined from the baseline.
- **Lesson:** a policy port must be checked against every live workload it matches. Server dry runs of the policy alone pass, so dry-run the *workloads* against the new policy as well.

### Codespace restart: the whole cluster down, pods stuck `Unknown`
- **Trigger:** the Codespace stopped on its idle timeout and restarted. The k3d node came back with a new IP (172.18.0.6 → .3).
- **Root cause:** `install.sh` pinned Cilium's `k8sServiceHost` to the node IP at install time, so the agent kept dialing the old address. No CNI means no pod starts, and Kyverno's fail-closed webhooks then blocked everything else.
- **Fix:** `k8sServiceHost: 127.0.0.1` (single-server; agent and operator use the host network). One value in the Cilium values file serves both Helm bootstrap and Argo CD. Their earlier disagreement was the cause of the `cilium` OutOfSync flapping.
- **Recovery:** after the CNI is back, force-delete `Unknown`/`Error` pods so controllers recreate them, starting with `security` (Kyverno).
- **Prevention:** never bake an IP that can change into config. Also raise the Codespace idle timeout (account setting, up to 240 min) so long background jobs don't lose their host.

### Disk: 32 GB root vs 118 GB /tmp (measured 2026-11-18)
- Codespace root (`/`, `/workspaces`) is 32 GB; `/tmp` is a separate ~118 GB ephemeral disk (emptied on Codespace restart).
- At ~86% root use the kubelet (nodefs 8% threshold) evicted pods; they restarted, re-pulled and refilled the disk — an eviction loop that also killed Temporal's schema Job midway (half-migrated DB).
- Each image existed three times: registry cache (~4.9 GB), containerd content (~2.3 GB), unpacked snapshots (~6.2 GB).
- Fix: registry pull-through caches are bind mounts under `/tmp/difme-registry/` (pure caches, safe to lose). Node containerd stays on root (moving it to /tmp broke non-root pods earlier).

### Long jobs without the client computer (2026-11-18)
- `bash ci/bg.sh NAME cmd…` runs a job under nohup in the Codespace. A keep-alive (`gh codespace ssh` to itself every 4 min) runs only while the job does, so the 60-minute idle timeout can't stop it midway, and the Codespace still idles out normally afterwards.
- Needs a one-time `gh auth login -s codespace` inside the Codespace; the default Codespace token has no `codespace` scope.

### Containerd store on `/tmp`: resolved (2026-11-18, third approach after the time-box)
- **Root cause (known):** `/tmp`'s default ACL (`default:other::rw-`, no traverse) is inherited by new directories, so non-root containers can't reach their image layers.
- **What changed:** install `acl` (`setfacl` was missing before, and `|| true` hid that), then clear the ACL on `/tmp/difme-containerd`. Verified on a throwaway cluster: CoreDNS and a non-root (uid 1000) busybox both run.
- **Restart case:** a Codespace restart empties `/tmp`, and Docker recreates the bind source with the bad ACL. `postStartCommand: ci/image-disk.sh heal` fixes the ACL and restarts the node; images re-pull from the registry caches, or from upstream if those were wiped too.
- **Gain:** about 8.4 GB off the 32 GB root disk (core alone), which leaves room for the streaming and observability profiles.

### Root disk filled to 95%, eviction storm (found 2026-11-18)
- **Main cause: SeaweedFS reserved disk.** With `-master.volumeSizeLimitMB=1024`, each new volume reserved about 1 GB on disk. The default collection got 7 volumes and the RisingWave bucket 13 more, so about 21 GB was reserved for a few KB of data. Fix: 64 MB volumes and `-master.volumePreallocate=false`. Check a store's real disk use with `du`, not file sizes.
- **Smaller cause: Docker build cache.** Trial image builds and Trivy left 2.8 GB of cache and about 1 GB of images on the root disk. Rule: after any local build or scan, run `docker builder prune -af && docker image prune -f`. Prefer CI builds.
- **Effect:** the kubelet evicted pods for `ephemeral-storage`, including all of Kyverno. Kyverno is fail-closed, so every API write was rejected, including Argo sync patches.
- **Recovery is slower than expected:** k3s adds a 10% **minimum reclaim**. Once pressure triggers, the taint stays until free space reaches threshold + 10% (18% here), then about 5 more minutes.
- **Watch:** keep root-disk use under 70%. The watchers now abort above 80–90%.

### The startup heal never ran: the Codespace's devcontainer config is captured at creation (found 2026-11-18)
- The Codespace restarted unexpectedly at 13:06 UTC. `/tmp` was emptied, which took the registry caches and the image store with it. Docker re-created `/tmp/difme-containerd` with `/tmp`'s default ACL, so 44 pods failed with `exec ...: permission denied`, Kyverno among them, and the cluster was blocked.
- `postStartCommand` (`ci/image-disk.sh heal`) did not run. `/workspaces/.codespaces/.persistedshare/repo_devcontainer.json` holds the config from creation time, which predates the hook, and a Codespace only re-reads `devcontainer.json` on **Rebuild container**.
- **Until the Codespace is rebuilt** (which also recreates the cluster), run `ci/cs.sh bg heal 'bash ci/image-disk.sh heal'` after any restart. Check with `uptime` and `getfacl -p /tmp/difme-containerd | grep default`.
- After a restart, image pulls come from the internet again (the caches lived on `/tmp`), so recovery takes about 15 min.

### The Codespaces host runs earlyoom: the real memory ceiling is ~90% of 16 GB (found 2026-11-18)
- **Symptom:** containers exit with SIGTERM (exit 143, or a "clean shutdown") about 8–10 s after start. The kubelet, containerd and Kubernetes events give no reason, and there are no probes.
  - Hit: the Argo CD application controller (restart loop for hours) and TigerBeetle (the largest process, about 2.1 GiB allocated at start).
  - The earlier Argo CD reinstall and the Codespace rebuild only helped while memory was lower.
- **Found with the kernel signal tracepoint**, as root in the Codespace:
  `echo 'sig==15' > /sys/kernel/tracing/events/signal/signal_generate/filter; echo 1 > .../enable`, then read `/sys/kernel/tracing/trace`. It shows `earlyoom-689 ... signal_generate: sig=15 comm=tigerbeetle`.
- **What earlyoom is:** it runs on the host VM, not in the Codespace container, so it is not visible in `ps` and not configurable from here. When available memory drops below about 10%, it SIGTERMs the process with the highest `oom_score`. That score is RSS share plus the `oom_score_adj` Kubernetes sets from the pod's QoS.
- **Consequences:**
  - The usable budget is about 14 GB used, not 16 GB.
  - Large processes that allocate at startup (TigerBeetle, JVMs) are killed first.
  - Lower memory *requests* raise a pod's `oom_score_adj`, which makes it a likelier victim.
- **Check memory headroom before** installing a profile or starting a load test. `free -m` "available" must stay above about 2 GB.

### Tier 1 memory: zswap + swapfile + kubelet LimitedSwap (measured 2026-11-18)
- **Setup:**
  - `ci/image-disk.sh swap`, run on every start through `heal`: 16 GiB swapfile on `/tmp`; zswap with zstd, zsmalloc, pool cap 25%.
  - `kubelet-difme.conf`: `failSwapOn: false`, `memorySwap.swapBehavior: LimitedSwap` (Kubernetes 1.32, cgroup v2).
  - The Codespace container is privileged, so zswap parameters and swapon work from inside it.
- **Result** with core and streaming fully up:

| | Before Tier 1 | After Tier 1 |
|---|---|---|
| Available RAM | 2.4 GB | **5.3 GB** |
| Swap in use | none | 2.8 GB |
| Held in the zswap pool | — | 2,656 MiB of pages in **155 MiB** of RAM (≈17:1; idle JVM/Go heaps are mostly empty pages) |
| Written to the disk swapfile | — | 135 MiB |

- **Why it matters:** the host's earlyoom only fires when RAM *and* swap are both below ~10%, so the effective ceiling rises by the swap headroom.
- **Check zswap:** `mount -t debugfs none /sys/kernel/debug`, then read `/sys/kernel/debug/zswap/{pool_total_size,stored_pages,written_back_pages}`.

### Tier 2: low-footprint JVM profile for control-plane JVMs (measured 2026-11-19)
- **Problem:** with the heap capped, a Java operator still had about 150 Mi of non-heap memory: JIT compilers and code cache, metaspace, thread stacks, and glibc malloc arenas (up to 8 per core).
- **Profile** for JVMs that are not on a hot path:
  `-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=24m -XX:MaxMetaspaceSize=96m -Xss256k`, plus env `MALLOC_ARENA_MAX=2`.
  - SerialGC: no G1 remembered sets and no parallel GC threads.
  - `TieredStopAtLevel=1`: only the small C1 compiler.
- **Flink operator (Java 17):**

| Container | Before | After | Change |
|---|---|---|---|
| operator | 369 Mi | 204 Mi | −45% |
| webhook | 218 Mi | 88 Mi | −60% |

- **Also applied to:** the Strimzi cluster operator (`extraEnvs` JAVA_OPTS), the topic operator (`jvmOptions."-XX"`) and Apicurio (`JAVA_OPTS_APPEND`).
- **Data-path JVMs** (Kafka broker, Connect, our Quarkus services) keep G1 and full JIT and only get `MALLOC_ARENA_MAX=2`. Our services already use compact object headers, the Java 25 AOT cache and 512k stacks.
- **TigerBeetle:** 0.16.78 exposes its big static allocations as start flags (`--memory-lsm-compaction`, `--limit-pipeline-requests`, `--cache-grid`; `--development` uses the minimums). No custom build is needed. Measure with a throwaway instance before changing the live one.
- **Gotchas found while rolling the profile out (2026-11-19):**
  - **Images whose launcher already picks a GC** (UBI `run-java`, e.g. Apicurio): appending `-XX:+UseSerialGC` gives two GCs and the JVM refuses to start ("Error occurred during initialization of VM"). Set `GC_CONTAINER_OPTIONS=-XX:+UseSerialGC` instead.
  - **Flink operator chart:** the webhook's env goes under `operatorPod.webhook.container.env`, not `webhook.container.env`.
  - **Measured so far:**

| Container | Before | After |
|---|---|---|
| Strimzi cluster operator | 270 Mi | 204 Mi |
| topic operator | 203 Mi | 159 Mi |
| Flink operator | 369 Mi | 204 Mi |
| Flink webhook | 218 Mi | 88 Mi |

  - **TigerBeetle in a plain `docker run`** needs `--security-opt seccomp=unconfined`. Docker's default seccomp profile blocks io_uring ("io_uring is not available"). The k3d node is privileged, so the in-cluster TigerBeetle is unaffected.


### TigerBeetle memory: what the flags do, and zswap (measured 2026-11-19 on a throwaway 0.16.78 instance)
- **RSS by flag set:**

| Flags | RSS |
|---|---|
| Cluster flags | 2.12 GiB |
| `--limit-pipeline-requests=0` | 2.02 GiB |
| … plus `--cache-grid=64MiB` | 1.92 GiB |
| `--development` (32 KiB requests, minimal caches) | 1.45 GiB |
| `--memory-lsm-compaction` | no measurable effect |

- **Model:** most of the static allocation is LSM table memory, sized by the maximum batch (request size) × 32 compaction ops across all trees. `--limit-request` at start is the production-safe lever; it is being measured.
- **With zswap on (Tier 1):** the live TigerBeetle shows **~48 Mi resident** at idle. Its untouched static buffers sit compressed in zswap. Under heavy load they are touched and decompressed again, so a smaller batch size still helps the hot path.
- **Throwaway runs** need `docker run --security-opt seccomp=unconfined` (io_uring). Clean up the image afterwards so the root disk doesn't grow.

### ysql_bench aborts silently on serialization failures
- **Symptom:** a SERIALIZABLE multi-statement script under concurrency ends with `Run was aborted; the above results are incomplete` and no error text. pgbench 15 aborts a client on the first serialization failure.
- **Fix:** add `--max-tries=10 --failures-detailed`. Add `-r` for per-statement latency.

### Kubernetes service-link env collided with flagd's own config: every payment waited 500 ms (found 2026-11-19)
- **Symptom:** a fixed ~520 ms per payment, even one request at a time with no concurrency. Load tests showed p50 ~550 ms at only 15 req/s and limiter shedding.
- **Cause:**
  - Kubernetes injects `<SERVICE>_PORT=tcp://<ip>:<port>` for every Service in the namespace. For the `flagd` Service that is `FLAGD_PORT=tcp://…:8013`, and flagd reads `FLAGD_*` env as its own config.
  - flagd therefore served on a random port (`Flag IResolver listening at [::]:43015`), and :8013 refused connections.
  - cmd-svc used flagd's default **RPC** resolver: one remote call per flag lookup with a 500 ms deadline, paid in full on every payment.
- **Fix:**
  - flagd: `enableServiceLinks: false` and explicit `--port/--sync-port/--ofrep-port`.
  - cmd-svc: the **in-process** resolver (flags sync on :8015 and are evaluated locally in µs), which is what the code comment always claimed.
- **How it was found:** sequential `curl` timings from an in-cluster pod (constant ~520 ms), then `curl` to flagd:8013 (exit 7, connection refused), then flagd's own startup log.
- **Rule:**
  - Any image that reads `<NAME>_*` env (flagd, many Kafka/Redis images) must run with `enableServiceLinks: false` when a Service of the same name exists.
  - Feature-flag lookups on a hot path must be in-process.

### Codespace idle stop and automatic recovery (2026-11-19, 02:17–07:56 IST)
- **What happened:** with no session talking to it, the Codespace stopped after its 60-minute idle timeout. The next SSH call started it again.
- **Since the rebuild, the restart heals itself:** `postStartCommand` re-creates the swapfile and zswap and clears `/tmp`'s default ACL. The cluster came back on its own in about 15 min of image pulls, with no permission errors.
- **Long jobs and the idle timeout:** `ci/bg.sh` now reads the keep-alive token from the **`GH_TOKEN` Codespaces secret** in `/workspaces/.codespaces/shared/.env` (SSH sessions don't load it), so jobs report "with keep-alive" and stay up through the idle timeout.
- **Anything kept in `/tmp` is gone after a restart.** Re-upload helper scripts before re-running.

### After a Codespace restart the k3d node can get a new IP, and Cilium half-breaks (found 2026-11-19)
- **Symptom:** 14 pods crash-loop and don't recover in 20 min.
  - DNS resolves, and Postgres connects.
  - YugabyteDB, Temporal and cmd-svc are unreachable.
  - The Kafka broker can't reach its own headless name.
- **Cause:**
  - Docker gave `k3d-difme-server-0` 172.18.0.3 instead of .2.
  - Cilium logged `endpoint sync cannot take ownership of CEP that is not local ... pod's hostIP "172.18.0.2", cilium nodeIP "172.18.0.3"`, and kept stale endpoint state.
- **Fix:** restart `ds/cilium` and `deploy/cilium-operator`, then delete pods whose `status.hostIP` is not the node's InternalIP. Connectivity came back at once.
- **Now automatic:** `ci/image-disk.sh heal` (postStartCommand) calls `refresh_network` once the node is Ready.
- **Check by hand:** `nc -z` from a busybox pod to `yb-tservers.database-tier:5433`, `temporal-frontend.temporal:7233` and `difme-kafka-bootstrap.streaming:9092`.

## Runtime on a plain VM (free-tier arm64 cloud VM) — 2026-11-20
- Bootstrap: `curl -fsSL https://raw.githubusercontent.com/pratikmohanty1994-ui/difme/main/ci/vm-bootstrap.sh | bash`, then log in again (docker group), then `make cluster && make up PROFILE=core`.
- Persistent disk: `DIFME_IMAGE_DIR=/var/lib/difme/containerd` and `DIFME_SWAP_FILE=/var/lib/difme/swap` (set in `/etc/profile.d/difme.sh` and in `~/.bashrc` for non-interactive SSH). The Makefile and `ci/image-disk.sh` honour both.
- There is no host earlyoom (that was a Codespaces host feature), so the full 24 GB is usable; zswap and swap still apply.
- Every image must be multi-arch: check new third-party pins with `python3 ci/archcheck.py <file of image refs>` before adding them.


### Back-office nginx pods crash-looped on the read-only root filesystem (cluster-verify 2026-11-20)
- **Symptom:** all six back-office pods (shell + 5 remotes) in CrashLoopBackOff: `mkdir() "/tmp/proxy_temp" failed (30: Read-only file system)`.
- **Root cause:** Kyverno `mutate-defaults` sets `readOnlyRootFilesystem: true` on every container; nginx-unprivileged keeps its pid and temp paths in `/tmp`.
- **Fix:** one kustomize patch in `back-office-ui/backoffice-web/kustomization.yaml` gives every Deployment a 16 Mi disk-backed `/tmp`.
- **Rule:** any new image (nginx, JVM, Node) needs its writable paths mounted before it ships; check the image's temp, cache and pid directories.

### Istio ambient on Cilium in k3d: istio-cni never ready (2026-11-20)
- **Symptom:** istio-cni-node readiness 503 for 50 min while its agent was enrolling pods normally.
- **Evidence:** node listing showed only `/etc/cni/net.d/05-cilium.conflist`; `/var/lib/rancher/k3s/agent/etc/cni/net.d` empty.
- **Causes:** (1) `global.platform: k3d` points istio-cni at the k3s CNI dirs, but with flannel disabled Cilium writes to the defaults; (2) Cilium's default `cni.exclusive: true` removes other plugins' entries from its conflist, so istio-cni's chained plugin kept disappearing.
- **Fix:** chart-default CNI dirs for istio-cni; Cilium `cni: { exclusive: false }`.

### The write side died on its first ledger call, and the change feed read nothing (cluster run 21, 2026-12-25)
- **Symptom:** `quarkus-cmd-svc` in CrashLoopBackOff with `io_uring is not available`; a payment never reached the read side while both Debezium connectors were Ready.
- **Cause 1:** with the security profile, Kyverno gives every new pod in `core-platform` the runtime's default seccomp profile. It refuses io_uring, the only way TigerBeetle's client does I/O, and the client ends the whole JVM.
- **Fix 1:** `deploy/bootstrap/seccomp/ledger-client.json`, the default profile plus the three io_uring calls, for `cmd-svc` and `qry-svc` only (`ledger: true` in `services.yaml`). It is a file on every node: `make cluster` and `ci/sites/up.sh` mount it, `infra/modules/rke2-node` writes it. A node without it doesn't start these two services. A cluster made before this needs `make destroy && make cluster`.
- **Cause 2:** after its first snapshot, Debezium stores the server's log position (`0/1000118`). YugabyteDB counts a slot's changes from 1, so every later change was dropped, without an error.
- **Fix 2:** `snapshot.mode: no_data` for both connectors. YugabyteDB 2.25.1 can't give Debezium an exported snapshot: the flag for it makes Debezium's `CREATE_REPLICATION_SLOT` fail.
- **On a feed that already ran with a snapshot:** delete the connector's stored offset as well, or it keeps the wrong position.

### Installing the mesh cut every mesh pod off for two minutes (cluster run 22, 2026-12-25)
- **Symptom:** about 15 pods (temporal, KEDA, core-platform, the edge proxy) restarted together during the security profile; afterwards the edge pod stayed at 1/2 ready and nothing inside the cluster reached `id.difme.local`.
- **Cause:** istio-cni sends every mesh pod's traffic to ztunnel from the moment it runs. It was in wave -4 with OpenBao and SPIRE, ztunnel in wave -3, two minutes later. Until then every health check failed.
- **Fix:** both in wave -3.
- **Also:** when the kubelet restarts Envoy Gateway's `shutdown-manager`, its shutdown hook makes Envoy fail its own health check for good (Envoy Gateway 1.4.0 source). The kubelet no longer restarts it (`gateway-config/gateway.yaml`). Not proven to be what kept the pod at 1/2: the run kept no logs of it. The report now has the state and logs of pods that run but are not ready.

### The read side set every payment event aside (cluster run 23, 2026-12-25)
- **Symptom:** the change feed delivered events to Kafka, nothing appeared in `read.payment_view`, no error in any log.
- **Cause:** `projection-svc` is a native binary and reads events with its own ObjectMapper. The event records were not registered for reflection, so each one failed to decode, counted as poison and went to the DLQ. Tests on the JVM pass.
- **Fix:** `@RegisterForReflection` on `PaymentEvent` (also for `replay-engine`), and an error line for every event set aside.
- **Checked:** old and fixed native binaries on the same six events, through PostgreSQL, Debezium in Kafka Connect and Kafka: 0 stored and 6 set aside before; stored and none set aside after.
- **Rule:** a native service that calls `readValue` or `writeValueAsString` on a type no REST endpoint uses must register that type.

### The engine's projector kept asking a closed client (cluster run 31, 2026-12-26)

- **Seen:** all six profiles converged and every check passed, `rails` with run 29's deposit freeze and term deposit product included. In the logs, two of three `projector` containers repeated `ArchiveException: client is closed` every second.
- **Cause:** the archive's client closes for good when it loses its session. `LogProjector` caught the error and tried again with the same client. The third member's projector still wrote the rows, so nothing was missing.
- **Fix:** `ProjectorMain` ends when its archive client is closed, and the container starts again (`aProjectorWithoutItsArchiveStops`).
- **Not exercised:** a fraud answer that comes too late (response code 96); every answer came in time.

### The core bank never started again after one interrupted start (cluster run 30, 2026-12-26)

- **Seen:** six profiles converged with their live buys; `rails` failed. `fineract` restarted seven times with `relation "public.stretchy_parameter" does not exist`.
- **Around it:** at 04:29 most controllers in the cluster restarted within half a minute (the runner stalled), about three minutes into Fineract's first start, while it was creating its tables.
- **Cause:** Fineract runs its first two migration files only when the database has no change log. After an interrupted first start the log exists, so it skipped the rest of those files and failed on the next one, on every start.
- **Fix:** `vendor/patches/fineract/0003-resume-interrupted-first-migration.patch`: with nothing recorded after those two files, the first migration is resumed. A migration lock older than 15 minutes, left by a dead instance, is released.
- **Checked:** Fineract's real tenant change sets on PostgreSQL 16, connection cut at change set 205: resumed to 1,019, then on to 2,068. A fresh lock is left alone.

### An image without its provenance was refused, and rails with it (cluster run 37, 2026-12-26)

- **Seen:** core, security, streaming and process converged; rails failed because `payee-bank` never had its simulator:
  Kyverno found no SLSA provenance on `mojaloop-simulator`. `ome` and `vc` were not reached.
- **Cause:** `cosign attest` reads the attestations at the registry, adds one and writes them all back. The registry showed
  the provenance late, so writing the SBOM right after it replaced it. 1 of 65 images; the admission policy was right.
- **Fix:** `_image.yml` and `_manifest.yml` wait until each attestation shows, add a lost one again, and fail the image's
  own job when both are not there after three rounds.
- **Checked:** against a stand-in registry that answers late, loses a write, or loses them all. Not yet on the real one.
- **Also:** the `metallb-speaker` restarts of runs 36 and 37 are frr's liveness check timing out after 1 s on a node at
  about 90% CPU; the limit is now 5 s.

### The mandate load test replayed one of its own tokens (cluster run 36, 2026-12-26)

- **Seen:** core, security, streaming, process and rails converged; `vc` failed on its load test only: 895 of 896 checks
  allowed (`nonce_reused`), 5 not sent in time, p50 29 ms, p99 1,164 ms (limit 400; run 35: 1,670 ms).
- **Cause of the refusal:** k6 ran one warm-up iteration more than planned and spent the load's first token. The service
  was right to refuse it.
- **The slow answers:** all the load was on one mandate, whose purchases wait for each other to keep its cap, so any stall
  was multiplied. Where the stall itself came from is not known.
- **Fix:** no shared token between the phases; the load is spread over 8 mandates; plain reads run beside it and slow
  answers are printed with their time, to tell a stalled machine from a slow check.
- `ome` was not reached: a run stops at the first gating failure. It needs only `rails`, so list it before `vc`.

### Purchases of one mandate queued for its row (cluster run 35, 2026-12-26)

- **Seen:** after the deadlock fix of run 34, 1 of 892 checks under load was not allowed, 9 were not sent in time, and p99 was 1,670 ms (limit 400). One check at a time took 141 ms at p99.
- **Cause:** the load is 20 checks a second on a single mandate, and they go one after the other. Each held the mandate's row for six or more round trips to the database. The waiting ones held a connection each, and the service has eight.
- **Fix:** the first statement is the conditional update itself, which takes the row and returns what is left; one look-up before it, not two. Purchases of one mandate wait for their turn before they take a connection.
- **Measured** on YugabyteDB 2.25.1, 16 callers on one mandate: 400 checks took 11 to 13 s before, 2.2 s now; 160 purchases with their releases 13 s before, 2.1 s now.
- **Not known:** why that one check was not allowed; the run kept no answer. The load test now prints the status and body of the first five.

### Purchases under one mandate deadlocked each other (cluster run 34, 2026-12-26)

- **Seen:** `core,security,streaming,process,rails,vc,ome` (run 51931913788): all of rails passed; then 66 of 901 closed-mandate checks at 20 a second answered 500 (`deadlock detected`), the slowest 1% took 638 ms, and `ome` was not started.
- **Cause:** `Mandates.check` wrote the nonce first and took the mandate's row second. The database is serializable, and nonces of one mandate share a lock there, so two checks at once each held what the other needed. `Db`, the small connection pool of five services, never tried a transaction again.
- **Reproduced** on YugabyteDB 2.25.1 with `MandatesAtOnceTest` (16 callers): 8 of 400 allowed, the rest deadlocks. H2, which the other tests use, has neither.
- **Fix:** `check` and `release` take the mandate's row first, so they queue on it. Looks are read-only transactions and take no locks. `Db.tx` runs a transaction again after a conflict or a deadlock, in vc-mandate, account aggregator, open finance, OfferMate and spec compiler. The month's row is updated first and inserted only when missing; the insert had failed on every purchase but the month's first.
- **Measured** after it: 400 of 400 allowed, the cap exact, and the slowest 1% at 20 a second took 15 ms (this machine, database idle otherwise).
- **Found next to it:** the check that no Aadhaar-shaped value is logged stopped on Kafka's build id (`c5e942859576203e`). Hex ids of 16 digits or more and UUIDs are left out now; twelve digits anywhere else still count.
- **Rule:** a transaction takes the row everyone shares before it writes anything of its own, and it can be run again.

### Rails without fraud failed on the second card network (cluster run 33, 2026-12-26)

- **Seen:** `core,security,streaming,process,rails,vc,ome` (run 51924376061): `ci/second-network-check.py` got no card credential (`no risk verdict (fail closed)`) and ended with an exception; rails failed, so `vc` and `ome` were not started. The other gating checks of rails passed.
- **Cause:** both card networks ask Tazama and refuse without an answer, by design. The live buy is skipped without fraud for that reason; this newer check was not.
- **Fix:** it is skipped too, and says so. Nothing in the product changed. A run that must cover cards has the fraud profile.
- **Rule:** a new check in a profile says which other profiles it needs, and is skipped without them.

### Rails without process: every purchase answered 500 (cluster run 32, 2026-12-26)

- **Seen:** `core,security,streaming,fraud,rails,ome` (run 51915491900): `ph-ee-deploy-flows` crash-looped, every `execute` of an auction answered 500 (`Fluxnova unreachable`), rails did not converge, and `ome` was never started.
- **Cause:** the run's own list. Fluxnova is in the process profile; the payment flows and the exchange's purchases run on it.
- **Fix:** `cluster-verify` refuses `rails` without `process` before it, in its first minute instead of after 80.
- **Seen working:** the engine's projector stopped when its archive client was closed, and its restarted container went on (all three members), as changed after run 31.

### All seven profiles on one runner; three faults behind them (cluster run 29, 2026-12-26)

- **Seen:** core, security, streaming, hub, fraud, process and rails converged together for the first time (run 51874267816). Staff sign-in, the bulk file and the read side after it passed. Three things did not.
- **A deposit above the limit did not freeze a capped account.** Fineract writes its events in Avro's single-object encoding: a marker (`C3 01`) and the schema's 8-byte fingerprint come before the record. `LoanEvents` read from the first byte, so it recognised no event at all, neither deposits nor the loan events that refresh the collections queue. The daily runs hid it. The test had made its messages without the marker; it has it now.
- **The term deposit product was refused**, so `fineract-service-requests` kept restarting: Fineract's names are `minDepositAmount` and `maxDepositAmount`.
- **A live buy was declined as suspected fraud, and the partner lost part of its deposit**, because Tazama had not answered within 3 s on a full runner. No verdict is this side's fault: the answer is 96 now, so the next partner is asked and nothing is taken. The wait is 8 s; the money is only authorised meanwhile.
- **Rule:** a test of a reader uses bytes the real writer made, or its exact framing.

### A staff sign-in was refused at random (cluster run 28, 2026-12-26)

- **Seen:** `ci/bulk-check.py` signed the same person in twice within five seconds; the second time, posting the login form got a 403 with no body, which is how the edge's firewall refuses.
- **Found:** Keycloak's cookie `KC_AUTH_SESSION_HASH` was not among the random values the firewall's rules skip. Plain base64 between quotes reads as a command now and then: 8 of 60,000 sign-ins were refused (rules 932250, 932260). The other random fields of the form: none in 40,000 each.
- **Fix:** `waf.yaml` accepts only base64 in that cookie and takes it out of the rules that misread it: 0 of 160,000 refused. `ci/waf` has the cookie now, and an attack in it.
- **Not proven:** that this was the refusal in the run. The run kept no firewall log, and one in 7,500 is rare for one failure. A failed sign-in now prints what the firewall and Keycloak wrote in the last minute.

### The read side locked itself out after a bulk file (cluster run 27, 2026-12-25)

- **Seen:** the bulk file was released and paid. Then `projection-svc` restarted again and again, `yb-tserver-0` stopped once, `exchange-svc` did not come back within 3 minutes, and rails did not converge. Half an hour later the tablet server had 1,025 request threads, used two CPUs, and answered 6,900 `ProbeTransactionDeadlock` calls a second.
- **Cause:** YugabyteDB hashes only the first column of a key. The inbox's key was `(consumer, event_id)`, and `INSERT … ON CONFLICT` looks for the row under the hashed part, so every event of a service waited for every other one, at any isolation level. It needs two writers, which `projection-svc` always has.
- **Measured** on YugabyteDB 2.25.1, inserts a second with 1, 2 and 3 writers: 705, 23, 0. With `event_id` first: over 2,000 with 24. Two `projection-svc` processes with Kafka: before, 3 of 600 events in 96 s; now, 6,000 of 6,000 in 15 s.
- **Fix:** `V13__keys_for_yugabyte.sql` puts `event_id` first; `of_spent` and `aa_spent` had the same fault. `ordered=key` works a payment's events one after the other. A record may wait 5 minutes, not 1, before the pod counts as unhealthy.
- **Found next to it:** an index on a time is hashed too, so the jobs that look for what is older than a moment read whole tables, and as serializable transactions they locked what they read. The indexes are `ASC` now, and those reads are read-only.
- **Not known:** why the tablet server stopped. Its last lines show the deadlock probes and the end of a stack trace, not the reason.
- **Rule:** on YugabyteDB, the first column of a key that `ON CONFLICT` uses has many values. An index for "older than" says `ASC`.

### A released bulk file took the database down (cluster run 25, 2026-12-25)

- **Seen:** 300 payments released; about a minute later every service lost its database connections, `yb-tserver-0` had restarted twice, and the release had not finished. In earlier runs it never restarted.
- **Likely cause:** the container's 2 Gi memory limit; the lock-out described above, found two runs later, was probably what kept so many connections busy. It used 1.25 Gi at rest. The payments' events made `projection-svc` scale to three pods, each allowed 50 connections and 1,024 records at a time (the defaults). The run's report did not keep the reason of the restart, so this is from a reproduction, not from the cluster itself.
- **Measured** on YugabyteDB 2.25.1 in a memory cgroup, with payment-like transactions: 50 busy connections take 1.6 GB, about 32 MB each. At 2 Gi, 120 connections got database processes killed.
- **Fix:** 8 connections and 8 records at a time per `projection-svc` pod, 4 connections for `replay-engine`; the limit is 4 Gi, 40% of it for the tablet server itself (`memoryLimitHardPercentage`). A failed run's report now has `restarts.txt`: why each container restarted, and its last log lines.
- **Found next to it:** a retry keeps its record's partition number, but the retry topics had 3 partitions and `payments.events.v1` has 12, so a retry from partition 3 to 11 could not be written. They have 12 now; `ci/topics-check.py` compares them.
- **Rule:** every service that connects to the database sets its pool's size.

### A bulk file checked within half a minute of its accounts was rejected whole (cluster run 24, 2026-12-25)
- **Symptom:** `ci/bulk-check.py`: `valid: 0, rejected: 303`; the same check had passed on earlier, slower runs.
- **Cause:** the bulk runner's lookups are follower reads, up to 30 s old (`yb_follower_read_staleness_ms`). The accounts were opened about 28 s before the check ended, so the runner did not see them. A reference paid in that window would have been missed the same way.
- **Fix:** `BulkRunner` starts the check once what it can read is no older than the upload (at most 31 s after it, by the database's clock). PostgreSQL has no such setting and no wait.
- **Checked:** `BulkRunnerTest` on YugabyteDB 2.25.1: 0 of 450 records valid before, all 450 after. The check signs in again when its token ends, and prints why records were rejected.
