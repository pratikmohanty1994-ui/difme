#!/usr/bin/env python3
"""ADR-002, reduced three-region simulation (ci/regions/up.sh): what being in three regions is for, checked.

  universe      one YugabyteDB universe, a node and a master in each region, replication factor 3 across them.
  serializable  two transfers on one account at once, from regions a and b: one commits, the other is refused with a
                serialization error or deadlock; the balance moves once (no lost update).
  latency       commit latency of a replicated write from region a and from region c (informational).
  region loss   region c's node stopped under a stream of writes from a: writes go on (a and b are a majority), every
                acknowledged write is still there (RPO 0), the pause is measured (RTO); a table partitioned by region
                keeps a's and b's rows writable and refuses c's while c is away (its rows live only in c); c rejoins.
  rate limit    the rate limiter's PN-counter (pn_counter.lua) in each region's Valkey: replicas merged slot by slot
                agree; while partitioned, the global
                limit is overshot by exactly (regions - 1) x the headroom at the partition; after healing they agree
                again and refuse.
  replication   the rate limiters themselves, over their API: what a and b count reaches c; with c cut off each side
                goes on alone and admits no more than what was left; joined again, all three agree and refuse.
  kafka         10,000 payment events in region a reach region b through MirrorMaker 2, in order per key, none lost
                (lag printed); a consumer group stopped half way in a goes on in b from the translated offsets after
                a's broker is stopped: nothing lost, nothing re-read from the start.
  global svc    region c (no backend) calls the ClusterMesh global echo service and is answered by a and b; with a's
                backend gone, b answers alone; the gap is measured.

One line per check; exit 1 if any fails. Needs psycopg, confluent-kafka and redis (pip).
"""
import os
import re
import statistics
import subprocess
import sys
import threading
import time
import urllib.request
import uuid

import psycopg
import rate_regions
import redis
from confluent_kafka import Consumer, Producer, TopicPartition

YB = {"a": 15433, "b": 25433, "c": 35433}
KAFKA = {"a": "localhost:19092", "b": "localhost:29092"}
VALKEY = {"a": 16379, "b": 26379, "c": 36379}
DELAY = {"a": "20ms 5ms", "b": "20ms 5ms", "c": "60ms 10ms"}
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


class Failed(Exception):
    pass


def db(region, autocommit=True):
    return psycopg.connect(host="localhost", port=YB[region], user="yugabyte", dbname="yugabyte", connect_timeout=10,
                           autocommit=autocommit)


def sh(*args, timeout=120, check=True):
    p = subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise Failed(f"{' '.join(args[:5])}: {p.stderr.strip()[:300]}")
    return p.stdout


def netem(container, region):
    """A restarted container has a new network namespace: its WAN delay is set again."""
    pid = sh("docker", "inspect", "-f", "{{.State.Pid}}", container).strip()
    sh("sudo", "nsenter", "-t", pid, "-n", "tc", "qdisc", "replace", "dev", "eth0", "root", "netem", "delay", *DELAY[region].split())


def until(what, fn, timeout, every=1.0):
    deadline = time.time() + timeout
    while True:
        try:
            v = fn()
        except Exception:  # noqa: BLE001 - a store coming back refuses for a while
            v = None
        if v:
            return v
        if time.time() > deadline:
            raise Failed(f"{what}: not within {timeout:.0f} s")
        time.sleep(every)


def check_universe():
    with db("a") as c:
        servers = c.execute("SELECT host, region FROM yb_servers() ORDER BY region").fetchall()
    regions = sorted(r for _, r in servers)
    if regions != ["region-a", "region-b", "region-c"]:
        raise Failed(f"tablet servers {servers}")
    masters = sh("docker", "exec", "yb-a", "bin/yb-admin", "--master_addresses", "yb-a:7100,yb-b:7100,yb-c:7100", "list_all_masters")
    alive = len(re.findall(r"\bALIVE\b", masters))
    config = sh("docker", "exec", "yb-a", "bin/yb-admin", "--master_addresses", "yb-a:7100,yb-b:7100,yb-c:7100", "get_universe_config")
    if alive != 3 or not re.search(r'"numReplicas":\s*3', config):
        raise Failed(f"masters alive {alive}, universe config {config[:300]}")
    for r in "abc":
        if f'"region-{r}"' not in config:
            raise Failed(f"region-{r} not in the placement: {config[:300]}")
    print("  universe: ok (tablet servers and masters in region-a, -b, -c; replication factor 3 placed across them)")


def check_serializable():
    with db("a") as c:
        c.execute("DROP TABLE IF EXISTS account; CREATE TABLE account (id int PRIMARY KEY, balance bigint NOT NULL)")
        c.execute("INSERT INTO account VALUES (1, 1000)")
    barrier = threading.Barrier(2, timeout=60)
    outcomes = {}

    def transfer(region):
        try:
            with db(region, autocommit=False) as c:
                c.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
                balance = c.execute("SELECT balance FROM account WHERE id = 1").fetchone()[0]
                barrier.wait()           # both have read the same balance
                c.execute("UPDATE account SET balance = %s WHERE id = 1", (balance - 10,))
                c.commit()
                outcomes[region] = "committed"
        except psycopg.Error as e:
            outcomes[region] = e.sqlstate or type(e).__name__
        except threading.BrokenBarrierError:
            outcomes[region] = "barrier"

    threads = [threading.Thread(target=transfer, args=(r,)) for r in "ab"]
    for t in threads:
        t.start()
    for t in threads:
        t.join(120)
    with db("c") as c:
        balance = c.execute("SELECT balance FROM account WHERE id = 1").fetchone()[0]
    states = sorted(outcomes.values())
    if states.count("committed") != 1 or not set(states) - {"committed"} <= {"40001", "40P01"} or balance != 990:
        raise Failed(f"serializable: outcomes {outcomes}, balance {balance} (want one commit and 990)")
    print(f"  serializable: ok (a and b debited one account at once: {outcomes}; balance 990 read from c)")


def commit_latency(region, n=50):
    with db(region) as c:
        c.execute("CREATE TABLE IF NOT EXISTS probe (id uuid PRIMARY KEY, at timestamptz NOT NULL DEFAULT now())")
        took = []
        for _ in range(n):
            t = time.perf_counter()
            c.execute("INSERT INTO probe (id) VALUES (%s)", (uuid.uuid4(),))
            took.append((time.perf_counter() - t) * 1000)
    took.sort()
    return statistics.median(took), took[int(len(took) * 0.99) - 1]


def check_latency():
    parts = []
    for r in "ac":
        p50, p99 = commit_latency(r)
        parts.append(f"from {r}: p50 {p50:.0f} ms, p99 {p99:.0f} ms")
    print(f"  latency (informational): replicated commit {'; '.join(parts)}")


def check_region_loss():
    with db("a") as c:
        c.execute("DROP TABLE IF EXISTS ledger; CREATE TABLE ledger (id bigint PRIMARY KEY, at timestamptz NOT NULL DEFAULT now())")
        c.execute("DROP TABLE IF EXISTS by_region")
        for r in "abc":
            c.execute(f"DROP TABLESPACE IF EXISTS region_{r}")
            c.execute(f"""CREATE TABLESPACE region_{r} WITH (replica_placement='{{"num_replicas": 1, "placement_blocks":
                [{{"cloud": "difme", "region": "region-{r}", "zone": "zone-{r}", "min_num_replicas": 1}}]}}')""")
        c.execute("CREATE TABLE by_region (id bigint, region text, PRIMARY KEY (id, region)) PARTITION BY LIST (region)")
        for r in "abc":
            c.execute(f"CREATE TABLE by_region_{r} PARTITION OF by_region FOR VALUES IN ('{r}') TABLESPACE region_{r}")
            c.execute("INSERT INTO by_region VALUES (0, %s)", (r,))
    acked, stop = [], threading.Event()

    def writer():
        n, conn = 0, None
        while not stop.is_set():
            try:
                conn = conn or db("a")
                conn.execute("SET statement_timeout = '5s'")
                n += 1
                conn.execute("INSERT INTO ledger (id) VALUES (%s)", (n,))
                acked.append((time.time(), n))
            except psycopg.Error:
                conn = None
                time.sleep(0.2)
            time.sleep(0.05)

    w = threading.Thread(target=writer, daemon=True)
    w.start()
    time.sleep(5)
    stopped = time.time()
    sh("docker", "stop", "yb-c")
    time.sleep(20)
    with db("a") as c:
        c.execute("SET statement_timeout = '10s'")
        for r in "ab":
            c.execute("INSERT INTO by_region VALUES (1, %s)", (r,))
        try:
            c.execute("INSERT INTO by_region VALUES (1, 'c')")
            raise Failed("region loss: a row for c was written while c was away (its partition should live only in c)")
        except psycopg.Error:
            pass
    stop.set()
    w.join(30)
    times = [t for t, _ in acked]
    after = [t for t in times if t > stopped]
    if not after:
        raise Failed("region loss: no write acknowledged after c stopped")
    rto = max(b - a for a, b in zip([stopped] + after, after, strict=False))
    ids = {n for _, n in acked}
    with db("a") as c:
        stored = {r[0] for r in c.execute("SELECT id FROM ledger").fetchall()}
    missing = ids - stored
    if missing:
        raise Failed(f"region loss: {len(missing)} acknowledged writes missing (RPO > 0): {sorted(missing)[:10]}")
    sh("docker", "start", "yb-c")
    netem("yb-c", "c")
    until("region c back in the universe", lambda: db("c").execute("SELECT 1").fetchone(), 180, every=5)
    with db("a") as c:
        c.execute("SET statement_timeout = '30s'")
        until("c's partition writable again", lambda: c.execute("INSERT INTO by_region VALUES (2, 'c') ON CONFLICT DO NOTHING") or True, 120, every=5)
    with db("c") as c:
        seen = c.execute("SELECT count(*) FROM ledger").fetchone()[0]
    if seen != len(stored):
        raise Failed(f"region loss: c reads {seen} rows, a {len(stored)}")
    print(f"  region loss: ok (c stopped: {len(after)} writes acknowledged after, longest pause {rto:.1f} s; all "
          f"{len(ids)} acknowledged writes kept; a's and b's partitions writable, c's refused until c came back; "
          f"c rejoined and reads {seen} rows)")


def check_rate_limit():
    script_src = open(os.path.join(ROOT, "services/core/rate-limiter/src/main/resources/pn_counter.lua")).read()
    r = {k: redis.Redis(port=p) for k, p in VALKEY.items()}
    for v in r.values():
        v.flushall()
    scripts = {k: v.register_script(script_src) for k, v in r.items()}
    key, prev, limit = "rl:{regions-check}:1", "rl:{regions-check}:0", 100

    def acquire(region, delta=1):
        allowed, _ = scripts[region](keys=[key, prev], args=[region, limit, 60, 0, delta])
        return allowed == 1

    def value(region):
        total = 0
        for f, v in r[region].hgetall(key).items():
            total += int(v) if f.startswith(b"P:") else -int(v)
        return total

    def merge():
        """State-based CRDT merge: each region's own slots copied to every replica, per slot the larger count."""
        for src in r:
            own = {f: int(v) for f, v in r[src].hgetall(key).items() if f.endswith(b":" + src.encode())}
            for dst in r:
                if dst != src:
                    for f, v in own.items():
                        cur = r[dst].hget(key, f)
                        if cur is None or int(cur) < v:
                            r[dst].hset(key, f, v)

    for region in r:
        if not all(acquire(region) for _ in range(30)):
            raise Failed("rate limit: an acquire under the limit was refused")
    for _ in range(5):
        acquire("b", -1)                       # refunds (compensation) are N slots
    merge()
    merged = {k: value(k) for k in r}
    if set(merged.values()) != {85}:
        raise Failed(f"rate limit: merged values {merged}, want 85 everywhere")
    headroom = limit - 85
    admitted = {k: 0 for k in r}
    for region in r:                           # partitioned: each region sees only its own new slots
        while acquire(region):
            admitted[region] += 1
    total = sum(admitted.values())
    overshoot = 85 + total - limit
    if overshoot != (len(r) - 1) * headroom:
        raise Failed(f"rate limit: overshoot {overshoot} while partitioned, want (regions - 1) x headroom = {(len(r) - 1) * headroom}")
    merge()
    healed = {k: value(k) for k in r}
    if len(set(healed.values())) != 1 or any(acquire(k) for k in r):
        raise Failed(f"rate limit: after healing {healed}, or a region still admits")
    print(f"  rate limit: ok (merged 85 everywhere; partitioned, each region admitted {headroom}: overshoot {overshoot} = "
          f"(regions - 1) x headroom; healed to {healed['a']} in every region, all refuse)")


def check_kafka():
    topic, n = "payments.events.v1", 10_000
    p = Producer({"bootstrap.servers": KAFKA["a"], "enable.idempotence": True, "linger.ms": 5})
    for i in range(n):
        p.produce(topic, key=f"k{i % 50}", value=str(i))
        if i % 1000 == 0:
            p.poll(0)
    if p.flush(60) != 0:
        raise Failed("kafka: not every event acknowledged in a")
    sent = time.time()
    remote = f"region-a.{topic}"

    def consume(bootstrap, group, want, idle_s):
        c = Consumer({"bootstrap.servers": bootstrap, "group.id": group, "auto.offset.reset": "earliest",
                      "enable.auto.commit": False})
        c.subscribe([remote if bootstrap == KAFKA["b"] else topic])
        got, last = [], time.time()
        while len(got) < want and time.time() - last < idle_s:
            m = c.poll(1.0)
            if m is None or m.error():
                continue
            got.append((m.key().decode(), int(m.value())))
            last = time.time()
        return c, got

    c, replica = consume(KAFKA["b"], f"verify-{uuid.uuid4()}", n, 120)
    c.close()
    lag = time.time() - sent
    values = sorted(v for _, v in replica)
    if values != list(range(n)):
        raise Failed(f"kafka: b has {len(set(values))} of {n} distinct events")
    per_key = {}
    for k, v in replica:
        if per_key.get(k, -1) > v:
            raise Failed(f"kafka: key {k} out of order in b")
        per_key[k] = v
    # a consumer group in a stops half way; its offsets reach b as checkpoints
    c, first = consume(KAFKA["a"], "settle", n // 2, 30)
    c.commit(asynchronous=False)
    c.close()

    def synced():
        probe = Consumer({"bootstrap.servers": KAFKA["b"], "group.id": "settle"})
        try:
            parts = [TopicPartition(remote, i) for i in range(3)]
            return sum(max(tp.offset, 0) for tp in probe.committed(parts, timeout=10)) > 0
        finally:
            probe.close()
    until("the group's offsets translated to b", synced, 90, every=3)
    sh("docker", "stop", "kafka-a")
    c, rest = consume(KAFKA["b"], "settle", n, 20)
    c.close()
    seen = {v for _, v in first} | {v for _, v in rest}
    if len(seen) != n:
        raise Failed(f"kafka: after failover {n - len(seen)} events never consumed")
    if len(rest) >= n:
        raise Failed("kafka: the group started over in b instead of going on from its translated offsets")
    again = len({v for _, v in first} & {v for _, v in rest})
    print(f"  kafka: ok ({n} events in b, in order per key, {lag:.1f} s after the last was acknowledged in a; group "
          f"stopped at {len(first)} in a, went on in b with {len(rest)} ({again} read twice, at least once), none lost)")


def check_global_service():
    ctx = ["kubectl", "--context", "k3d-region-c", "-n", "regions"]
    sh(*ctx, "delete", "pod", "client", "--ignore-not-found", "--wait=true")
    loop = ("while true; do h=$(curl -s -m 2 http://echo.regions.svc.cluster.local/ | sed -n 's/^Hostname: //p'); "
            "echo \"$(date +%s) ${h:-FAIL}\"; sleep 0.2; done")
    sh(*ctx, "run", "client", "--image=curlimages/curl:8.11.0", "--restart=Never", "--command", "--", "sh", "-c", loop)
    sh(*ctx, "wait", "--for=condition=Ready", "pod/client", "--timeout=180s")

    def answers(since):
        out = []
        for line in sh(*ctx, "logs", "client").splitlines():
            t, _, who = line.partition(" ")
            if t.isdigit() and int(t) >= since:
                out.append((int(t), who))
        return out

    start = int(time.time())
    until("answers from both a and b", lambda: {"a", "b"} <= {w.split("-")[1] for _, w in answers(start) if w.startswith("echo-")}, 60)
    cut = int(time.time())
    sh("kubectl", "--context", "k3d-region-a", "-n", "regions", "delete", "deploy", "echo-a", "--wait=true")
    time.sleep(30)
    after = answers(cut)
    tail = [w for t, w in after if t >= cut + 15]
    if not tail or any(not w.startswith("echo-b-") for w in tail):
        raise Failed(f"global svc: 15 s after a's backend went, answers {sorted(set(tail))[:5]}")
    failed = [t for t, w in after if w == "FAIL"]
    gap = (max(failed) - min(failed) + 1) if failed else 0
    sh(*ctx, "delete", "pod", "client", "--wait=false")
    print(f"  global svc: ok (c answered by a and b; a's backend deleted: b alone answers, {len(failed)} failed calls "
          f"over {gap} s)")


def check_replication():
    urls = {"a": "http://localhost:18084", "b": "http://localhost:28084", "c": "http://localhost:38084"}
    for u in urls.values():
        until(f"limiter {u}", lambda u=u: urllib.request.urlopen(u + "/q/health/ready", timeout=3).status == 200, 60)
    pid = sh("docker", "inspect", "-f", "{{.State.Pid}}", "valkey-c").strip()
    others = [sh("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", f"valkey-{r}").strip() for r in "ab"]

    def rules(op):
        for ip in others:
            for chain, side in (("INPUT", "-s"), ("OUTPUT", "-d")):
                sh("sudo", "nsenter", "-t", pid, "-n", "iptables", op, chain, side, ip, "-j", "DROP")

    print("  replication: ok (" + rate_regions.check(urls, lambda: rules("-I"), lambda: rules("-D"), "regions-check-live") + ")")


def main():
    failures = 0
    for check in (check_universe, check_serializable, check_latency, check_region_loss, check_rate_limit, check_replication, check_kafka,
                  check_global_service):
        try:
            check()
        except Exception as e:  # noqa: BLE001 - each check reports and the others still run
            failures += 1
            print(f"  {check.__name__.removeprefix('check_').replace('_', ' ')}: FAILED - {type(e).__name__}: {e}")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
