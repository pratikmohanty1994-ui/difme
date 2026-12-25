#!/usr/bin/env bash
# ADR-028, scenario C emulated on one runner (sites-verify): an on-premises site and a cloud site that reach each other
# only through a WireGuard tunnel over a "public" network, with the repo's own settings wherever there are any.
#   on-premises  10.20.1.0/24: a k3d cluster, and the site router (FRR) that MetalLB announces service addresses to;
#   cloud        10.10.1.0/24: a k3d cluster whose LoadBalancers are k3s's own (the cloud provider's, in life), and the
#                WireGuard gateway, configured by the very line of cloud-init in infra/scenarios/c-hybrid-cloud;
#   public       203.0.113.0/24: the router and the gateway only.
# Docker keeps the three networks apart. Not covered: RKE2, kube-proxy replacement (k3d can't, ADR-013), real hardware.
set -euo pipefail
cd "$(dirname "$0")/../.."
K3S=rancher/k3s:v1.32.3-k3s1 CILIUM=1.17.3 METALLB=0.14.9
ROUTER_WAN=203.0.113.10 GATEWAY_WAN=203.0.113.20
V=deploy/overlays/values
log() { echo "== $(date +%T) $*"; }
on() { local s=$1; shift; kubectl --context "k3d-$s" "$@"; }

log "networks"
# the last addresses are Docker's own; nodes are numbered from .128, so that the fixed ones stay free
docker network create --subnet 10.20.1.0/24 --gateway 10.20.1.254 --ip-range 10.20.1.128/26 site-onprem >/dev/null
docker network create --subnet 10.10.1.0/24 --gateway 10.10.1.254 --ip-range 10.10.1.128/26 site-cloud >/dev/null
docker network create --subnet 203.0.113.0/24 public >/dev/null

log "site router and WireGuard gateway"
sudo modprobe wireguard
docker run -d --name router --cap-add NET_ADMIN --cap-add SYS_ADMIN --cap-add NET_RAW --sysctl net.ipv4.ip_forward=1 --network site-onprem --ip 10.20.1.1 \
  --entrypoint sleep quay.io/frrouting/frr:9.1.0 infinity >/dev/null
docker network connect --ip "$ROUTER_WAN" public router
docker run -d --name gateway --cap-add NET_ADMIN --sysctl net.ipv4.ip_forward=1 --network site-cloud --ip 10.10.1.250 ubuntu:24.04 sleep infinity >/dev/null
docker network connect --ip "$GATEWAY_WAN" public gateway
docker exec router apk add -q wireguard-tools
docker exec -e DEBIAN_FRONTEND=noninteractive gateway sh -c 'apt-get -qq update && apt-get -qq install -y wireguard-tools iproute2 >/dev/null'
for h in router gateway; do   # each makes its own key, which stays there
  docker exec "$h" sh -c 'mkdir -p /etc/wireguard && umask 077 && wg genkey | tee /etc/wireguard/private.key | wg pubkey > /etc/wireguard/public.key'
done
python3 - "$(docker exec router cat /etc/wireguard/public.key)" "$ROUTER_WAN" > /tmp/gateway-wg.sh <<'PY'
import re, sys
tf = open("infra/scenarios/c-hybrid-cloud/main.tf").read()
line = re.search(r"^\s*- (printf '\[Interface\].*wg0\.conf)$", tf, re.M).group(1)
ranges = re.search(r'variable "onprem_ranges" \{.*?default\s*=\s*\[(.*?)\]', tf, re.S).group(1).replace('"', "")
for name, value in (("${var.onprem_wg_public_key}", sys.argv[1]), ("${var.onprem_public_ip}", sys.argv[2]), ('${join(", ", var.onprem_ranges)}', ranges)):
    assert name in line, name
    line = line.replace(name, value)
assert "${" not in line, line
print(line)
PY
docker exec -i gateway bash < /tmp/gateway-wg.sh
docker exec -i router sh -c 'umask 077; cat > /etc/wireguard/wg0.conf' <<EOF
[Interface]
Address = 10.99.0.2/30
ListenPort = 51820
PostUp = wg set %i private-key /etc/wireguard/private.key
[Peer]
PublicKey = $(docker exec gateway cat /etc/wireguard/public.key)
Endpoint = $GATEWAY_WAN:51820
AllowedIPs = 10.10.0.0/16, 10.48.0.0/12, 10.99.0.1/32
PersistentKeepalive = 25
EOF
docker exec gateway wg-quick up wg0
docker exec router wg-quick up wg0
docker exec router ping -c 3 -W 5 10.99.0.1
docker cp ci/sites/router.conf router:/etc/frr/frr.conf
docker exec router sh -c 'sed -i "s/^bgpd=no/bgpd=yes/" /etc/frr/daemons; echo "service integrated-vtysh-config" > /etc/frr/vtysh.conf; chown -R frr:frr /etc/frr; /usr/lib/frr/frrinit.sh start'

log "clusters"
create() { k3d cluster create "$1" --network "site-$1" --image "$K3S" --servers 1 --agents 0 --no-lb \
  --k3s-arg "--flannel-backend=none@server:*" --k3s-arg "--disable-network-policy@server:*" --k3s-arg "--disable=traefik@server:*" \
  --volume "$PWD/deploy/bootstrap/seccomp:/var/lib/kubelet/seccomp/difme@server:*" \
  --k3s-arg "--disable=metrics-server@server:*" "${@:2}" --kubeconfig-update-default --kubeconfig-switch-context=false; }
create onprem --k3s-arg "--disable=servicelb@server:*"
create cloud
docker exec k3d-onprem-server-0 ip route add 10.10.0.0/16 via 10.20.1.1    # the site's network sends the cloud's ranges to its router,
docker exec k3d-cloud-server-0 ip route add 10.20.0.0/16 via 10.10.1.250   # the cloud's network the site's to the gateway

log "one CA for the mesh (docs/deployment-scenarios.md)"
openssl req -x509 -newkey rsa:3072 -nodes -days 3650 -subj "/CN=Cilium CA" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout /tmp/mesh-ca.key -out /tmp/mesh-ca.crt 2>/dev/null
for s in onprem cloud; do on "$s" -n kube-system create secret generic cilium-ca --from-file=ca.crt=/tmp/mesh-ca.crt --from-file=ca.key=/tmp/mesh-ca.key; done
rm -f /tmp/mesh-ca.key

log "Cilium"
helm repo add cilium https://helm.cilium.io >/dev/null; helm repo add metallb https://metallb.github.io/metallb >/dev/null; helm repo update >/dev/null
for s in onprem cloud; do
  helm upgrade --install cilium cilium/cilium -n kube-system --version "$CILIUM" --kube-context "k3d-$s" \
    -f deploy/platform/kube-system/cilium/values.yaml -f "$V/cilium-mesh-$s.yaml" --timeout 10m
  on "$s" -n kube-system rollout status ds/cilium --timeout=8m
  on "$s" -n kube-system rollout status deploy/coredns --timeout=5m
done

log "MetalLB over BGP, on premises"
helm upgrade --install metallb metallb/metallb -n ingress-system --create-namespace --version "$METALLB" --kube-context k3d-onprem \
  -f deploy/platform/ingress-system/metallb/values.yaml --wait --timeout 8m
for _ in $(seq 1 20); do on onprem apply -k deploy/overlays/components/metallb-bgp && break; sleep 5; done   # its webhook answers a little later

address() { local a=""; for _ in $(seq 1 60); do a=$(on "$1" -n "$2" get svc "$3" -o jsonpath='{.status.loadBalancer.ingress[0].ip}'); [ -n "$a" ] && break; sleep 5; done
  [ -n "$a" ] || { echo "no address for $3 ($1)" >&2; return 1; }; echo "$a"; }
A_ONPREM=$(address onprem kube-system clustermesh-apiserver); A_CLOUD=$(address cloud kube-system clustermesh-apiserver)
log "names: clustermesh.difme-onprem.internal $A_ONPREM, clustermesh.difme-cloud.internal $A_CLOUD"
for s in onprem cloud; do   # the sites' DNS, in life
  on "$s" -n kube-system create configmap coredns-custom --from-literal=difme.server="internal:53 {
    hosts {
        $A_ONPREM clustermesh.difme-onprem.internal
        $A_CLOUD clustermesh.difme-cloud.internal
    }
}"
  on "$s" -n kube-system rollout restart deploy/coredns
  on "$s" -n kube-system rollout status deploy/coredns --timeout=3m
done
for s in onprem cloud; do on "$s" -n kube-system rollout status deploy/clustermesh-apiserver --timeout=5m; done

log "the services that cross"
for s in onprem cloud; do for n in security core-platform; do on "$s" create namespace "$n"; done; on "$s" apply -f "deploy/overlays/scenario-c-hybrid/$s/crossing.yaml"; done
on onprem apply -f ci/sites/backends.yaml
for d in security/keycloak security/attestation-verifier core-platform/quarkus-cmd-svc; do on onprem -n "${d%/*}" rollout status "deploy/${d#*/}" --timeout=3m; done
on cloud -n core-platform run caller --image=busybox:1.36.1 --restart=Never --command -- sleep infinity
on cloud -n core-platform wait --for=condition=Ready pod/caller --timeout=3m
for s in onprem cloud; do cilium clustermesh status --context "k3d-$s" --wait --wait-duration 6m; done
log "up"
