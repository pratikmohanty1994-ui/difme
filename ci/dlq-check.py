#!/usr/bin/env python3
"""ADR-017 cluster check: dead-letter inspect and replay through replay-engine.

1. A poison record (an event id that is not a UUID, a body that is not JSON) is written to projection-svc's own first
   retry topic (only projection-svc reads it, so no other consumer of payments.events.v1 sees it).
2. projection-svc dead-letters it (dead-letter-retryable=false); replay-engine's GET /v1/dlq/{dlq} must show it with the
   failure headers.
3. A plain replay must be refused (409: poison needs force); a forced replay goes back to the retry topic, and the
   record must come back to the DLQ carrying dlq-replayed-from: proof that the replay reached the consumer again.
4. The same for the Flink fraud job (fraud-cep): a PaymentInitiated that is not JSON, written to its own replay topic,
   must land in fraud-cep.payments.dlq (the job keeps running), and a forced replay must bring it back.

usage: dlq-check.py --replay http://127.0.0.1:18087
"""
import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

# (DLQ, the consumer's own input topic for replays, the poison record's CloudEvents type)
CONSUMERS = [
    ("projection-svc.payments.dlq", "projection-svc.payments.retry_1000", "dev.difme.payments.PaymentCompleted.v1"),
    ("fraud-cep.payments.dlq", "fraud-cep.payments.replay", "dev.difme.payments.PaymentInitiated.v1"),
]


def http(method, url, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except ValueError:
            return e.code, {"raw": raw.decode(errors="replace")[:200]}


def produce(topic, key, headers, value):
    line = ",".join(f"{k}:{v}" for k, v in headers.items()) + "\t" + key + "\t" + value + "\n"
    cmd = ["kubectl", "-n", "streaming", "exec", "-i", "difme-dual-0", "--", "/opt/kafka/bin/kafka-console-producer.sh",
           "--bootstrap-server", "localhost:9092", "--topic", topic,
           "--property", "parse.key=true", "--property", "parse.headers=true"]
    p = subprocess.run(cmd, input=line, text=True, capture_output=True, timeout=60)
    return p.returncode, (p.stderr or p.stdout)[-300:]


def find(base, dlq, key, want_replayed, deadline):
    """Our record in the DLQ (any partition), optionally only the copy that came back after a replay."""
    while time.time() < deadline:
        st, q = http("GET", f"{base}/v1/dlq")
        parts = []
        if st == 200:
            for queue in q.get("queues", []):
                if queue.get("dlq") == dlq:
                    parts = sorted(int(p) for p in queue.get("depthByPartition", {}))
        for part in parts:
            st, page = http("GET", f"{base}/v1/dlq/{dlq}?partition={part}&from=0&limit=200")
            for r in page.get("records", []) if st == 200 else []:
                if r.get("key") == key and (("dlq-replayed-from" in r.get("headers", {})) == want_replayed):
                    return r
        time.sleep(3)
    return None


def check(base, dlq, topic, ce_type):
    """One consumer: poison in, dead-lettered with its headers, plain replay refused, forced replay comes back."""
    fails = []
    name = dlq.split(".")[0]
    key = f"dlq-check-{uuid.uuid4().hex[:8]}"
    rc, out = produce(topic, key, {"ce_type": ce_type, "ce_id": "not-a-uuid"}, "not json")
    print(f"  dlq[{name}]: poison record {key} -> {topic} (rc {rc}{'' if rc == 0 else ': ' + out})")
    if rc != 0:
        return ["could not produce"]
    rec = find(base, dlq, key, False, time.time() + 120)
    if not rec:
        return ["the poison record never reached the DLQ"]
    h = rec.get("headers", {})
    print(f"  dlq[{name}]: dead-lettered at {rec['partition']}/{rec['offset']}: reason {h.get('dead-letter-reason', '')[:80]!r},"
          f" retryable {h.get('dead-letter-retryable')}, from {h.get('dead-letter-topic')}")
    if h.get("dead-letter-retryable") != "false":
        fails.append("poison not marked non-retryable")
    body = {"partition": rec["partition"], "fromOffset": rec["offset"]}
    st, r = http("POST", f"{base}/v1/dlq/{dlq}/replay", body)
    print(f"  dlq[{name}]: replay without force -> {st} {r.get('error', '')[:100]}")
    if st != 409:
        fails.append("poison replayed without force")
    st, r = http("POST", f"{base}/v1/dlq/{dlq}/replay", dict(body, force=True))
    print(f"  dlq[{name}]: forced replay -> {st} {json.dumps(r)[:200]}")
    if st != 202 or r.get("replayed") != 1 or r.get("replayTo") != topic:
        fails.append("forced replay")
    else:
        back = find(base, dlq, key, True, time.time() + 120)
        if not back:
            fails.append("replayed record did not reach the consumer again")
        else:
            print(f"  dlq[{name}]: back in the DLQ at {back['partition']}/{back['offset']} with dlq-replayed-from "
                  f"{back['headers'].get('dlq-replayed-from')} (the consumer saw it again)")
    return fails


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--replay", required=True)
    base = a.parse_args().replay.rstrip("/")
    fails = []
    st, q = http("GET", f"{base}/v1/dlq")
    print(f"  dlq: queues -> {st} {json.dumps(q)[:200]}")
    if st != 200:
        print("  dlq: FAILED: replay-engine has no DLQ API")
        return 1
    for dlq, topic, ce_type in CONSUMERS:
        fails += [f"{dlq.split('.')[0]}: {f}" for f in check(base, dlq, topic, ce_type)]
    st, r = http("POST", f"{base}/v1/dlq/payments.events.v1/replay", {"partition": 0, "fromOffset": 0})
    print(f"  dlq: replay from a non-DLQ topic -> {st}")
    if st != 404:
        fails.append("non-DLQ topic accepted")
    print("  dlq: " + ("ok" if not fails else "FAILED: " + ", ".join(fails)))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
