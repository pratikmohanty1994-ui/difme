#!/usr/bin/env python3
"""Every metric that an alert, a dashboard or the canary gate reads must come from somewhere: our code, or a named exporter.
An alert on a metric nobody sends never fires, and nothing else would show it.

  alerts-check.py              reads the repository; needs no cluster
  alerts-check.py --live URL   asks VictoriaMetrics which of the metrics it holds (after some payments ran)"""
import json
import re
import subprocess
import sys
import urllib.parse
import urllib.request

import yaml

# metric (or prefix ending in _) -> who sends it
EXPORTERS = {
    "up": "the collector itself", "http_server_requests_seconds": "Quarkus' HTTP binder", "ft_": "SmallRye Fault Tolerance",
    "flink_jobmanager_job_numRestarts": "Flink", "flink_taskmanager_job_task_operator_difme_dlq": "Flink, from the counter difme_dlq",
    "kafka_consumergroup_lag": "Kafka Exporter (kafka.yaml)", "kafka_connect_connector_tasks": "Kafka Connect (debezium/connect.yaml)",
    "kube_": "kube-state-metrics", "container_cpu_allocation": "OpenCost", "container_memory_allocation_bytes": "OpenCost",
    "istio_": "the waypoints (scrape.yaml)", "envoy_cluster_": "the edge gateway (scrape.yaml)",
    "node_cpu_hourly_cost": "OpenCost", "node_ram_hourly_cost": "OpenCost",
}
# sent only once the thing it counts has happened, or by a program that not every profile has: a healthy cluster may not hold them
ON_EVENT = re.compile(r"difme_exchange_aggregator_|difme_.*_total$|ft_|difme_saga_start|difme_settlement_write|difme_rehydration|difme_cache_get|difme_request_duration|difme_tls_edge_|difme_hub_|flink_|istio_|envoy_")
WORDS = set("sum by rate increase histogram_quantile max min avg count time clamp_min absent vector on ignoring group_left group_right or and unless".split())

exprs = []
for d in yaml.safe_load_all(open("deploy/platform/observability/dashboards/alerts.yaml")):
    for g in d["spec"]["groups"]:
        for r in g["rules"]: exprs.append((r.get("alert") or r["record"], str(r["expr"])))
recorded = {n for n, _ in exprs if ":" in n}
for d in yaml.safe_load_all(open("deploy/platform/core-platform/canary-gates/rollouts.yaml")):
    for m in d["spec"].get("metrics", []): exprs.append(("canary " + m["name"], m["provider"]["prometheus"]["query"]))


def queries(o):
    if isinstance(o, dict):
        if "expr" in o: yield o["expr"]
        for v in o.values(): yield from queries(v)
    elif isinstance(o, list):
        for v in o: yield from queries(v)


for f in ("business", "finops", "latency-budget"):
    exprs += [(f"dashboard {f}", q) for q in queries(json.load(open(f"observability/dashboards/{f}.json")))]

code = subprocess.run(["git", "grep", "--untracked", "-hoE", r'"difme_[a-z_]+"', "--", "services/*.java", "analytics/*.java", "services/*.go", "services/hub/src/*.rs", ":!*/src/test/*", ":!*_test.go"],
                      capture_output=True, text=True).stdout.replace('"', "").split()
bad, used = [], set()
for name, e in exprs:
    e = re.sub(r'"[^"]*"', "", e)
    e = re.sub(r"\b(by|on|ignoring|group_left|group_right)\s*\([^)]*\)|\{[^}]*\}|\[[^\]]*\]", " ", e)
    for m in set(re.findall(r"[a-zA-Z_:][a-zA-Z0-9_:]*", e)) - WORDS - recorded:
        used.add(m)
        base = re.sub(r"_(bucket|count|sum)$", "", m)
        if base not in code and not any(base == x or (x.endswith("_") and base.startswith(x)) for x in EXPORTERS):
            bad.append(f"{name}: nobody sends {m}")

if len(sys.argv) == 3 and sys.argv[1] == "--live":
    with urllib.request.urlopen(sys.argv[2].rstrip("/") + "/api/v1/label/__name__/values", timeout=30) as r: held = set(json.load(r)["data"])
    for m in sorted(used - held):
        if ON_EVENT.match(m): print(f"  metrics: not seen yet, sent when it happens: {m}")
        else: bad.append(f"not collected: {m}")
    for service, what in (("quarkus-cmd-svc", "the payment service"), ("waypoint", "the core services' waypoint"), ("difme-edge", "the edge gateway"), ("quinn-hub", "the hub")):
        q = urllib.parse.urlencode({"query": f'up{{service="{service}"}} == 1'})
        with urllib.request.urlopen(sys.argv[2].rstrip("/") + "/api/v1/query?" + q, timeout=30) as r:
            if not json.load(r)["data"]["result"]: bad.append(f"{what} is not measured")

print("\n".join(f"  metrics: FAILED ({b})" for b in bad) or f"  metrics: ok ({len(used)} metrics read by {len(exprs)} alerts, panels and gates, each with a sender)")
sys.exit(1 if bad else 0)
