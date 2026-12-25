#!/usr/bin/env python3
"""Open finance and agentic commerce on the cluster (ADR-040, ADR-043), through the edge as agents, sellers and the bank
app reach them. One story with both: an agent buys from two sellers and the customer pays from their account.

Setup: a customer (Keycloak realm difme, group customers, and their account in Fineract with 1,000.00 INR), a throwaway
test device registered with the attestation verifier, an agent registered at the gateway (its operators' port) and in the
card network's key directory, two sellers registered at the engine's operators' port, which makes each a merchant account
and a connector at the live Hyperswitch.

  - the edge: metadata names the edge's address, no route to agent registration or to the customer's side for an agent;
    a forged identity header and no token is 401;
  - reading: the customer signs the grant on the device; the agent reads the balance Fineract holds, cannot pay with it,
    and the token is useless with another key;
  - asking the bank: a deposit is opened in core banking only after the customer's yes, shows in the bank app and is paid
    back when closed; a dispute reaches the bank's staff without a prompt; a stopped cheque says it is simulated;
  - buying: search without a signature, a quote only with one; the customer approves one payment to this basket;
    the payment settles on the simulated rail and the basket is placed, once; each seller sees its own order and the
    address, no other seller's; one order is cancelled before dispatch and its money goes back;
  - the customer ends the grant in the bank app: the agent's next call is refused;
  - the delivery address is in no log;
  - certifying agents (ci/aa_conformance.py): two classes go through the conformance suite on trial consents, the verifier
    node judges the enclave's receipts, and the enclave certifies on the node's receipt only;
  - shared data (ci/aa_flow.py): a lender's agent works on it inside the confidential runtime, every step receipted, and
    stops when the customer ends the consent; the figures are in no log;
  - the task market's door (ci/market_flow.py): one agent offers a task, another bids on it, over MCP and A2A.
Not here: card credentials through Hyperswitch (they need a cardholder's passkey in a browser).
Exit 1 on a failed check."""
import base64
import datetime
import hashlib
import importlib.util
import json
import os
import secrets
import sys
import time
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), os.path.join(HERE, name + ".py"))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


edge, bank, vc, aa, market = (load(n) for n in ("offermate-check", "bank-check", "vc-check", "aa_flow", "market_flow"))
b64u = vc.b64u
GATEWAY, ENGINE, NETWORK, SURFACE, ENCLAVE, AGGREGATOR, VERIFIER = 18701, 18702, 18703, 18704, 18705, 18706, 18707
OF, SHOP, BANK, LENDERS = "openfinance.difme.local", "commerce.difme.local", "bank.difme.local", "aa-enclave.difme.local"
ISSUER, BACK = "https://" + OF, "https://agent.example/cb"
fails = []


def check(name, ok, detail=""):
    print(f"  openfinance: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:260] + ')') if detail and not ok else ''}")
    if not ok:
        fails.append(name)
    return ok


def sha(b):
    return hashlib.sha256(b if isinstance(b, bytes) else b.encode()).digest()


def thumb(jwk):
    return b64u(sha(json.dumps({k: jwk[k] for k in sorted(jwk) if k in ("crv", "kty", "x", "y")}, separators=(",", ":"))))


def digest(raw):
    return "sha-256=:" + base64.b64encode(sha(raw)).decode() + ":"


class Http:
    """The edge, seen by one client."""

    def __init__(self, browser):
        self.b = browser

    def send(self, method, host, path, body=None, headers=None, form=None):
        s, h, t = self.b.send(method, f"https://{host}{path}", body, headers, form)
        try:
            return s, json.loads(t)
        except ValueError:
            return s, {"raw": t[:300]}


class Agent:
    """An AI agent: its client key and DPoP key (P-256) at the gateway, its web key (Ed25519) at the card network."""

    def __init__(self, http):
        from cryptography.hazmat.primitives.asymmetric import ed25519
        self.http, self.id = http, "check-" + secrets.token_hex(5)
        self.key, self.dpop, self.web = vc.Wallet(), vc.Wallet(), ed25519.Ed25519PrivateKey.generate()
        self.web_id = f"agent-{self.id}"

    def register(self, gateway, network):
        from cryptography.hazmat.primitives import serialization as ser
        s, r = bank.call("PUT", f"{gateway}/internal/clients/{self.id}", {"name": "Check agent", "jwk": self.key.jwk, "redirect_uris": [BACK]})
        check("setup: agent registered at the gateway (operators' side)", s == 200, f"{s} {r}")
        self.x = b64u(self.web.public_key().public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw))
        der = self.web.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
        s, r = bank.call("POST", f"{network}/vars/v1/agents", {"agentId": self.web_id, "keyId": "web-" + self.id, "alg": "Ed25519", "publicKey": base64.b64encode(der).decode()})
        check("setup: agent's web key in the network's directory", s in (200, 201), f"{s} {r}")

    def proof(self, method, path, token=None, key=None):
        k = key or self.dpop
        p = {"htm": method, "htu": ISSUER + path, "iat": int(time.time()), "jti": secrets.token_urlsafe(16)}
        if token:
            p["ath"] = b64u(sha(token))
        return k.sign({"alg": "ES256", "typ": "dpop+jwt", "jwk": k.jwk}, p)

    def form(self, path, fields):
        now = int(time.time())
        assertion = self.key.sign({"alg": "ES256"}, {"iss": self.id, "sub": self.id, "aud": ISSUER, "iat": now, "exp": now + 60, "jti": secrets.token_urlsafe(16)})
        return self.http.send("POST", OF, path, headers={"DPoP": self.proof("POST", path)}, form={
            **fields, "client_assertion_type": "urn:ietf:params:oauth:client-assertion-type:jwt-bearer", "client_assertion": assertion})

    def obtain(self, customer, details, what):
        """Ask, have the customer agree in the bank app, and take the tokens."""
        verifier = secrets.token_urlsafe(48)
        s, r = self.form("/of/oauth/par", {"response_type": "code", "redirect_uri": BACK, "state": "s1", "code_challenge": b64u(sha(verifier)),
                                           "code_challenge_method": "S256", "authorization_details": json.dumps(details)})
        if not check(f"{what}: the agent's request is taken", s == 201, f"{s} {r}"):
            return False
        s, asked = customer.post("/of/v1/customer/approvals", {"client_id": self.id, "request_uri": r["request_uri"]})
        if not check(f"{what}: the bank app shows the customer what is asked", s == 200 and asked.get("action") == "grant", f"{s} {asked}"):
            return False
        st = asked["statement"]
        check(f"{what}: the digest is of what is shown", asked["digest"] == b64u(sha(vc.jcs(st))), asked["digest"])
        s, r = customer.confirm(f"/of/v1/customer/approvals/{st['approval_id']}/decision", "grant", st["approval_id"], asked["digest"])
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(r.get("redirect", "")).query)
        if not check(f"{what}: granted with the device's attested confirmation", s == 200 and q.get("iss") == [ISSUER] and "code" in q, f"{s} {r}"):
            return False
        s, t = self.form("/of/oauth/token", {"grant_type": "authorization_code", "code": q["code"][0], "redirect_uri": BACK, "code_verifier": verifier})
        self.token, self.grant = t.get("access_token"), t.get("grant_id")
        return check(f"{what}: tokens for the agent's key", s == 200 and bool(self.token), f"{s} {str(t)[:200] if s != 200 else ''}")

    def get(self, path, key=None):
        return self.http.send("GET", OF, path, headers={"Authorization": "DPoP " + self.token, "DPoP": self.proof("GET", path, self.token, key)})

    def pay(self, body, idem):
        return self.signed("/of/v1/payments", body, idem)

    def signed(self, path, body, idem):
        raw, auth = json.dumps(body).encode(), "DPoP " + self.token
        params = f'("@method" "@target-uri" "authorization" "content-digest");created={int(time.time())};keyid="{thumb(self.key.jwk)}"'
        base = f'"@method": POST\n"@target-uri": {ISSUER}{path}\n"authorization": {auth}\n"content-digest": {digest(raw)}\n"@signature-params": {params}'
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import ec
        r, s = vc.decode_dss_signature(self.key.key.sign(base.encode(), ec.ECDSA(hashes.SHA256())))
        sig = base64.b64encode(r.to_bytes(32, "big") + s.to_bytes(32, "big")).decode()
        return self.http.send("POST", OF, path, body, {"Authorization": auth, "DPoP": self.proof("POST", path, self.token), "Content-Digest": digest(raw),
                                                       "Signature-Input": "a=" + params, "Signature": f"a=:{sig}:", "Idempotency-Key": idem})

    def tool(self, name, args, signed=True):
        """One MCP tool call at the engine; signed as Web Bot Auth agents sign."""
        body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}}
        h, raw = {"MCP-Protocol-Version": "2025-11-25"}, json.dumps(body).encode()
        if signed:
            now = int(time.time())
            kid = b64u(sha(f'{{"crv":"Ed25519","kty":"OKP","x":"{self.x}"}}'))
            params = f'("@method" "@authority" "@path" "content-digest");created={now};expires={now + 50};keyid="{kid}";alg="ed25519";nonce="{secrets.token_hex(12)}";tag="agent-payer-auth"'
            base = f'"@method": POST\n"@authority": {SHOP}\n"@path": /mcp\n"content-digest": {digest(raw)}\n"@signature-params": {params}'
            h.update({"Content-Digest": digest(raw), "Signature-Input": "sig1=" + params, "Signature": "sig1=:" + base64.b64encode(self.web.sign(base.encode())).decode() + ":"})
        s, r = self.http.send("POST", SHOP, "/mcp", body, h)
        res = r.get("result") or {}
        return s == 200 and "result" in r and not res.get("isError"), res.get("structuredContent") or r


class Customer:
    """The bank app: the edge's token, the device and the holder key."""

    def __init__(self, http, token, device, surface):
        self.http, self.token, self.device, self.surface, self.key = http, token, device, surface, vc.Wallet()

    def headers(self):
        return {"Authorization": "Bearer " + self.token}

    def get(self, path):
        return self.http.send("GET", BANK, path, headers=self.headers())

    def post(self, path, body):
        return self.http.send("POST", BANK, path, body, self.headers())

    def confirm(self, path, action, subject, shown):
        # a mounted ConfigMap reaches the attestation verifier within about a minute; until then the EAT fails "signature"
        deadline = time.time() + 150
        while True:
            ev, why = vc.surface_event(self.surface, self.device, self.key, action, subject, shown)
            if not ev:
                return 0, {"raw": why}
            s, r = self.post(path, {"approve": True, "holder_jwk": self.key.jwk, "surface_event": ev})
            if s == 200 or "signature" not in json.dumps(r) or time.time() > deadline:
                return s, r
            time.sleep(10)


def fineract_account(name):
    """The customer's client and wallet account in Fineract with 1,000.00 INR, as ci/bank-check.py makes them."""
    auth = {"Authorization": bank.admin_token(), "Fineract-Platform-TenantId": "default"}
    f = f"http://127.0.0.1:{bank.FINERACT}/fineract-provider/api/v1"
    today = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=5, minutes=30))).strftime("%d %B %Y")
    dated = {"dateFormat": "dd MMMM yyyy", "locale": "en"}
    _, prods = bank.call("GET", f"{f}/savingsproducts", headers=auth)
    product = next((p["id"] for p in (prods if isinstance(prods, list) else []) if p.get("name") == "DIFME Wallet"), None)
    if product is None:
        _, r = bank.call("POST", f"{f}/savingsproducts", {"name": "DIFME Wallet", "shortName": "DWL", "currencyCode": "INR", "digitsAfterDecimal": 2, "inMultiplesOf": 0,
                                                          "nominalAnnualInterestRate": 0, "interestCompoundingPeriodType": 1, "interestPostingPeriodType": 4,
                                                          "interestCalculationType": 1, "interestCalculationDaysInYearType": 365, "accountingRule": 1, "locale": "en"}, auth)
        product = r.get("resourceId") if isinstance(r, dict) else None
    _, c = bank.call("POST", f"{f}/clients", {**dated, "officeId": 1, "legalFormId": 1, "firstname": "Check", "lastname": name, "externalId": name,
                                              "active": True, "activationDate": today, "submittedOnDate": today}, auth)
    s, a = bank.call("POST", f"{f}/savingsaccounts", {**dated, "clientId": c.get("clientId") if isinstance(c, dict) else None, "productId": product,
                                                      "externalId": name, "submittedOnDate": today}, auth)
    sid = a.get("savingsId") if isinstance(a, dict) else None
    if not sid:
        return False, f"{c} / {s} {a}"
    bank.call("POST", f"{f}/savingsaccounts/{sid}?command=approve", {**dated, "approvedOnDate": today}, auth)
    bank.call("POST", f"{f}/savingsaccounts/{sid}?command=activate", {**dated, "activatedOnDate": today}, auth)
    _, types = bank.call("GET", f"{f}/paymenttypes", headers=auth)
    s, d = bank.call("POST", f"{f}/savingsaccounts/{sid}/transactions?command=deposit", {
        **dated, "transactionDate": today, "transactionAmount": "1000", "paymentTypeId": types[0]["id"] if isinstance(types, list) and types else 1}, auth)
    return s == 200, f"{s} {d}"


def bank_sign_in(ca, account):
    """A bank app customer signs in: code flow with PKCE of the public client difme-bank-app, a loopback redirect."""
    form = urllib.parse.urlencode({"grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": edge.secret("security", "keycloak", "admin-password")}).encode()
    with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{edge.KEYCLOAK}/realms/master/protocol/openid-connect/token", data=form), timeout=20) as r:
        adm = json.loads(r.read())["access_token"]
    user, password, back = f"of-check-{uuid.uuid4().hex[:10]}@example.org", "Ck1-" + secrets.token_urlsafe(18), "http://127.0.0.1/openfinance-check"
    s, r = edge.admin("POST", "/admin/realms/difme/users", {"username": user, "email": user, "firstName": "Check", "lastName": "Customer", "enabled": True, "emailVerified": True,
                                                            "groups": ["/customers"], "attributes": {"difme_account": [account]},
                                                            "credentials": [{"type": "password", "value": password, "temporary": False}]}, adm)
    if s != 201:
        return None, f"user: {s} {r}"
    b, verifier = edge.Browser(ca), secrets.token_urlsafe(48)
    q = urllib.parse.urlencode({"client_id": "difme-bank-app", "response_type": "code", "scope": "openid", "redirect_uri": back, "state": "s1",
                                "code_challenge": b64u(sha(verifier)), "code_challenge_method": "S256"})
    loc = edge.login(b, edge.url(edge.ID, "/realms/difme/protocol/openid-connect/auth?" + q), user, password, lambda l: l.startswith(back))
    code = urllib.parse.parse_qs(urllib.parse.urlsplit(loc or "").query).get("code", [""])[0]
    s, _, t = b.send("POST", edge.url(edge.ID, "/realms/difme/protocol/openid-connect/token"), form={
        "grant_type": "authorization_code", "client_id": "difme-bank-app", "code": code, "redirect_uri": back, "code_verifier": verifier})
    if s != 200:
        return None, f"token: {s} {t[:200]}"
    c = edge.claims(json.loads(t)["access_token"])
    return json.loads(t)["access_token"], "" if c.get("difme_account") == account and "customers" in c.get("groups", []) else f"claims: {c}"


def sellers(engine, http):
    """Two sellers with a merchant account each at Hyperswitch, and what they sell. Returns their ids and tokens."""
    run, out = secrets.token_hex(3), {}
    for i, (kind, title, price) in enumerate([("shoes", "Red running shoes, men's", 49900), ("books", "A book about running", 19900)]):
        sid = f"check-{kind}-{run}"
        s, r = bank.call("PUT", f"{engine}/internal/sellers/{sid}", {"name": f"Check {kind} {run}", "fee_bps": 200, "payout_ref": f"acct:{sid}"}, timeout=60)
        if not check(f"seller {kind}: merchant account and connector at Hyperswitch", s == 200 and r.get("token"), f"{s} {r}"):
            return None
        out[sid] = r["token"]
        h = {"Authorization": "Bearer " + r["token"]}
        s, r = http.send("POST", SHOP, "/v1/seller/feed", {"seq": 1, "full": True, "products": [
            {"sku": f"sku-{i}", "title": title, "description": f"check {run}", "category": kind, "price_minor": price, "currency": "INR", "stock": 5}]}, h)
        check(f"seller {kind}: feed taken", s == 200 and r.get("taken") is True, f"{s} {r}")
    return run, out


def reading(agent, customer, http):
    if not agent.obtain(customer, [{"type": "account_read", "datatypes": ["balances"]}], "read"):
        return
    s, r = agent.get("/of/v1/accounts/balances")
    check("read: the balance is Fineract's", s == 200 and "100000" in json.dumps(r), f"{s} {r}")
    s, r = agent.get("/of/v1/accounts/balances", key=vc.Wallet())
    check("read: the token with another key is 401", s == 401, f"{s} {r}")
    s, r = agent.pay({"mandate_id": vc.uuid7(), "amount_minor": 100, "payee": "grocer", "category": "groceries"}, str(uuid.uuid4()))
    check("read: a read grant pays nothing", s in (403, 404), f"{s} {r}")
    s, r = customer.get("/of/v1/customer/permissions")
    check("read: the bank app lists the permission", s == 200 and agent.grant in json.dumps(r), f"{s} {str(r)[:200]}")


def asking(agent, customer, http):
    """Service requests: the gateway checks who allowed them, the bank carries them out."""
    s, _ = http.send("PUT", BANK, f"/internal/bank/service-requests/{vc.uuid7()}", {"verb": "stop_cheque"}, customer.headers())
    check("ask: edge: no route to the bank's side", s == 404, s)
    if not agent.obtain(customer, [{"type": "service_initiation", "mode": "autonomous", "verbs": ["open_deposit", "close_deposit", "raise_dispute", "stop_cheque"]}], "ask"):
        return

    def money():
        s, r = customer.get("/bank/v1/accounts")
        sav, dep = (r.get("savings") or [{}])[0], r.get("deposits") or []
        return sav.get("id"), (sav.get("balance") or {}).get("ledger_minor"), [(d["account_no"], d["amount_minor"]) for d in dep]

    def confirmed(verb, body):
        s, r = agent.signed(f"/of/v1/services/{verb}", body, str(uuid.uuid4()))
        if not check(f"ask: {verb} waits for the customer", s == 202 and r.get("state") == "HELD", f"{s} {r}"):
            return {}
        s, h = customer.get("/of/v1/customer/holds")
        mine = next((x for x in h.get("holds", []) if x["statement"]["hold_id"] == r["service_id"]), None)
        if not check(f"ask: {verb} is shown to the customer as asked", bool(mine) and mine["statement"].get("request") == body, h):
            return {}
        s, d = customer.confirm(f"/of/v1/customer/holds/{r['service_id']}/decision", "service", r["service_id"], mine["digest"])
        for _ in range(10):   # the gateway asks the bank again every 30 s while it gets no answer
            if d.get("state") != "ACCEPTED":
                break
            time.sleep(10)
            _, d = agent.get(f"/of/v1/service-requests/{r['service_id']}")
        check(f"ask: the bank carries out {verb}", d.get("state") == "DONE" and d.get("simulated") is False, f"{s} {d}")
        return d.get("result") or {}

    ref = confirmed("open_deposit", {"amount_minor": 10000, "currency": "INR", "tenure_months": 12}).get("deposit_ref")
    sid, left, deposits = money()
    check("ask: the deposit is in core banking, paid from the account", bool(ref) and left == 90000 and deposits == [(ref, 10000)], (left, deposits))
    if ref:
        confirmed("close_deposit", {"deposit_ref": ref})
        _, left, deposits = money()
        check("ask: closed the same day, the money is back", left == 100000 and deposits == [], (left, deposits))
    s, t = customer.get(f"/bank/v1/accounts/{sid}/transactions")
    dispute = {"transaction_ref": str(t[0]["id"]) if s == 200 and isinstance(t, list) and t else "0", "reason": "not_authorised"}
    if edge.kubectl("-n", "process", "get", "svc", "fluxnova", "-o", "name"):
        s, r = agent.signed("/of/v1/services/raise_dispute", dispute, str(uuid.uuid4()))
        check("ask: a dispute goes to the bank's staff without a prompt", s == 201 and r.get("state") == "DONE", f"{s} {r}")
    else:
        print("  openfinance: ask: a dispute for the bank's staff: skipped: needs the process profile")
    s, r = agent.signed("/of/v1/services/raise_dispute", {**dispute, "transaction_ref": "999999999"}, str(uuid.uuid4()))
    check("ask: the bank refuses a transaction that is not the customer's", s == 422 and r.get("reason") == "no such transaction", f"{s} {r}")
    s, r = agent.signed("/of/v1/services/stop_cheque", {"cheque_number": "000123"}, str(uuid.uuid4()))
    check("ask: a stopped cheque is recorded and says it is simulated", s == 201 and r.get("simulated") is True, f"{s} {r}")


def buying(agent, customer, http, engine, line):
    made = sellers(engine, http)
    if not made:
        return
    run, tokens = made
    shoes, books = tokens
    ok, r = agent.tool("catalog_search", {"query": "men's running shoes", "seller_id": shoes}, signed=False)
    check("buy: search needs no signature", ok and len(r.get("products", [])) == 1, r)
    items = {"items": [{"seller_id": shoes, "sku": "sku-0", "quantity": 1}, {"seller_id": books, "sku": "sku-1", "quantity": 2}]}
    ok, r = agent.tool("basket_quote", items, signed=False)
    check("buy: a quote needs the agent's signature", not ok and r.get("error") == "agent_signature_required", r)
    ok, basket = agent.tool("basket_quote", items)
    total = 49900 + 2 * 19900
    if not check("buy: one basket at two sellers", ok and basket.get("total_minor") == total, basket):
        return
    payee, bid = "basket:" + basket["basket_id"], basket["basket_id"]
    grant = [{"type": "payment_initiation", "mode": "user_consented", "rail": "recurring", "payee": payee, "category": "shopping", "currency": "INR", "per_payment_minor": total,
              "per_period_minor": total, "period": "month", "period_count": 1, "total_minor": total, "not_after": int(time.time()) + 86400}]
    if not agent.obtain(customer, grant, "buy"):
        return
    s, m = agent.get("/of/v1/mandates")
    mid = (m.get("mandates") or [{}])[0].get("mandate_id")
    pay, idem = {"mandate_id": mid, "amount_minor": total, "payee": payee, "category": "shopping"}, str(uuid.uuid4())
    s, p = agent.pay(pay, idem)
    check("buy: the approved payment settles on the simulated rail", s == 201 and p.get("simulated") is True, f"{s} {p}")
    s, again = agent.pay(pay, idem)
    check("buy: the same key is the same payment", again.get("payment_id") == p.get("payment_id"), f"{s} {again}")
    s, more = agent.pay({**pay, "amount_minor": 100}, str(uuid.uuid4()))
    check("buy: nothing beyond what was approved", s != 201, f"{s} {more}")
    place = {"basket_id": bid, "payment": {"method": "account", "mandate_id": mid, "payment_id": p.get("payment_id")},
             "ship_to": {"recipient": "A. D'Souza", "address_line": line, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}}
    ok, r = agent.tool("basket_place", place)
    check("buy: the basket is placed at both sellers", ok and r.get("state") == "PLACED" and all(o.get("state") == "PAID" for o in r.get("orders", [])), r)
    ok, r = agent.tool("basket_place", place)
    check("buy: placing it again changes nothing", ok and r.get("state") == "PLACED" and line not in json.dumps(r), r)
    orders = {}
    for sid, token in tokens.items():
        s, r = http.send("GET", SHOP, "/v1/seller/orders", headers={"Authorization": "Bearer " + token})
        l = r.get("orders", [])
        orders[sid] = l[0].get("order_id") if l else None
        check(f"buy: {sid.split('-')[1]} sees its own order and where to send it", s == 200 and len(l) == 1 and l[0].get("ship_to", {}).get("address_line") == line, f"{s} {len(l)} orders")
    s, r = http.send("POST", SHOP, f"/v1/seller/orders/{orders[shoes]}/dispatched", {"tracking": "X"}, {"Authorization": "Bearer " + tokens[books]})
    check("buy: a seller cannot touch another's order", s == 404, f"{s} {r}")
    ok, r = agent.tool("order_cancel", {"order_id": orders[books]})
    check("buy: an order is cancelled before dispatch", ok and r.get("state") in ("CANCELLED", "REFUNDED"), r)
    s, r = http.send("GET", SHOP, "/v1/seller/balance", headers={"Authorization": "Bearer " + tokens[books]})
    check("buy: and its money left the seller's balance", s == 200 and not any(b["balance_minor"] for b in (r.get("balances") or {}).values()), f"{s} {r}")
    for state in ("dispatched", "delivered"):
        s, r = http.send("POST", SHOP, f"/v1/seller/orders/{orders[shoes]}/{state}", {}, {"Authorization": "Bearer " + tokens[shoes]})
        check(f"sell: the shoes are {state}", s == 200 and r.get("state") == state.upper(), f"{s} {r}")
    s, r = http.send("GET", SHOP, "/v1/seller/balance", headers={"Authorization": "Bearer " + tokens[shoes]})
    b = (r.get("balances") or {}).get("INR") or {}
    check("sell: the seller's part waits out the customer's time", s == 200 and b.get("balance_minor", 0) > 0 and b.get("payable_minor") == 0, f"{s} {r}")
    ok, r = agent.tool("order_report", {"order_id": orders[shoes], "reason": "one shoe is missing"})
    check("sell: the customer reports a problem", ok and r.get("reported") == "one shoe is missing", r)
    s, r = customer.post(f"/of/v1/customer/grants/{agent.grant}/revoke", {})
    check("end: the customer ends the grant in the bank app", s == 200, f"{s} {r}")
    s, r = agent.get("/of/v1/mandates")
    check("end: the agent's next call is refused", s == 401, f"{s} {r}")


def billing(agent, customer):
    """A bill at a simulated biller: the customer approves one monthly limit for its payee, and the agent pays inside it."""
    ok, r = agent.tool("biller_list", {}, signed=False)
    check("bill: the billers are labelled simulated", ok and r.get("simulated") is True and len(r.get("billers", [])) > 0, r)
    ask = {"biller_id": "sim-water", "account": f"W{secrets.randbelow(90000) + 10000}11"}
    ok, b = agent.tool("bill_fetch", ask)
    if not check("bill: fetched, and labelled simulated", ok and b.get("state") == "DUE" and b.get("simulated") is True, b):
        return
    amount, payee = b["amount_minor"], b["payee"]
    grant = [{"type": "payment_initiation", "mode": "user_consented", "rail": "recurring", "payee": payee, "category": "bills", "currency": "INR", "per_payment_minor": 60000,
              "per_period_minor": 60000, "period": "month", "period_count": 1, "total_minor": 120000, "not_after": int(time.time()) + 86400}]
    if not agent.obtain(customer, grant, "bill"):
        return
    s, m = agent.get("/of/v1/mandates")
    mid = next((x.get("mandate_id") for x in m.get("mandates") or [] if x.get("payee") == payee), None)
    pay = {"mandate_id": mid, "amount_minor": amount, "payee": payee, "category": "bills"}
    s, p = agent.pay(pay, str(uuid.uuid4()))
    check("bill: the payment settles inside the approved limit", s == 201 and p.get("simulated") is True, f"{s} {p}")
    s, more = agent.pay(pay, str(uuid.uuid4()))
    check("bill: a second one this month is refused", s != 201, f"{s} {more}")
    done = {"bill_id": b["bill_id"], "payment": {"method": "account", "mandate_id": mid, "payment_id": p.get("payment_id")}}
    ok, r = agent.tool("bill_pay", done)
    check("bill: paid, with the biller's receipt", ok and r.get("state") == "PAID" and bool(r.get("receipt")), r)
    ok, again = agent.tool("bill_pay", done)
    check("bill: paying it again changes nothing", ok and again.get("receipt") == r.get("receipt"), again)
    ok, r = agent.tool("bill_fetch", ask)
    check("bill: nothing more is due", ok and r.get("state") == "PAID", r)


def assisting(customer, http, engine, line):
    """A chat assistant with no key: the customer signs in for it, it asks, and the customer's word in the bank app buys."""
    made = sellers(engine, http)
    if not made:
        return
    shoes = list(made[1])[0]
    aid, back, resource, verifier = "chat-" + secrets.token_hex(5), "https://assistant.example/callback", f"https://{SHOP}/mcp", secrets.token_urlsafe(48)
    s, r = bank.call("PUT", f"http://127.0.0.1:{GATEWAY}/internal/assistants/{aid}", {"name": "Check assistant", "redirect_uris": [back],
                     "budget": {"per_payment_minor": 60000, "per_month_minor": 200000, "days": 30, "currency": "INR"}})
    check("assistant: registered with a budget (operators' side)", s == 200, f"{s} {r}")

    def tool(name, args, token=None):
        s, h, t = http.b.send("POST", f"https://{SHOP}/mcp", {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}},
                              {"Authorization": "Bearer " + token} if token else {}, None)
        return s, json.loads(t).get("result", {}).get("structuredContent", {}) if t.startswith("{") else {}

    items = {"items": [{"seller_id": shoes, "sku": "sku-0", "quantity": 1}]}
    s, r = tool("basket_quote", items)
    check("assistant: without a token it is told to sign in", s == 401, f"{s} {r}")
    s, r = http.send("GET", SHOP, "/.well-known/oauth-protected-resource/mcp")
    check("assistant: and where", s == 200 and r.get("resource") == resource and r.get("authorization_servers") == [ISSUER + "/assistant"], f"{s} {r}")
    s, r = http.send("GET", OF, "/.well-known/oauth-authorization-server/assistant")
    check("assistant: that server's metadata", s == 200 and r.get("issuer") == ISSUER + "/assistant", f"{s} {r}")
    q = urllib.parse.urlencode({"response_type": "code", "client_id": aid, "redirect_uri": back, "resource": resource, "state": "s1", "code_challenge": b64u(sha(verifier)), "code_challenge_method": "S256"})
    s, h, _ = http.b.send("GET", f"https://{OF}/of/oauth/assistant/authorize?{q}", None, None, None)
    asked = urllib.parse.parse_qs(urllib.parse.urlsplit({k.lower(): v for k, v in dict(h).items()}.get("location", "")).query)
    if not check("assistant: the browser goes to the bank app", s == 303 and "request_uri" in asked, f"{s} {asked}"):
        return
    s, a = customer.post("/of/v1/customer/approvals", {"client_id": aid, "request_uri": asked["request_uri"][0]})
    st = a.get("statement") or {}
    s, r = customer.confirm(f"/of/v1/customer/approvals/{st.get('approval_id')}/decision", "grant", st.get("approval_id"), a.get("digest"))
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(r.get("redirect", "")).query)
    if not check("assistant: the customer lets it shop", s == 200 and "code" in q, f"{s} {r}"):
        return
    s, t = http.send("POST", OF, "/of/oauth/assistant/token", form={"grant_type": "authorization_code", "client_id": aid, "resource": resource, "code": q["code"][0], "redirect_uri": back, "code_verifier": verifier})
    token = t.get("access_token", "")
    check("assistant: a bearer token for the shop", s == 200 and t.get("token_type") == "Bearer", s)
    s, r = http.send("GET", OF, "/of/v1/mandates", headers={"Authorization": "Bearer " + token})
    check("assistant: which opens nothing at the bank", s == 401, f"{s} {r}")
    s, b = tool("basket_quote", items, token)
    place = {"basket_id": b.get("basket_id"), "payment": {"method": "account"}, "ship_to": {"recipient": "A. D'Souza", "address_line": line, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}}
    s, r = tool("basket_place", place, token)
    if not check("assistant: the payment waits for the customer", r.get("error") == "payment_waiting", f"{s} {r}"):
        return
    s, r = customer.get("/of/v1/customer/holds")
    hold = next((x for x in r.get("holds", []) if b["basket_id"] in json.dumps(x)), {})
    st = hold.get("statement") or {}
    s, r = customer.confirm(f"/of/v1/customer/holds/{st.get('hold_id')}/decision", hold.get("action"), st.get("hold_id"), hold.get("digest"))
    check("assistant: the customer confirms it in the bank app", s == 200 and r.get("state") == "SETTLED", f"{s} {r}")
    for _ in range(12):   # the engine looks every 15 s
        s, r = tool("order_status", {"basket_id": b["basket_id"]}, token)
        if r.get("state") == "PLACED":
            break
        time.sleep(5)
    check("assistant: the order is placed without it asking again", r.get("state") == "PLACED", f"{s} {r}")
    s, b = tool("bill_fetch", {"biller_id": "sim-water", "account": f"W{secrets.randbelow(90000) + 10000}11"}, token)
    pay = {"bill_id": b.get("bill_id"), "payment": {"method": "account"}}
    s, r = tool("bill_pay", pay, token)
    if not check("assistant: a bill's payment waits for the customer too", b.get("simulated") is True and r.get("error") == "payment_waiting", f"{s} {b} {r}"):
        return
    s, r = customer.get("/of/v1/customer/holds")
    hold = next((x for x in r.get("holds", []) if '"bill:' in json.dumps(x)), {})
    st = hold.get("statement") or {}
    s, r = customer.confirm(f"/of/v1/customer/holds/{st.get('hold_id')}/decision", hold.get("action"), st.get("hold_id"), hold.get("digest"))
    check("assistant: the customer confirms the bill", s == 200 and r.get("state") == "SETTLED", f"{s} {r}")
    s, r = tool("bill_pay", pay, token)
    check("assistant: the bill is paid, with the biller's receipt", r.get("state") == "PAID" and bool(r.get("receipt")), f"{s} {r}")


def main():
    esvc = edge.kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if not check("the edge proxy is there", bool(esvc)):
        return 1
    procs = [edge.forward(*f) for f in [("ingress-system", esvc, edge.EDGE, 443), ("security", "svc/keycloak", edge.KEYCLOAK, 8080), ("rails", "svc/fineract", bank.FINERACT, 8080),
                                        ("security", "svc/keycloak", bank.KEYCLOAK, 8080), ("open-finance", "deploy/open-finance-gw", GATEWAY, 8096),
                                        ("commerce", "deploy/commerce-engine", ENGINE, 8081), ("card-network", "svc/scheme-sim", NETWORK, 8080), ("vc", "svc/vc-mandate-svc", SURFACE, 8095),
                                        ("open-finance", "deploy/aa-confidential-svc", ENCLAVE, 8098), ("open-finance", "deploy/aa-sim", AGGREGATOR, 8080),
                                        ("verifier", "deploy/verifier", VERIFIER, 8443)]]
    line = f"Flat {secrets.randbelow(900) + 100}, 3rd Cross & Check Rd, {secrets.token_hex(4)}"
    device = vc.Device()
    try:
        ca = edge.secret("ingress-system", "difme-ca", "ca.crt")   # the CA's public certificate only
        http = Http(edge.Browser(ca))
        s, r = http.send("GET", OF, "/.well-known/oauth-authorization-server")
        check("edge: the server's metadata names the edge's address", s == 200 and r.get("issuer") == ISSUER, f"{s} {r}")
        s, _ = http.send("PUT", OF, "/internal/clients/intruder", {"name": "x"})
        s2, _ = http.send("GET", OF, "/of/v1/customer/permissions", headers={"X-Difme-Investor": "someone"})
        s3, _ = http.send("PUT", SHOP, "/internal/sellers/intruder", {"name": "x"})
        check("edge: no route to registration or to the customer's side", (s, s2, s3) == (404, 404, 404), (s, s2, s3))
        s, _ = http.send("GET", BANK, "/of/v1/customer/permissions", headers={"X-Difme-Investor": "someone", "X-Difme-Account": "someone"})
        check("edge: a forged identity without a token is 401", s == 401, s)
        account = f"cust-ofcheck-{int(time.time())}"
        check("setup: the customer's account", *fineract_account(account))
        token, why = bank_sign_in(ca, account)
        if not check("setup: the customer signs in to the bank app", bool(token) and not why, why):
            return 1
        if not vc.register_device(device):
            return 1
        agent, customer = Agent(http), Customer(http, token, device, f"http://127.0.0.1:{SURFACE}")
        agent.register(f"http://127.0.0.1:{GATEWAY}", f"http://127.0.0.1:{NETWORK}")
        reading(agent, customer, http)
        asking(agent, customer, http)
        buying(agent, customer, http, f"http://127.0.0.1:{ENGINE}", line)
        billing(agent, customer)
        assisting(customer, http, f"http://127.0.0.1:{ENGINE}", line)
        s, _ = http.send("POST", OF, "/aa/v1/consents", {})
        out = [http.send(m, LENDERS, p, "eyJ.a.b", {"Content-Type": "application/jose"})[0] for m, p in
               (("PUT", "/internal/parties/intruder"), ("POST", "/aa/v1/consents"), ("POST", "/aa/v1/consents/x/data"), ("POST", "/aa/v1/runs/x/end"))]
        check("aa: edge: institutions reach the enclave, which refuses an unsigned request; registration, consents and data have no route",
              out[:3] == [404] * 3 and out[3] in (400, 401), out)
        s2, _ = http.send("GET", BANK, "/aa/v1/customer/consents", headers={"X-Difme-Investor": edge.claims(token)["sub"]})
        check("aa: edge: no route to the enclave, and a named customer without a token is 401", (s, s2) == (404, 401), (s, s2))
        aa.run(vc, check, customer, edge.claims(token)["sub"], f"http://127.0.0.1:{ENCLAVE}", f"http://127.0.0.1:{AGGREGATOR}", f"127.0.0.1:{VERIFIER}",
               front=lambda path, jws: http.send("POST", LENDERS, path, jws, {"Content-Type": "application/jose"}))
        market.run(check, bank.call, http, f"http://127.0.0.1:{NETWORK}")
        for d in ("aa-confidential-svc", "aa-sim"):
            log = edge.kubectl("-n", "open-finance", "logs", "deploy/" + d, "--tail=5000")
            check(f"aa: no figure is in {d}'s log", "8500000" not in log, "found")
        for ns, d in (("open-finance", "open-finance-gw"), ("commerce", "commerce-engine")):
            log = edge.kubectl("-n", ns, "logs", "deploy/" + d, "--tail=5000")
            check(f"the address is not in {d}'s log", line not in log, "found")
        return 1 if fails else 0
    finally:
        vc.unregister_device()
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    rc = main()
    print("openfinance: ok" if rc == 0 else f"openfinance: FAILED ({', '.join(fails)})")
    sys.exit(rc)
