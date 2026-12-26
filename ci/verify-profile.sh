#!/usr/bin/env bash
# Install one profile on the running cluster and judge it: converged, sync failure or timeout. Prints the memory
# footprint before/after. Exit 0 only when every Argo CD app is Synced+Healthy.
#   ci/verify-profile.sh <profile> [deadline-seconds]
set -uo pipefail
cd "$(dirname "$0")/.."
P=${1:?profile}; DEADLINE=${2:-1800}
echo "== $P: before"; bash ci/mem-report.sh 3 | head -4
t=$(date +%s); make up PROFILE="$P" > "/tmp/up-$P.log" 2>&1; up_rc=$?; echo "UP_EXIT $up_rc $(( $(date +%s)-t ))s"
# A rejected Application is absent, not unhealthy, so the app check below would not see it (run 3: no Keycloak, yet
# "security: converged"). Fail fast instead.
if grep -q "FAILFAST: Application" "/tmp/up-$P.log"; then grep "FAILFAST: Application" "/tmp/up-$P.log"; echo "FAILFAST $P: Application rejected"; exit 1; fi
grep -E -A6 "⚠|error" "/tmp/up-$P.log" | head -40   # the apps a wave waited on (indented lines after ⚠)
apps() { kubectl -n argocd get applications -o jsonpath='{range .items[*]}{.metadata.name} {.status.operationState.phase} {.status.sync.status} {.status.health.status}{"\n"}{end}'; }
end=$(( $(date +%s) + DEADLINE )); firstfail=0; rc=1
# Fail fast (owner request 2026-11-20): a pod that is clearly broken ends the wait instead of the full deadline.
# Crash loop: >= 5 restarts and still crash-looping 3 min after first seen. Image/config errors: unchanged for 4 min.
# Startup crashes that recover (a service waiting for its database) stay below these bounds.
declare -A broken_since
broken_pods() {
  kubectl get pods -A --no-headers 2>/dev/null | awk '
    $4 == "CrashLoopBackOff" && $5+0 >= 5 { print $1"/"$2" crashloop 180"; next }
    $4 ~ /^(ImagePullBackOff|ErrImagePull|InvalidImageName|CreateContainerConfigError)$/ { print $1"/"$2" "$4" 240" }'
}
while :; do
  bad=$(apps | grep -vE "Succeeded Synced Healthy|^fleet-bundles|Synced Healthy$")
  [ -z "$bad" ] && { echo "CONVERGED $P $(( $(date +%s)-t ))s"; rc=0; break; }
  if echo "$bad" | grep -qE " (Failed|Error) "; then
    [ $firstfail -eq 0 ] && firstfail=$(date +%s)
    if [ $(( $(date +%s)-firstfail )) -gt 180 ]; then
      echo "SYNC FAILURE $P"; echo "$bad"
      kubectl -n argocd get applications -o jsonpath='{range .items[?(@.status.operationState.phase=="Failed")]}{.metadata.name}: {.status.operationState.message}{"\n"}{end}' | cut -c1-400
      # which resources were refused, and why (the message above names none)
      kubectl -n argocd get applications -o json | jq -r '.items[] | select(.status.operationState.phase=="Failed") | .metadata.name as $a
        | .status.operationState.syncResult.resources[]? | select(.status=="SyncFailed" or .hookPhase=="Failed") | "  \($a): \(.kind) \(.namespace)/\(.name): \(.message)"' | cut -c1-400
      break
    fi
  else firstfail=0; fi
  failfast=""; now=$(date +%s); declare -A seen=()
  while read -r pod why limit; do
    [ -n "$pod" ] || continue
    seen[$pod]=1; : "${broken_since[$pod]:=$now}"
    [ $(( now - broken_since[$pod] )) -ge "$limit" ] && failfast="$failfast $pod($why)"
  done < <(broken_pods)
  for k in "${!broken_since[@]}"; do [ -n "${seen[$k]:-}" ] || unset "broken_since[$k]"; done   # recovered pods reset
  [ -n "$failfast" ] && { echo "FAILFAST $P after $(( now - t ))s:$failfast"; echo "$bad"; break; }
  [ "$(date +%s)" -gt "$end" ] && { echo "TIMEOUT $P"; echo "$bad"; break; }
  sleep 20
done
if [ $rc -ne 0 ]; then
  echo "== pods not ready"; kubectl get pods -A --no-headers | grep -vE "Running|Completed" | cut -c1-120 | head -25
  # Crash-looping pods, plus pods that run but never turn ready (e.g. a new revision failing its probe).
  for p in $(kubectl get pods -A --no-headers | awk '$4 ~ /CrashLoop|Error|Pending/ || ($4 == "Running" && $3 ~ /^0\//) {print $1"/"$2}' | head -8); do
    echo "--- logs $p"; kubectl -n "${p%%/*}" logs "${p#*/}" --all-containers --tail=40 2>&1 | cut -c1-300
    kubectl -n "${p%%/*}" logs "${p#*/}" --all-containers --previous --tail=15 2>/dev/null | sed 's/^/  (previous) /' | cut -c1-300
    # Errors of the previous run: a long config dump (Trino's Bootstrap table) pushes them out of the tail.
    kubectl -n "${p%%/*}" logs "${p#*/}" --all-containers --previous 2>/dev/null | grep -E 'ERROR|FATAL|Exception:|Caused by|panic' | grep -v '^\s*at ' | head -8 | sed 's/^/  (previous error) /' | cut -c1-300
    kubectl -n "${p%%/*}" describe pod "${p#*/}" 2>/dev/null | sed -n '/^Events:/,$p' | tail -8
    # Startup lines: setup steps log once at start and scroll out of --tail (formio's db setup, 2026-11-20).
    echo "  (startup)"; kubectl -n "${p%%/*}" logs "${p#*/}" --all-containers 2>/dev/null | grep -vE '^    at |Update found|[█▄▀]' | head -70 | cut -c1-300
    # The body of a failing HTTP readiness probe often names the cause (formio's /health 400, 2026-11-20).
    probe=$(kubectl -n "${p%%/*}" get pod "${p#*/}" -o jsonpath='{.spec.containers[0].readinessProbe.httpGet.port} {.spec.containers[0].readinessProbe.httpGet.path}' 2>/dev/null)
    if [ -n "${probe% *}" ] && [ "${probe#* }" != "$probe" ]; then
      echo "  readiness body (${probe#* }):"; kubectl get --raw "/api/v1/namespaces/${p%%/*}/pods/${p#*/}:${probe% *}/proxy${probe#* }" 2>&1 | head -c 600; echo
    fi
  done
  # Apps can stay Progressing while every pod is Ready (a FlinkDeployment whose job keeps failing, a Rollout, a Job).
  # Print the resources Argo CD itself marks unhealthy, with their status and events (found 2026-11-20: flink-jobs).
  # Sync status Unknown/OutOfSync for a long time: Argo CD could not compare or generate the manifests (repo server
  # error, Helm/Kustomize failure, timeout); the reason is only in the app's conditions (run 8, 2026-11-23:
  # core-services stayed "Unknown" for 30 minutes with no failing pod).
  echo "== apps not Synced: Argo CD conditions"
  for a in $(kubectl -n argocd get applications -o jsonpath='{range .items[*]}{.metadata.name} {.status.sync.status}{"\n"}{end}' \
             | awk '$2 != "Synced" {print $1}' | grep -v '^fleet-bundles'); do
    kubectl -n argocd get application "$a" -o jsonpath='{range .status.conditions[*]}{.type}: {.message}{"\n"}{end}' 2>/dev/null \
      | sed "s|^|--- $a: |" | cut -c1-600
  done
  echo "== unhealthy resources (Argo CD view)"
  for a in $(apps | awk '$4 != "Healthy" {print $1}' | grep -v '^fleet-bundles'); do
    kubectl -n argocd get application "$a" -o jsonpath='{range .status.resources[?(@.health.status)]}{.kind} {.namespace} {.name} {.health.status} {.health.message}{"\n"}{end}' \
      | awk '$4 != "Healthy"' | head -6 | while read -r kind ns name hs msg; do
        echo "--- $a: $kind $ns/$name $hs ${msg:-}" | cut -c1-300
        kubectl -n "$ns" get "$kind" "$name" -o jsonpath='{.status}' 2>/dev/null | cut -c1-900; echo
        kubectl -n "$ns" get events --field-selector "involvedObject.name=$name" --sort-by=.lastTimestamp 2>/dev/null | tail -5 | cut -c1-250
        if [ "$kind" = DaemonSet ]; then           # node agents (istio-cni, ztunnel): their own log says why they aren't ready
          kubectl -n "$ns" logs "ds/$name" --all-containers --tail=60 2>&1 | grep -viE 'ip6?tables|^-A |^-N |^\*|COMMIT' | tail -25 | cut -c1-300
        fi
        if [ "$kind" = Job ]; then                 # a Job still running or failing: its own log says where (polaris-catalog, run 54)
          kubectl -n "$ns" logs "job/$name" --all-containers --tail=20 2>&1 | tail -20 | cut -c1-300
        fi
        if [ "$kind" = FlinkDeployment ]; then
          kubectl -n "$ns" logs "deploy/$name" --tail=40 2>&1 | grep -iE 'exception|error|caused by|failed' | tail -15 | cut -c1-300
        fi
      done
  done
  if kubectl -n istio-system get ds istio-cni-node >/dev/null 2>&1; then   # where do CNI configs live on this k3d node?
    for d in /etc/cni/net.d /var/lib/rancher/k3s/agent/etc/cni/net.d; do
      echo "--- node $d: $(docker exec k3d-difme-server-0 ls -la "$d" 2>&1 | tail -n +2 | awk '{print $NF}' | tr '\n' ' ')"
    done
  fi
  # Synced+Healthy is required; name what drifts (istio-base/istiod, 2026-11-20).
  echo "== out-of-sync resources (Argo CD view)"
  for a in $(apps | awk '$3 == "OutOfSync" {print $1}'); do
    kubectl -n argocd get application "$a" -o jsonpath='{range .status.resources[?(@.status=="OutOfSync")]}{.kind} {.namespace} {.name}{"\n"}{end}' \
      | head -8 | sed "s/^/  $a: /"
  done
  kubectl get rollouts -A 2>/dev/null | head; kubectl get rs -n core-platform 2>/dev/null | head -15
  # Kyverno's fail-closed webhooks block every Deployment while its server has no certificate (run 23, 2026-11-28:
  # startup probe "tls: internal error", webhook calls EOF/502, pods Ready). Its own log and cert secrets say why.
  if kubectl get events -A --field-selector type=Warning 2>/dev/null | grep -q 'kyverno.svc'; then
    echo "== kyverno: webhook calls failing"
    for d in kyverno-admission-controller kyverno-cleanup-controller; do
      echo "--- $d (restarts: $(kubectl -n security get pods -l app.kubernetes.io/component=${d#kyverno-} -o jsonpath='{.items[*].status.containerStatuses[*].restartCount}' 2>/dev/null))"
      kubectl -n security logs "deploy/$d" --tail=400 2>&1 | grep -iE 'error|fail|tls|cert|leader|panic' | grep -v 'level=info' | head -20 | cut -c1-300
      p=$(kubectl -n security get pods -l app.kubernetes.io/component=${d#kyverno-} -o name 2>/dev/null | head -1)
      [ -n "$p" ] && echo "  last termination: $(kubectl -n security get "$p" -o jsonpath='{range .status.containerStatuses[*]}{.name}={.lastState.terminated.reason}/{.lastState.terminated.exitCode} limit {.resources.limits.memory}{" "}{end}' 2>/dev/null)$(kubectl -n security get "$p" -o jsonpath='{.spec.containers[0].resources.limits.memory}' 2>/dev/null)"
      [ -n "$p" ] && kubectl -n security logs "$p" --previous --tail=25 2>/dev/null | sed 's/^/  (previous) /' | cut -c1-300
    done
    echo "--- security secrets (tls)"; kubectl -n security get secrets 2>/dev/null | grep -iE 'tls|kyverno' | head
    echo "--- endpoints"; kubectl -n security get endpoints kyverno-svc kyverno-cleanup-controller 2>&1 | head -4
    echo "--- webhook caBundle lengths"; kubectl get validatingwebhookconfigurations,mutatingwebhookconfigurations -o jsonpath='{range .items[*]}{.metadata.name} {range .webhooks[*]}{.clientConfig.caBundle}{end}{"\n"}{end}' 2>/dev/null | awk '/kyverno/ {print "  " $1, length($2)}'
    echo "--- node: $(uname -r), docker $(docker version -f '{{.Server.Version}}' 2>/dev/null)"
  fi
  echo "== recent warning events"; kubectl get events -A --field-selector type=Warning --sort-by=.lastTimestamp 2>/dev/null | tail -20 | cut -c1-250
fi
echo "== $P: after"; bash ci/mem-report.sh 12
# Process/thread level (owner rule 2026-11-20): every process in every pod, its PSS, threads and thread groups.
# Idle measurements need the startup burst (jar and catalog loading) to pass first (2026-11-20 io pass).
if [ "${PROC_SETTLE:-0}" -gt 0 ] 2>/dev/null; then echo "== settling ${PROC_SETTLE}s before the process report"; sleep "$PROC_SETTLE"; fi
echo "== $P: processes"; sudo -n env "PATH=$PATH" "KUBECONFIG=${KUBECONFIG:-$HOME/.kube/config}" bash ci/proc-report.sh 45 2>/dev/null || bash ci/proc-report.sh 45
# YugabyteDB RPC mix (informational): which RPCs drive the idle tserver<->master traffic (2026-11-20: not heartbeats,
# not tablet count). Two samples of the *_count handler metrics 15 s apart; top methods by calls/s.
if kubectl -n database-tier get pod yb-master-0 >/dev/null 2>&1; then
  echo "== YugabyteDB RPC calls/s (top methods)"
  for t in "yb-master-0:7000" "yb-tserver-0:9000"; do
    u="/api/v1/namespaces/database-tier/pods/$t/proxy/prometheus-metrics"
    kubectl get --raw "$u" 2>/dev/null | grep -E '^handler_latency_.*_count' > /tmp/yb1.txt; sleep 15
    kubectl get --raw "$u" 2>/dev/null | grep -E '^handler_latency_.*_count' > /tmp/yb2.txt
    awk 'FNR==NR {a[$1]=$2; next} ($1 in a) {d=($2-a[$1])/15; if (d>0) printf "%.1f %s\n", d, $1}' /tmp/yb1.txt /tmp/yb2.txt \
      | sed -E 's/handler_latency_//; s/\{[^}]*\}//' | sort -nr | head -6 | sed "s|^|  ${t%%:*}: |"
  done
fi
# A/B for the catalog reads (2026-11-20: ~230 master Read/s from the streaming profile on): stop the Debezium
# connectors (YugabyteDB logical replication) for 45 s and sample the master's Read rate again, then resume them.
yb_reads() {
  u=/api/v1/namespaces/database-tier/pods/yb-master-0:7000/proxy/prometheus-metrics
  a=$(kubectl get --raw "$u" 2>/dev/null | awk '/^handler_latency_yb_tserver_TabletServerService_Read_count/ {s+=$2} END {print s+0}'); sleep 15
  b=$(kubectl get --raw "$u" 2>/dev/null | awk '/^handler_latency_yb_tserver_TabletServerService_Read_count/ {s+=$2} END {print s+0}')
  awk -v a="$a" -v b="$b" 'BEGIN {printf "%.1f", (b - a) / 15}'
}
if kubectl -n database-tier get pod yb-master-0 >/dev/null 2>&1 && kubectl -n streaming get kafkaconnector core-outbox >/dev/null 2>&1; then
  echo "== catalog reads A/B (Debezium connectors running vs stopped)"
  kubectl get --raw "/api/v1/namespaces/database-tier/pods/yb-tserver-0:9000/proxy/varz?raw=1" 2>/dev/null | grep -iE 'walsender|cdcsdk_.*(interval|poll)' | head -8 | sed 's/^/  flag: /'
  echo "  running: $(yb_reads) Read/s"
  conns=$(kubectl -n streaming get kafkaconnector -o name 2>/dev/null)
  for c in $conns; do kubectl -n streaming patch "$c" --type merge -p '{"spec":{"state":"stopped"}}' >/dev/null 2>&1; done
  sleep 45
  echo "  stopped: $(yb_reads) Read/s"
  for c in $conns; do kubectl -n streaming patch "$c" --type merge -p '{"spec":{"state":"running"}}' >/dev/null 2>&1; done
fi
# Every waypoint must have its proxy: a Service on a waypoint that never started answers nobody (cluster run 8, 2026-12-24:
# the namespace's admission rules refused the proxy, and the shop's calls to exchange-svc were 502).
if [ "$rc" -eq 0 ] && kubectl get gatewayclass istio-waypoint >/dev/null 2>&1; then
  echo "== waypoints"
  while read -r ns gw; do
    if kubectl -n "$ns" wait --for=condition=Programmed "gateways.gateway.networking.k8s.io/$gw" --timeout=120s >/dev/null 2>&1 \
       && kubectl -n "$ns" rollout status "deploy/$gw" --timeout=120s >/dev/null 2>&1; then
      echo "  $ns/$gw: running"
    else
      rc=1; echo "  $ns/$gw: FAILED (gating)"
      kubectl -n "$ns" get gateways.gateway.networking.k8s.io "$gw" -o jsonpath='{range .status.conditions[*]}    {.type}={.status} {.message}{"\n"}{end}' 2>/dev/null | cut -c1-600
      kubectl -n "$ns" get events --sort-by=.lastTimestamp 2>/dev/null | grep "$gw" | tail -4 | sed 's/^/    /' | cut -c1-400
      kubectl -n istio-system logs deploy/istiod --tail=400 2>/dev/null | grep -i "$gw" | grep -iE 'error|denied|fail' | tail -3 | sed 's/^/    istiod: /' | cut -c1-600
    fi
  done < <(kubectl get gateways.gateway.networking.k8s.io -A -o jsonpath='{range .items[?(@.spec.gatewayClassName=="istio-waypoint")]}{.metadata.namespace} {.metadata.name}{"\n"}{end}' 2>/dev/null)
fi
# Evidence custody smoke: with the security switch present, the published keys must be the transit operator key and the
# notary's own key (local dev keys are named exchange-svc / exchange-witness).
if [ "$rc" -eq 0 ] && kubectl -n core-platform get configmap exchange-evidence >/dev/null 2>&1; then
  echo "== evidence signers"
  # port-forward, not the API server's service proxy: exchange-svc's pods admit its API port only from the waypoint
  # (istio-config/exchange-identity.yaml), and the API server is outside the mesh
  kubectl -n core-platform port-forward svc/exchange-svc 18388:8089 >/dev/null 2>&1 & evpf=$!
  sleep 3
  curl -s --max-time 10 http://127.0.0.1:18388/v1/exchange/keys 2>/dev/null \
    | python3 -c "import json,sys; k=json.load(sys.stdin); print('  published keys:', sorted(k)); print('  notary witness:', 'yes' if 'notary-1' in k else 'NO (local witness)')" 2>/dev/null \
    || echo "  (exchange-svc keys endpoint not reachable)"
  # During a rolling update the old pod keeps answering with local keys while a new one may be failing: show both.
  if ! curl -s --max-time 10 http://127.0.0.1:18388/v1/exchange/keys 2>/dev/null | grep -q notary; then
    kubectl -n core-platform get pods -l app=exchange-svc --no-headers 2>&1 | cut -c1-140
    newest=$(kubectl -n core-platform get pods -l app=exchange-svc --sort-by=.metadata.creationTimestamp -o name 2>/dev/null | tail -1)
    [ -n "$newest" ] && kubectl -n core-platform logs "$newest" --tail=30 2>&1 | grep -iE 'evidence|openbao|notary|transit|error|exception|caused' | tail -12 | cut -c1-260
    echo "  restart job:"; kubectl -n core-platform logs job/exchange-evidence-restart --tail=5 2>&1 | cut -c1-200
    echo "  configmap: $(kubectl -n core-platform get configmap exchange-evidence -o jsonpath='{.data.DIFME_EVIDENCE_OPERATOR}' 2>&1)"
    kubectl -n argocd get application exchange-evidence -o jsonpath='  app: {.status.sync.status} {.status.health.status} {.status.operationState.phase} {.status.operationState.message}{"\n"}' 2>&1 | cut -c1-300
    kubectl -n core-platform get events --sort-by=.lastTimestamp 2>/dev/null | grep -iE 'exchange-evidence|exchange-svc' | tail -6 | cut -c1-220
  fi
  kill "$evpf" 2>/dev/null || true
fi
# Live buy smoke (informational): the full FR-01 path through the shopbot PWA's /api proxy.
if [ "$rc" -eq 0 ] && kubectl -n core-platform get svc pwa-shopbot >/dev/null 2>&1; then
  echo "== live buy through the PWA"
  # the rails profile restarts exchange-svc to pick up its rails settings (exchange-rails-restart): buy on the new pod
  kubectl -n core-platform rollout status deploy/exchange-svc --timeout=180s >/dev/null 2>&1 || echo "  (exchange-svc rollout not finished)"
  if kubectl -n card-network get deploy scheme-sim >/dev/null 2>&1 && ! kubectl -n fraud get svc tazama-tms >/dev/null 2>&1; then
    # the card network asks Tazama before each authorisation and fails closed without a verdict: the partner's buy
    # is declined 59 by design (cluster-verify 2026-12-12, rails without fraud). Run rails with the fraud profile.
    echo "  live buy: skipped: the card network runs without the fraud profile (fails closed, 59 by design)"
  else
    python3 ci/live-buy.py || true
  fi
fi
# Rails checks (informational): settings that only show in healthy pods' logs, which the failing-pod report never sees.
if [ "$rc" -eq 0 ] && kubectl -n acquirer get deploy hyperswitch >/dev/null 2>&1; then
  echo "== rails: network tokenization, PH-EE flows, security module"
  kubectl -n acquirer logs deploy/hyperswitch -c nts-public-key --tail=3 2>&1 | sed 's/^/  hyperswitch init: /' | cut -c1-200
  # The router enables network tokenization only with both halves present (hyperswitch.yaml); ask the container
  # rather than its log, whose first lines scroll away (run 13: "NOT on" read from a truncated log).
  if kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'test -s /nts/public.env && grep -q PRIVATE_KEY /vault/secrets/nts.env' 2>/dev/null; then
    echo "  hyperswitch: network tokenization on (public key and secrets present)"
  else
    echo "  hyperswitch: network tokenization NOT on: public.env $(kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'test -s /nts/public.env && echo present || echo missing' 2>&1 | tail -1), secrets $(kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'grep -q PRIVATE_KEY /vault/secrets/nts.env && echo present || echo missing' 2>&1 | tail -1)"
  fi
  echo "  hyperswitch: telemetry $(kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'tr "\0" "\n" < /proc/1/environ | grep -E "TELEMETRY__(TRACES|METRICS)_ENABLED" | tr "\n" " "' 2>&1 | cut -c1-160)"
  kubectl -n rails logs job/ph-ee-deploy-flows -c deploy --tail=2 2>&1 | sed 's/^/  ph-ee flows: /' | cut -c1-240
  kubectl -n rails logs deploy/hsm --tail=400 2>/dev/null | grep -iE "key release|attest|bootstrap|listening" | tail -4 | sed 's/^/  hsm: /' | cut -c1-200
  # D3: escrow movements through PH-EE (exchange-svc's PhEePaymentHub); booking failures are retried and logged.
  kubectl -n core-platform logs deploy/exchange-svc --tail=5000 2>/dev/null | grep -E "rails: |through Mifos PH-EE|CBS refused|CBS booking .* failed" \
    | tail -5 | sed 's/^/  exchange escrow: /' | cut -c1-260
  # Security module callers through the rails waypoint: the ACS's scheme-issued certificate (it exits after ~2 min
  # without one; --previous shows why), the scheme simulator's CA and token service, the module's refusals.
  for p in "" "--previous"; do
    kubectl -n rails logs deploy/acs $p --tail=300 2>/dev/null | grep -iE "signing certificate|scheme CA|security module|certificate request|fatal" \
      | tail -3 | sed "s/^/  acs${p:+ (previous)}: /" | cut -c1-260
  done
  kubectl -n card-network logs deploy/scheme-sim --tail=400 2>/dev/null | grep -iE "scheme CA|network tokenization|security module|nts" \
    | tail -3 | sed 's/^/  scheme-sim: /' | cut -c1-240
  kubectl -n rails logs deploy/hsm --tail=400 2>/dev/null | grep -iE " 4[0-9][0-9] |denied|error|refus" | tail -3 | sed 's/^/  hsm: /' | cut -c1-200
  # Does Hyperswitch accept the admin key the rails-worker uses (Secret hyperswitch, admin-api-key)?
  if adm=$(kubectl -n acquirer get secret hyperswitch -o jsonpath='{.data.admin-api-key}' 2>/dev/null | base64 -d) && [ -n "$adm" ]; then
    kubectl -n acquirer port-forward svc/hyperswitch 18282:8080 >/dev/null 2>&1 & hpf=$!; sleep 3
    code=$(curl -s -m 15 -o /dev/null -w '%{http_code}' -H "Authorization: admin-api-key=$adm" http://127.0.0.1:18282/accounts/difme_marketplace)
    echo "  hyperswitch admin key: GET /accounts/difme_marketplace -> HTTP $code (200 = key accepted; 401 = refused OR the merchant doesn't exist yet: the router answers a missing route merchant with 401)"
    dflt=$(curl -s -m 15 -o /dev/null -w '%{http_code}' -H "Authorization: admin-api-key=test_admin" http://127.0.0.1:18282/accounts/difme_marketplace)
    rh=$(kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c '. /vault/secrets/router.env 2>/dev/null; printf %s "$ROUTER__SECRETS__ADMIN_API_KEY" | sha256sum | cut -c1-12' 2>&1 | tail -1)
    echo "  hyperswitch admin key: router's key (router.env) sha256 $rh, Secret's $(printf %s "$adm" | sha256sum | cut -c1-12); built-in default test_admin -> HTTP $dflt"
    # A payment straight to the router (run 27: the worker's POST payments got the connection closed with no reply,
    # twice). Status, time and body of a 1 INR manual-capture charge on a Luhn-valid test card; then the router's errors.
    kubectl -n acquirer wait --for=condition=Ready pod -l app=hyperswitch --timeout=180s >/dev/null 2>&1
    pk=$(curl -s -m 20 --retry 6 --retry-delay 10 --retry-all-errors -X POST -H "Authorization: admin-api-key=$adm" -H 'Content-Type: application/json' \
      -d '{"name":"verify-probe","expiration":"never"}' http://127.0.0.1:18282/api_keys/difme_marketplace | sed -n 's/.*"api_key":"\([^"]*\)".*/\1/p')
    if [ -n "$pk" ]; then
      curl -s -m 60 -o /tmp/hs-pay.json -w '  hyperswitch probe payment: HTTP %{http_code} in %{time_total}s\n' -X POST -H "api-key: $pk" -H 'Content-Type: application/json' \
        -d '{"amount":100,"currency":"INR","confirm":true,"capture_method":"manual","payment_method":"card","payment_method_type":"credit","authentication_type":"no_three_ds","description":"verify probe","payment_method_data":{"card":{"card_number":"4375510000000007","card_exp_month":"12","card_exp_year":"2030","card_holder_name":"verify probe","card_cvc":"123"}}}' \
        http://127.0.0.1:18282/payments 2>&1 || echo "  hyperswitch probe payment: curl exit $? (connection closed or timed out)"
      echo "  hyperswitch probe body: $(head -c 400 /tmp/hs-pay.json 2>/dev/null)"
      python3 "$(dirname "$0")/reauth-check.py" http://127.0.0.1:18282 /tmp/hs-pay.json <<<"$pk" || rc=1
    else
      echo "  hyperswitch probe payment: no API key issued"
    fi
    echo "  hyperswitch router restarts: $(kubectl -n acquirer get pods -l app=hyperswitch -o jsonpath='{range .items[*].status.containerStatuses[*]}{.name}={.restartCount} last={.lastState.terminated.reason}/{.lastState.terminated.exitCode} {end}' 2>/dev/null)"
    # How the previous router died (run 29: a payment hung ~60 s, then the router restarted). Messages only.
    kubectl -n acquirer logs deploy/hyperswitch -c router --previous --tail=20000 2>/dev/null | grep -viE 'superposition|LocalResolutionProvider' \
      | sed -E 's/.*"level":"([A-Z]+)".*"time":"([^"]+)".*"message":"([^"]{0,180}).*"flow":"([^"]*)".*/\2 \1 [\4] \3/; s/.*"level":"([A-Z]+)".*"time":"([^"]+)".*"message":"([^"]{0,220}).*/\2 \1 \3/' \
      | tail -45 | sed 's/^/  hyperswitch router (previous): /' | cut -c1-330
    kubectl -n acquirer logs deploy/hyperswitch -c router --tail=3000 2>/dev/null | grep -iE 'panic|"level":"(ERROR|WARN)"|ERROR|thread .* panicked' \
      | grep -viE 'health' | tail -10 | sed 's/^/  hyperswitch router: /' | cut -c1-400
    # The probe's own payment, step by step (run 34: POST /payments hung 60 s with the router otherwise healthy and the
    # scheme untouched, so the flow waits on something before the connector). Time, level, message, last 40 lines.
    kubectl -n acquirer logs deploy/hyperswitch -c router --tail=20000 2>/dev/null | grep '"flow":"PaymentsCreate"' | grep -v 'Lock busy by other request' \
      | sed -E 's/\\"//g; s/.*"level":"([A-Z]+)".*"time":"([^"]+)".*"message":"([^"]{0,240}).*/\2 \1 \3/' \
      | tail -70 | sed 's/^/  hyperswitch payment step: /' | cut -c1-320
    # The acquirer leg on its own (run 36: the router's connector call to iso-adapter ran into its 30 s timeout, and the
    # scheme saw nothing). (1) straight to iso-adapter through a port-forward: the app; (2) from a pod in rails: the
    # router's path through the mesh. The same body Hyperswitch's test processor sends.
    acq=$(kubectl -n acquirer get secret hyperswitch -o jsonpath='{.data.acquirer-api-key}' 2>/dev/null | base64 -d)
    body='{"amount":100,"currency":"INR","payment_method_data":{"card":{"number":"4375510000000007","expiry_month":"12","expiry_year":"2030","cvc":"123"}}}'
    kubectl -n acquirer port-forward svc/iso-adapter 18284:8080 >/dev/null 2>&1 & ipf=$!; sleep 3
    curl -s -m 20 -o /tmp/acq.json -w '  acquirer direct: HTTP %{http_code} in %{time_total}s' -X POST -H "api-key: $acq" -H 'Content-Type: application/json' \
      -d "$body" http://127.0.0.1:18284/dummy-connector/payment; echo " $(head -c 200 /tmp/acq.json 2>/dev/null)"
    kill $ipf 2>/dev/null
    ovr=$(ACQ="$acq" BODY="$body" python3 -c 'import json,os
c={"name":"acq-mesh-probe","image":"curlimages/curl:8.11.1","args":["-s","-m","20","-o","/dev/null","-w","HTTP %{http_code} in %{time_total}s",
   "-X","POST","-H","api-key: "+os.environ["ACQ"],"-H","Content-Type: application/json","-d",os.environ["BODY"],
   "http://iso-adapter.acquirer.svc:8080/dummy-connector/payment"],
   "resources":{"requests":{"cpu":"10m","memory":"16Mi"},"limits":{"memory":"32Mi"}},
   "securityContext":{"allowPrivilegeEscalation":False,"readOnlyRootFilesystem":True,"capabilities":{"drop":["ALL"]}}}
print(json.dumps({"spec":{"securityContext":{"runAsNonRoot":True,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[c]}}))')
    timeout 150 kubectl -n rails run acq-mesh-probe --rm -i --restart=Never --quiet --image=curlimages/curl:8.11.1 --labels=difme/team=rails \
      --overrides="$ovr" --pod-running-timeout=90s 2>&1 | tail -2 | sed 's/^/  acquirer via mesh (pod in rails): /' | cut -c1-300
    # From the router's own container (run 37: iso-adapter answers in <1 s directly and from another rails pod, yet the
    # router's connector call never reaches it): the base URL the router process actually has, and a raw TCP + HTTP
    # request to iso-adapter from that pod (bash /dev/tcp, no curl in the image).
    echo "  router env: $(kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'tr "\0" "\n" < /proc/1/environ | grep -E "DUMMYCONNECTOR|_PROXY|NO_PROXY" | sed "s/=.*KEY.*/=<redacted>/"' 2>&1 | tr '\n' ' ' | cut -c1-300)"
    echo "  router -> iso-adapter (tcp): $(timeout 20 kubectl -n acquirer exec deploy/hyperswitch -c router -- bash -c 'exec 3<>/dev/tcp/iso-adapter.acquirer.svc/8080 || exit 7; printf "GET /healthz HTTP/1.0\r\nHost: iso-adapter\r\n\r\n" >&3; timeout 8 head -c 120 <&3' 2>&1 | tr '\r\n' '  ' | cut -c1-200) (exit $?)"
    # The router's request shape over raw TCP from its own container: HTTP/1.1 keep-alive POST with the key in
    # Authorization. Time to the status line.
    echo "  router -> iso-adapter (keep-alive POST): $(timeout 25 kubectl -n acquirer exec deploy/hyperswitch -c router -- env ACQ="$acq" bash -c '
      b="{\"amount\":100,\"currency\":\"INR\",\"payment_method_data\":{\"card\":{\"number\":\"4375510000000007\",\"expiry_month\":\"12\",\"expiry_year\":\"2030\"}}}"
      exec 3<>/dev/tcp/iso-adapter.acquirer.svc/8080 || exit 7; s=$(date +%s%N)
      printf "POST /dummy-connector/payment HTTP/1.1\r\nHost: iso-adapter.acquirer.svc:8080\r\nAuthorization: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: keep-alive\r\n\r\n%s" "$ACQ" ${#b} "$b" >&3
      IFS= read -r -t 15 line <&3; echo "$line in $(( ($(date +%s%N)-s)/1000000 )) ms"' 2>&1 | tr -d '\r' | head -c 200)"
    # The test processor's calls land on DIFME's acquirer (iso-adapter -> ISO 8583 -> scheme-sim).
    # What the scheme decided (masked PANs): MTI, response code, state (run 31: a charge declined 05, cause unknown).
    kubectl -n card-network port-forward svc/scheme-sim 18283:8080 >/dev/null 2>&1 & spf=$!; sleep 3
    curl -s -m 10 'http://127.0.0.1:18283/v1/transactions?limit=8' \
      | python3 -c 'import json,sys; ts=json.load(sys.stdin).get("transactions") or []; print("  scheme txn: %d processed" % len(ts)); [print("  scheme txn: %s %s %s rc=%s %s %s" % (t.get("at","")[:19], t.get("mti"), t.get("pan"), t.get("responseCode"), t.get("state"), t.get("amountMinor"))) for t in ts[-8:]]' 2>/dev/null \
      || echo "  scheme txn: not readable"
    kill $spf 2>/dev/null
    kubectl -n acquirer logs deploy/iso-adapter --tail=2000 2>/dev/null | tail -14 | sed 's/^/  iso-adapter: /' | cut -c1-300
    kill $hpf 2>/dev/null
  fi
  # D3 (c): card checkout on PH-EE (DifmeCardCheckout/DifmeCardRefund answered by the rails-worker).
  # The flow retries a failed task after 5 s: wait, so the report shows how it ended (run 26 printed only the first try).
  sleep 20
  kubectl -n rails logs deploy/rails-worker --tail=2000 2>/dev/null | grep -E "flows worker|card task|hyperswitch-|tazama-check|fineract-open-account|Fluxnova poll|ERROR|Exception" \
    | tail -12 | sed 's/^/  card checkout: /' | cut -c1-240
  kubectl -n rails logs deploy/rails-worker --tail=20000 2>/dev/null | grep "not captured" | tail -8 | sed 's/^/  refused for fraud: /' | cut -c1-400
  # Network tokens through Hyperswitch (informational): tokenise on a saved card, cryptogram (TAVV) on the next charge.
  timeout 240 python3 ci/hyperswitch-nt-check.py 2>&1 | cut -c1-400
  # ADR-030 step 2 (informational): an agent's VIC credential charged by the merchant through Hyperswitch, marked by the scheme.
  timeout 240 python3 ci/vic-cluster-check.py 2>&1 | cut -c1-400
  # The card issuer, the ACS and the agent PSP refuse without a risk verdict (TAZAMA_FAIL_OPEN=false): their checks
  # below pass only where the fraud profile runs too.
  kubectl -n fraud get svc tazama-tms >/dev/null 2>&1 \
    || echo "  note: fraud profile not deployed: card, 3-D Secure and agent-PSP checks below fail closed (no risk verdict) by design"
  # ADR-030 step 4 + ADR-027 (informational): the agent PSP with a cardholder in a real browser (Chromium WebAuthn,
  # virtual authenticator), push through ntfy, and the agent's credential charged through Hyperswitch.
  if kubectl -n agent-psp get deploy agent-psp >/dev/null 2>&1; then
    (cd ci/browser && npm install --no-save --no-audit --no-fund --silent playwright@1.57.0 >/dev/null 2>&1 \
      && npx --yes playwright install --with-deps chromium >/dev/null 2>&1) || echo "  agent-psp: browser setup failed"
    kubectl -n agent-psp port-forward svc/agent-psp 18300:8080 >/dev/null 2>&1 & apf=$!
    kubectl -n rails port-forward svc/ntfy 18301:8080 >/dev/null 2>&1 & npf=$!
    kubectl -n acquirer port-forward svc/hyperswitch 18302:8080 >/dev/null 2>&1 & hspf=$!
    kubectl -n merchant port-forward svc/shop 18312:8080 >/dev/null 2>&1 & shpf=$!
    kubectl -n card-network port-forward svc/scheme-sim 18288:8080 >/dev/null 2>&1 & sspf=$!
    kubectl -n partner-agent port-forward svc/partner-agent 18303:8080 >/dev/null 2>&1 & papf=$!
    kubectl -n core-platform port-forward svc/exchange-svc 18389:8089 >/dev/null 2>&1 & expf=$!
    kubectl -n rails port-forward svc/card-issuer 18322:8080 >/dev/null 2>&1 & cipf=$!
    sleep 4
    adm=$(kubectl -n agent-psp get secret agent-psp -o jsonpath='{.data.admin-token}' | base64 -d)
    hsadm=$(kubectl -n acquirer get secret hyperswitch -o jsonpath='{.data.admin-api-key}' | base64 -d)
    patok=$(kubectl -n partner-agent get secret partner-agent -o jsonpath='{.data.partner-app-token}' 2>/dev/null | base64 -d)
    timeout 420 python3 ci/agent-psp-check.py --card-issuer http://127.0.0.1:18322 --psp http://agent-psp.difme.local:18300 --api http://127.0.0.1:18300 --admin "$adm" \
      --host agent-psp.difme.local=127.0.0.1 --host shop.difme.local=127.0.0.1 --ntfy http://127.0.0.1:18301 --hyperswitch http://127.0.0.1:18302 --hs-admin "$hsadm" \
      --shop-agent "kubectl -n agent-psp exec deploy/agent-psp -- /usr/local/bin/shop-agent -scheme http://scheme-sim.card-network.svc:8080 -psp http://127.0.0.1:8080 -shop http://shop.merchant.svc:8080" \
      --shop-browser http://shop.difme.local:18312 --scheme-api http://127.0.0.1:18288 \
      --partner-agent http://127.0.0.1:18303 --partner-app-token "$patok" --exchange http://127.0.0.1:18389 2>&1 | cut -c1-400
    # ADR-031: a partner that runs its own agent; it exists for this check only
    if kubectl apply -f ci/own-agent.yaml >/dev/null && kubectl -n partner-agent rollout status deploy/own-agent --timeout=120s >/dev/null; then
      kubectl -n partner-agent port-forward deploy/own-agent 18381:8081 >/dev/null 2>&1 & oapf=$!
      sleep 3
      timeout 240 python3 ci/own-agent-check.py --exchange http://127.0.0.1:18389 --agent http://127.0.0.1:18381 2>&1 | cut -c1-400
      [ "${PIPESTATUS[0]}" = 0 ] || rc=1
      kill $oapf 2>/dev/null
    else
      echo "  own agent: FAILED: the simulated partner's agent did not start"; rc=1
      kubectl -n partner-agent get pods -l app=own-agent 2>&1 | sed 's/^/    /'
    fi
    kubectl delete -f ci/own-agent.yaml --wait=false >/dev/null 2>&1
    # ADR-018: the same agent and cardholder with a card on the second, simulated network
    if ! kubectl -n fraud get svc tazama-tms >/dev/null 2>&1; then
      echo "  second network: skipped: needs the fraud profile (a card network without a risk verdict fails closed)"
    elif kubectl -n card-network-b get deploy scheme-sim >/dev/null 2>&1; then
      kubectl -n card-network port-forward svc/scheme-sim 18583:8583 >/dev/null 2>&1 & isoa=$!
      kubectl -n card-network-b port-forward svc/scheme-sim 18289:8080 18584:8583 >/dev/null 2>&1 & netb=$!
      kubectl -n acquirer port-forward svc/threeds-server 18311:8080 >/dev/null 2>&1 & tdsb=$!
      kubectl -n acquirer port-forward svc/iso-adapter 18285:8080 >/dev/null 2>&1 & isob=$!
      sleep 3
      timeout 300 python3 ci/second-network-check.py --card-issuer http://127.0.0.1:18322 --psp http://agent-psp.difme.local:18300 --api http://127.0.0.1:18300 --admin "$adm" \
        --host agent-psp.difme.local=127.0.0.1 --hyperswitch http://127.0.0.1:18302 --hs-admin "$hsadm" --network-a http://127.0.0.1:18288 --iso-a 127.0.0.1:18583 \
        --network-b http://127.0.0.1:18289 --iso-b 127.0.0.1:18584 \
        --threeds http://127.0.0.1:18311 --acquirer http://127.0.0.1:18285 2>&1 | cut -c1-400
      [ "${PIPESTATUS[0]}" = 0 ] || rc=1
      kill $isoa $netb $tdsb $isob 2>/dev/null
    fi
    # ADR-043: the shop page's tools for a browser's agent (localhost: browsers offer them on secure pages only)
    timeout 90 node ci/browser/shop-tools.mjs http://localhost:18312 2>&1 | cut -c1-300
    kubectl -n agent-psp logs deploy/agent-psp --tail=40 2>/dev/null | grep -E "agent-psp:" | tail -8 | sed 's/^/    /' | cut -c1-240
    kubectl -n partner-agent logs deploy/partner-agent --tail=10 2>/dev/null | sed 's/^/    /' | cut -c1-240
    kubectl -n rails logs deploy/rails-worker --tail=300 2>/dev/null | grep -E "card task hyperswitch-(charge|capture)|network.token|nt:" | tail -4 | sed 's/^/    partner buy (rails-worker): /' | cut -c1-240
    kill $apf $npf $hspf $shpf $sspf $papf $expf $cipf 2>/dev/null
  fi
  # ADR-027 (informational): 3-D Secure end to end through the 3DS Server, the directory server and the ACS, the
  # cardholder in real Chromium: passkey enrolment, merchant SPC (falls back to the ACS's challenge where the browser
  # has no SPC), the ACS's passkey challenge, an out-of-band challenge pushed through ntfy, frictionless, 3RI.
  if kubectl -n acquirer get deploy threeds-server >/dev/null 2>&1 && kubectl -n card-network get deploy ds >/dev/null 2>&1; then
    kubectl -n rails port-forward svc/card-issuer 18320:8080 >/dev/null 2>&1 & p1=$!
    kubectl -n rails port-forward svc/acs 18310:8090 >/dev/null 2>&1 & p2=$!
    kubectl -n acquirer port-forward svc/threeds-server 18311:8080 >/dev/null 2>&1 & p3=$!
    kubectl -n rails port-forward svc/ntfy 18301:8080 >/dev/null 2>&1 & p4=$!
    kubectl -n card-network port-forward svc/scheme-sim 18314:8080 >/dev/null 2>&1 & p5=$!
    sleep 4
    itok=$(kubectl -n rails get secret acs -o jsonpath='{.data.issuer-token}' | base64 -d)
    timeout 300 python3 ci/threeds-check.py --card-issuer http://127.0.0.1:18320 --acs http://127.0.0.1:18310 --issuer-token "$itok" \
      --threeds http://127.0.0.1:18311 --ntfy http://127.0.0.1:18301 --scheme-ca http://127.0.0.1:18314 --host acs.difme.local=127.0.0.1 --host 3ds.difme.local=127.0.0.1 \
      --origin http://acs.difme.local:18310 --origin http://3ds.difme.local:18311 2>&1 | cut -c1-400 | tee /tmp/threeds.out
    kill $p1 $p2 $p3 $p4 $p5 2>/dev/null
    if grep -q "3ds: FAILED" /tmp/threeds.out; then   # where the AReq/ARes broke: the three hops' own logs
      kubectl -n acquirer logs deploy/threeds-server --tail=15 2>/dev/null | sed 's/^/    threeds-server: /' | cut -c1-260
      kubectl -n card-network logs deploy/ds --tail=15 2>/dev/null | sed 's/^/    ds: /' | cut -c1-260
      kubectl -n rails logs deploy/acs --tail=15 2>/dev/null | sed 's/^/    acs: /' | cut -c1-260
    fi
  fi
  # ADR-026 (informational until it has passed once): card-present authorisations through the acquirer. A foreign ARQC
  # and a wrong track 2 CVV are declined by card-issuer for those reasons; issuer scripts queue. Genuine ARQCs/ARPCs
  # are proven by the live tests (card-present workflow): the cluster's chip keys never leave the module.
  if kubectl -n rails get deploy card-issuer >/dev/null 2>&1 && kubectl -n acquirer get deploy iso-adapter >/dev/null 2>&1; then
    kubectl -n rails port-forward svc/card-issuer 18321:8080 >/dev/null 2>&1 & cp1=$!
    kubectl -n acquirer port-forward svc/iso-adapter 18285:8080 >/dev/null 2>&1 & cp2=$!
    possim=""
    if kubectl -n merchant get deploy pos-sim >/dev/null 2>&1; then
      kubectl -n merchant port-forward svc/pos-sim 18286:8080 >/dev/null 2>&1 & cp3=$!
      possim="--pos-sim http://127.0.0.1:18286"
    fi
    if kubectl -n card-bureau get deploy bureau-sim >/dev/null 2>&1; then
      kubectl -n card-bureau port-forward deploy/bureau-sim 18287:8080 >/dev/null 2>&1 & cp4=$!
      possim="$possim --bureau http://127.0.0.1:18287"
    fi
    sleep 4
    timeout 480 python3 ci/card-present-check.py --card-issuer http://127.0.0.1:18321 --acquirer http://127.0.0.1:18285 $possim --fund-from-cluster \
      --issuer-logs "kubectl -n rails logs deploy/card-issuer --since=10m" 2>&1 | cut -c1-400
    kubectl -n acquirer logs deploy/iso-adapter --tail=50 2>/dev/null | grep -E "zone PIN key" | sed 's/^/  card-present: /' | cut -c1-200
    kill ${cp3:-} ${cp4:-} 2>/dev/null
    kubectl -n rails logs deploy/hsm --tail=400 2>/dev/null | grep -E "key (imk-dcvv|zpk) " | sed 's/^/  card-present: /' | cut -c1-200
    kubectl -n card-network logs deploy/hsm-network --tail=400 2>/dev/null | grep -E "key (zpk-acq|zpk-iss|cvk|zmk-iss)|imported" | tail -6 | sed 's/^/  network: /' | cut -c1-200
    kubectl -n card-network logs deploy/scheme-sim --tail=400 2>/dev/null | grep -iE "issuer key" | tail -3 | sed 's/^/  network: /' | cut -c1-200
    # why a capture came back 91 with a valid ARPC: the network's clear call to the issuer and the issuer's own reason
    kubectl -n card-network logs deploy/scheme-sim --since=10m 2>/dev/null | grep -E "clearing at the issuer|reversal at the issuer" | tail -4 | sed 's/^/  network: /' | cut -c1-400
    kubectl -n rails logs deploy/card-issuer --since=10m 2>/dev/null | grep -E "clearing" | tail -4 | sed 's/^/  card-issuer: /' | cut -c1-400
    kubectl -n merchant logs deploy/hsm-possim --tail=40 2>/dev/null | grep -iE "error|released|start" | tail -3 | sed 's/^/  pos-sim module: /' | cut -c1-200
    kill $cp1 $cp2 2>/dev/null
  fi
  # D3 (d/e): a cross-bank payment through the Mojaloop switch to the other bank.
  if ! kubectl -n process get svc fluxnova >/dev/null 2>&1; then
    # the check opens its account through the account-opening process, which runs on the process profile's engine
    echo "  mojaloop cross-bank: skipped: needs the process profile"
  elif kubectl -n mojaloop get deploy mojaloop-switch >/dev/null 2>&1 && kubectl -n payee-bank get deploy payeefsp-sdk >/dev/null 2>&1; then
    # Gating since run 44 (it has passed on every run since 20): a failed cross-bank payment fails the profile.
    # PIPESTATUS: the check's own exit code, not cut's.
    timeout 300 python3 ci/mojaloop-cluster-check.py 2>&1 | cut -c1-500
    if [ "${PIPESTATUS[0]}" -ne 0 ]; then
      rc=1
      echo "  mojaloop cross-bank: FAILED (gating); errors from the parties involved:"
      for d in ph-ee-connector-ams-mifos ph-ee-connector-mojaloop ph-ee-connector-channel mojaloop-switch payeefsp-sdk payeefsp-simulator; do
        n=rails; case $d in payeefsp-*) n=payee-bank;; mojaloop-switch) n=mojaloop;; esac
        kubectl -n $n logs deploy/$d --tail=400 2>/dev/null | grep -iE "error|exception|fail|refus|denied|timeout" | grep -v "engine unreachable" \
          | tail -4 | sed "s/^/    $d: /" | cut -c1-260
      done
    fi
  fi
  # ADR-025 lending: Fineract setup (penal charge, write-off / restructuring reasons, loan events) and saga-orchestrator's
  # collections queue and portfolio reports (informational until it has passed on a run).
  if kubectl -n rails get deploy fineract >/dev/null 2>&1 && kubectl -n core-platform get deploy saga-orchestrator >/dev/null 2>&1; then
    echo "== lending (ADR-025)"
    timeout 240 python3 ci/lending-check.py 2>&1 | cut -c1-400
    [ "${PIPESTATUS[0]}" -eq 0 ] || echo "  lending: FAILED (informational)"
  fi
  # The bank app's accounts facade (rails-worker /bank/v1, ADR-035/039; informational until it has passed on a run):
  # two fresh customers, scoping (another customer's account is 404), payees, transfers within limits, idempotency,
  # and the edge refusing a forged identity header without a token.
  if kubectl -n rails get deploy fineract >/dev/null 2>&1 && kubectl -n rails get svc rails-worker >/dev/null 2>&1; then
    echo "== bank accounts facade"
    timeout 600 python3 ci/bank-check.py 2>&1 | cut -c1-400
    [ "${PIPESTATUS[0]}" -eq 0 ] || echo "  bank: FAILED (informational)"
  fi
  # Per-resource separation in Trustee: the hsm's keys must be refused to the notary's measurement (gating since run 51).
  if kubectl -n rails get deploy hsm >/dev/null 2>&1 && kubectl -n security get svc trustee-kbs >/dev/null 2>&1; then
    echo "== tee resource separation"
    timeout 200 bash ci/tee-separation-check.sh 2>&1 | cut -c1-300
    [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  tee separation: FAILED (gating)"; }
  fi
  # LMK rotation drill with the live Trustee KBS and OpenBao (last, because it restarts the hsm 3x).
  if kubectl -n rails get deploy hsm >/dev/null 2>&1 && kubectl -n argocd get application card-security >/dev/null 2>&1; then
    echo "== security module LMK rotation drill"
    # Gating since run 51 (passed in runs 49 and 51): a drill that changes or loses a key fails the profile.
    timeout 1200 bash ci/hsm-rotation-drill.sh 2>&1 | cut -c1-300
    [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  lmk drill: FAILED (gating)"; }
  fi
fi
# quinn-hub (PDF §5.2, ADR-016, informational): the QUIC front door is up, the edge's UDP listener routes to it, it
# answers health and metrics, and which WASI plug-ins it loaded (HUB_PLUGINS; none configured is reported, not hidden).
# The phone of ci/phone-check.py is a pod: the way in from outside (the edge's UDP listener) is not covered.
if [ "$rc" -eq 0 ] && [ "$P" = hub ] && kubectl -n quinn-hub get statefulset quinn-hub >/dev/null 2>&1; then
  echo "== quinn-hub"
  echo "  hub: ready $(kubectl -n quinn-hub get statefulset quinn-hub -o jsonpath='{.status.readyReplicas}/{.spec.replicas}' 2>/dev/null)"
  echo "  hub: UDPRoute quic-hub on difme-edge: $(kubectl -n quinn-hub get udproute quic-hub -o jsonpath='{range .status.parents[*].conditions[*]}{.type}={.status} {end}' 2>/dev/null)"
  kubectl -n quinn-hub port-forward svc/quinn-hub 18330:9100 >/dev/null 2>&1 & hpf=$!
  sleep 3
  echo "  hub: /healthz -> $(curl -s -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:18330/healthz)"
  curl -s --max-time 5 http://127.0.0.1:18330/metrics | grep -E '^difme_hub_(sessions_(active|opened_total|refused_total)|plugin_refusals_total) ' | sed 's/^/  hub: /'
  kill $hpf 2>/dev/null
  echo "  hub: certificate: $(kubectl -n quinn-hub get secret quinn-hub-tls -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d | openssl x509 -noout -subject -issuer -enddate 2>/dev/null | tr '\n' ' ')"
  pl=$(kubectl -n quinn-hub logs statefulset/quinn-hub --tail=500 2>/dev/null | grep -c "hub: plug-in ")
  echo "  hub: WASI plug-ins loaded: $pl ($([ -n "$(kubectl -n quinn-hub get statefulset quinn-hub -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="HUB_PLUGINS")].value}' 2>/dev/null)" ] && echo "HUB_PLUGINS set" || echo "HUB_PLUGINS not set"))"
  # Counts: a phone pays without a network and syncs through the hub (ADR-016).
  timeout 900 python3 ci/phone-check.py || rc=1
fi
# Credentials and mandates (ADR-034, gating): issuer key and status lists, OpenID4VCI issue → revoke → status bit,
# UIDAI sandbox → OVSE (selective disclosure, single-use nonce, refused after revocation, consent deletion receipt),
# NoAutonomousESign for an agent workload, and no Aadhaar-shaped value in the pod log. The positive mandate and eSign
# paths need a registered device EAT, which the dev attestation policy has none of; unit tests cover them.
if [ "$rc" -eq 0 ] && [ "$P" = vc ] && kubectl -n vc get deploy vc-mandate-svc >/dev/null 2>&1; then
  echo "== vc"
  kubectl -n vc port-forward svc/vc-mandate-svc 18095:8095 >/dev/null 2>&1 & vpf=$!
  sleep 3
  python3 -c "import cryptography" 2>/dev/null || pip install -q --break-system-packages cryptography 2>&1 | tail -1
  timeout 900 python3 ci/vc-check.py --vc http://127.0.0.1:18095 --register-device --k6 "${VC_K6:-20:45}" --log-cmd "kubectl -n vc logs deploy/vc-mandate-svc --tail=5000" 2>&1 | cut -c1-300
  [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  vc: FAILED (gating)"; kubectl -n vc logs deploy/vc-mandate-svc --tail=400 2>&1 | grep -E 'ERROR|Caused by' | tail -15 | cut -c1-300; }
  kill $vpf 2>/dev/null
  # The kill-switch audit reaches Kafka (vc_outbox -> mandates.status.v1); only when the streaming profile runs too.
  kp=$(kubectl -n streaming get pod -l strimzi.io/name=difme-kafka -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [ "$rc" -eq 0 ] && [ -n "$kp" ]; then
    ev=$(kubectl -n streaming exec "$kp" -- /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
      --topic mandates.status.v1 --from-beginning --timeout-ms 20000 2>/dev/null)
    if grep -q '"registered"' <<<"$ev" && grep -q '"kill_switch"' <<<"$ev"; then echo "  mandate status events on Kafka: ok ($(grep -c mandate_id <<<"$ev"))"
    else rc=1; echo "  mandate status events on Kafka: FAILED (gating): registered and kill_switch expected, got $(grep -c mandate_id <<<"$ev") events"; fi
  fi
fi
# OfferMate (ADR-042, gating): through the edge only. Two shoppers sign in (code flow + PKCE at the realm offermate);
# a forged X-Difme-Customer is ignored, one shopper never reaches the other's objects, the agent asks the front door
# (spec-compiler through core-platform's waypoint), the web build's session is HttpOnly cookies under the strict CSP. With
# offermate-sim also the simulated stores, banks and affiliate network, and the agent's browser at each kind of checkout.
if [ "$rc" -eq 0 ] && [[ "$P" == offermate || "$P" == offermate-sim ]] && kubectl -n core-platform get deploy offermate-svc >/dev/null 2>&1; then
  echo "== offermate"
  kubectl -n core-platform rollout status deploy/offermate-svc deploy/hsm-offermate deploy/spec-compiler deploy/offermate-web deploy/checkout-browser --timeout=300s 2>&1 | tail -5
  timeout 1200 python3 ci/offermate-check.py 2>&1 | cut -c1-300
  [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  offermate: FAILED (gating)"
    for d in offermate-svc spec-compiler hsm-offermate checkout-browser; do kubectl -n core-platform logs deploy/$d --tail=300 2>&1 | grep -E 'ERROR|WARN|Caused by' | tail -6 | sed "s/^/    $d: /" | cut -c1-300; done; }
fi
# The task market to its settlement (ADR-036/037, gating): two outside agents deal through the edge, the verifier node
# judges their work, the exchange pays or slashes on its receipt; needs rails for the card network's agent directory.
if [ "$rc" -eq 0 ] && [ "$P" = ome ] && kubectl -n verifier get deploy verifier >/dev/null 2>&1; then
  echo "== ome"
  if kubectl -n card-network get deploy scheme-sim >/dev/null 2>&1; then
    kubectl -n core-platform rollout status deploy/exchange-svc --timeout=300s 2>&1 | tail -1
    kubectl -n verifier rollout status deploy/verifier deploy/hsm-verifier --timeout=300s 2>&1 | tail -2
    python3 -c "import cryptography" 2>/dev/null || pip install -q --break-system-packages cryptography 2>&1 | tail -1
    timeout 900 python3 ci/ome-check.py 2>&1 | cut -c1-400
    [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  ome: FAILED (gating)"
      for d in verifier/verifier verifier/hsm-verifier core-platform/exchange-svc; do
        kubectl -n "${d%/*}" logs "deploy/${d#*/}" --tail=300 2>&1 | grep -iE 'ERROR|WARN|Caused by|receipt|panic' | tail -8 | sed "s|^|    ${d#*/}: |" | cut -c1-300; done; }
  else
    echo "  ome: skipped (no card network, so no agent directory: the rails profile is not deployed)"
  fi
fi
# Work given out from the bank app (ADR-038 B7, gating): a signed-in customer, their limit signed on the device, the fee
# held in Fineract. Needs rails (the bank's side) and vc (the limit is a mandate).
if [ "$rc" -eq 0 ] && [ "$P" = ome ] && kubectl -n verifier get deploy verifier >/dev/null 2>&1; then
  echo "== delegation"
  if kubectl -n rails get deploy rails-worker >/dev/null 2>&1 && kubectl -n vc get deploy vc-mandate-svc >/dev/null 2>&1; then
    timeout 1200 python3 ci/delegation-check.py 2>&1 | cut -c1-400
    [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  delegation: FAILED (gating)"
      for d in rails/rails-worker core-platform/exchange-svc vc/vc-mandate-svc verifier/verifier; do
        kubectl -n "${d%/*}" logs "deploy/${d#*/}" --tail=300 2>&1 | grep -iE 'ERROR|WARN|Caused by|receipt|panic' | tail -8 | sed "s|^|    ${d#*/}: |" | cut -c1-300; done; }
  else
    echo "  delegation: skipped (needs the rails and vc profiles)"
  fi
fi
# Open finance and the commerce engine (ADR-040/043, gating): through the edge as agents, sellers and the bank app. An
# agent reads a balance and buys at two sellers with one approval on an attested device; needs vc and rails. Classes of
# agents for shared data are certified through the conformance suite at the verifier node, which this profile brings.
if [ "$rc" -eq 0 ] && [ "$P" = openfinance ] && kubectl -n open-finance get deploy open-finance-gw >/dev/null 2>&1; then
  echo "== openfinance"
  kubectl -n verifier rollout status deploy/verifier deploy/hsm-verifier --timeout=300s 2>&1 | tail -2
  python3 -c "import cryptography, grpc" 2>/dev/null || pip install -q --break-system-packages cryptography grpcio 2>&1 | tail -1
  timeout 1500 python3 ci/openfinance-check.py 2>&1 | cut -c1-400
  [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  openfinance: FAILED (gating)"
    for d in open-finance/open-finance-gw open-finance/upi-sim open-finance/hsm-openfinance open-finance/aa-confidential-svc open-finance/aa-sim open-finance/hsm-aa verifier/verifier commerce/commerce-engine commerce/hsm-commerce; do
      kubectl -n "${d%/*}" logs "deploy/${d#*/}" --tail=300 2>&1 | grep -iE 'ERROR|WARN|Caused by|fail|panic' | tail -6 | sed "s|^|    ${d#*/}: |" | cut -c1-300; done; }
fi
# MF vertical (ADR-035, gating when rails is up): mf-sim's investor order paid A2A through the PH-EE channel into the
# fund house's collection account, folio credential offered, agent order without a valid closed mandate refused, SIP
# presented NACH-style. Without the rails profile there is no PH-EE to settle through, so the check is skipped.
if [ "$rc" -eq 0 ] && [ "$P" = vc ] && kubectl -n mf get deploy mf-sim >/dev/null 2>&1; then
  echo "== mf"
  if kubectl -n rails get deploy ph-ee-connector-channel >/dev/null 2>&1; then
    timeout 600 python3 ci/mf-check.py 2>&1 | cut -c1-300
    [ "${PIPESTATUS[0]}" -eq 0 ] || { rc=1; echo "  mf: FAILED (gating)"; kubectl -n mf logs deploy/mf-sim --tail=60 2>&1 | cut -c1-300; }
  else
    echo "  mf: skipped (no PH-EE channel: the rails profile is not deployed)"
  fi
fi
# Scale-to-zero (ADR-029, informational): KEDA's view and the replicas it set.
if [ "$rc" -eq 0 ] && kubectl get crd scaledobjects.keda.sh >/dev/null 2>&1; then
  if [ -n "$(kubectl get scaledobject -A --no-headers 2>/dev/null)" ]; then
    echo "== scale-to-zero"
    kubectl get scaledobject -A --no-headers 2>/dev/null | awk '{printf "  %s/%s target=%s ready=%s active=%s\n", $1, $2, $4, $7, $8}'
  fi
fi
# Trino cold start (ADR-029): Trino scaled to zero, then a dbt run (its wait-for-trino init container carries
# difme/wakes-trino=true) must wake it through KEDA and finish its Iceberg models through Polaris (the oauth scope fix).
if [ "$rc" -eq 0 ] && [ "$P" = lakehouse ] && kubectl -n lakehouse get scaledobject trino >/dev/null 2>&1 && kubectl -n lakehouse get cronjob dbt-run >/dev/null 2>&1; then
  echo "== trino cold start"
  kubectl -n lakehouse logs job/polaris-catalog --tail=5 2>/dev/null | sed 's/^/  polaris catalog: /' | cut -c1-240
  kubectl -n lakehouse scale deploy/trino-coordinator --replicas=0 >/dev/null 2>&1
  for _ in $(seq 36); do kubectl -n lakehouse get pods --no-headers 2>/dev/null | grep -q '^trino-coordinator' || break; sleep 5; done
  echo "  trino pods before: $(kubectl -n lakehouse get pods --no-headers 2>/dev/null | grep -c '^trino-coordinator')"
  kubectl -n lakehouse delete job trino-wake-check --ignore-not-found >/dev/null 2>&1
  t0=$(date +%s)
  if kubectl -n lakehouse create job --from=cronjob/dbt-run trino-wake-check >/dev/null 2>&1; then
    up=""
    for _ in $(seq 60); do
      [ -z "$up" ] && [ "$(kubectl -n lakehouse get deploy trino-coordinator -o jsonpath='{.status.readyReplicas}' 2>/dev/null)" = 1 ] && up=$(( $(date +%s)-t0 ))
      st=$(kubectl -n lakehouse get job trino-wake-check -o jsonpath='{.status.succeeded}{.status.failed}' 2>/dev/null)
      [ -n "$st" ] && break; sleep 10
    done
    echo "  trino woke and turned ready after ${up:-never} s; dbt job: $(kubectl -n lakehouse get job trino-wake-check -o jsonpath='succeeded={.status.succeeded} failed={.status.failed}' 2>/dev/null) after $(( $(date +%s)-t0 )) s"
    wl=$(kubectl -n lakehouse logs job/trino-wake-check --all-containers --tail=400 2>/dev/null)
    grep -E "Done\. PASS|lineage off|Completed successfully" <<<"$wl" | tail -3 | sed 's/^/  dbt: /' | cut -c1-260
    grep -E "ERROR|Error|FAIL" <<<"$wl" | grep -v "Done\. PASS" | tail -6 | sed 's/^/  dbt: /' | cut -c1-260
    kubectl -n lakehouse logs deploy/trino-coordinator --tail=2000 2>/dev/null | grep -iE "polaris|oauth|401|403|unauthori" | grep -viE "^\s*at " | tail -4 | sed 's/^/  trino: /' | cut -c1-260
  else
    echo "  could not create the dbt job"
  fi
fi
# Feature store (ADR-021): the tables dbt builds reach the online store the fraud scorer reads. Needs lakehouse before ml.
if [ "$rc" -eq 0 ] && [ "$P" = ml ] && kubectl -n lakehouse get cronjob dbt-run >/dev/null 2>&1; then
  echo "== fraud features"
  ok=1
  for j in lakehouse/dbt-run ml-platform/feast-load; do
    ns=${j%/*}; cj=${j#*/}
    kubectl -n "$ns" delete job "$cj-check" --ignore-not-found >/dev/null 2>&1
    kubectl -n "$ns" create job --from="cronjob/$cj" "$cj-check" >/dev/null || { ok=0; break; }
    st=""
    for _ in $(seq 60); do
      st=$(kubectl -n "$ns" get job "$cj-check" -o jsonpath='{range .status.conditions[?(@.status=="True")]}{.type} {end}' 2>/dev/null)
      case "$st" in *Complete*|*Failed*) break ;; esac
      sleep 10
    done
    case "$st" in *Complete*) ;; *) ok=0; kubectl -n "$ns" logs "job/$cj-check" --all-containers --tail=30 2>&1 | sed 's/^/  /' | cut -c1-260; break ;; esac
  done
  if [ "$ok" = 1 ]; then
    kubectl -n ml-platform logs job/feast-load-check 2>/dev/null | grep -E "loaded|no rows|nothing" | sed 's/^/  /'
    echo "  fraud features: ok"
  else
    echo "  fraud features: FAILED"; rc=1
  fi
fi
# Tazama end to end: a payment and a 3-D Secure pain.001 through the deployed fraud engine, verdicts read
# from its evaluation database (ci/tazama-cluster-check.py; the cluster counterpart of ci/tazama-e2e.sh). Once per run,
# with the fraud profile.
if [ "$rc" -eq 0 ] && [ "$P" = fraud ] && kubectl -n fraud get svc tazama-tms >/dev/null 2>&1; then
  echo "== tazama end to end"
  # Gating since run 44: a payment verdict and the 3-D Secure pain.001 (difme-3ds-risk, intent divergence 0) must come back.
  if ! python3 ci/tazama-cluster-check.py; then
    rc=1; echo "  tazama end to end: FAILED (gating)"
    # Where an evaluation stops (run 45: pain.001 accepted, no evaluation): each stage's errors and its pain.001 lines.
    for d in tms event-director rule-d01 typology-processor event-adjudicator; do
      kubectl -n fraud logs deploy/tazama-$d --tail=3000 2>/dev/null | grep -iE "pain|error|fail|reject|invalid|not found|no .*config" \
        | grep -viE "health" | tail -6 | sed "s/^/    tazama-$d: /" | cut -c1-300
    done
  fi
fi
# ADR-017: the gateway's circuit breakers, outlier ejection and read retries must be accepted by Envoy Gateway (a
# policy it refuses is silently not applied). Gating.
if [ "$rc" -eq 0 ] && [ "$P" = core ] && kubectl get crd backendtrafficpolicies.gateway.envoyproxy.io >/dev/null 2>&1; then
  echo "== gateway resilience policies (ADR-017)"
  for btp in public-payments-limits public-accounts-limits back-office-limits; do
    acc=$(kubectl -n ingress-system get backendtrafficpolicy "$btp" \
      -o jsonpath='{range .status.ancestors[*].conditions[?(@.type=="Accepted")]}{.status}:{.message}{"\n"}{end}' 2>/dev/null | head -1)
    echo "  $btp: ${acc:-no status}" | cut -c1-220
    case "$acc" in True:*) ;; *) rc=1 ;; esac
  done
fi
# ADR-017: dead-letter inspect and replay (replay-engine). Informational on its first run, gating once it has passed.
# The schema registry holds the contracts (job publish-contracts; ci/contracts-check.py keeps its list complete).
# Informational on its first run.
if [ "$P" = streaming ] && kubectl -n streaming get deploy apicurio-registry >/dev/null 2>&1; then
  want=$(grep -c '^      - ' deploy/platform/streaming/apicurio/kustomization.yaml)
  kubectl -n streaming port-forward deploy/apicurio-registry 18981:8081 >/dev/null 2>&1 & apf=$!
  sleep 3
  have=$(curl -s -m 10 'http://127.0.0.1:18981/apis/registry/v3/search/artifacts?groupId=difme&limit=1' | grep -oE '"count" *: *[0-9]+' | grep -oE '[0-9]+$')
  kill $apf 2>/dev/null || true
  if [ "$have" = "$want" ]; then echo "  streaming/contracts: ok ($have in the registry)"
  else echo "  streaming/contracts: FAILED (informational): ${have:-none} of $want in the registry"
    kubectl -n streaming logs job/publish-contracts --tail=60 2>/dev/null | grep -v ": version" | cut -c1-300; fi
fi
if [ "$P" = streaming ] && kubectl -n core-platform get deploy replay-engine >/dev/null 2>&1 && kubectl -n streaming get pod difme-dual-0 >/dev/null 2>&1; then
  echo "== dead letters: inspect and replay (ADR-017)"
  kubectl -n core-platform port-forward svc/replay-engine 18087:8087 >/dev/null 2>&1 & dpf=$!; sleep 3
  timeout 600 python3 ci/dlq-check.py --replay http://127.0.0.1:18087 || echo "  dlq: FAILED (informational)"
  kubectl -n core-platform logs deploy/replay-engine --tail=200 2>/dev/null | grep -iE "DLQ|error|exception" | tail -4 | cut -c1-220
  kill $dpf 2>/dev/null
fi
# Every metric an alert, dashboard or the canary gate reads is really collected (ADR-017). Informational on its first run.
if [ "$P" = observability ]; then
  echo "== alerts have data"
  kubectl -n observability port-forward svc/vmsingle-victoria-metrics-k8s-stack 18429:8429 >/dev/null 2>&1 & vpf=$!; sleep 3
  for _ in 1 2 3 4 5 6; do out=$(timeout 60 python3 ci/alerts-check.py --live http://127.0.0.1:18429 2>&1) && break; sleep 30; done
  echo "$out" | cut -c1-240
  kill $vpf 2>/dev/null
fi
# ADR-032: a buying partner bids over FIX 4.4 (Artio gateway in exchange-svc, bids to the matching engine over Aeron):
# logon (a wrong password refused), QuoteRequest when an intent opens, Quote accepted, a second quote refused (a sealed
# bid is final), the outcome at close. Counts: a failure fails the profile.
if [ "$rc" -eq 0 ] && [ "$P" = core ] && kubectl -n core-platform get svc exchange-svc -o jsonpath='{.spec.ports[*].name}' 2>/dev/null | grep -q tcp-fix; then
  echo "== buying partner over FIX (ADR-032)"
  kubectl -n core-platform port-forward svc/exchange-svc 18489:8089 19878:9878 >/dev/null 2>&1 & fpf=$!; sleep 3
  timeout 120 python3 ci/fix-check.py --exchange http://127.0.0.1:18489 --fix 127.0.0.1:19878 || rc=1
  kubectl -n core-platform logs deploy/exchange-svc --tail=400 2>/dev/null | grep -E "FIX|matching transport" | tail -6 | cut -c1-220
  kill $fpf 2>/dev/null
fi
# ADR-032: the same partner flow over FIX/TLS through the edge: listener `fix` passes TLS through (TLSRoute fix-gateway)
# to fix-edge, the security module in TLS edge mode whose key exists only there (emulated TEE, released by Trustee).
# The client pins the module's self-signed certificate (public, from its own endpoint). Informational on its first run.
if [ "$rc" -eq 0 ] && [ "$P" = security ] && kubectl -n core-platform get deploy fix-edge >/dev/null 2>&1; then
  echo "== buying partner over FIX/TLS through the edge (ADR-032)"
  kubectl -n core-platform rollout status deploy/fix-edge --timeout=300s 2>&1 | tail -1
  kubectl -n core-platform logs deploy/fix-edge --tail=20 2>/dev/null | grep -E "tls edge|Exception|refus" | tail -3 | cut -c1-260
  kubectl -n core-platform get tlsroute fix-gateway \
    -o jsonpath='{range .status.parents[*].conditions[?(@.type=="Accepted")]}  route: {.status} {.message}{"\n"}{end}' 2>/dev/null | cut -c1-220
  esvc=$(kubectl -n ingress-system get svc -l gateway.envoyproxy.io/owning-gateway-name=difme-edge -o name 2>/dev/null | head -1)
  kubectl -n core-platform port-forward deploy/fix-edge 18700:8700 >/dev/null 2>&1 & cpf=$!
  kubectl -n core-platform port-forward svc/exchange-svc 18489:8089 >/dev/null 2>&1 & fpf=$!
  kubectl -n ingress-system port-forward "$esvc" 29878:9878 29443:443 >/dev/null 2>&1 & tpf=$!; sleep 3
  if [ -z "$esvc" ]; then
    echo "  fix/tls: FAILED (informational): no edge proxy service for difme-edge in ingress-system"
  elif curl -sf -m 10 http://127.0.0.1:18700/v1/tls-edge/certificate -o /tmp/fix-edge.crt; then   # public certificate only
    openssl x509 -in /tmp/fix-edge.crt -noout -subject -ext subjectAltName -enddate 2>/dev/null | tr '\n' ' ' | cut -c1-220; echo
    timeout 120 python3 ci/fix-check.py --exchange http://127.0.0.1:18489 --fix 127.0.0.1:29878 --tls-ca /tmp/fix-edge.crt --sni fix.difme.local \
      || echo "  fix/tls: FAILED (informational)"
    # partners get the same certificate, and before a renewal the next one with it, from the edge itself
    curl -sk -m 10 --resolve fix.difme.local:29443:127.0.0.1 https://fix.difme.local:29443/v1/tls-edge/certificate | cmp -s - /tmp/fix-edge.crt \
      && echo "  fix/tls: certificate published at the edge: ok" || echo "  fix/tls: certificate not published at the edge: FAILED (informational)"
  else
    echo "  fix/tls: FAILED (informational): no certificate from fix-edge"
  fi
  kill $cpf $fpf $tpf 2>/dev/null
fi
# ADR-001: every program signs in to YugabyteDB as its own role. Counts: a failure fails the profile.
if [ "$P" = core ]; then
  echo "== database sign-in (ADR-001)"
  timeout 420 bash ci/db-signin-check.sh || rc=1
fi
# ADR-001/017: a payment's event reaches the read side through the change feed. Counts: a failure fails the profile.
if [ "$P" = streaming ] && kubectl -n streaming get kafkaconnector core-outbox >/dev/null 2>&1; then
  echo "== events: outbox to read side"
  timeout 420 python3 ci/events-check.py || rc=1
fi
# ADR-001: operators reach the payment database through Warpgate, signed in at Keycloak. Counts: a failure fails the profile.
if [ "$P" = security ] && kubectl -n ingress-system get sts warpgate >/dev/null 2>&1 && kubectl -n database-tier get job db-init >/dev/null 2>&1; then
  echo "== operator access to the database (ADR-001)"
  kubectl -n ingress-system rollout status sts/warpgate --timeout=180s 2>&1 | tail -1
  kubectl -n ingress-system wait --for=condition=complete job/warpgate-configure --timeout=180s 2>&1 | tail -1
  esvc=$(kubectl -n ingress-system get svc -l gateway.envoyproxy.io/owning-gateway-name=difme-edge -o name 2>/dev/null | head -1)
  kubectl -n ingress-system port-forward "$esvc" 28443:443 28888:8888 25432:55432 >/dev/null 2>&1 & wpf=$!; sleep 3
  if ! timeout 300 python3 ci/warpgate-check.py --id 127.0.0.1:28443 --access 127.0.0.1:28888 --db 127.0.0.1:25432; then
    rc=1
    kubectl -n ingress-system logs job/warpgate-configure --tail=8 2>&1 | cut -c1-260
    kubectl -n ingress-system logs sts/warpgate --tail=200 2>&1 | grep -E "ERROR|WARN" | tail -8 | cut -c1-400
  fi
  kill $wpf 2>/dev/null
fi
# ADR-011: a bulk payment file, uploaded, checked, released by a second person and paid, through the edge. Counts: a
# failure fails the profile. Needs the streaming profile (KEDA's scaler, the runner) and the security profile (sign-in).
if [ "$P" = process ] && kubectl -n streaming get scaledjob bulk-runner >/dev/null 2>&1 && kubectl -n security get deploy,sts -o name 2>/dev/null | grep -q keycloak; then
  echo "== bulk payment file (ADR-011)"
  esvc=$(kubectl -n ingress-system get svc -l gateway.envoyproxy.io/owning-gateway-name=difme-edge -o name 2>/dev/null | head -1)
  kubectl -n ingress-system port-forward "$esvc" 28443:443 >/dev/null 2>&1 & bpf=$!; sleep 3
  if ! timeout 1000 python3 ci/bulk-check.py --edge 127.0.0.1:28443; then
    rc=1
    kubectl -n streaming get scaledjob,job,pod -l app=bulk-runner 2>&1 | cut -c1-200
    kubectl -n streaming describe scaledjob bulk-runner 2>&1 | sed -n '/Conditions/,$p' | tail -20 | cut -c1-250
    kubectl -n streaming logs -l app=bulk-runner --tail=60 2>&1 | grep -vE "INFO|DEBUG" | tail -25 | cut -c1-300
    kubectl -n process logs deploy/process-gateway --tail=200 2>&1 | grep -E "ERROR|WARN|Exception" | tail -8 | cut -c1-300
  fi
  kill $bpf 2>/dev/null
fi
# ADR-020: the request-for-quotes service exchange (FR-07 run-it-for-me: quotes, award, escrow, proof, refund).
# Counts: a failure fails the profile.
if [ "$rc" -eq 0 ] && [ "$P" = core ] && kubectl -n core-platform get deploy exchange-svc >/dev/null 2>&1; then
  echo "== service exchange (ADR-020)"
  timeout 180 python3 ci/service-exchange-check.py || rc=1
fi
# ADR-018 / ADR-032 step 3: the three-member matching cluster: one leader, the order book and sealed-bid auctions
# across the leader's loss, the projectors' archive written once, a restart of all members from a snapshot. Stops
# engine members, so it runs after the other exchange checks. Counts: a failure fails the profile.
if [ "$rc" -eq 0 ] && [ "$P" = core ] && kubectl -n core-platform get statefulset exchange-engine >/dev/null 2>&1; then
  echo "== matching cluster: election, failover, snapshot (ADR-018)"
  timeout 1200 python3 ci/engine-check.py || rc=1
  kubectl -n core-platform logs deploy/exchange-svc --tail=2000 2>/dev/null | grep -E "cluster session|cluster connect|lost by the matching" | tail -6 | cut -c1-220
fi
# Exchange restart smoke (informational): a mandate registered before the pod is replaced must still be there after
# (StateStore in YugabyteDB). Runs only where exchange-svc has its store configured.
if [ "$rc" -eq 0 ] && kubectl -n core-platform get deploy exchange-svc -o yaml 2>/dev/null | grep -q DIFME_EXCHANGE_STORE_URL; then
  echo "== exchange state survives a restart"
  ex=/api/v1/namespaces/core-platform/services/exchange-svc:8089/proxy/v1/exchange
  kubectl -n core-platform port-forward svc/exchange-svc 18089:8089 >/dev/null 2>&1 & pf=$!; sleep 3
  mid=$(curl -s -m 20 -X POST -H 'Content-Type: application/json' localhost:18089/v1/exchange/fr01-buy/mandates -d '{"partnerRef":"restart-smoke","limitMinor":2500000,"maxPerOrderMinor":2500000,"minYieldPct":4,"depositMinor":2000000,"budgetTotalMinor":2500000,"merchantCount":2,"goodsCount":5,"validityDays":5,"cardJurisdiction":"IN_DOMESTIC_AFA"}' | python3 -c 'import json,sys; print(json.load(sys.stdin).get("mandateId",""))' 2>/dev/null)
  kill $pf 2>/dev/null
  sleep 1   # > the 50 ms flush interval
  if [ -n "$mid" ]; then
    kubectl -n core-platform rollout restart deploy/exchange-svc >/dev/null && kubectl -n core-platform rollout status deploy/exchange-svc --timeout=180s >/dev/null 2>&1
    got=$(kubectl get --raw "$ex/fr01-buy/mandates/$mid" 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin).get("mandateId",""))' 2>/dev/null)
    [ "$got" = "$mid" ] && echo "  mandate $mid survived the restart: ok" || echo "  mandate $mid NOT found after the restart"
    # revoke it: an active standing mandate bids in every later auction on this cluster (the next pass's live buy)
    kubectl -n core-platform port-forward svc/exchange-svc 18089:8089 >/dev/null 2>&1 & pf=$!; sleep 3
    curl -s -m 20 -o /dev/null -X POST -H 'Content-Type: application/json' "localhost:18089/v1/exchange/fr01-buy/mandates/$mid/status" -d '{"status":"REVOKED"}'
    kill $pf 2>/dev/null
    kubectl -n core-platform logs deploy/exchange-svc --tail=200 2>/dev/null | grep -E "state restored|state store|cannot load" | tail -2 | cut -c1-200
  else
    echo "  could not register a mandate"
  fi
fi
# Lineage smoke (informational): what has reached Marquez (Trino queries, dbt runs every 15 min, Flink job status).
if [ "$rc" -eq 0 ] && kubectl -n governance get svc marquez >/dev/null 2>&1; then
  echo "== lineage in Marquez"
  # Active smoke: run dbt now (it goes through dbt-ol and Trino, so both emitters fire) instead of waiting for the cron.
  if kubectl -n lakehouse get cronjob dbt-run >/dev/null 2>&1; then
    kubectl -n lakehouse delete job dbt-lineage-smoke --ignore-not-found >/dev/null 2>&1
    if ! out=$(kubectl -n lakehouse create job --from=cronjob/dbt-run dbt-lineage-smoke 2>&1); then
      echo "  dbt run: could not create the job: $out" | cut -c1-300
    else
      # Stream its output while waiting: a failed Job's pods can be gone by the time the wait gives up.
      (sleep 5; kubectl -n lakehouse logs -f job/dbt-lineage-smoke --all-containers 2>&1) > /tmp/dbt-smoke.log & lp=$!
      if kubectl -n lakehouse wait --for=condition=complete job/dbt-lineage-smoke --timeout=420s >/dev/null 2>&1; then
        echo "  dbt run: complete"; kill $lp 2>/dev/null
      else
        kill $lp 2>/dev/null
        echo "  dbt run: not complete"
        grep -iE "error|fail|exception|warn" /tmp/dbt-smoke.log | tail -15 | cut -c1-240
        tail -10 /tmp/dbt-smoke.log | cut -c1-240
      kubectl -n lakehouse get pods -l job-name=dbt-lineage-smoke --no-headers 2>&1 | cut -c1-160
      kubectl -n lakehouse logs -l job-name=dbt-lineage-smoke --all-containers --tail=25 2>&1 | cut -c1-220
      kubectl -n lakehouse get events --field-selector involvedObject.kind=Pod --sort-by=.lastTimestamp 2>/dev/null | grep dbt-lineage | tail -5 | cut -c1-220
      fi
    fi
    sleep 10
  fi
  m=/api/v1/namespaces/governance/services/marquez:5000/proxy/api/v1
  kubectl get --raw "$m/namespaces" 2>/dev/null | python3 -c "import json,sys; print('  namespaces:', [n['name'] for n in json.load(sys.stdin).get('namespaces',[])])" 2>/dev/null || echo "  (Marquez API not reachable)"
  kubectl get --raw "$m/namespaces/difme/jobs?limit=20" 2>/dev/null | python3 -c "import json,sys; j=json.load(sys.stdin).get('jobs',[]); print('  difme jobs:', len(j), [x['name'][:60] for x in j[:8]])" 2>/dev/null || true
fi
exit $rc
