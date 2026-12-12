#!/usr/bin/env python3
"""ADR-025 lending on the cluster: what the Fineract setup job made and what saga-orchestrator serves.

Fineract (admin token, Keycloak client credentials from Secret rails/fineract-admin-oauth):
  - the GLs the portfolio run posts to, incl. written-off loans, recoveries and the escrow bank;
  - the penal charge (penalty, overdue instalment) attached to the DIFME term loan, and a 3-day penalty-wait-period;
  - the charge-off reason LOSS_ASSET and the reschedule reason FINANCIAL_DIFFICULTY;
  - the loan events the collections queue follows enabled for Kafka, and the Strimzi topic.
saga-orchestrator (port-forward): the collections queue and Fineract's portfolio reports answer; an unknown report is 404.
Exit 1 on a failed check."""
import base64
import json
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

FINERACT, KEYCLOAK, SAGA = 18391, 18392, 18393
EVENTS = ["LoanTransactionMakeRepaymentPostBusinessEvent", "LoanDelinquencyRangeChangeBusinessEvent", "LoanChargeOffPostBusinessEvent",
          "LoanUndoChargeOffBusinessEvent", "LoanRescheduledDueAdjustScheduleBusinessEvent", "LoanAdjustTransactionBusinessEvent",
          "LoanApplyOverdueChargeBusinessEvent"]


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
        return e.code, e.read().decode()[:300]
    except OSError as e:
        return 0, str(e)


def secret(ns, name, key):
    v = kubectl("-n", ns, "get", "secret", name, "-o", "jsonpath={.data." + key + "}")
    return base64.b64decode(v).decode() if v else ""


def token():
    form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": secret("rails", "fineract-admin-oauth", "client-id"),
                                   "client_secret": secret("rails", "fineract-admin-oauth", "client-secret")}).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{KEYCLOAK}/realms/difme/protocol/openid-connect/token", data=form,
                                 headers={"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return "Bearer " + json.loads(r.read())["access_token"]


def diagnose_reports(admin):
    """A report failed through saga-orchestrator: the same report straight from Fineract as loan-origination (its own
    client and token) and as the admin, and the loan-origination user's roles, so the log says which side refused."""
    path = "runreports/Aging%20Detail?genericResultSet=false&R_officeId=1"
    cid, cs = secret("core-platform", "loan-origination-oauth", "FINERACT_CLIENT_ID"), secret("core-platform", "loan-origination-oauth", "FINERACT_CLIENT_SECRET")
    try:
        form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": cid, "client_secret": cs}).encode()
        req = urllib.request.Request(f"http://127.0.0.1:{KEYCLOAK}/realms/difme/protocol/openid-connect/token", data=form,
                                     headers={"Content-Type": "application/x-www-form-urlencoded"})
        with urllib.request.urlopen(req, timeout=20) as r:
            tok = json.loads(r.read())["access_token"]
        claims = json.loads(base64.urlsafe_b64decode(tok.split(".")[1] + "==="))
        print(f"    loan-origination token: fineract_user={claims.get('fineract_user')} iss={claims.get('iss')} azp={claims.get('azp')}")
        code, body = call("GET", f"http://127.0.0.1:{FINERACT}/fineract-provider/api/v1/{path}",
                          headers={"Authorization": "Bearer " + tok, "Fineract-Platform-TenantId": "default"})
        print(f"    Aging Detail as loan-origination -> {code} {str(body)[:200] if code != 200 else 'ok'}")
    except Exception as e:  # noqa: BLE001 - diagnostics only
        print(f"    loan-origination token: {e}")
    code, body = admin(path)
    print(f"    Aging Detail as admin -> {code} {str(body)[:200] if code != 200 else 'ok'}")
    code, users = admin("users")
    lo = next((u for u in users if u.get("username") == "loan-origination"), None) if code == 200 and isinstance(users, list) else None
    print(f"    Fineract user loan-origination: {'missing' if not lo else [r.get('name') for r in lo.get('selectedRoles', [])]}")
    log = kubectl("-n", "rails", "logs", "job/fineract-service-users", "--tail=200")
    for line in log.splitlines():
        if "loan-origination" in line or "refused" in line:
            print(f"    setup job: {line[:300]}")


def main():
    errors = []
    pfs = [forward("rails", "svc/fineract", FINERACT, 8080), forward("security", "svc/keycloak", KEYCLOAK, 8080),
           forward("core-platform", "svc/saga-orchestrator", SAGA, 8082)]
    try:
        try:
            h = {"Authorization": token(), "Fineract-Platform-TenantId": "default"}
        except OSError as e:
            print(f"  lending: no Fineract token: {e}")
            return 1
        f = lambda path: call("GET", f"http://127.0.0.1:{FINERACT}/fineract-provider/api/v1/{path}", headers=h)

        code, gls = f("glaccounts")
        have = {g.get("glCode") for g in gls} if code == 200 and isinstance(gls, list) else set()
        for c in ["DIFME-PROV-EXP", "DIFME-PROV-RES", "DIFME-CLM-ESCROW", "DIFME-LOAN-WO", "DIFME-WO-RECOV"]:
            if c not in have:
                errors.append(f"GL {c} missing")
        print(f"  lending: GLs {sorted(c for c in have if c.startswith('DIFME-'))}")

        code, products = f("loanproducts")
        dtl = next((p for p in products if p.get("name") == "DIFME term loan"), None) if code == 200 and isinstance(products, list) else None
        if not dtl:
            errors.append("loan product DIFME term loan missing")
        else:
            code, p = f(f"loanproducts/{dtl['id']}")
            pen = [c for c in (p.get("charges") or [])] if code == 200 and isinstance(p, dict) else []
            pen = [c for c in pen if c.get("name") == "DIFME penal charge" and c.get("penalty")]
            print(f"  lending: penal charge on the product: {[(c.get('name'), c.get('amount'), (c.get('chargeTimeType') or {}).get('code')) for c in pen]}")
            if not pen:   # say which currencies Fineract compared (it refused the charge for a currency mismatch once)
                cc, charges = f("charges")
                ours = [(c.get("id"), (c.get("currency") or {}).get("code")) for c in charges if c.get("name") == "DIFME penal charge"] \
                    if cc == 200 and isinstance(charges, list) else charges
                print(f"    product currency {(p.get('currency') or {}).get('code') if isinstance(p, dict) else p}, penal charge(s) {ours}")
            if not pen or (pen[0].get("chargeTimeType") or {}).get("id") != 9:
                errors.append("penal charge (overdue instalment) not on DIFME term loan")

        code, cfg = f("configurations")
        wait = next((c for c in (cfg or {}).get("globalConfiguration", []) if c.get("name") == "penalty-wait-period"), None) if isinstance(cfg, dict) else None
        print(f"  lending: penalty-wait-period {wait and wait.get('value')}")
        if not wait or wait.get("value") != 3:
            errors.append("penalty-wait-period is not 3")

        code, codes = f("codes")
        for name, value in [("ChargeOffReasons", "LOSS_ASSET"), ("LoanRescheduleReason", "FINANCIAL_DIFFICULTY")]:
            cid = next((c["id"] for c in codes if c.get("name") == name), None) if code == 200 and isinstance(codes, list) else None
            vc, vals = f(f"codes/{cid}/codevalues") if cid else (0, [])
            if not (vc == 200 and any(v.get("name") == value for v in vals)):
                errors.append(f"{name} {value} missing")
        print("  lending: charge-off and reschedule reasons checked")

        code, ev = f("externalevents/configuration")
        on = {e.get("type") for e in (ev or {}).get("externalEventConfiguration", []) if e.get("enabled")} if isinstance(ev, dict) else set()
        missing = [e for e in EVENTS if e not in on]
        print(f"  lending: loan events enabled {len(EVENTS) - len(missing)}/{len(EVENTS)}")
        if missing:
            errors.append(f"loan events not enabled: {missing}")
        # the topic belongs to the streaming profile (Strimzi): checked only where Kafka is deployed
        if not kubectl("-n", "streaming", "get", "kafka", "difme", "-o", "name"):
            print("  lending: loan events topic not checked (streaming profile not deployed)")
        elif not kubectl("-n", "streaming", "get", "kafkatopic", "fineract.loan-events.v1", "-o", "name"):
            errors.append("KafkaTopic fineract.loan-events.v1 missing")

        s = lambda path: call("GET", f"http://127.0.0.1:{SAGA}{path}")
        code, q = s("/v1/lending/collections")
        print(f"  lending: collections queue -> {code} {json.dumps(q)[:160] if code == 200 else q}")
        if code != 200:
            errors.append(f"collections queue: HTTP {code}")
        for r in ["portfolio-at-risk", "aging-summary", "aging-detail", "expected-payments"]:
            code, t = s(f"/v1/lending/reports/{r}")
            print(f"  lending: report {r} -> {code} {len(t.get('columns', [])) if isinstance(t, dict) else t} columns, "
                  f"{len(t.get('rows', [])) if isinstance(t, dict) else 0} rows")
            if code != 200 or not isinstance(t, dict) or not t.get("columns"):
                errors.append(f"report {r}: HTTP {code} {str(t)[:160]}")
        if any(e.startswith("report ") for e in errors):
            diagnose_reports(f)
        code, _ = s("/v1/lending/reports/nope")
        if code != 404:
            errors.append(f"unknown report: HTTP {code}, expected 404")
    finally:
        for p in pfs:
            p.terminate()
    if any("penal charge" in e for e in errors):
        # the setup job says why Fineract refused the charge or the product update
        log = kubectl("-n", "rails", "logs", "job/fineract-service-users", "--tail=200")
        for line in log.splitlines():
            if "penal" in line:
                print(f"    setup job: {line[:400]}")
    for e in errors:
        print(f"  lending: FAILED {e}")
    print("  lending: " + ("PASSED" if not errors else f"{len(errors)} failed"))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
