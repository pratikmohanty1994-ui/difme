#!/usr/bin/env python3
"""OfferMate on the cluster (ADR-042), everything through the edge gateway as the app and the browser reach it.

Setup as Keycloak's admin (Secret security/keycloak, the bootstrap admin): two fresh shoppers in realm offermate.

Native app (host offermate-api.difme.local, bearer tokens):
  - each shopper signs in with the authorization code flow + PKCE (S256) of the public client `offermate`, posting the
    realm's own login form, as the system browser does; the token is exchanged at the edge;
  - no token is 401; a token from another realm is 401;
  - the customer is the token's subject: A with B's subject in X-Difme-Customer (and a forged phone) still gets A;
  - one shopper never reaches the other's objects: B cannot list, delete or make default A's address, nor read A's
    run (404, ids are not revealed);
  - the shopper's agent asks the front door (spec-compiler, through core-platform's waypoint, the caller's mesh
    identity in X-Forwarded-Client-Cert) and is routed to Buy It For Me;
  - the address is sealed: its line never appears in offermate-svc's log.
Simulated market (profile offermate-sim, ADR-045/046/042; skipped without it): made-up stores, banks and an affiliate network.
  - the operator loads its catalogue; the stores' own feeds set prices and codes, the banks' pages the offers, except where
    robots.txt refuses; a price changes with the market's clock and an ended offer is gone;
  - a shopper opens a tracked link, buys at the store and sees nothing paid until the network confirms it, then a share,
    and none after a return; a repeated report changes nothing, a forged one is refused, and a statement that disagrees is
    pointed out;
  - the agent's browser buys at each kind of checkout, and stops where the store wants a sign-in or a one-time code;
  - bookings, recharges and bills (ADR-047): the shopper's agent works out the whole price of a coach for two and of a bill,
    refuses what can't be booked and a number that could be an identity number, and shows an account by its last four
    characters; the agent's browser books and pays at the simulated desk, at exactly the approved total;
  - household bills (ADR-043; skipped without profile openfinance): the shopper adds an account, agrees to a monthly limit
    once as a customer of the bank, and the bill is paid; another shopper can neither see it nor bring the bank's answer.
Web build (host offermate.difme.local, the edge's OIDC session):
  - without a session the edge starts the code flow at the realm (client offermate-web);
  - after sign-in the session is in HttpOnly, Secure cookies only (no token a script could read), the page carries the
    strict CSP with Trusted Types, and the API on the same origin answers as the same shopper.
Exit 1 on a failed check."""
import base64
import datetime
import hashlib
import html.parser
import importlib.util
import http.cookiejar
import json
import os
import re
import secrets
import socket
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from edge_staff import Staff, open_edge

KEYCLOAK, EDGE, CONTROL, BROWSER = 18591, 18592, 18593, 18594
API, WEB, ID = "offermate-api.difme.local", "offermate.difme.local", "id.difme.local"
NATIVE_REDIRECT = "http://127.0.0.1/offermate-check"

fails = []


def check(name, ok, detail=""):
    print(f"  offermate: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:240] + ')') if detail and not ok else ''}")
    if not ok:
        fails.append(name)
    return ok


def kubectl(*args):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True, check=False).stdout.strip()


def forward(ns, target, local, remote):
    p = subprocess.Popen(["kubectl", "-n", ns, "port-forward", target, f"{local}:{remote}"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(50):
        try:
            socket.create_connection(("127.0.0.1", local), timeout=1).close()
            return p
        except OSError:
            time.sleep(0.2)
    return p


def secret(ns, name, key):
    v = kubectl("-n", ns, "get", "secret", name, "-o", "jsonpath={.data." + key.replace(".", "\\.") + "}")
    return base64.b64decode(v).decode() if v else ""


# *.difme.local resolves to the edge's port-forward; the TLS name and the Host header stay the real host names.
_resolve = socket.getaddrinfo


def _getaddrinfo(host, port, *a, **k):
    return _resolve("127.0.0.1", EDGE, *a, **k) if isinstance(host, str) and host.endswith(".difme.local") else _resolve(host, port, *a, **k)


socket.getaddrinfo = _getaddrinfo


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


class Browser:
    """A cookie jar and TLS checked against the cluster's own CA (the public certificate only)."""

    def __init__(self, ca_pem):
        self.ca = ca_pem
        self.jar = http.cookiejar.CookieJar()
        ctx = ssl.create_default_context(cadata=ca_pem)
        self.opener = urllib.request.build_opener(NoRedirect, urllib.request.HTTPSHandler(context=ctx), urllib.request.HTTPCookieProcessor(self.jar))
        self.set_cookies = []

    def send(self, method, url, body=None, headers=None, form=None):
        data, h = None, dict(headers or {})
        if form is not None:
            data, h["Content-Type"] = urllib.parse.urlencode(form).encode(), "application/x-www-form-urlencoded"
        elif isinstance(body, str):   # as it is, with the caller's content type
            data = body.encode()
        elif body is not None:
            data, h["Content-Type"] = json.dumps(body).encode(), "application/json"
        h.setdefault("Accept", "application/json")
        req = urllib.request.Request(url, data=data, method=method, headers={"Host": urllib.parse.urlsplit(url).hostname, **h})
        try:
            r = self.opener.open(req, timeout=30)
        except urllib.error.HTTPError as e:
            r = e
        except OSError as e:
            return 0, {}, str(e)
        self.set_cookies += r.headers.get_all("Set-Cookie") or []
        return r.status, r.headers, r.read().decode(errors="replace")


def url(host, path):
    return f"https://{host}{path}"


def follow(b, location):
    """A redirect target on the cluster's own names (the port is the edge's); the native callback is returned as is."""
    s = urllib.parse.urlsplit(location)
    return location if s.hostname == "127.0.0.1" else urllib.parse.urlunsplit(("https", s.hostname, s.path, s.query, ""))


class LoginForm(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.action = None

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "form" and a.get("id") == "kc-form-login":
            self.action = a.get("action")


def login(b, start, user, password, until):
    """Follows redirects from `start`, posts the realm's login form once, and stops at the first redirect whose target
    satisfies `until` (returned) or at a page that is not the login form (None)."""
    target, method, form, posted = start, "GET", None, False
    for _ in range(12):
        s, h, body = b.send(method, target, form=form, headers={"Accept": "text/html"})
        if s in (301, 302, 303, 307):
            loc = h.get("Location", "")
            if until(loc):
                return loc
            target, method, form = follow(b, urllib.parse.urljoin(target, loc)), "GET", None
            continue
        p = LoginForm()
        p.feed(body)
        if s == 200 and p.action and not posted:
            target, method, form, posted = follow(b, p.action.replace("&amp;", "&")), "POST", {"username": user, "password": password}, True
            continue
        print(f"    login stopped at {s} {target[:120]}: {body[:160]!r}")
        return None
    return None


def native_sign_in(ca, user, password):
    b = Browser(ca)
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode()
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    state = secrets.token_urlsafe(16)
    q = urllib.parse.urlencode({"client_id": "offermate", "response_type": "code", "scope": "openid", "redirect_uri": NATIVE_REDIRECT,
                                "state": state, "code_challenge": challenge, "code_challenge_method": "S256"})
    loc = login(b, url(ID, "/realms/offermate/protocol/openid-connect/auth?" + q), user, password, lambda l: l.startswith(NATIVE_REDIRECT))
    if not loc:
        return None
    cb = urllib.parse.parse_qs(urllib.parse.urlsplit(loc).query)
    if cb.get("state", [""])[0] != state or "code" not in cb:
        print(f"    callback without the state or a code: {loc[:160]}")
        return None
    s, _, body = b.send("POST", url(ID, "/realms/offermate/protocol/openid-connect/token"), form={
        "grant_type": "authorization_code", "client_id": "offermate", "code": cb["code"][0], "redirect_uri": NATIVE_REDIRECT, "code_verifier": verifier})
    return json.loads(body)["access_token"] if s == 200 else None


def claims(jwt):
    p = jwt.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))


def admin(method, path, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(f"http://127.0.0.1:{KEYCLOAK}{path}", data=data, method=method,
                                 headers={"Content-Type": "application/json", **({"Authorization": "Bearer " + token} if token else {})})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            txt = r.read().decode()
            return r.status, json.loads(txt) if txt.strip() else None
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:200]


def shopper(token, tag):
    email = f"offermate-check-{tag}-{uuid.uuid4().hex[:10]}@example.org"
    password = "Ck1-" + secrets.token_urlsafe(18)
    s, r = admin("POST", "/admin/realms/offermate/users", {"username": email, "email": email, "firstName": "Check", "lastName": tag.title(),
                                                           "enabled": True, "emailVerified": True,
                                                           "credentials": [{"type": "password", "value": password, "temporary": False}]}, token)
    if s != 201:
        print(f"    user {tag}: {s} {r}")
    return email, password


def local(port, path, body=None):
    """A port-forwarded service's answer: (status, text)."""
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=None if body is None else json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except OSError as e:
        return 0, str(e)


def wait(what, seconds=90):
    """What `what` answers once it is true, or its last answer."""
    end = time.time() + seconds
    while not (got := what()) and time.time() < end:
        time.sleep(3)
    return got


def forward_clock(seconds):
    return local(CONTROL, "/v1/clock", {"add_s": seconds})[0] == 200


def market(b, A, B):
    """The simulated market as the shopper's app sees it, once an operator has loaded its stores."""
    doc = json.loads(local(CONTROL, "/v1/catalogue")[1])
    staff = Staff(open_edge(**{"id.difme.local:443": f"127.0.0.1:{EDGE}", "ops.difme.local:443": f"127.0.0.1:{EDGE}"}), "ops")
    try:
        ops = {"Authorization": "Bearer " + staff.console_token()}
        s, _, r = b.send("PUT", url("ops.difme.local", "/v1/operator/offermate/catalog"), doc, ops)
        if check("sim: an operator loads the simulated stores", s == 200, f"{s} {r}"):
            stores(b, A)
            referral(b, A, ops)
            checkouts(doc)
            desk(b, A, doc)
        if all(kubectl("-n", ns, "get", "deploy", d, "--ignore-not-found", "-o", "name") for ns, d in (("open-finance", "open-finance-gw"), ("commerce", "commerce-engine"))):
            bills(b, A, B, ops)
        else:
            print("  offermate: household bills: skipped (profile openfinance is not deployed)")
    finally:
        staff.delete()


def stores(b, A):
    def catalogue():
        s, _, r = b.send("GET", url(API, "/v1/offermate/catalog"), headers=A)
        return json.loads(r) if s == 200 else {}

    def price(c, pid):
        return next((p["listMinor"] for p in c.get("products", []) if p["id"] == pid), None)

    def fed():
        c = catalogue()
        return c if {o["bank"] for o in c.get("offers", []) if o.get("source")} >= {"Sample Bank North", "Sample Bank South"} else None

    c = wait(fed, 150) or {}
    offers = [o for o in c.get("offers", []) if o.get("source")]
    check("sim: the banks' offers are read from their pages, linked and plain", bool(offers), "no offer with a source")
    check("sim: a bank whose robots.txt refuses is not read, and an ended offer doesn't count",
          offers and all(o["bank"] != "Sample Bank West" and o.get("untilMs", 0) > time.time() * 1000 for o in offers), offers)
    check("sim: a shopper never sees the operator's terms", "affiliate" not in json.dumps(c.get("stores")) and "cardForm" not in json.dumps(c.get("stores")))
    before = price(c, "maple-kettle")
    forward_clock(3600)   # a price stands for an hour
    after = wait(lambda: (p := price(catalogue(), "maple-kettle")) != before and p, 150)
    check("sim: a store's new price arrives through its feed", bool(before and after), f"{before} -> {after}")


def field(page, pattern):
    m = re.search(pattern, page)
    return m[1] if m else ""


def referral(b, A, ops):
    """One purchase through a tracked link, from the visit to the return."""
    W = Browser(b.ca)   # the shopper's own browser, not the app
    s, _, r = b.send("POST", url(API, "/v1/offermate/referrals"), {"productId": "maple-kettle"}, {**A, "Idempotency-Key": str(uuid.uuid4())})
    opened = json.loads(r) if s == 201 else {}
    if not check("sim: the app opens a tracked link", opened.get("tracked") is True and opened["url"].startswith("https://affiliate-sim.difme.local/go?"), f"{s} {r}"):
        return
    s, h, r = W.send("GET", opened["url"], headers={"Accept": "text/html"})
    s, _, page = W.send("GET", h.get("Location", "") or url("maple-sim.difme.local", "/"), headers={"Accept": "text/html"})
    visit = field(page, r'name="aff" value="(v[0-9a-f]{32})"')
    at = lambda path: url("maple-sim.difme.local", path)
    s, _, page = W.send("GET", at("/checkout?" + urllib.parse.urlencode({"item": "maple-kettle", "aff": visit})), headers={"Accept": "text/html"})
    cid = field(page, r'name="checkout" value="([0-9a-f]+)"')
    W.send("POST", at("/checkout/guest"), form={"checkout": cid})
    s, _, page = W.send("POST", at("/checkout/pay"), form={
        "checkout": cid, "name": "Check Alpha", "line": "Flat 1, Check Residency", "city": "Bengaluru", "pin": "560001", "phone": "9876543210",
        "holder": "Check Alpha", "number": "4111111111111111", "exp_month": "12", "exp_year": "2030", "cvc": "123"})
    order = field(page, r'id="order">([^<]+)<')
    if not check("sim: the shopper buys at the store the link leads to", bool(visit and order), f"{s} {page[-300:]}"):
        return

    def reports():
        return [p for p in json.loads(local(CONTROL, "/v1/postbacks")[1])["postbacks"] if p["order"] == order]

    def told(n):
        return wait(lambda: (p := reports()) and len(p) >= n and p[-1]["delivered"] and p[-1])

    def share():
        s, _, r = b.send("GET", url(API, "/v1/offermate/cashback"), headers=A)
        return json.loads(r) if s == 200 else {"status": s, "error": r}

    first = told(1)
    check("sim: the network reports the order, signed, inside the mesh", bool(first), reports())
    check("sim: no share before the order is confirmed", share().get("balanceMinor") == 0, share())
    edge = lambda query: b.send("GET", url(API, "/v1/referrals/sample-affiliate/postback?" + query))[0]
    if first:
        forged = first["query"].replace("state=Tracked", "state=Validated")
        check("sim: a forged report is refused", edge(forged) == 401 and edge(forged.split("&sig=")[0]) == 401 and share().get("balanceMinor") == 0, share())
    forward_clock(8 * 86400)
    second = told(2)
    earned = share()
    check("sim: a confirmed order gives the shopper their share", bool(second) and earned.get("balanceMinor", 0) > 0, earned)
    if second:
        check("sim: a repeated report changes nothing", edge(second["query"]) == 200 and share() == earned, share())

    def statement(query):
        _, csv = local(CONTROL, "/v1/statement" + query)
        s, _, r = b.send("POST", url("ops.difme.local", "/v1/operator/offermate/referrals/sample-affiliate/statement"), csv, {**ops, "Content-Type": "text/csv"})
        return s, json.loads(r) if s == 200 else r

    s, good = statement(f"?order={order}")
    check("sim: the network's statement agrees", s == 200 and good["recorded"] >= 1 and not any(p.get("order") == order for p in good["problems"]), f"{s} {good}")
    s, odd = statement(f"?order={order}&contradict={order}")
    check("sim: a statement that disagrees is pointed out, and changes nothing", s == 200 and any(p.get("order") == order for p in odd["problems"]) and share() == earned, f"{s} {odd}")
    pay = lambda upi, amount: b.send("POST", url(API, "/v1/offermate/cashback/withdrawals"), {"upiId": upi, "amountMinor": amount}, {**A, "Idempotency-Key": str(uuid.uuid4())})
    owed = earned.get("balanceMinor", 0)
    check("sim: more than the balance isn't paid out", pay("check@samplebank", owed + 1)[0] == 409 and share() == earned, share())
    s, _, r = pay("check@samplebank", owed)
    sent = wait(lambda: (w := share().get("withdrawals")) and w[0]["state"] != "PAYING" and share())
    check("sim: cashback is paid to the shopper's UPI ID", s == 201 and sent and sent["balanceMinor"] == 0 and sent["withdrawals"][0]["state"] == "PAID", f"{s} {r} {sent}")
    W.send("POST", at(f"/orders/{order}/return"), form={})
    check("sim: after a return the share is taken back, below zero as it was paid", bool(told(3)) and share().get("balanceMinor") == -owed, share())
    if second:
        check("sim: a late repeat of the confirmation doesn't bring it back", edge(second["query"]) == 200 and share().get("balanceMinor") == -owed, share())


def desk(b, A, doc):
    """Bookings, recharges and bills (ADR-047) at the simulated desk: asked in the app, then bought in the agent's browser."""
    ist = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
    day = str((datetime.datetime.now(ist) + datetime.timedelta(days=2)).date())
    yesterday = str((datetime.datetime.now(ist) - datetime.timedelta(days=1)).date())
    number = "CK-" + secrets.token_hex(4)

    def ask(**q):
        s, _, r = b.send("POST", url(API, "/v1/offermate/runs"), q, {**A, "Idempotency-Key": str(uuid.uuid4())})
        return s, r

    s, r = ask(productId="juniper-bus", date=day, people=2)
    got = json.loads(r).get("product", {}) if s == 201 else {}
    check("sim: a coach for two is asked for at its whole price", got.get("listMinor") == 90000 and got.get("booking", {}).get("date") == day, f"{s} {r}")
    refused = [ask(productId="juniper-bus")[0], ask(productId="juniper-bus", date=yesterday, people=1)[0], ask(productId="juniper-bus", date=day, people=10)[0]]
    check("sim: no day, a day gone by and ten people are refused", refused == [422] * 3, refused)
    s, r = ask(productId="juniper-power", account=number, amountMinor=345650)
    got = json.loads(r).get("product", {}) if s == 201 else {}
    check("sim: a bill is asked for at its own amount, its number by the end only",
          got.get("listMinor") == 345650 and got.get("bill", {}).get("ending") == number[-4:] and number not in r, f"{s} {got}")
    refused = [ask(productId="juniper-power", account=number)[0], ask(productId="juniper-power", account="234567890124", amountMinor=345650)[0],
               ask(productId="juniper-plan", account="98765")[0]]
    check("sim: no amount, a number that could be an identity number and a short one are refused", refused == [422] * 3, refused)
    log = kubectl("-n", "core-platform", "logs", "deploy/offermate-svc", "--tail=-1") or ""
    check("sim: the consumer number is not in offermate-svc's log", bool(log) and number not in log, "no log" if not log else "found")

    recipe = next(s["cardForm"] for s in doc["stores"] if s["id"] == "juniper")
    for what, total, job in (("a coach is booked", 90000, {"product": "juniper-bus", "date": day, "people": 2}),
                             ("a recharge is paid", 85900, {"product": "juniper-plan", "account": "9876543210"}),
                             ("a bill is paid", 345650, {"product": "juniper-power", "account": number, "amount": "3456.50"})):
        r = browse(recipe, total + 100, job)
        check(f"sim: {what}: not at another total than the approved one", r["status"] == "refused" and f"total {total}," in r.get("reason", ""), r)
        r = browse(recipe, total, job)
        check(f"sim: {what} at exactly the approved total", r["status"] == "placed" and r.get("storeOrderId", "").startswith("JNP-"), r)


def browse(recipe, total, job):
    """One purchase by the agent's browser, with a test card number the sites only look at."""
    ref = "check-" + uuid.uuid4().hex
    s, r = local(BROWSER, "/v1/checkouts", {
        "reference": ref, "recipe": recipe, "totalMinor": total, **job,
        "shipTo": {"name": "Check Alpha", "line": "Flat 1, Check Residency", "city": "Bengaluru", "pincode": "560001", "phone": "9876543210"},
        "card": {"name": "Check Alpha", "number": "4111111111111111", "expMonth": "12", "expYear": "2030", "code": "123"}})
    if s != 202:
        return {"status": f"{s} {r}"}
    return wait(lambda: (o := json.loads(local(BROWSER, f"/v1/checkouts/{ref}")[1])).get("status") != "running" and o, 100) or {"status": "running"}


def checkouts(doc):
    """The agent's browser (ADR-042, decision 16) at each kind of checkout."""
    recipes = {s["id"]: s["cardForm"] for s in doc["stores"]}

    def buy(store, product, total, coupon=None):
        return browse(recipes[store], total, {"product": product, "coupon": coupon, "bin": "437551"})

    for store, product, coupon, how in (("maple", "maple-kettle", "MAPLE100", "guest"), ("harbour", "harbour-watch", "DOCK10", "discount code")):
        r = buy(store, product, 1, coupon)
        shown = field(r.get("reason", ""), r"^total (\d+),")
        check(f"sim: {how} checkout: another total than the approved one is not paid", r["status"] == "refused" and shown, r)
        r = buy(store, product, int(shown or 1), coupon)
        check(f"sim: {how} checkout: bought at exactly the approved total", r["status"] == "placed" and bool(r.get("storeOrderId")), r)
    r = buy("cedar", "cedar-headset", 100)
    check("sim: a sign-in wall is left to the person", (r["status"], r.get("needs")) == ("refused", "sign-in"), r)
    shown = field(buy("quartz", "quartz-kurta", 1).get("reason", ""), r"^total (\d+),")
    r = buy("quartz", "quartz-kurta", int(shown or 1))
    check("sim: a one-time code is left to the person, and nothing is bought", (r["status"], r.get("needs")) == ("challenge", "one-time-code"), r)


def bills(b, A, B, ops):
    """One household bill, from the account to the receipt; the customer of the bank is ci/openfinance-check.py's."""
    spec = importlib.util.spec_from_file_location("openfinance_check", os.path.join(os.path.dirname(os.path.abspath(__file__)), "openfinance-check.py"))
    of = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(of)

    def call(method, path, body=None, who=A):
        s, _, r = b.send(method, url(API, "/v1/offermate/bills" + path), body, {**who, **({} if method == "GET" else {"Idempotency-Key": str(uuid.uuid4())})})
        return s, json.loads(r) if r.strip() else {}

    procs = [forward("rails", "svc/fineract", of.bank.FINERACT, 8080), forward("security", "svc/keycloak", of.bank.KEYCLOAK, 8080),
             forward("open-finance", "deploy/open-finance-gw", of.GATEWAY, 8096), forward("vc", "svc/vc-mandate-svc", of.SURFACE, 8095)]
    device = of.vc.Device()
    try:
        s, _, r = b.send("GET", url("ops.difme.local", "/v1/operator/offermate/bank-client"), headers=ops)
        client = json.loads(r) if s == 200 else {}
        cid = client.pop("client_id", "")
        s, r = of.bank.call("PUT", f"http://127.0.0.1:{of.GATEWAY}/internal/clients/{cid}", client)
        if not check("bills: the gateway's operator registers OfferMate, public key only", s == 200 and "d" not in client.get("jwk", {"d": 1}), f"{s} {r}"):
            return
        got = wait(lambda: (r := call("GET", ""))[1].get("available") and r[1]) or {}
        if not check("bills: the billers are shown, as simulated", got.get("simulated") is True and any(x["id"] == "sim-water" for x in got.get("billers", [])), got):
            return
        s, _ = call("POST", "", {"billerId": "sim-water", "account": "1234-5678-9012"})
        check("bills: a number that could be an identity number is refused", s == 422, s)
        number = f"W{secrets.randbelow(90000) + 10000}11"
        s, bill = call("POST", "", {"billerId": "sim-water", "account": number})
        if not check("bills: this month's bill is read, the number masked", s == 201 and (bill.get("due") or {}).get("state") == "DUE" and number not in json.dumps(bill), f"{s} {bill}"):
            return
        s, asked = call("POST", f"/{bill['id']}/limit", {"monthlyMaxMinor": 60000})
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(asked.get("approvalUrl", "")).query))
        if not check("bills: the limit is asked of the bank", s == 201 and "request_uri" in q, f"{s} {asked}"):
            return
        account = f"cust-omcheck-{int(time.time())}"
        made, why = of.fineract_account(account)
        token, no = of.bank_sign_in(b.ca, account)
        if not check("bills: a customer of the bank", made and token and not no, f"{why} {no}") or not of.vc.register_device(device):
            return
        customer = of.Customer(of.Http(b), token, device, f"http://127.0.0.1:{of.SURFACE}")
        s, shown = customer.post("/of/v1/customer/approvals", {"client_id": cid, "request_uri": q["request_uri"]})
        st = shown.get("statement") or {}
        s, r = customer.confirm(f"/of/v1/customer/approvals/{st.get('approval_id')}/decision", "grant", st.get("approval_id"), shown.get("digest"))
        back = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(r.get("redirect", "")).query))
        if not check("bills: the customer agrees once, on their device", s == 200 and r.get("redirect", "").startswith(url(WEB, "/bills?")), f"{s} {r}"):
            return
        answer = {k: back.get(k) for k in ("state", "code", "iss")}
        s, r = call("POST", "/return", answer, B)
        check("bills: another shopper cannot bring the bank's answer (404)", s == 404, f"{s} {r}")
        s, r = call("POST", "/return", answer)
        check("bills: the limit stands and the bill is paid inside it", s == 200 and r.get("permission") == "ACTIVE" and (r.get("due") or {}).get("state") == "PAID" and r["due"].get("receipt"), f"{s} {r}")
        s, r = call("POST", "/return", answer)
        check("bills: the bank's answer counts once", s == 404, f"{s} {r}")
        s, r = call("GET", "", who=B)
        check("bills: another shopper sees nothing of it", s == 200 and r.get("bills") == [], r)
        s, _ = call("DELETE", f"/{bill['id']}", who=B)
        check("bills: nor can they remove it (404)", s == 404, s)
        s, _ = call("DELETE", f"/{bill['id']}")
        _, held = customer.get("/of/v1/customer/permissions")
        check("bills: removing the account ends the permission at the bank", s == 204 and not any(p.get("status", p.get("state")) == "ACTIVE" for p in held.get("permissions", [])), f"{s} {held}")
        log = kubectl("-n", "core-platform", "logs", "deploy/offermate-svc", "--tail=5000")
        check("bills: the account number is not in offermate-svc's log", bool(log) and number not in log, "no log" if not log else "found")
    finally:
        of.vc.unregister_device()
        for p in procs:
            p.terminate()


def main():
    procs = [forward("security", "svc/keycloak", KEYCLOAK, 8080)]
    esvc = kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if not esvc:
        print("  offermate: FAILED: no edge proxy service for difme-edge")
        return 1
    procs.append(forward("ingress-system", esvc, EDGE, 443))
    try:
        ca = secret("ingress-system", "difme-ca", "ca.crt")   # the CA's public certificate only
        form = urllib.parse.urlencode({"grant_type": "password", "client_id": "admin-cli", "username": "admin",
                                       "password": secret("security", "keycloak", "admin-password")}).encode()
        with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{KEYCLOAK}/realms/master/protocol/openid-connect/token", data=form), timeout=20) as resp:
            adm = json.loads(resp.read())["access_token"]
        (ua, pa), (ub, pb) = shopper(adm, "alpha"), shopper(adm, "bravo")

        # native app: code flow + PKCE, bearer tokens at offermate-api.difme.local
        ta, tb = native_sign_in(ca, ua, pa), native_sign_in(ca, ub, pb)
        check("native sign-in: code flow with PKCE (S256) for two shoppers", bool(ta and tb))
        if not (ta and tb):
            return 1
        ca_, cb_ = claims(ta), claims(tb)
        check("token: issuer and audience", ca_.get("iss") == "https://id.difme.local/realms/offermate"
              and "offermate" in (ca_.get("aud") if isinstance(ca_.get("aud"), list) else [ca_.get("aud")]), {k: ca_.get(k) for k in ("iss", "aud", "azp")})
        b = Browser(ca)
        A, B = {"Authorization": "Bearer " + ta}, {"Authorization": "Bearer " + tb}
        me = url(API, "/v1/offermate/me")
        s, _, _ = b.send("GET", me)
        check("no token is 401", s == 401, s)
        s, _, _ = b.send("GET", me, headers={"X-Difme-Customer": cb_["sub"]})
        check("a bare X-Difme-Customer without a token is 401", s == 401, s)
        s, _, _ = b.send("GET", me, headers={"Authorization": "Bearer " + adm})
        check("a token of another realm is 401", s == 401, s)
        s1, _, r1 = b.send("PUT", me, {"name": "Check Alpha"}, {**A, "Idempotency-Key": str(uuid.uuid4())})
        s2, _, r2 = b.send("PUT", me, {"name": "Check Bravo"}, {**B, "Idempotency-Key": str(uuid.uuid4())})
        check("each shopper names their profile", s1 == 200 and s2 == 200, f"{s1} {r1[:100]} / {s2} {r2[:100]}")
        s, _, r = b.send("GET", me, headers={**A, "X-Difme-Customer": cb_["sub"], "X-Difme-Customer-Phone": "+919999999999"})
        check("A with B's subject in X-Difme-Customer is still A", s == 200 and json.loads(r).get("name") == "Check Alpha"
              and json.loads(r).get("phoneMasked") in (None, ""), f"{s} {r[:160]}")

        line = f"Flat {secrets.randbelow(900) + 100}, Check Residency {uuid.uuid4().hex[:8]}"
        s, _, r = b.send("POST", url(API, "/v1/offermate/addresses"), {"label": "Home", "name": "Check Alpha", "line": line, "city": "Bengaluru",
                                                                       "pincode": "560001", "phone": "9876543210"}, {**A, "Idempotency-Key": str(uuid.uuid4())})
        aid = json.loads(r).get("id") if s == 201 else None
        check("A adds an address", bool(aid), f"{s} {r[:160]}")
        s, _, r = b.send("GET", url(API, "/v1/offermate/addresses"), headers=B)
        check("B's address book does not hold A's address", s == 200 and aid not in r and line not in r, f"{s} {r[:160]}")
        s, _, _ = b.send("POST", url(API, f"/v1/offermate/addresses/{aid}/default"), headers={**B, "Idempotency-Key": str(uuid.uuid4())})
        check("B cannot make A's address default (404)", s == 404, s)
        s, _, _ = b.send("DELETE", url(API, f"/v1/offermate/addresses/{aid}"), headers={**B, "Idempotency-Key": str(uuid.uuid4())})
        check("B cannot delete A's address (404)", s == 404, s)
        s, _, r = b.send("GET", url(API, "/v1/offermate/addresses"), headers=A)
        check("A still has the address, unsealed for A only", s == 200 and line in r, f"{s} {r[:160]}")

        s, _, r = b.send("GET", url(API, "/v1/offermate/catalog"), headers=A)
        products = json.loads(r).get("products", []) if s == 200 else []
        check("the catalogue lists products", s == 200 and bool(products), f"{s} {r[:160]}")
        if products:
            s, _, r = b.send("POST", url(API, "/v1/offermate/runs"), {"productId": products[0]["id"]}, {**A, "Idempotency-Key": str(uuid.uuid4())})
            run = json.loads(r) if s == 201 else {}
            fd = [st for st in run.get("steps", []) if st.get("service") == "front door"]
            check("the agent asks the front door and is routed to Buy It For Me", s == 201 and any(st.get("ok") for st in fd),
                  f"{s} {[(st.get('service'), st.get('ok'), st.get('detail', '')[:60]) for st in run.get('steps', [])]} {r[:120] if s != 201 else ''}")
            print(f"    run {run.get('id')}: {run.get('state')} ({len(run.get('routes', []))} routes)")
            if run.get("id"):
                s, _, _ = b.send("GET", url(API, f"/v1/offermate/runs/{run['id']}"), headers=B)
                check("B cannot read A's run (404)", s == 404, s)

        # web build: the edge's OIDC session
        w = Browser(ca)
        s, h, _ = w.send("GET", url(WEB, "/"), headers={"Accept": "text/html"})
        loc = h.get("Location", "") if h else ""
        lq = urllib.parse.parse_qs(urllib.parse.urlsplit(loc).query)
        check("web: without a session the edge starts the code flow at the realm", s == 302 and loc.startswith("https://id.difme.local/realms/offermate/")
              and lq.get("client_id") == ["offermate-web"], f"{s} {loc[:160]}")
        back = login(w, follow(w, loc), ua, pa, lambda l: urllib.parse.urlsplit(l).path == "/oauth2/callback") if s == 302 else None
        if back:
            w.set_cookies = []   # only the edge's own cookies count (the realm's are on id.difme.local)
            s, h, _ = w.send("GET", follow(w, back), headers={"Accept": "text/html"})   # the edge exchanges the code and sets its cookies
            ok_cookies = bool(w.set_cookies) and all("httponly" in c.lower() and "secure" in c.lower() for c in w.set_cookies)
            check("web: the session is in HttpOnly, Secure cookies only", s in (302, 303) and ok_cookies, f"{s} {[c.split('=')[0] + ' ' + c.split(';', 1)[-1][:80] for c in w.set_cookies]}")
            s, h, body = w.send("GET", url(WEB, "/"), headers={"Accept": "text/html"})
            csp = h.get("Content-Security-Policy", "") if h else ""
            check("web: the page is served with the strict CSP and Trusted Types", s == 200 and "require-trusted-types-for 'script'" in csp
                  and "default-src 'none'" in csp and "frame-ancestors 'none'" in csp and "offermate" in body.lower(), f"{s} {csp[:160]}")
            s, _, r = w.send("GET", url(WEB, "/v1/offermate/me"), headers={"X-Difme-Customer": cb_["sub"]})
            check("web: the API on the same origin answers as the same shopper", s == 200 and json.loads(r).get("name") == "Check Alpha", f"{s} {r[:160]}")
        else:
            check("web: sign-in through the edge's OIDC session", False, "no callback")

        logs = kubectl("-n", "core-platform", "logs", "deploy/offermate-svc", "--tail=5000")
        check("the address line is not in offermate-svc's log", bool(logs) and line not in logs, "no log" if not logs else "found")
        if kubectl("-n", "core-platform", "get", "configmap", "offermate-sim", "--ignore-not-found", "-o", "name"):
            procs += [forward("sample-market", "deploy/sample-market", CONTROL, 8081), forward("core-platform", "deploy/checkout-browser", BROWSER, 8098)]
            market(b, A, B)
        else:
            print("  offermate: simulated market: skipped (profile offermate-sim is not deployed)")
        return 1 if fails else 0
    finally:
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    rc = main()
    print(f"  offermate: {'all checks passed' if rc == 0 else 'FAILED: ' + ', '.join(fails)}")
    sys.exit(rc)
