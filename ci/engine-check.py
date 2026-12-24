#!/usr/bin/env python3
"""ADR-018 / ADR-032 step 3: the three-member matching cluster (exchange-engine) on the dev cluster.

Steps, one line each; any failure fails the check (exit 1):
  1. membership   three members up, exactly one leader (each member logs "engine role: ..." on a change).
  2. retention    a member up longer than two snapshot intervals has purged its log (ADR-033): skipped when none is.
  3. order book   a resting CLOB offer survives the leader's loss: after the election a buyer's intent is filled by it.
  4. auctions     sealed-bid auctions opened under load while the leader is lost: every accepted auction ends (closed
                  by the engine, or closed as lost when the engine never held its open), service resumes within a bound,
                  and the projectors' archive (YugabyteDB exchange_close) has exactly one row per engine-closed auction
                  and none for a lost one.
  5. snapshot     a resting offer, then a snapshot, then all three members restarted at once: a member starts from the
                  snapshot, exchange-svc resumes by itself (a new session if its old one timed out meanwhile; the count
                  of sessions is printed), and the offer still fills an intent.

Members are stopped with a 1 s grace period (SIGTERM, then SIGKILL), never force-deleted: a force delete can start the
new pod while the old process still writes the member's volume.

Reaches exchange-svc through `kubectl port-forward` and YugabyteDB through `kubectl exec` (ysqlsh in a tablet server).
"""
import argparse
import calendar
import json
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

NS = "core-platform"
PODS = [f"exchange-engine-{i}" for i in range(3)]
PORT = 18491
BASE = f"http://127.0.0.1:{PORT}/v1/exchange"
INTENT = {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000, "discountBps": 2000, "feeMinor": 20000,
          "maxPriceMinor": 1900000}
ROLE = re.compile(r"engine role: (\w+)")


class Failed(Exception):
    pass


def kubectl(*args, timeout=60, check=True):
    p = subprocess.run(["kubectl", *args], capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise Failed(f"kubectl {' '.join(args[:4])}: {p.stderr.strip()[:300]}")
    return p.stdout if p.returncode == 0 else None


def call(method, path, body=None, timeout=15):
    """(status, body): HTTP errors are answers here (503 is the exchange shedding during an election)."""
    data = json.dumps(body).encode() if body is not None else (b"" if method == "POST" else None)
    req = urllib.request.Request(BASE + path, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode()
            return r.status, (json.loads(text) if text.strip() else {})
    except urllib.error.HTTPError as e:
        text = e.read().decode()
        try:
            return e.code, json.loads(text)
        except ValueError:
            return e.code, {"error": text[:300]}
    except OSError as e:
        return 0, {"error": str(e)}


def ok(method, path, body=None, timeout=15):
    status, out = call(method, path, body, timeout)
    if status // 100 != 2:
        raise Failed(f"{method} {path}: HTTP {status} {json.dumps(out)[:300]}")
    return out


def until(what, fn, timeout, every=0.5):
    deadline = time.time() + timeout
    while True:
        v = fn()
        if v:
            return v
        if time.time() > deadline:
            raise Failed(f"{what}: not within {timeout:.0f} s")
        time.sleep(every)


def logs(pod):
    return kubectl("-n", NS, "logs", pod, "-c", "engine", "--tail=-1", check=False) or ""


def roles():
    """pod -> its role now: the last role line (FOLLOWER when none), or None while the pod's engine is not up."""
    out = {}
    for pod in PODS:
        text = logs(pod)
        if "matching cluster member" not in text:
            out[pod] = None
            continue
        found = ROLE.findall(text)
        out[pod] = found[-1] if found else "FOLLOWER"
    return out


def one_leader():
    """The leader, once all three members are up and exactly one leads."""
    r = roles()
    leaders = [p for p, role in r.items() if role == "LEADER"]
    return leaders[0] if len(leaders) == 1 and all(r.values()) else None


def leader_now():
    """Whoever leads after stop(). It may be the stopped member: its replacement is up in seconds, before the others miss
    the old one's heartbeats, takes part in the election and can win it (cluster-verify 2026-12-24, twice in one run)."""
    return next((p for p, role in roles().items() if role == "LEADER"), None)


def uid(pod):
    return kubectl("-n", NS, "get", "pod", pod, "-o", "jsonpath={.metadata.uid}", check=False)


def stop(*pods):
    """Stops members and returns once each has been replaced by a new pod (an old container's log still names its
    old role, so roles are read only from the new ones)."""
    old = {p: uid(p) for p in pods}
    kubectl("-n", NS, "delete", "pod", *pods, "--grace-period=1", "--wait=false")
    until("replacement pods", lambda: all((u := uid(p)) and u != old[p] for p in pods), 120, every=1)


def show_projectors():
    """What a projector that doesn't connect needs explained: its log and the one before it, how often each container
    restarted and why, and whether the members' names resolve to the pods' present addresses."""
    print(kubectl("-n", NS, "get", "pods", "-l", "app=exchange-engine", "-o", "jsonpath={range .items[*]}  {.metadata.name} "
                  "{.status.podIP} started {.status.startTime}{range .status.containerStatuses[*]}; {.name} restarts "
                  "{.restartCount} {.lastState.terminated.reason} {.lastState.terminated.exitCode}{end}{\"\\n\"}{end}", check=False))
    print("  headless service: " + (kubectl("-n", NS, "get", "endpoints", "exchange-engine", "-o",
          "jsonpath={range .subsets[*].addresses[*]}{.targetRef.name}={.ip} {end}", check=False) or "?"))
    for pod in PODS:
        for title, args in (("projector", ["-c", "projector", "--tail=12"]),
                            ("projector before its restart", ["-c", "projector", "--previous", "--tail=6"]),
                            ("engine", ["-c", "engine", "--tail=8"])):
            text = kubectl("-n", NS, "logs", pod, *args, check=False)
            if text and text.strip():
                print(f"  {pod} {title}:\n    " + "\n    ".join(line[:420] for line in text.strip().splitlines()))


def projectors_connected(timeout):
    """One connected projector writes every row, so ask each: a member whose projector can't connect is a spare that isn't."""
    def connected(pod):
        text = kubectl("-n", NS, "logs", pod, "-c", "projector", "--tail=-1", check=False) or ""
        # the whole log: a session outlives an election without a new line, so its line may be far back
        said = [x for x in text.splitlines() if "close projector: cluster " in x]
        return bool(said) and " open, leader member " in said[-1]
    waiting = list(PODS)

    def all_connected():
        waiting[:] = [p for p in waiting if not connected(p)]
        return not waiting
    try:
        until("projectors", all_connected, timeout, every=3)
    except Failed:
        show_projectors()
        raise Failed(f"projectors not connected to the cluster within {timeout} s: {', '.join(waiting)}") from None


def step_projectors():
    """Before any member is stopped: a failure here is the set-up, one after a stop is the recovery."""
    projectors_connected(60)
    print("  projectors: ok (each member's has a cluster session)")


def pod_age_s(pod):
    out = kubectl("-n", NS, "get", "pod", pod, "-o", "jsonpath={.status.startTime}", check=False)
    return time.time() - calendar.timegm(time.strptime(out, "%Y-%m-%dT%H:%M:%SZ")) if out else 0


def sql(query):
    """One query through a tablet server's ysqlsh (dev YugabyteDB, the projectors' database)."""
    out = kubectl("-n", "database-tier", "exec", "yb-tserver-0", "-c", "yb-tserver", "--", "sh", "-c",
                  'exec "$(command -v ysqlsh || echo /home/yugabyte/bin/ysqlsh)" -h "$(find /tmp -maxdepth 1 -name ".yb.*" | head -1)" '
                  '-p 5433 -U yugabyte -d difme -tAc "$0"', query, timeout=60)
    return [line.split("|") for line in out.strip().splitlines() if line.strip()]


def standing_mandate(tag, budget=4000000):
    return ok("POST", "/fr01-buy/mandates", {
        "partnerRef": f"engine-{tag}-{int(time.time())}", "limitMinor": budget, "maxPerOrderMinor": 2000000,
        "minYieldPct": 4, "depositMinor": 1440000, "budgetTotalMinor": budget, "merchantCount": 2, "goodsCount": 5,
        "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"})["mandateId"]


def revoke(mid):
    if mid is not None:
        call("POST", f"/fr01-buy/mandates/{mid}/status", {"status": "REVOKED"})


def resting_offer(mid):
    oid = ok("POST", "/fr01-buy/book/offers", {"mandateId": mid, "yieldBps": 600, "capacityMinor": 4000000})["orderId"]
    until(f"offer {oid} resting", lambda: ok("GET", f"/fr01-buy/book/orders/{oid}").get("state") == "RESTING", 30)
    return oid


def fills(offer, mid, timeout, lost_after_s):
    """A buyer's intent into the book, retried while the exchange sheds; it must be filled by `offer` at 600 bps. One the
    engine never got (sent on a session that died with its members) must end as LOST, and the buyer asks again."""
    def place():
        status, out = call("POST", "/fr01-buy/book/intents", INTENT)
        if status == 503 or status == 0:
            return None
        if status // 100 != 2:
            raise Failed(f"book intent: HTTP {status} {json.dumps(out)[:300]}")
        return out["orderId"]
    for attempt in range(3):
        intent = until("book intent accepted", place, timeout, every=1)
        state = until(f"intent {intent} done", lambda: (lambda s: s if s not in ("PENDING", "RESTING") else None)(
            ok("GET", f"/fr01-buy/book/orders/{intent}").get("state")), lost_after_s + 15, every=0.2)
        if state != "LOST":
            break
        print(f"  intent {intent}: lost with the old session and ended after {lost_after_s} s; asking again")
    if state != "FILLED":
        raise Failed(f"intent {intent} is {state}, want FILLED by offer {offer}")
    award = ok("GET", f"/auctions/{intent}").get("award") or {}
    if (award.get("winner") or {}).get("askMinor") != 96000 or award.get("mandateId") != mid:
        raise Failed(f"intent {intent} award {award}, want offer {offer} of mandate {mid} at 600 bps")
    return intent


def step_membership():
    leader = until("three members up with one leader", one_leader, 300, every=2)
    print(f"  membership: ok (leader {leader}; followers {', '.join(p for p in PODS if p != leader)})")
    return leader


def step_retention(interval_min):
    due = 2 * interval_min * 60 + 60
    aged = [p for p in PODS if pod_age_s(p) >= due]
    if not aged:
        print(f"  retention: skipped (no member up {due // 60} min yet)")
        return
    purged = [p for p in aged if "log purged before position" in logs(p)]
    if not purged:
        raise Failed(f"retention: {', '.join(aged)} up over {due // 60} min, no log purge")
    print(f"  retention: ok ({', '.join(purged)} purged the log before its second-newest snapshot)")


def step_book(leader, lost_after_s):
    mid = offer = None
    try:
        mid = standing_mandate("book")
        offer = resting_offer(mid)
        t0 = time.time()
        stop(leader)
        new = until("a leader again", leader_now, 120, every=1)
        elected = time.time() - t0
        intent = fills(offer, mid, 120, lost_after_s)
        print(f"  order book: ok (leader {leader} stopped, {new} leads after {elected:.1f} s; resting offer {offer} "
              f"filled intent {intent})")
    finally:
        if offer is not None:
            call("DELETE", f"/fr01-buy/book/orders/{offer}")
        revoke(mid)


def step_auctions(lost_after_s, resume_bound_s):
    leader = until("three members up with one leader", one_leader, 300, every=2)
    accepted, shed, stop_at = [], [], [None]
    lock = threading.Lock()

    def load():
        while stop_at[0] is None or time.time() < stop_at[0]:
            status, out = call("POST", "/fr01-buy/intents", INTENT, timeout=10)
            with lock:
                (accepted if status // 100 == 2 else shed).append((time.time(), out.get("auctionId"), status))
            time.sleep(0.1)

    t = threading.Thread(target=load, daemon=True)
    t.start()
    time.sleep(5)
    killed_at = time.time()
    stop(leader)
    until("a leader again", leader_now, 120, every=1)
    until("an auction accepted after the election", lambda: any(ts > killed_at + 2 for ts, _, _ in accepted), 120)
    stop_at[0] = time.time() + 10
    t.join(30)
    times = sorted([killed_at] + [ts for ts, _, _ in accepted if ts >= killed_at - 1])
    gap = max(b - a for a, b in zip(times, times[1:], strict=False))
    if gap > resume_bound_s:
        raise Failed(f"auctions: no auction accepted for {gap:.1f} s around the election (bound {resume_bound_s} s)")
    bad = [s for _, _, s in shed if s not in (503, 0)]
    if bad:
        raise Failed(f"auctions: refused with {sorted(set(bad))} (only 503 is a shed)")
    ids = [a for _, a, _ in accepted]
    results = {}
    deadline = time.time() + lost_after_s + 60
    while len(results) < len(ids):
        for a in ids:
            if a not in results:
                status, out = call("GET", f"/auctions/{a}")
                if status == 200 and "ranked" in out:
                    results[a] = out
        if time.time() > deadline:
            open_ = sorted(set(ids) - set(results))
            raise Failed(f"auctions: {len(open_)} accepted auctions never ended: {open_[:10]}")
        time.sleep(1)
    lost = sorted(a for a, r in results.items() if r.get("lost"))
    closed = sorted(a for a, r in results.items() if not r.get("lost"))

    def rows():
        got = {int(r[0]): int(r[1]) for r in sql(
            f"SELECT auction_id, count(*) FROM exchange_close WHERE auction_id IN ({','.join(map(str, ids))}) GROUP BY auction_id")}
        return got if all(a in got for a in closed) else None
    try:
        counts = until("the projectors' rows for every engine-closed auction", rows, 120, every=3)
    except Failed as e:
        have = {int(r[0]) for r in sql(f"SELECT auction_id FROM exchange_close WHERE auction_id IN ({','.join(map(str, ids))})")}
        missing = [a for a in closed if a not in have]
        show_projectors()
        raise Failed(f"{e}: {len(missing)} of {len(closed)} missing: {missing[:20]}") from None
    projectors_connected(90)
    twice = {a: n for a, n in counts.items() if n != 1}
    ghosts = [a for a in lost if a in counts]
    if twice or ghosts:
        raise Failed(f"auctions: archive rows {twice or ''} {'lost yet closed by the engine: ' + str(ghosts) if ghosts else ''}")
    print(f"  auctions: ok ({len(ids)} accepted, {len(shed)} shed with 503 during the election; {len(closed)} closed by "
          f"the engine, each archived once; {len(lost)} lost with their open and closed with no award; longest gap "
          f"{gap:.1f} s)")


def step_snapshot(interval_min, lost_after_s):
    until("three members up with one leader", one_leader, 300, every=2)
    mid = offer = None
    try:
        mid = standing_mandate("snapshot")
        offer = resting_offer(mid)
        taken = lambda: sum(logs(p).count("snapshot taken") for p in PODS)
        before = taken()
        until("a snapshot after the offer rested", lambda: taken() > before, interval_min * 60 + 90, every=5)
        sessions = lambda: len(re.findall(r"cluster session \d+ open", kubectl(
            "-n", NS, "logs", "deploy/exchange-svc", "--tail=-1", check=False) or ""))
        s0 = sessions()
        stop(*PODS)
        until("all three members restarted with one leader", one_leader, 300, every=2)
        # onStart runs before Aeron assigns the member id, so the line reads "member -1". The leader can be known before
        # every member's start line is in its log (cluster-verify 2026-12-12: read as '?' right after the election, the
        # lines "member -1 from a snapshot" were there moments later): wait for each member's line first.
        start = re.compile(r"engine start: member -?\d+ from (a snapshot|the log alone)")
        until("every member logged how it started", lambda: all(start.search(logs(p)) for p in PODS), 120, every=2)
        starts = {p: (start.findall(logs(p)) or ["?"])[-1] for p in PODS}
        if not any(v == "a snapshot" for v in starts.values()):
            raise Failed(f"snapshot: no member started from a snapshot: {starts}")
        intent = fills(offer, mid, 180, lost_after_s)
        s1 = sessions()
        print(f"  snapshot: ok (members restarted from {sorted(set(starts.values()))}; exchange-svc sessions "
              f"{s0} -> {s1}; resting offer {offer} filled intent {intent})")
    finally:
        if offer is not None:
            call("DELETE", f"/fr01-buy/book/orders/{offer}")
        revoke(mid)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--snapshot-minutes", type=int, default=3, help="DIFME_ENGINE_SNAPSHOT_MINUTES of the deployment")
    ap.add_argument("--lost-after", type=int, default=60, help="difme.exchange.cluster.lost-after-ms / 1000")
    ap.add_argument("--resume-bound", type=int, default=45, help="seconds without an accepted auction allowed")
    a = ap.parse_args()
    pf = subprocess.Popen(["kubectl", "-n", NS, "port-forward", "svc/exchange-svc", f"{PORT}:8089"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    failures = 0

    def run(step, *args):
        nonlocal failures
        try:
            return step(*args)
        except (Failed, subprocess.TimeoutExpired) as e:
            failures += 1
            print(f"  {step.__name__.removeprefix('step_')}: FAILED - {e}")
            return None

    try:
        if run(until, "exchange-svc reachable", lambda: call("GET", "/orders?limit=1")[0] == 200, 30) is not None:
            leader = run(step_membership)
            run(step_projectors)
            run(step_retention, a.snapshot_minutes)
            if leader:
                run(step_book, leader, a.lost_after)
            run(step_auctions, a.lost_after, a.resume_bound)
            run(step_snapshot, a.snapshot_minutes, a.lost_after)
    finally:
        pf.terminate()
    for pod in PODS:
        lines = [l for l in logs(pod).splitlines() if re.search(r"engine (role|start)|snapshot|purged", l)]
        print(f"  {pod}: " + " | ".join(lines[-4:])[:300])
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
