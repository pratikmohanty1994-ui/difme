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
  - B sees the credit;
  - A registers a phone (ADR-016), sees it, removes it; a key that is no P-256 point is 400, B can't remove A's phone.
And through the edge gateway: /bank/v1/me with a forged X-Difme-Account and no token is refused (401).
The customer's own application (saga-orchestrator /v1/kyc/customer, route bank-app-apply), when saga-orchestrator is
up: a presentation request is an openid4vp:// link for the verifier's Response URI (redirect_uri client prefix), the
same Idempotency-Key gives the same request, a wrong response code starts nothing, an unknown application is 404, and
through the edge the route without a token is 401.
The officer's side and the limits (/v1/kyc/applications): only an officer sees the list or decides; an application by
video is in the list until the officer refuses it; an OTP e-KYC account is frozen by a deposit above its limit, which
Fineract reports on Kafka. No signature can be recorded there.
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
import uuid

FINERACT, KEYCLOAK, BANK, EDGE, SAGA, KYC = 18491, 18492, 18493, 18494, 18495, 18496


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


def apply_checks(esvc):
    """The customer's account application (ADR-035 §1 / ADR-039): saga-orchestrator straight, then the edge."""
    k = f"http://127.0.0.1:{SAGA}/v1/kyc/customer"
    me = {"X-Difme-Investor": str(uuid.uuid4())}   # a Keycloak subject, as the edge sets it from the token's sub
    key = {"Idempotency-Key": f"bank-check-apply-{int(time.time())}"}
    s, r = call("POST", f"{k}/presentations", None, {**me, **key})
    link = r.get("authorizationRequest", "") if isinstance(r, dict) else ""
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(link).query)
    rid = r.get("requestId") if isinstance(r, dict) else None
    check("apply: presentation request is an openid4vp:// link to a request the verifier signed",
          s == 201 and link.startswith("openid4vp://") and q.get("client_id", [""])[0] == "decentralized_identifier:did:web:vc.difme.local"
          and q.get("request_uri", [""])[0].startswith("https://vc.difme.local/oid4vp/request/"), f"{s} {str(r)[:200]}")
    s2, r2 = call("POST", f"{k}/presentations", None, {**me, **key})
    check("apply: the same Idempotency-Key gives the same request", s2 == 201 and isinstance(r2, dict) and r2.get("requestId") == rid, f"{s2} {str(r2)[:120]}")
    form = {"holderName": "Check Applicant", "productCode": "difme-sb-basic", "path": "CAPPED_OTP_EKYC", "taxResidentIndiaOnly": True,
            "acceptCharges": True, "acceptTerms": True, "consentKyc": True, "otpDeclaration": True, "pan": "ABCPS1201K", "dateOfBirth": "1990-01-31", "mobile": "9876543210"}
    s, r = call("POST", f"{k}/applications", {"requestId": rid, "responseCode": "not-the-right-code-0000", "form": form}, me)
    check("apply: an unanswered request or a wrong response code starts nothing", s in (403, 409, 422), f"{s} {r}")
    s, r = call("POST", f"{k}/applications", {"requestId": rid, "responseCode": "not-the-right-code-0000", "form": {**form, "holderName": "x 2345 6789 0123"}}, me)
    check("apply: an Aadhaar-shaped form value is refused", s == 400, f"{s} {r}")
    s, r = call("GET", f"{k}/applications/c-{rid}", headers=me)
    check("apply: no application was started", s == 404, f"{s} {r}")
    if esvc:
        out = subprocess.run(["curl", "-sk", "-o", "/dev/null", "-w", "%{http_code}", "--max-time", "10", "-X", "POST", "--resolve", f"bank.difme.local:{EDGE}:127.0.0.1",
                              "-H", f"X-Difme-Investor: {me['X-Difme-Investor']}", f"https://bank.difme.local:{EDGE}/bank/v1/kyc/presentations"], capture_output=True, text=True).stdout
        check("apply: edge without a token is 401", out == "401", out)


def staff(name, *groups):
    """A token as the edge has verified it; straight at the service, which reads the officer from it."""
    enc = lambda o: base64.urlsafe_b64encode(json.dumps(o).encode()).decode().rstrip("=")
    return {"Authorization": f"Bearer {enc({'alg': 'none'})}.{enc({'preferred_username': name, 'groups': list(groups)})}.x"}


def uuid7():
    v = uuid.uuid4().int & ~(0xffffffffffff << 80) & ~(0xf << 76)
    return str(uuid.UUID(int=v | int(time.time() * 1000) << 80 | 7 << 76))


def until(what, seconds):
    end = time.time() + seconds
    while True:
        v = what()
        if v or time.time() > end:
            return v
        time.sleep(3)


def person(last, mobile):
    """A made-up person; the PAN's last two digits choose what the simulated authorities say (services/scheme-sim internal/kycsim)."""
    a = lambda: chr(65 + uuid.uuid4().int % 26)
    return {"pan": f"{a()}{a()}{a()}P{a()}{uuid.uuid4().int % 90 + 10}{last}{a()}", "dateOfBirth": "1990-01-31", "mobile": mobile}


def sms(number, text):
    return call("POST", f"http://127.0.0.1:{KYC}/numbers/v1/messages", {"number": number, "text": text})


def officer_checks(f, auth, dated, today, payment_type):
    k = f"http://127.0.0.1:{SAGA}/v1/kyc/applications"
    asha = staff("asha", "kyc-officers")
    post = lambda path, body, who=asha: call("POST", k + path, body, {**who, "Idempotency-Key": uuid7()})
    s, _ = call("GET", k, headers=staff("mallory", "customers"))
    check("officer: the list is closed to others", s == 403, s)
    run, common = str(int(time.time())), {"holderName": "Check Applicant", "verifiedName": "Check Applicant"}
    video, capped = f"chk-v-{run}", f"chk-c-{run}"
    s, r = post("", {"applicationId": video, "customerRef": f"sd_check_video_{run}", "path": "FULL_KYC_VCIP", **common})
    check("checks: an application without PAN, date of birth and number is refused", s == 400, f"{s} {r}")
    s, r = post("", {"applicationId": video, "customerRef": f"sd_check_video_{run}", "path": "FULL_KYC_VCIP", **common, **person("97", "9876500001")})
    check("officer: a video application starts", s in (200, 202), f"{s} {r}")
    state = lambda i: (call("GET", f"{k}/{i}", headers=asha)[1] or {})
    status = lambda i: state(i).get("status") if isinstance(state(i), dict) else None
    listed = lambda: [x for x in (call("GET", k, headers=asha)[1] or {}).get("items", []) if x["applicationId"] == video]

    def prove(i, number):
        m = until(lambda: state(i).get("message"), 60) or {}
        return m and sms(number, m["text"])[0] == 202

    other = until(lambda: state(video).get("message"), 60) or {"text": "DIFME KYC NONE"}
    sms("9876500009", other["text"])
    check("checks: a message from another number proves nothing", status(video) == "AWAITING_NUMBER", state(video))
    check("checks: the number's own SIM proves it", prove(video, "9876500001") and until(lambda: status(video) != "AWAITING_NUMBER", 90), state(video))
    row = until(listed, 60)
    check("checks: another name at the PAN authority waits for an officer", row and row[0]["waitingFor"] == "review" and "another name" in row[0]["reason"], row or state(video))
    for last, number, why, word in (("98", "9876500002", "an inactive PAN", "not active"), ("01", "9876500099", "a SIM changed an hour ago", "SIM")):
        i = f"chk-{last}-{run}"
        post("", {"applicationId": i, "customerRef": f"sd_check_refuse_{run}", "path": "FULL_KYC_VCIP", **common, **person(last, number)})
        prove(i, number)
        refused = until(lambda: status(i) == "REJECTED", 90)
        check(f"checks: {why} is refused", refused and word in state(i).get("reason", ""), state(i))
        gone = until(lambda: call("GET", f"{f}/clients/external-id/kyc-{i}", headers=auth)[0] == 404, 60)
        check(f"checks: {why}: the applicant's file is erased", gone)
    check("officer: it waits in the list", row and row[0]["waitingFor"] in ("vcip", "review"), row or state(video))
    s, r = post(f"/{video}/esign", {"documentDigest": "A" * 43})
    check("officer: staff cannot record a signature", s in (404, 405), f"{s} {r}")
    if row:
        s, r = post(f"/{video}/{row[0]['waitingFor']}", {"approved" if row[0]["waitingFor"] == "vcip" else "cleared": False, "note": "bank-check"})
        check("officer: refused under their own name", s == 202 and until(lambda: not listed(), 30), f"{s} {r}")
    who = person("03", "9876500003")
    s, r = post("", {"applicationId": capped, "customerRef": f"sd_check_capped_{run}", "path": "CAPPED_OTP_EKYC", "otpDeclaration": True, **common, **who})
    ok = s in (200, 202) and prove(capped, "9876500003") and until(lambda: status(capped) not in ("STARTED", "AWAITING_NUMBER"), 90) and until(lambda: status(capped) in ("CAPPED", "AWAITING_REVIEW"), 90)
    if ok and status(capped) == "AWAITING_REVIEW":
        post(f"/{capped}/review", {"cleared": True, "note": "bank-check"})
        ok = until(lambda: status(capped) == "CAPPED", 90)
    check("limits: an OTP e-KYC account opens", ok, f"{s} {r} {state(capped)}")
    if not ok:
        return
    k2 = f"http://127.0.0.1:{KYC}/registry/v1"

    def filed():
        _, e = call("POST", f"{k2}/searches", {"pan": who["pan"], "name": common["holderName"], "dateOfBirth": who["dateOfBirth"]})
        return e.get("found") and call("POST", f"{k2}/downloads", {"reference": e["reference"], "consent": "bank-check"})[1].get("basis") == "OTP"
    check("checks: the customer is filed in the registry with the OTP e-KYC flag", until(filed, 60))
    again = f"chk-2-{run}"
    post("", {"applicationId": again, "customerRef": f"sd_check_again_{run}", "path": "CAPPED_OTP_EKYC", "otpDeclaration": True, **common, **who})
    prove(again, "9876500003")
    check("checks: a second OTP e-KYC account is refused", until(lambda: status(again) == "REJECTED", 90), state(again))
    s, d = call("POST", f"{f}/savingsaccounts/{state(capped).get('accountId')}/transactions?command=deposit",
                {**dated, "transactionDate": today, "transactionAmount": "100001", "paymentTypeId": payment_type, "note": "bank-check"}, auth)
    frozen = s == 200 and until(lambda: status(capped) == "FROZEN", 180)   # Fineract sends its events once a minute
    check("limits: a deposit above the limit freezes it", frozen, f"{s} {d} {state(capped)}")


def main():
    procs = [forward("rails", "svc/fineract", FINERACT, 8080), forward("security", "svc/keycloak", KEYCLOAK, 8080),
             forward("rails", "svc/rails-worker", BANK, 8091)]
    esvc = kubectl("-n", "ingress-system", "get", "svc", "-l", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "-o", "name").split("\n")[0]
    if esvc:
        procs.append(forward("ingress-system", esvc, EDGE, 443))
    saga = kubectl("-n", "core-platform", "get", "svc", "saga-orchestrator", "-o", "name")
    if saga:
        procs.append(forward("core-platform", "svc/saga-orchestrator", SAGA, 8082))
        procs.append(forward("rails", "svc/kyc-sim", KYC, 8080))
    try:
        if saga and kubectl("-n", "vc", "get", "deploy", "vc-mandate-svc", "-o", "name"):
            apply_checks(esvc)
        elif saga:
            print("  bank: account application: skipped: needs the vc profile (the verifier)")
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
        if saga:
            officer_checks(f, auth, dated, today, pt)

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

        if kubectl("-n", "core-platform", "get", "svc", "quarkus-cmd-svc", "-o", "name"):
            der = subprocess.run("openssl ecparam -name prime256v1 -genkey -noout | openssl ec -pubout -outform DER 2>/dev/null", shell=True, capture_output=True).stdout
            phone, d = {"device_id": f"phone-check-{run}", "public_key": der[-65:].hex()}, f"{b}/wallet/devices"
            s, r = call("POST", d, phone, A)
            s2, r2 = call("POST", d, phone, A)
            acct = r.get("account_id") if isinstance(r, dict) else None
            check("phone: registered for A's wallet account, again without harm", s == s2 == 201 and acct and r2 == r, f"{s} {r} / {s2} {r2}")
            s, r = call("GET", d, headers=A)
            check("phone: A sees it", s == 200 and [x["device_id"] for x in (r or {}).get("devices", [])] == [phone["device_id"]], f"{s} {r}")
            der = subprocess.run("openssl ecparam -name prime256v1 -genkey -noout | openssl ec -pubout -outform DER 2>/dev/null", shell=True, capture_output=True).stdout
            other = {"device_id": f"phone-other-{run}", "public_key": der[-65:].hex()}
            s, r = call("POST", d, other, A)
            s2, r2 = call("POST", d, other, A)
            req = r.get("request_id") if isinstance(r, dict) else None
            check("phone: a second one waits for the first, asked again without harm", s == s2 == 202 and req and len(r.get("code", "")) == 6 and r2 == r, f"{s} {r} / {s2} {r2}")
            s, r = call("GET", d, headers=A)
            check("phone: the first sees it asking, not linked", s == 200 and [x["request_id"] for x in (r or {}).get("waiting", [])] == [req]
                  and [x["device_id"] for x in r["devices"]] == [phone["device_id"]], f"{s} {r}")
            s, r = call("POST", f"{d}/requests/{req}", {"by": phone["device_id"], "approve": True, "signature": "00" * 64}, A)
            check("phone: a yes without the first phone's signature is refused", s == 403, f"{s} {r}")
            s, r = call("POST", d, {**phone, "public_key": "04" + "11" * 64}, A)
            check("phone: a key that is no key is 400", s == 400, f"{s} {r}")
            s, r = call("POST", f"{d}/{phone['device_id']}/offline", {"amount_minor": 100}, {**A, "Idempotency-Key": "not-a-uuid"})
            check("phone: setting aside needs a UUIDv7 key", s == 400, f"{s} {r}")
            s, r = call("DELETE", f"{d}/{phone['device_id']}", headers=B)
            s2, r2 = call("DELETE", f"{d}/{phone['device_id']}", headers=A)
            check("phone: only A can remove it", s == 404 and s2 == 204, f"{s} {r} / {s2} {r2}")
            s, r = call("GET", d, headers=A)
            check("phone: A still sees that it was linked", s == 200 and (r or {}).get("devices") == []
                  and phone["device_id"] in [x["device_id"] for x in (r or {}).get("removed", [])], f"{s} {r}")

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
    if any(not n.startswith("apply") for n in fails):
        # the Fineract setup job says what it granted the facade's role, or why Fineract refused
        for line in kubectl("-n", "rails", "logs", "job/fineract-service-users", "--tail=300").splitlines():
            if "Customer bank" in line or "customer-bank" in line or "difme_payee" in line or "KYC account" in line or "difme_kyc" in line:
                print(f"    setup job: {line[:400]}")
    if fails:
        print("  bank: FAILED: " + ", ".join(fails))
        sys.exit(1)
    print("  bank: ok")
