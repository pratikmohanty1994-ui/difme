#!/usr/bin/env python3
"""A bank customer gives work to the task market from the bank app, on a cluster (ADR-038 B7: /bank/v1/delegation at
rails-worker). Profile ome with rails and vc. Everything the customer does goes through the edge with their own sign-in and
is signed by their device; a provider inside the platform does the work (agents outside are not offered bank customers'
tasks), the verifier node judges it, and the money is in Fineract.

Setup: a customer with 1,000.00 INR and another one, both signed in; a test device registered with the attestation
verifier; a provider with a card at the exchange, and an agent outside. The provider's calls go through a port-forward
with its identity in the header the mesh normally sets, so the mesh's own part is not checked for them.

  - the limit: drafted by the bank, signed on the phone; an altered one, or a confirmation of something else, registers
    nothing; one limit at a time;
  - the front door (where spec-compiler runs): its kinds of work, and nobody names another buyer;
  - offering: only a TaskSpec the registered device signed, under the customer's own limit;
  - funding: the ceiling is locked on the savings account and counted against the limit; the same key does it once; a task
    above the limit per task locks nothing;
  - correct work: the fee bid is paid from the account, the rest is free again;
  - wrong work: nothing is paid, the provider's bond goes to the customer, the limit has its amount back;
  - another customer sees none of it, nor does an agent outside; without a sign-in there is nothing;
  - the limit revoked on the phone: nothing more can be funded.
Exit 1 on a failed check."""
import hashlib
import importlib.util
import json
import os
import secrets
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
NETWORK, SURFACE, EXCHANGE = 18721, 18722, 18723
D, BUYER = "/bank/v1/delegation", "spiffe://difme.local/ns/rails/sa/rails-worker"
PER_TASK, TOTAL, MONEY = 50_000, 80_000, 100_000
CEILING, BID, BOND = 40_000, 30_000, 10_000
fails = []


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), os.path.join(HERE, name + ".py"))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


market, vc, ome = load("market_flow"), load("vc-check"), load("ome-check")


def check(name, ok, detail=""):
    print(f"  delegation: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:300] + ')') if detail and not ok else ''}", flush=True)
    if not ok:
        fails.append(name)
    return ok


class Customer:
    """The bank app of one signed-in customer: send(method, path, body, headers) is the edge with their sign-in; `surface`
    is where the phone gets its challenges."""

    def __init__(self, send, device, surface):
        self.send, self.device, self.surface, self.key = send, device, surface, vc.Wallet()
        j = self.key.jwk
        self.kid = vc.b64u(hashlib.sha256(json.dumps({k: j[k] for k in ("crv", "kty", "x", "y")}, separators=(",", ":")).encode()).digest())

    def get(self, path):
        return self.send("GET", path, None, {})

    def post(self, path, body=None, key=None):
        return self.send("POST", path, body, {"Idempotency-Key": key or market.uuid7()})

    def confirm(self, path, action, subject, shown, more=None):
        """Asks on the phone and sends the answer. A new test device reaches the attestation verifier within about a minute."""
        end = time.time() + 150
        while True:
            event, why = vc.surface_event(self.surface, self.device, self.key, action, subject, shown)
            if not event:
                return 0, why
            s, r = self.post(path, {**(more or {}), **event})
            if s == 200 or "signature" not in json.dumps(r) or time.time() > end:
                return s, r
            time.sleep(10)

    def limit(self):
        s, r = self.get(f"{D}/limits")
        return r.get("limit") if s == 200 else {"error": f"{s} {r}"}

    def money(self):
        """(account, booked, free to spend)"""
        _, r = self.get("/bank/v1/accounts")
        a = (r.get("savings") or [{}])[0]
        b = a.get("balance") or {}
        return a.get("id"), b.get("ledger_minor"), b.get("available_spendable_minor")

    def task(self, kernel, mandate, ceiling, key=None):
        """A TaskSpec signed on the phone: find an integer above 3."""
        key = key or self.key
        return key.sign({"alg": "ES256", "typ": "taskspec+jwt", "kid": self.kid}, {
            "type": "difme.task.spec.v1", "task_id": market.uuid7(), "buyer": BUYER, "open_mandate_id": mandate, "objective": "Give an integer above 3",
            "verification": {"tier": 1, "kernel_digest": kernel, "formal_constraints": ome.CONSTRAINTS},
            "audit": {"translators_agreed": 2, "counterexamples_resolved": 0, "caveat": market.caveat()},
            "max_fee_minor": ceiling, "collateral_bond_minor": BOND, "currency": "INR", "expires_at": int(time.time()) + 1800})


class Provider:
    """A workload of the platform that takes on work, straight at the exchange."""

    def __init__(self, call, exchange):
        self.call, self.exchange, self.name = call, exchange, "check-" + secrets.token_hex(4)
        self.id = f"spiffe://difme.local/ns/partners/sa/{self.name}"

    def ask(self, method, path, body=None):
        h = {"X-Forwarded-Client-Cert": f"By=spiffe://difme.local/ns/core-platform/sa/exchange-svc;URI={self.id}", "Idempotency-Key": market.uuid7()}
        return self.call(method, self.exchange + path, body, h)

    def register(self):
        s, r = self.ask("PUT", f"/v1/registry/agents/{self.name}", {
            "agent_id": self.name, "spiffe_id": self.id, "platform": "did:web:vc.difme.local", "a2a_endpoint": "https://check.example.org/a2a", "tiers": [1]})
        return s == 200, f"{s} {r}"


def set_limit(me):
    check("limit: there is none at first", me.limit() is None, me.limit())
    s, d = me.post(f"{D}/limits", {"jwk": me.key.jwk, "per_task_minor": PER_TASK, "total_minor": TOTAL, "valid_days": 1})
    if not check("limit: the bank drafts what the phone shows", s == 201 and d["mandate"]["policy_constraints"]["cap_minor"] == TOTAL and bool(d.get("terms")), f"{s} {d}"):
        return None
    mid, mandate, path = d["mandate_id"], d["mandate"], f"{D}/limits/{d['mandate_id']}/register"
    sign = lambda m: (me.key.sign({"alg": "ES256", "typ": "mandate+jwt"}, m), vc.b64u(hashlib.sha256(vc.jcs(m)).digest()))
    jws, digest = sign({**mandate, "policy_constraints": {**mandate["policy_constraints"], "cap_minor": 10 * TOTAL}})
    s, r = me.confirm(path, "register", mid, digest, {"jws": jws})
    check("limit: one the phone altered is refused", s == 422, f"{s} {r}")
    jws, digest = sign(mandate)
    s, r = me.confirm(path, "revoke", mid, digest, {"jws": jws})
    check("limit: a confirmation of something else registers nothing", s in (401, 403, 422) and me.limit() is None, f"{s} {r}")
    s, r = me.confirm(path, "register", mid, digest, {"jws": jws})
    want = {"mandate_id": mid, "per_task_minor": PER_TASK, "total_minor": TOTAL, "used_minor": 0, "left_minor": TOTAL}
    if not check("limit: signed and confirmed on the phone, it is in force", s == 200 and want.items() <= (r.get("limit") or {}).items(), f"{s} {r}"):
        return None
    s, r = me.post(f"{D}/limits", {"jwk": me.key.jwk, "per_task_minor": 1, "total_minor": 1, "valid_days": 1})
    check("limit: one at a time", s == 409, f"{s} {r}")
    return mid


def run(me, other, provider, outsider, front_door):
    """me, other: customers; provider: a Provider whose card the exchange has; outsider: a market.Agent; front_door: whether
    spec-compiler runs."""
    mid = set_limit(me)
    if not mid:
        return
    s, r = me.post(f"{D}/keys", {"jwk": me.key.jwk})
    check("the phone's key is registered under its thumbprint", s == 201 and r.get("kid") == me.kid, f"{s} {r}")
    if front_door:
        s, r = me.get(f"{D}/templates")
        check("the front door names the kinds of work", s == 200 and bool(r.get("market")), f"{s} {r}")
        s, r = me.post(f"{D}/intents", {"buyer": "spiffe://difme.local/ns/x/sa/y", "objective": "x"})
        check("nobody drafts as another buyer", s == 400, f"{s} {r}")
    else:
        print("  delegation: the front door's drafts: skipped (spec-compiler is not deployed: profile offermate)")

    s, r = provider.ask("GET", "/v1/tasks/kernels")
    kernel = next((k["digest"] for k in (r.get("kernels") or [] if s == 200 else []) if (k["name"], k["tier"]) == ("smt-model", 1)), None)
    if not check("the exchange says what can judge the work", bool(kernel), f"{s} {r}"):
        return
    s, r = me.post(f"{D}/tasks", {"jws": me.task(kernel, mid, CEILING, vc.Wallet())})
    check("offer: a request another key signed is refused", s == 422, f"{s} {r}")
    s, r = me.post(f"{D}/tasks", {"jws": me.task(kernel, market.uuid7(), CEILING)})
    check("offer: a request under no limit is refused", s in (403, 422), f"{s} {r}")
    jobs = []
    for name, ceiling in (("good", CEILING), ("bad", CEILING), ("dear", PER_TASK + 1)):
        s, t = me.post(f"{D}/tasks", {"jws": me.task(kernel, mid, ceiling)})
        if not check(f"offer: the {name} job is on the market", s == 201 and t.get("state") == "OPEN", f"{s} {t}"):
            return
        salt = secrets.token_urlsafe(24)
        sealed = market.b64u(hashlib.sha256(json.dumps({"bond_minor": BOND, "fee_minor": BID, "salt": salt}, separators=(",", ":")).encode()).digest())
        s, r = provider.ask("POST", f"/v1/tasks/{t['task_id']}/bids", {"provider": provider.id, "commitment": sealed})
        if not check(f"offer: the {name} job has a sealed bid", s == 202, f"{s} {r}"):
            return
        jobs.append({**t, "salt": salt, "ceiling": ceiling})
    good, bad, dear = jobs
    s, r = other.get(f"{D}/tasks/{good['task_id']}")
    s2, r2 = other.post(f"{D}/tasks/{good['task_id']}/award")
    check("another customer does not see it, or end its bids", (s, s2) == (404, 404), f"{s} {r} / {s2} {r2}")
    r = outsider.mcp("task_get", {"task_id": good["task_id"]})
    check("an agent outside is not told of it", r.get("refused") == 404, r)
    end = time.time() + 150   # bids are opened once the window (a minute by default) has closed
    for j in jobs:
        opened = lambda j=j: provider.ask("POST", f"/v1/tasks/{j['task_id']}/bids/reveal", {"provider": provider.id, "fee_minor": BID, "bond_minor": BOND, "salt": j["salt"]})
        while (r := opened())[0] == 409 and time.time() < end:
            time.sleep(2)
        if not check("award: the bid is opened after the window", r[0] == 200, r):
            return
        s, v = me.post(f"{D}/tasks/{j['task_id']}/award")
        j["provider"], j["digest"] = v.get("provider"), v.get("spec_digest")
    if not check("award: the one bidder won each", all(j["provider"] == provider.id for j in jobs), jobs):
        return

    account, booked, free = me.money()
    check("the account has its money", (booked, free) == (MONEY, MONEY), (booked, free))

    def fund(who, j, key=None):
        return who.post(f"{D}/tasks/{j['task_id']}/fund", {"from_account_id": account, "expected_max_fee_minor": j["ceiling"], "expected_spec_digest": j["digest"], "provider": j["provider"]}, key)
    s, r = fund(me, dear)
    check("fund: above the limit per task is refused, and nothing stays locked", s == 422 and "per task" in json.dumps(r) and me.money()[2] == MONEY and me.limit().get("used_minor") == 0, f"{s} {r} {me.money()}")
    s, r = fund(other, good)
    check("fund: another customer cannot", s == 404, f"{s} {r}")
    key = market.uuid7()
    s, r = fund(me, good, key)
    s2, r2 = fund(me, good, key)
    check("fund: the ceiling is locked once, whatever is repeated", (s, s2) == (200, 200) and r.get("state") == "FUNDED" and me.money() == (account, MONEY, MONEY - CEILING) and me.limit().get("used_minor") == CEILING, f"{s} {r} / {s2} {r2} {me.money()} {me.limit()}")
    s, r = fund(me, bad)
    if not check("fund: a second task uses up the limit", s == 200 and me.money()[2] == MONEY - 2 * CEILING and me.limit().get("left_minor") == TOTAL - 2 * CEILING, f"{s} {r} {me.money()} {me.limit()}"):
        return

    def ended(j, x):
        """Hands x in and answers the bank's view once the verifier's receipt has ended the task."""
        s, r = provider.ask("POST", f"/v1/tasks/{j['task_id']}/submissions", {"provider": provider.id, **ome.work(x), "nonce": secrets.token_urlsafe(24)})
        if s != 202:
            return {"handed in": f"{s} {r}"}
        end = time.time() + 180
        while (v := me.get(f"{D}/tasks/{j['task_id']}")[1]).get("task", {}).get("state") not in ("COMPLETED", "REJECTED") and time.time() < end:
            time.sleep(2)
        me.get(f"{D}/tasks/{j['task_id']}")   # the hold is settled before the answer to the first look after the end
        return v
    v = ended(good, "4")   # first: what it pays is where the wrong work's bond is paid from
    check("correct work: verified, with the receipt for the customer to see", v.get("task", {}).get("state") == "COMPLETED" and bool(v.get("validations")), v)
    check("correct work: the fee bid is paid, the rest of the ceiling is free", me.money()[1:] == (MONEY - BID, MONEY - BID - CEILING), me.money())
    v = ended(bad, "1")
    check("wrong work: rejected", v.get("task", {}).get("state") == "REJECTED", v)
    check("wrong work: nothing is paid and the provider's bond is the customer's", me.money()[1:] == (MONEY - BID + BOND,) * 2, me.money())
    check("wrong work: the limit has its amount back", me.limit().get("used_minor") == CEILING, me.limit())

    s, r = me.confirm(f"{D}/limits/{mid}/revoke", "revoke", mid, None)
    check("the limit is revoked on the phone", s == 200 and r.get("limit") is None, f"{s} {r}")
    s, r = fund(me, dear)
    check("and nothing more can be funded", s == 422 and "revoked" in json.dumps(r) and me.money()[2] == MONEY - BID + BOND, f"{s} {r} {me.money()}")


def main():
    of = load("openfinance-check")   # the customer: an account in Fineract, a sign-in at the edge
    edge, bank = of.edge, of.bank
    esvc = edge.kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if not check("the edge proxy is there", bool(esvc)):
        return
    procs = [edge.forward(*f) for f in [("ingress-system", esvc, edge.EDGE, 443), ("security", "svc/keycloak", edge.KEYCLOAK, 8080), ("security", "svc/keycloak", bank.KEYCLOAK, 8080),
                                        ("rails", "svc/fineract", bank.FINERACT, 8080), ("card-network", "svc/scheme-sim", NETWORK, 8080), ("vc", "svc/vc-mandate-svc", SURFACE, 8095),
                                        ("core-platform", "deploy/exchange-svc", EXCHANGE, 8089)]]
    device = vc.Device()
    try:
        ca = edge.secret("ingress-system", "difme-ca", "ca.crt")   # the CA's public certificate only
        http = of.Http(edge.Browser(ca))
        s, r = http.send("GET", of.BANK, f"{D}/limits", headers={"X-Difme-Account": "someone"})
        check("edge: a forged identity without a sign-in is 401", s == 401, f"{s} {r}")
        people = []
        for name in ("a", "b"):
            account = f"cust-delegation-{name}-{int(time.time())}"
            check(f"setup: customer {name}'s account", *of.fineract_account(account))
            token, why = of.bank_sign_in(ca, account)
            if not check(f"setup: customer {name} signs in to the bank app", bool(token) and not why, why):
                return
            send = lambda method, path, body, h, t=token: http.send(method, of.BANK, path, body, {**h, "Authorization": "Bearer " + t})
            people.append(Customer(send, device, f"http://127.0.0.1:{SURFACE}"))
        if not vc.register_device(device):
            check("setup: the test device", False)
            return
        provider, outsider = Provider(bank.call, f"http://127.0.0.1:{EXCHANGE}"), market.Agent(http, "outsider")
        if not check("setup: the provider has its card at the exchange", *provider.register()):
            return
        if not check("setup: the agent outside is registered at the network", *outsider.register(bank.call, f"http://127.0.0.1:{NETWORK}")):
            return
        end = time.time() + 30   # the exchange reads the network's directory at most every 5 s
        while (outsider.mcp("task_search", {}).get("tasks")) is None and time.time() < end:
            time.sleep(3)
        run(*people, provider, outsider, bool(edge.kubectl("-n", "core-platform", "get", "deploy", "spec-compiler", "-o", "name")))
    finally:
        vc.unregister_device()
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    main()
    print(f"delegation: FAILED ({', '.join(fails)})" if fails else "delegation: ok")
    sys.exit(bool(fails))
