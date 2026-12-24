#!/usr/bin/env bash
# ADR-002, reduced three-region simulation on one runner (regions-verify). Brings up:
#   - three k3d clusters, region-a (primary), region-b (replica), region-c (disaster recovery), on one Docker network,
#     each with Cilium, joined by ClusterMesh, and a global echo service with backends in a and b;
#   - one YugabyteDB universe across the regions (a node per region, placement difme.region-<r>.zone-<r>, RF 3);
#   - Kafka (KRaft, one broker) in a and b, MirrorMaker 2 from a to b;
#   - Valkey and a rate limiter per region, the limiters replicating their counters (ADR-001);
#   - WAN delay: every container of a region delays what it sends (netem): a and b 20 ms, c 60 ms, each with jitter,
#     so a-b round trips are ~40 ms and anything to or from c ~80 ms.
# The data stores run as containers beside each region's cluster, not in it: the run needs one universe across three
# clusters, and containers give its nodes stable addresses on the shared network without cross-cluster pod DNS.
set -euo pipefail
cd "$(dirname "$0")"

NET=difme-regions
K3S=rancher/k3s:v1.32.3-k3s1
CILIUM=1.17.3
YB=yugabytedb/yugabyte:2.25.1.0-b381
KAFKA=apache/kafka:3.9.0
VALKEY=valkey/valkey:8.1.1
LIMITER=${LIMITER:-ghcr.io/pratikmohanty1994-ui/difme-rate-limiter:0.1.0}
REGIONS=(a b c)
declare -A ID=([a]=1 [b]=2 [c]=3) DELAY=([a]="20ms 5ms" [b]="20ms 5ms" [c]="60ms 10ms")
log() { echo "== $(date +%T) $*"; }

docker network inspect "$NET" >/dev/null 2>&1 || docker network create "$NET" >/dev/null

log "k3d clusters"
for r in "${REGIONS[@]}"; do
  # as the dev cluster (deploy/bootstrap/k3d.yaml): Cilium replaces flannel; no Traefik, ServiceLB or load balancer
  k3d cluster create "region-$r" --network "$NET" --image "$K3S" --servers 1 --agents 0 --no-lb \
    --k3s-arg "--flannel-backend=none@server:*" --k3s-arg "--disable-network-policy@server:*" \
    --k3s-arg "--disable=traefik@server:*" --k3s-arg "--disable=servicelb@server:*" \
    --k3s-arg "--disable=metrics-server@server:*" --kubeconfig-update-default --kubeconfig-switch-context=false
done

log "Cilium"
helm repo add cilium https://helm.cilium.io >/dev/null
helm repo update cilium >/dev/null
for r in "${REGIONS[@]}"; do
  helm upgrade --install cilium cilium/cilium -n kube-system --version "$CILIUM" --kube-context "k3d-region-$r" \
    -f cilium.yaml --set cluster.name="region-$r" --set cluster.id="${ID[$r]}" \
    --set "ipam.operator.clusterPoolIPv4PodCIDRList={10.10${ID[$r]}.0.0/16}" --wait --timeout 10m
done

log "ClusterMesh"
for r in "${REGIONS[@]}"; do
  cilium clustermesh enable --context "k3d-region-$r" --service-type NodePort
done
for r in "${REGIONS[@]}"; do
  cilium clustermesh status --context "k3d-region-$r" --wait --wait-duration 5m >/dev/null
done
cilium clustermesh connect --context k3d-region-a --destination-context k3d-region-b
cilium clustermesh connect --context k3d-region-a --destination-context k3d-region-c
cilium clustermesh connect --context k3d-region-b --destination-context k3d-region-c
for r in "${REGIONS[@]}"; do
  cilium clustermesh status --context "k3d-region-$r" --wait --wait-duration 5m
done

log "global echo service"
for r in "${REGIONS[@]}"; do
  kubectl --context "k3d-region-$r" apply -f echo.yaml >/dev/null
done
for r in a b; do
  sed "s/REGION/$r/" echo-backend.yaml | kubectl --context "k3d-region-$r" apply -f - >/dev/null
  kubectl --context "k3d-region-$r" -n regions rollout status deploy/"echo-$r" --timeout=180s
done

log "YugabyteDB universe"
port=15433
for r in "${REGIONS[@]}"; do
  join=(); [ "$r" != a ] && join=(--join=yb-a)
  docker run -d --name "yb-$r" --hostname "yb-$r" --net "$NET" --memory 2g --ulimit nofile=1048576:1048576 \
    -p "$port:5433" "$YB" \
    bin/yugabyted start --background=false --advertise_address="yb-$r" --cloud_location="difme.region-$r.zone-$r" \
    "${join[@]}" >/dev/null
  for _ in $(seq 1 60); do docker exec "yb-$r" bin/ysqlsh -h "yb-$r" -tAc 'SELECT 1' >/dev/null 2>&1 && break; sleep 5; done
  port=$((port + 10000))
done
ysql() { docker exec yb-a bin/ysqlsh -h yb-a -tAc "$1"; }
for _ in $(seq 1 60); do [ "$(ysql 'SELECT count(*) FROM yb_servers()')" = 3 ] && break; sleep 5; done
masters=yb-a:7100,yb-b:7100,yb-c:7100
docker exec yb-a bin/yb-admin --master_addresses "$masters" modify_placement_info \
  difme.region-a.zone-a,difme.region-b.zone-b,difme.region-c.zone-c 3
ysql "SELECT host, cloud, region, zone FROM yb_servers() ORDER BY region"

log "Kafka in a and b, MirrorMaker 2 a -> b"
port=19092
for r in a b; do
  docker run -d --name "kafka-$r" --hostname "kafka-$r" --net "$NET" --memory 768m -p "$port:19092" \
    -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
    -e KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093,EXTERNAL://:19092 \
    -e KAFKA_ADVERTISED_LISTENERS="PLAINTEXT://kafka-$r:9092,EXTERNAL://localhost:$port" \
    -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,EXTERNAL:PLAINTEXT \
    -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT \
    -e KAFKA_CONTROLLER_QUORUM_VOTERS="1@kafka-$r:9093" -e KAFKA_NUM_PARTITIONS=3 \
    -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
    -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
    -e KAFKA_HEAP_OPTS="-Xmx384m -Xms384m" "$KAFKA" >/dev/null
  port=$((port + 10000))
done
for r in a b; do
  for _ in $(seq 1 60); do
    docker exec "kafka-$r" /opt/kafka/bin/kafka-topics.sh --bootstrap-server "kafka-$r:9092" --list >/dev/null 2>&1 && break
    sleep 3
  done
done
docker exec kafka-a /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka-a:9092 --create --if-not-exists \
  --topic payments.events.v1 --partitions 3 --replication-factor 1
docker run -d --name mm2 --net "$NET" --memory 512m -e KAFKA_HEAP_OPTS="-Xmx320m" \
  -v "$PWD/mm2.properties:/mm2/mm2.properties:ro" "$KAFKA" /opt/kafka/bin/connect-mirror-maker.sh /mm2/mm2.properties >/dev/null

log "Valkey per region"
port=16379
for r in "${REGIONS[@]}"; do
  docker run -d --name "valkey-$r" --net "$NET" --memory 64m -p "$port:6379" -p "$((port + 1705)):8084" "$VALKEY" valkey-server --save "" --appendonly no >/dev/null
  port=$((port + 10000))
done

log "Rate limiter per region, telling the others what it counted"
for r in "${REGIONS[@]}"; do
  peers=""
  for p in "${REGIONS[@]}"; do [ "$p" = "$r" ] || peers="$peers${peers:+,}region-$p=http://valkey-$p:8084"; done
  # in its Valkey's network namespace, so that the WAN delay and a cut hold for both
  docker run -d --name "limiter-$r" --net "container:valkey-$r" --memory 128m -e VALKEY_URL=redis://127.0.0.1:6379 -e DIFME_REGION="region-$r" \
    -e DIFME_RATE_WINDOW=PT60S -e DIFME_RATE_PEERS="$peers" "$LIMITER" >/dev/null
done

log "WAN delay (netem)"
for r in "${REGIONS[@]}"; do
  for c in "k3d-region-$r-server-0" "yb-$r" "kafka-$r" "valkey-$r"; do
    docker inspect "$c" >/dev/null 2>&1 || continue
    pid=$(docker inspect -f '{{.State.Pid}}' "$c")
    # shellcheck disable=SC2086  # "delay jitter" are two words on purpose
    sudo nsenter -t "$pid" -n tc qdisc replace dev eth0 root netem delay ${DELAY[$r]}
    echo "  $c: $(sudo nsenter -t "$pid" -n tc qdisc show dev eth0 | head -1)"
  done
done

log "up"
docker stats --no-stream --format '{{.Name}} {{.MemUsage}}' | sort
free -m | sed -n 1,2p
