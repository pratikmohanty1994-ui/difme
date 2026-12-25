#!/usr/bin/env python3
"""Expand core-services/services.yaml into Deployments + Services, split by profile group:
   core      -> deploy/platform/core-platform/core-services/generated.yaml   (profile: core)
   streaming -> deploy/platform/core-platform/stream-services/generated.yaml (profile: streaming; needs Kafka)
Run by `make check AREA=deploy`; CI fails if the generated files are stale."""
import pathlib
import yaml

ROOT = pathlib.Path(__file__).resolve().parents[3]
SRC = ROOT / "deploy/platform/core-platform/core-services/services.yaml"
OUT = {
    "core": ROOT / "deploy/platform/core-platform/core-services/generated.yaml",
    "streaming": ROOT / "deploy/platform/core-platform/stream-services/generated.yaml",
}


def manifests(s: dict) -> list[dict]:
    # difme/metrics: vmagent collects the pod's metrics (observability/dashboards/scrape.yaml)
    labels = {"app": s["name"], "version": "stable", "difme/team": s["team"], "business.metric": s["metric"], "difme/metrics": "true"}
    env = [
        {"name": "QUARKUS_HTTP_PORT", "value": str(s["port"])},
        {"name": "QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT", "value": "http://alloy.observability.svc:4317"},
        {"name": "QUARKUS_OTEL_SDK_DISABLED", "value": "true"},  # enabled by the observability overlay
        {"name": "FLAGD_HOST", "value": "flagd.core-platform.svc"},
    ]
    # Root filesystem is read-only (policies/kyverno/mutate-defaults.yaml); Quarkus/Vert.x needs a small writable /tmp
    # for its file cache (found live). Disk-backed so it doesn't count against the memory limit.
    volumes = [{"name": "tmp", "emptyDir": {"sizeLimit": "64Mi"}}]
    mounts = [{"name": "tmp", "mountPath": "/tmp"}]
    container = {
        "name": "app",
        "image": f"ghcr.io/pratikmohanty1994-ui/{s['image']}:0.1.0",
        "ports": [{"name": "http", "containerPort": s["port"]}, {"name": "grpc", "containerPort": 9000}],
        "env": env,
        "readinessProbe": {"httpGet": {"path": "/q/health/ready", "port": s["port"]}, "periodSeconds": 10},
        "livenessProbe": {"httpGet": {"path": "/q/health/live", "port": s["port"]}, "initialDelaySeconds": 30},
        "resources": {"requests": {"cpu": s["cpu"], "memory": s["mem"]}, "limits": {"memory": s["mem"]}},
    }
    # TigerBeetle's client needs io_uring, which the default sandbox refuses: the default plus those three calls, a file on every
    # node (deploy/bootstrap/seccomp). On the container, so it wins over the pod's default from policies/kyverno/mutate-defaults.yaml.
    if s.get("ledger"):
        container["securityContext"] = {"seccompProfile": {"type": "Localhost", "localhostProfile": "difme/ledger-client.json"}}
    # Evidence custody (decided 2026-11-20): with the security profile, the operator seal is signed by OpenBao transit
    # and the notary witnesses. The settings arrive in an optional ConfigMap that only the security profile creates
    # (deploy/platform/core-platform/exchange-evidence); without it the service keeps local dev keys. The projected
    # token (audience "vault") is what the exchange presents to OpenBao's Kubernetes auth.
    if s.get("evidence"):
        container.setdefault("envFrom", []).append({"configMapRef": {"name": "exchange-evidence", "optional": True}})
        volumes.append({"name": "openbao-sa", "projected": {"sources": [{"serviceAccountToken": {
            "audience": "vault", "expirationSeconds": 3600, "path": "token"}}]}})
        mounts.append({"name": "openbao-sa", "mountPath": "/var/run/secrets/openbao-sa", "readOnly": True})
    # The service's login on YugabyteDB, a new one every 15 minutes (ADR-001, database-tier/db-init/rotate.sh): the driver reads
    # user and password from the mounted file for every new connection
    if s.get("db"):
        env.append({"name": "PGSERVICEFILE", "value": "/run/yb/pg_service.conf"})
        volumes.append({"name": "yb-login", "secret": {"secretName": "yb-login-" + s["db"].replace("_", "-")}})
        mounts.append({"name": "yb-login", "mountPath": "/run/yb", "readOnly": True})
        if not s.get("store"):
            env.append({"name": "DB_URL", "value": "jdbc:postgresql://yb-tservers.database-tier.svc:5433/difme?service=yb"})
            env.append({"name": "DB_USER", "value": ""})
    # Durable exchange state (StateStore, 2026-11-21): latest version of each record in YugabyteDB, schema "exchange".
    if s.get("store"):
        env.append({"name": "DIFME_EXCHANGE_STORE_URL", "value": "jdbc:postgresql://yb-tservers.database-tier.svc:5433/difme?service=yb"})
    # TaskSpec market events (ADR-036): tasks.events.v1 on the streaming profile's Kafka. Without Kafka the events stay in
    # the service's outbox (StateStore) and go out once the broker answers.
    if s.get("taskevents"):
        env.append({"name": "DIFME_TASKS_EVENTS_BOOTSTRAP", "value": "difme-kafka-bootstrap.streaming.svc:9092"})
        # agent integrity (ADR-037 §1): each award goes to Tazama as a pain.013 for rule D04 (fraud profile). Without the
        # fraud profile the send fails and is logged; the award is never affected.
        env.append({"name": "DIFME_TASKS_INTEGRITY_TMS_URL", "value": "http://tazama-tms.fraud.svc:3000"})
        # the verifier node (ADR-037): the ome profile ships ConfigMap exchange-verifier; without it receipts are refused
        container.setdefault("envFrom", []).append({"configMapRef": {"name": "exchange-verifier", "optional": True}})
    # Real rails (2026-11-21): the rails profile ships ConfigMap exchange-rails (payment hub URL, partner cards on file).
    # Without it the exchange keeps its simulated rails, so the core profile works on its own.
    if s.get("rails"):
        # verification clusters' timing (dispute window 0, escrow pass "as of"): in every profile, not only rails
        container.setdefault("envFrom", []).append({"configMapRef": {"name": "exchange-verification", "optional": True}})
        container["envFrom"].append({"configMapRef": {"name": "exchange-rails", "optional": True}})
        # D3: PH-EE client credentials and Fluxnova login for escrow movements through PH-EE (PhEePaymentHub)
        container["envFrom"].append({"secretRef": {"name": "exchange-phee", "optional": True}})
    # Loan origination (ADR-025): Fineract/Tazama endpoints and the Keycloak client, shipped by the rails profile.
    if s.get("loans"):
        container.setdefault("envFrom", []).append({"configMapRef": {"name": "loan-origination", "optional": True}})
        container["envFrom"].append({"secretRef": {"name": "loan-origination-oauth", "optional": True}})
        # KYC routes (ADR-035): the Keycloak client that links an applicant's bank sign-in to the opened account
        container["envFrom"].append({"secretRef": {"name": "kyc-onboarding-oauth", "optional": True}})
        # ... and the one that opens the account in Fineract (its own user: lending may not)
        container["envFrom"].append({"secretRef": {"name": "account-opening-oauth", "optional": True}})
        # also as optional volumes: envFrom is read once at start, and the rails profile may ship the ConfigMap after this
        # pod started; the kubelet fills the volumes in once they exist, and the loan activities read them on every call
        volumes.append({"name": "loan-config", "configMap": {"name": "loan-origination", "optional": True}})
        volumes.append({"name": "loan-oauth", "secret": {"secretName": "loan-origination-oauth", "optional": True}})
        mounts.append({"name": "loan-config", "mountPath": "/etc/difme/loan-origination/config", "readOnly": True})
        mounts.append({"name": "loan-oauth", "mountPath": "/etc/difme/loan-origination/oauth", "readOnly": True})
    # FIX gateway for buying partners (ADR-032): Artio accepts FIX 4.4 sessions on this TCP port.
    if s.get("fix"):
        env.append({"name": "DIFME_EXCHANGE_FIX_PORT", "value": str(s["fix"])})
        container["ports"].append({"name": "tcp-fix", "containerPort": s["fix"]})
    # FIX message log (ADR-032): an Aeron Archive records every FIX message on this claim, kept across restarts.
    if s.get("fixlog"):
        env.append({"name": "DIFME_EXCHANGE_FIX_ARCHIVE_DIR", "value": "/var/lib/difme-fix/archive"})
        env.append({"name": "DIFME_EXCHANGE_JOURNAL_DIR", "value": "/var/lib/difme-fix/journal"})   # ADR-033 trade journal
        volumes.append({"name": "fix-log", "persistentVolumeClaim": {"claimName": f"{s['name']}-fix-log"}})
        mounts.append({"name": "fix-log", "mountPath": "/var/lib/difme-fix"})
    # Matching cluster (ADR-032 step 3): opens and bids go through the clustered engine (exchange-engine StatefulSet)
    # over UDP; the members reach this pod's egress at its own IP.
    if s.get("engine"):
        # a fixed media-driver directory, wiped on start: a crashed container's driver files stay in the pod's /dev/shm
        # and an embedded driver's random directory would leave them behind on every restart (cluster-verify 2026-12-05)
        env.append({"name": "DIFME_EXCHANGE_AERON_DIR", "value": "/dev/shm/difme-exchange"})
        members = ",".join(f"{i}=exchange-engine-{i}.exchange-engine.core-platform.svc:9010"
                           for i in range(int(s["engine"])))
        env.extend([
            {"name": "POD_IP", "valueFrom": {"fieldRef": {"fieldPath": "status.podIP"}}},
            {"name": "DIFME_EXCHANGE_TRANSPORT", "value": "cluster"},
            {"name": "DIFME_EXCHANGE_CLUSTER_INGRESS_ENDPOINTS", "value": members},
            {"name": "DIFME_EXCHANGE_CLUSTER_EGRESS_ENDPOINT", "value": "$(POD_IP):9020"},
        ])
        container["ports"].append({"name": "udp-egress", "containerPort": 9020, "protocol": "UDP"})
    containers = [container]
    # The merge engine for phones' offline wallets (ADR-016, services/hub/wallet-replica): on the pod's loopback only, keeps
    # nothing. A binary of the hub's image.
    if s.get("wallets"):
        # notices to customers' phones (core.push_notice): they wait when the rails profile isn't there, 12 hours at most
        container["env"].append({"name": "PUSH_URL", "value": "http://ntfy.rails.svc:8080"})
        containers.append({
            "name": "wallet-replica", "image": "ghcr.io/pratikmohanty1994-ui/difme-quinn-hub:0.1.0",
            "command": ["/usr/local/bin/wallet-replica"],
            "resources": {"requests": {"cpu": "5m", "memory": "32Mi"}, "limits": {"memory": "96Mi"}}})
    if mounts:
        container["volumeMounts"] = mounts
    # No service-link env (KUBERNETES-style <SVC>_PORT=tcp://...): our services resolve by DNS, and those variables
    # collided with an image's own config once (flagd, 2026-11-19).
    spec = {"serviceAccountName": s["name"], "enableServiceLinks": False, "containers": containers}
    if s.get("fixlog"):
        spec["securityContext"] = {"fsGroup": 185}   # the image's user writes the claim
    if volumes:
        spec["volumes"] = volumes
    deploy_spec = {"selector": {"matchLabels": {"app": s["name"]}},
                   "template": {"metadata": {"labels": labels, "annotations": {"difme/metrics-path": "/q/metrics"}}, "spec": spec}}
    # KEDA owns the replica count of autoscaled services; declaring it here made Argo CD and the HPA reset each
    # other's value in a loop (found live). Same for services behind a canary Rollout (canary-gates, workloadRef with
    # scaleDown): Argo Rollouts scales the Deployment to 0 and Argo CD self-heal put it back to 1, so a fresh pod was
    # started and killed about once a minute (cluster-verify 2026-11-20). Left out, the API default of 1 still applies
    # when the profile has no Rollout. Everyone else runs one replica in the Codespace.
    if not (s.get("autoscaled") or s.get("rollout")):
        deploy_spec = {"replicas": 1, **deploy_spec}
    # Single writer of durable state (StateStore): the old pod stops before the new one starts, so two exchange pods
    # never run their matching and stores side by side during a rollout (a short gap instead of split state).
    if s.get("store"):
        deploy_spec["strategy"] = {"type": "RollingUpdate", "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1}}
    return [
        {"apiVersion": "apps/v1", "kind": "Deployment", "metadata": {"name": s["name"], "labels": {"app": s["name"]}},
         "spec": deploy_spec},
        # waypoint: the Service's calls pass core-platform's waypoint, which sets X-Forwarded-Client-Cert (the caller's
        # mesh identity); the pods' own policy admits the API port only from it, so nobody else can forge that header
        {"apiVersion": "v1", "kind": "Service", "metadata": {"name": s["name"], "labels": {"app": s["name"],
                                                                                        **({"istio.io/use-waypoint": "waypoint"} if s.get("waypoint") else {})}},
         "spec": {"selector": {"app": s["name"]}, "ports": [{"name": "http", "port": s["port"]}, {"name": "grpc", "port": 9000}]
                  + ([{"name": "tcp-fix", "port": s["fix"], "appProtocol": "tcp"}] if s.get("fix") else [])}},
        {"apiVersion": "v1", "kind": "ServiceAccount", "metadata": {"name": s["name"]}},
    ] + ([{"apiVersion": "v1", "kind": "PersistentVolumeClaim", "metadata": {"name": f"{s['name']}-fix-log"},
           "spec": {"accessModes": ["ReadWriteOnce"], "resources": {"requests": {"storage": s["fixlog"]}}}}]
         if s.get("fixlog") else [])


def main() -> None:
    cm = yaml.safe_load(SRC.read_text(encoding="utf-8"))
    groups: dict[str, list[dict]] = {g: [] for g in OUT}
    for s in yaml.safe_load(cm["data"]["services.yaml"]):
        groups[s.get("group", "core")].extend(manifests(s))
    for g, docs in groups.items():
        OUT[g].parent.mkdir(parents=True, exist_ok=True)
        OUT[g].write_text("# generated by deploy/components/quarkus-service/render.py — edit core-services/services.yaml\n"
                          + yaml.safe_dump_all(docs, sort_keys=False), encoding="utf-8", newline="\n")
        print(f"rendered {sum(d['kind'] == 'Deployment' for d in docs)} {g} services")


if __name__ == "__main__":
    main()
