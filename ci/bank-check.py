#!/usr/bin/env python3
"""The bank app's accounts facade on the cluster (rails-worker /bank/v1, ADR-035/039).

Setup as Fineract's admin (Keycloak client credentials from Secret rails/fineract-admin-oauth): two fresh customers
(client + DIFME Wallet savings account, external id = the DIFME account name the token's difme_account claim carries),
and a deposit of 1,000.00 INR to the first.

Then, straight to the facade (port-forward; the mesh admits only the edge gateway, which sets X-Difme-Account from the
verified token):
  - me / accounts for customer A, with the canonical balance (difme.balance.v1);
  - B's account id under A's identity is 404 (ids of other customers are not revealed);
  - a payee: registered once (a second registration 422), then a transfer within its limit, the same Idempotency-Key
    answered from the first booking, a transfer above the limit 422, B moving money out of A's account 404;
  - B sees the credit.
And through the edge gateway: /bank/v1/me with a forged X-Difme-Account and no token is refused (401).
Exit 1 on a failed check."""
import base64
import datetime
import json
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

FINERACT, KEYCLOAK, BANK, EDGE = 18491, 18492, 18493, 18494


def kubectl(*args):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True).stdout.strip()


def forward(ns, target, local, remote):
    p = subprocess.Popen(["kubectl", "-n", ns, "port-forward", target, f"{local}:{remote}"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(50):
        try:
            socket.create_connection(("127.0.0.1", local), timeout=1).close()
            return p
        except OSError:
            time.sleep(0.2)
    return p


def call(method, url, body=None, headers=None, timeout=30):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json", "Accept": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, json.loads(txt) if txt.strip() else None
    except urllib.error.HTTPError as e:
        txt = e.read().decode()[:300]
        try:
            return e.code, json.loads(txt)
        except ValueError:
            return e.code, txt
    except OSError as e:
        return 0, str(e)


def secret(ns, name, key):
    v = kubectl("-n", ns, "get", "secret", name, "-o", "jsonpath={.data." + key + "}")
    return base64.b64decode(v).decode() if v else ""


def admin_token():
    form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": secret("rails", "fineract-admin-oauth", "client-id"),
                                   "client_secret": secret("rails", "fineract-admin-oauth", "client-secret")}).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{KEYCLOAK}/realms/difme/protocol/openid-connect/token", data=form,
                                 headers={"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return "Bearer " + json.loads(r.read())["access_token"]


fails = []


def check(name, ok, detail=""):
    print(f"  bank: {name}: {'ok' if ok else 'FAILED'}{(' (' + str(detail)[:240] + ')') if detail and not ok else ''}")
    if not ok:
        fails.append(name)


def main():
    procs = [forward("rails", "svc/fineract", FINERACT, 8080), forward("security", "svc/keycloak", KEYCLOAK, 8080),
             forward("rails", "svc/rails-worker", BANK, 8091)]
    esvc = kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if esvc:
        procs.append(forward("ingress-system", esvc, EDGE, 443))
    try:
        auth = {"Authorization": admin_token(), "Fineract-Platform-TenantId": "default"}
        f = f"http://127.0.0.1:{FINERACT}/fineract-provider/api/v1"
        today = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=5, minutes=30))).strftime("%d %B %Y")
        dated = {"dateFormat": "dd MMMM yyyy", "locale": "en"}
        s, prods = call("GET", f"{f}/savingsproducts", headers=auth)
        product = next((p["id"] for p in (prods if isinstance(prods, list) else []) if p.get("name") == "DIFME Wallet"), None)
        if product is None:
            s, r = call("POST", f"{f}/savingsproducts", {"name": "DIFME Wallet", "shortName": "DWL", "currencyCode": "INR", "digitsAfterDecimal": 2,
                                                         "inMultiplesOf": 0, "nominalAnnualInterestRate": 0, "interestCompoundingPeriodType": 1,
                                                         "interestPostingPeriodType": 4, "interestCalculationType": 1,
                                                         "interestCalculationDaysInYearType": 365, "accountingRule": 1, "locale": "en"}, auth)
            product = (r or {}).get("resourceId") if isinstance(r, dict) else None
        check("setup: savings product", product is not None, s)
        if product is None:
            return
        run = str(int(time.time()))
        names, ids = [f"cust-bankcheck-a-{run}", f"cust-bankcheck-b-{run}"], []
        for n in names:
            s, c = call("POST", f"{f}/clients", {**dated, "officeId": 1, "legalFormId": 1, "firstname": "Check", "lastname": n, "externalId": n,
                                                 "active": True, "activationDate": today, "submittedOnDate": today}, auth)
            s2, a = call("POST", f"{f}/savingsaccounts", {**dated, "clientId": (c or {}).get("clientId") if isinstance(c, dict) else None,
                                                          "productId": product, "externalId": n, "submittedOnDate": today}, auth)
            sid = a.get("savingsId") if isinstance(a, dict) else None
            if sid:
                call("POST", f"{f}/savingsaccounts/{sid}?command=approve", {**dated, "approvedOnDate": today}, auth)
                call("POST", f"{f}/savingsaccounts/{sid}?command=activate", {**dated, "activatedOnDate": today}, auth)
            ids.append(sid)
            check(f"setup: customer {n[-12:]}", sid is not None, f"{s} {c} / {s2} {a}")
        if None in ids:
            return
        s, types = call("GET", f"{f}/paymenttypes", headers=auth)
        pt = types[0]["id"] if isinstance(types, list) and types else 1
        s, d = call("POST", f"{f}/savingsaccounts/{ids[0]}/transactions?command=deposit",
                    {**dated, "transactionDate": today, "transactionAmount": "1000", "paymentTypeId": pt, "note": "bank-check"}, auth)
        check("setup: deposit 1,000.00 to A", s == 200, f"{s} {d}")

        b = f"http://127.0.0.1:{BANK}/bank/v1"
        A, B = {"X-Difme-Account": names[0]}, {"X-Difme-Account": names[1]}
        s, me = call("GET", f"{b}/me", headers=A)
        check("me", s == 200 and isinstance(me, dict) and me.get("account") == names[0], f"{s} {me}")
        s, acc = call("GET", f"{b}/accounts", headers=A)
        sav = (acc or {}).get("savings", []) if isinstance(acc, dict) else []
        bal = sav[0]["balance"] if sav else {}
        check("accounts: canonical balance", s == 200 and len(sav) == 1 and sav[0]["id"] == ids[0] and bal.get("ledger_minor") == 100000
              and bal.get("available_spendable_minor") == 100000 and bal.get("currency") == "INR", f"{s} {acc}")
        s, t = call("GET", f"{b}/accounts/{ids[0]}/transactions", headers=A)
        check("own transactions", s == 200 and isinstance(t, list) and any(x.get("amount_minor") == 100000 for x in t), f"{s} {t}")
        s, t = call("GET", f"{b}/accounts/{ids[1]}/transactions", headers=A)
        check("another customer's account is 404", s == 404, s)
        s, none = call("GET", f"{b}/me")
        check("no identity is 401", s == 401, s)
        s, p = call("POST", f"{b}/payees", {"label": "Check B", "account": names[1], "limit_minor": 50000}, A)
        pid = p.get("id") if isinstance(p, dict) else None
        check("payee registered", s == 201 and pid, f"{s} {p}")
        s, p2 = call("POST", f"{b}/payees", {"label": "Check B again", "account": names[1], "limit_minor": 100}, A)
        check("payee registered once", s == 422, f"{s} {p2}")
        key = {"Idempotency-Key": f"bank-check-{run}"}
        s, tr = call("POST", f"{b}/transfers", {"from_account_id": ids[0], "payee_id": pid, "amount_minor": 25000, "note": "check"}, {**A, **key})
        check("transfer to payee", s == 200 and isinstance(tr, dict) and tr.get("amount_minor") == 25000, f"{s} {tr}")
        s, tr2 = call("POST", f"{b}/transfers", {"from_account_id": ids[0], "payee_id": pid, "amount_minor": 25000, "note": "check"}, {**A, **key})
        check("same key answered from the first booking", s == 200 and isinstance(tr2, dict) and isinstance(tr, dict)
              and tr2.get("transfer_id") == tr.get("transfer_id"), f"{s} {tr2}")
        s, r = call("POST", f"{b}/transfers", {"from_account_id": ids[0], "payee_id": pid, "amount_minor": 50001}, {**A, "Idempotency-Key": f"bank-check-{run}-2"})
        check("above the payee's limit is 422", s == 422, f"{s} {r}")
        s, r = call("POST", f"{b}/transfers", {"from_account_id": ids[0], "payee_id": pid, "amount_minor": 1}, {**B, "Idempotency-Key": f"bank-check-{run}-3"})
        check("B cannot spend from A's account", s == 404, f"{s} {r}")
        s, accb = call("GET", f"{b}/accounts", headers=B)
        lb = ((accb or {}).get("savings") or [{}])[0].get("balance", {}).get("ledger_minor") if isinstance(accb, dict) else None
        check("B sees the credit once", s == 200 and lb == 25000, f"{s} {accb}")

        if esvc:
            out = subprocess.run(["curl", "-sk", "-o", "/dev/null", "-w", "%{http_code}", "--max-time", "10", "--resolve", f"bank.difme.local:{EDGE}:127.0.0.1",
                                  "-H", f"X-Difme-Account: {names[0]}", f"https://bank.difme.local:{EDGE}/bank/v1/me"], capture_output=True, text=True).stdout
            check("edge: forged identity without a token is 401", out == "401", out)
        else:
            check("edge: gateway service found", False, "no edge proxy service for difme-edge in ingress-system")
    finally:
        for p in procs:
            p.terminate()


if __name__ == "__main__":
    main()
    if fails:
        print("  bank: FAILED: " + ", ".join(fails))
        sys.exit(1)
    print("  bank: ok")
