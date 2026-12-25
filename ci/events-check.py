#!/usr/bin/env python3
"""A payment's event goes the whole way (ADR-001/017): the write side's outbox, the change feed (Debezium), Kafka, and the
read side's view. One payment between two made-up accounts is submitted; what the ledger says to it does not matter, its
first event is enough. A connector can say RUNNING while it reads nothing (cluster run 19, 2026-12-25: YugabyteDB refused
the feed for the tables' replica identity), so the payment is looked for, not the connector's state. Needs kubectl."""
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

PORT, WAIT = 18408, 180


def kubectl(*args, **kw):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True, timeout=60, **kw)


def seen(payment):
    r = kubectl("-n", "database-tier", "exec", "-i", "yb-tserver-0", "-c", "yb-tserver", "--", "sh", "-c",
                'exec "$(command -v ysqlsh || echo /home/yugabyte/bin/ysqlsh)" -h "$(find /tmp -maxdepth 1 -name ".yb.*" | head -1)" '
                '-U yugabyte -d difme -tAc "$0"',
                f"SELECT count(*) FROM read.payment_view WHERE payment_id = '{payment}'")
    return r.stdout.strip() == "1", (r.stderr or r.stdout).strip()[-200:]


def submit():
    ms = f"{int(time.time() * 1000):012x}"
    key = uuid.UUID(ms + "7" + uuid.uuid4().hex[13:16] + "8" + uuid.uuid4().hex[17:])   # UUIDv7
    body = {"debitAccountId": "00000000-0000-0000-0000-0000000e0001", "creditAccountId": "00000000-0000-0000-0000-0000000e0002",
            "amount": {"amountMinor": 100, "currency": "INR"}, "channel": "MOBILE"}
    q = urllib.request.Request(f"http://127.0.0.1:{PORT}/v1/payments", json.dumps(body).encode(),
                               {"Content-Type": "application/json", "Idempotency-Key": str(key)})
    for _ in range(20):
        try:
            with urllib.request.urlopen(q, timeout=15) as r:
                return json.load(r)["paymentId"]
        except urllib.error.HTTPError as e:
            raise SystemExit(f"  events: FAILED (the payment was refused: {e.code} {e.read()[:200]})")
        except OSError:
            time.sleep(1)   # the port-forward is not up yet
    raise SystemExit("  events: FAILED (the write side does not answer)")


def main():
    pf = subprocess.Popen(["kubectl", "-n", "core-platform", "port-forward", "svc/quarkus-cmd-svc", f"{PORT}:8080"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        payment = submit()
    finally:
        pf.terminate()
    start = time.time()
    while time.time() - start < WAIT:
        there, said = seen(payment)
        if there:
            print(f"  events: ok (a payment is on the read side {time.time() - start:.0f} s after it was accepted)")
            return
        time.sleep(3)
    print(f"  events: FAILED (payment {payment} is not on the read side after {WAIT} s) {said}")
    print(kubectl("-n", "streaming", "get", "kafkaconnectors").stdout)
    log = kubectl("-n", "streaming", "logs", "debezium-connect-0", "--tail=4000").stdout
    print("\n".join(line[:300] for line in log.splitlines() if "Caused by" in line or " ERROR " in line)[-1500:])
    for topic in ("payments.events.v1", "projection-svc.payments.dlq"):   # did it reach Kafka, did the reader set it aside?
        print(kubectl("-n", "streaming", "exec", "difme-dual-0", "--", "/opt/kafka/bin/kafka-get-offsets.sh", "--bootstrap-server",
                      "localhost:9092", "--topic", topic).stdout.strip())
    print(kubectl("-n", "core-platform", "logs", "-l", "app=projection-svc", "--tail=300", "--prefix").stdout[-3000:])
    # where the feed started reading, and whether the write side itself keeps restarting (cluster run 21: both at once)
    print("\n".join(line[:260] for line in log.splitlines() if "replication stream from LSN" in line or "First LSN" in line)[-800:])
    print(kubectl("-n", "core-platform", "get", "pods").stdout)
    sys.exit(1)


if __name__ == "__main__":
    main()
