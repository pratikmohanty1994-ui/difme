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
Web build (host offermate.difme.local, the edge's OIDC session):
  - without a session the edge starts the code flow at the realm (client offermate-web);
  - after sign-in the session is in HttpOnly, Secure cookies only (no token a script could read), the page carries the
    strict CSP with Trusted Types, and the API on the same origin answers as the same shopper.
Exit 1 on a failed check."""
import base64
import hashlib
import html.parser
import http.cookiejar
import json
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

KEYCLOAK, EDGE = 18591, 18592
API, WEB, ID = "offermate-api.difme.local", "offermate.difme.local", "id.difme.local"
NATIVE_REDIRECT = "http://127.0.0.1/offermate-check"

fails = []


def check(name, ok, detail=""):
    print(f"  offermate: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:240] + ')') if detail and not ok else ''}")
    if not ok:
        fails.append(name)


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
    password = "Ck-" + secrets.token_urlsafe(18)
    s, r = admin("POST", "/admin/realms/offermate/users", {"username": email, "email": email, "firstName": "Check", "lastName": tag.title(),
                                                           "enabled": True, "emailVerified": True,
                                                           "credentials": [{"type": "password", "value": password, "temporary": False}]}, token)
    if s != 201:
        print(f"    user {tag}: {s} {r}")
    return email, password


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
        return 1 if fails else 0
    finally:
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    rc = main()
    print(f"  offermate: {'all checks passed' if rc == 0 else 'FAILED: ' + ', '.join(fails)}")
    sys.exit(rc)
