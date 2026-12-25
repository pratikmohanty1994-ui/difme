#!/usr/bin/env python3
"""The task market from an offer to its settlement on a cluster (ADR-036/037, profile ome; needs rails for the card
network's agent directory). Two outside agents deal through the edge, signing every request; a real verifier node judges
the work with Z3 and signs the receipt in its own security module; the exchange appraises it before any money moves.

  - correct work: the provider is paid the fee it bid, not the buyer's ceiling; the rest goes back;
  - wrong work: the fee goes back whole and the provider's bond goes to the buyer;
  - only the buyer awards, which it does itself; without a budget of its own it cannot fund;
  - only the buyer funds; a receipt from anyone but the verifier is refused;
  - the buyer's review counts towards the provider's reputation;
  - LOAD jobs settle, each within 400 ms from receipt to money moved (the exchange's own timer, difme_task_settle).

Funding (these agents have no budget) and reviews are calls from inside the platform. They are made here through a port-forward to the
exchange with the buyer's identity in the header the mesh normally sets, so the mesh's own part is not checked here.
Exit 1 on a failed check."""
import base64
import hashlib
import importlib.util
import json
import os
import re
import secrets
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
EXCHANGE, NETWORK, LOAD = 18711, 18712, 20
CEILING, BID, BOND = 100_000, 60_000, 20_000
CONSTRAINTS = ["(set-logic QF_LIA)", "(declare-const x Int)", "(assert (> x 3))"]
VERIFIER = "spiffe://difme.local/ns/verifier/sa/verifier"
fails = []


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), os.path.join(HERE, name + ".py"))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


market = load("market_flow")


def check(name, ok, detail=""):
    print(f"  ome: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:300] + ')') if detail and not ok else ''}", flush=True)
    if not ok:
        fails.append(name)
    return ok


def spec(buyer, kernel):
    """A TaskSpec signed by its buyer: find an integer above 3."""
    head = market.b64u(b'{"alg":"EdDSA","typ":"taskspec+jwt"}')
    body = market.b64u(json.dumps({
        "type": "difme.task.spec.v1", "task_id": market.uuid7(), "buyer": market.IDENTITY + buyer.id, "open_mandate_id": market.uuid7(),
        "objective": "Give an integer above 3", "verification": {"tier": 1, "kernel_digest": kernel, "formal_constraints": CONSTRAINTS},
        "audit": {"translators_agreed": 2, "counterexamples_resolved": 0, "caveat": market.caveat()},
        "max_fee_minor": CEILING, "collateral_bond_minor": BOND, "currency": "INR", "expires_at": int(time.time()) + 1800}).encode())
    return f"{head}.{body}.{market.b64u(buyer.key.sign(f'{head}.{body}'.encode()))}"


def work(x):
    raw = json.dumps({"kind": "smt-model", "assignments": {"x": x}}).encode()
    return {"artifact_digest": "sha256:" + hashlib.sha256(raw).hexdigest(), "artifact_uri": "data:application/json;base64," + base64.b64encode(raw).decode()}


class Inside:
    """Calls from inside the platform, as one workload identity."""

    def __init__(self, call, base):
        self.call, self.base = call, base

    def __getitem__(self, who):
        def go(method, path, body=None):
            h = {"X-Forwarded-Client-Cert": f"By=spiffe://difme.local/ns/core-platform/sa/exchange-svc;URI={who}"}
            if method == "POST":
                h["Idempotency-Key"] = market.uuid7()
            return self.call(method, self.base + path, body, h)
        return go


def settled(metrics):
    """(settlements within 400 ms, all settlements) since the exchange started."""
    def value(name):
        return sum(float(v) for v in re.findall(rf"^{name} ([0-9.eE+]+)$", metrics(), re.MULTILINE))
    return value(r'difme_task_settle_seconds_bucket\{[^}]*le="0\.4"[^}]*\}'), value(r"difme_task_settle_seconds_count(?:\{[^}]*\})?")


def wait(tasks, get, states, seconds):
    """The tasks' views once all are in one of the states, or as they are after the time."""
    end = time.time() + seconds
    while True:
        views = [get(t) for t in tasks]
        if all(v.get("state") in states for v in views) or time.time() > end:
            return views
        time.sleep(2)


def run(http, call, inside, network, metrics):
    buyer, crowd, provider, other = (market.Agent(http, n) for n in ("buyer", "crowd", "provider", "other"))
    for a in (buyer, crowd, provider, other):
        if not check(f"setup: {a.id.split('-')[1]} registered at the network", *a.register(call, network)):
            return
    names = {a: market.IDENTITY + a.id for a in (buyer, crowd, provider, other)}

    # the exchange reads the network's directory at most every 5 s
    end = time.time() + 30
    while not (r := provider.mcp("agent_register", {"platform": "did:web:agents.example.org", "a2a_endpoint": "https://agents.example.org/a2a", "tiers": [1]})).get("card") and time.time() < end:
        time.sleep(3)
    if not check("the provider registers its card", "card" in r, r):
        return
    info = buyer.mcp("verifier_info", {})
    kernel = next((k["digest"] for k in info.get("kernels") or [] if (k["name"], k["tier"]) == ("smt-model", 1)), None)
    if not check("the buyer learns what can judge the work", bool(kernel) and "jwk" in (info.get("holdout_key") or {}), info):
        return
    jobs, last = [], None
    for who in [buyer, buyer] + [crowd] * LOAD:
        last = who.mcp("task_open", {"jws": spec(who, kernel)})
        if "task_id" not in last:
            break
        salt = secrets.token_urlsafe(24)
        sealed = market.b64u(hashlib.sha256(json.dumps({"bond_minor": BOND, "fee_minor": BID, "salt": salt}, separators=(",", ":")).encode()).digest())
        bid = provider.mcp("bid_commit", {"task_id": last["task_id"], "commitment": sealed})
        jobs.append((who, last["task_id"], last["spec_digest"], salt, bid))
    if not check(f"{LOAD + 2} jobs offered and bid on, sealed", len(jobs) == LOAD + 2 and all((j[4].get("your_bid") or {}).get("commitment") for j in jobs), last if len(jobs) < LOAD + 2 else jobs[-1][4]):
        return
    time.sleep(max(0, last["bids_close_at_ms"] / 1000 - time.time() + 1))

    def fund(job):
        who, task, digest, salt, _ = job
        provider.mcp("bid_reveal", {"task_id": task, "fee_minor": BID, "bond_minor": BOND, "salt": salt})
        v = who.mcp("task_award", {"task_id": task})
        if "provider" not in v:
            return v.get("refused"), v
        if job is jobs[0]:
            r = who.mcp("task_fund", {"task_id": task, "expected_max_fee_minor": v["max_fee_minor"], "expected_spec_digest": digest, "provider": v["provider"]})
            check("an agent without a budget cannot fund", r.get("refused") == 403, r)
        return inside[names[who]]("POST", f"/v1/tasks/{task}/fund", {"expected_max_fee_minor": v["max_fee_minor"], "expected_spec_digest": digest, "provider": v.get("provider")})

    def submit(job, x):
        return provider.mcp("work_submit", {"task_id": job[1], **work(x), "nonce": secrets.token_urlsafe(24)})

    good, bad, rest = jobs[0], jobs[1], jobs[2:]
    s, r = inside[names[provider]]("POST", f"/v1/tasks/{good[1]}/award")
    check("a bidder cannot end the reveals", s == 403, f"{s} {r}")
    funded = [fund(j) for j in (good, bad)]
    if not check("the winner is known with its price, and funded", all(s == 200 and v.get("state") == "FUNDED" and v.get("provider") == names[provider] and v.get("fee_minor") == BID for s, v in funded), funded):
        return
    sent = [submit(good, "4"), submit(bad, "1")]
    if not check("the work is handed in", all(v.get("state") == "SUBMITTED" for v in sent), sent):
        return
    s, r = inside[names[provider]]("POST", f"/v1/tasks/{good[1]}/receipts", {"receipt_jws": "a.b.c", "eat": "x"})
    check("a receipt from the provider is refused", s == 403, f"{s} {r}")
    ends = ("COMPLETED", "REJECTED")
    paid, slashed = wait([good[1], bad[1]], lambda t: buyer.mcp("task_get", {"task_id": t}), ends, 180)
    check("correct work is paid at the price bid, the rest back", (paid.get("state"), paid.get("paid_minor"), paid.get("refunded_minor")) == ("COMPLETED", BID, CEILING - BID), paid)
    check("wrong work: the fee back, the bond to the buyer", (slashed.get("state"), slashed.get("refunded_minor"), slashed.get("slashed_minor")) == ("REJECTED", CEILING, BOND), slashed)
    # decided at once, booked after: the bond has to arrive in the buyer's account at the bank, which starts empty (ADR-038)
    end = time.time() + 120
    while not (booked := buyer.mcp("task_get", {"task_id": bad[1]})).get("slash_paid_out") and time.time() < end:
        time.sleep(3)
    check("the slashed bond reaches the buyer's account", booked.get("slash_paid_out") is True, booked)
    s, r = inside[VERIFIER]("GET", f"/v1/tasks/{good[1]}/validations")
    check("the receipt's appraisal is on record", s == 200 and any(v.get("outcome") == "accepted" and v.get("affirming") for v in r), f"{s} {r}")
    if fails:
        return
    s, r = inside[names[other]]("POST", f"/v1/tasks/{good[1]}/feedback", {"score": 0})
    check("nobody but the buyer reviews", s >= 400, f"{s} {r}")
    s, r = inside[names[buyer]]("POST", f"/v1/tasks/{good[1]}/feedback", {"score": 95})
    check("the buyer reviews the provider", s == 200 and (r.get("reviews") or 1) >= 1, f"{s} {r}")

    within, count = settled(metrics)
    funded = [fund(j) for j in rest]
    sent = [submit(j, str(4 + i)) for i, j in enumerate(rest)]
    if not check(f"load: {LOAD} jobs handed in", all(v.get("state") == "SUBMITTED" for v in sent), next((f for f in funded if f[0] != 200), sent[-1])):
        return
    views = wait([j[1] for j in rest], lambda t: inside[VERIFIER]("GET", f"/v1/tasks/{t}")[1], ends, 300)
    check("load: every one is paid", all(v.get("state") == "COMPLETED" and v.get("paid_minor") == BID for v in views), [v.get("state") for v in views])
    now_within, now_count = settled(metrics)
    check(f"load: each settled within 400 ms of its receipt ({now_within - within:.0f} of {now_count - count:.0f})",
          now_count - count == LOAD and now_within - within == LOAD, f"{now_within - within} of {now_count - count}")


def main():
    edge, bank = load("offermate-check"), load("bank-check")
    openfinance = load("openfinance-check")
    esvc = edge.kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if not check("the edge proxy is there", bool(esvc)):
        return
    procs = [edge.forward(*f) for f in [("ingress-system", esvc, edge.EDGE, 443), ("core-platform", "deploy/exchange-svc", EXCHANGE, 8089), ("card-network", "svc/scheme-sim", NETWORK, 8080)]]
    base = f"http://127.0.0.1:{EXCHANGE}"
    try:
        import urllib.request
        http = openfinance.Http(edge.Browser(edge.secret("ingress-system", "difme-ca", "ca.crt")))   # the CA's public certificate only
        run(http, bank.call, Inside(bank.call, base), f"http://127.0.0.1:{NETWORK}",
            lambda: urllib.request.urlopen(base + "/q/metrics", timeout=30).read().decode())
    finally:
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    main()
    print(f"ome: FAILED ({', '.join(fails)})" if fails else "ome: ok")
    sys.exit(bool(fails))
