#!/usr/bin/env python3
"""ADR-026 cluster check: card-present authorisations through the acquirer (iso-adapter -> ISO 8583 -> scheme-sim ->
card-issuer -> the card security module).

The cluster's chip keys are generated inside the module and never leave it, so no test here can make a genuine ARQC
(the live tests in .github/workflows/card-present.yml do, with dev keys and pyemv). This check proves the wiring:
fields 22/35/55 reach the issuer and are enforced there.

1. A card-present 0100 with chip data whose ARQC is not this card's: declined 05, no field 55 in the answer, and
   card-issuer logged that the ARQC did not verify (not some other refusal).
2. A magstripe swipe whose track 2 CVV is wrong: declined 05, card-issuer logged the track 2 refusal.
3. An issuer script queued for the card (PIN_UNBLOCK) shows as pending; an unknown script is refused.
4. With --pos-sim: the genuine flow. card-issuer makes the bureau file (issuer key certified by the scheme EMV CA),
   pos-sim loads it into its own security module, then pays at the terminal: CDA, a real ARQC from the card's keys,
   P2PE track 2 under the terminal's DUKPT key -> iso-adapter (acquirer module decrypts) -> scheme-sim -> card-issuer
   (ARQC and iCVV verify) -> approved with an ARPC the card accepts; after a PIN is generated at the issuer, the next
   payment carries the PIN CHANGE script, which the card verifies and applies. (The PIN itself is revealed only to the
   cardholder's app, so the online DUKPT PIN path is proven by pos-sim's and iso-adapter's tests instead.)

usage: card-present-check.py --card-issuer http://127.0.0.1:18320 --acquirer http://127.0.0.1:18284 \
         --issuer-logs "kubectl -n rails logs deploy/card-issuer --since=5m"
"""
import argparse
import base64
import json
import socket
import subprocess
import sys
import time
import urllib.parse
import urllib.error
import urllib.request

# A Visa CVN 18 ARQC for another card and other keys (ci/chip-vectors.py), amount 49.99
FOREIGN_F55 = ("9F2608C2DE48F7C0197F1D9F2701809F100706011203A000009F360200229F37045EED00029F02060000000049999F0306000000000000"
               "9F1A020356950500000080005F2A0203569A032612059C0100820218005F340100")


def call(method, url, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except ValueError:
            return e.code, {"raw": raw.decode(errors="replace")[:200]}


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--card-issuer", required=True)
    a.add_argument("--acquirer", required=True)
    a.add_argument("--issuer-logs", required=True)
    a.add_argument("--pos-sim")
    a.add_argument("--fund-from-cluster", action="store_true",
                   help="deposit into the pos-sim card's Fineract savings account first (kubectl: Fineract and Keycloak)")
    o = a.parse_args()
    ci, acq = o.card_issuer.rstrip("/"), o.acquirer.rstrip("/")
    fails = []
    st, c = call("POST", f"{ci}/v1/cards", {"product": "DEBIT", "account": 1, "holder": "card-present-check"})
    pan, exp, cid = c.get("panFull") or c.get("pan"), c.get("expiry"), c.get("id")
    print(f"  card-present: card issued -> {st} ...{str(pan)[-4:]} ({exp})")
    if st not in (200, 201) or not pan:
        print("  card-present: FAILED: no card")
        return 1

    st, r = call("POST", f"{acq}/v1/authorize", {"pan": pan, "expiry": exp, "amountMinor": 4999, "merchantId": "MERCHANT01",
                                                 "terminalId": "POS00001", "entryMode": "051", "icc": FOREIGN_F55})
    print(f"  card-present: chip 0100 with another card's ARQC -> {st} {r.get('responseCode')} icc={r.get('icc', '')!r}")
    if st != 200 or r.get("responseCode") != "05" or r.get("icc"):
        fails.append("foreign ARQC not declined 05 without field 55")

    track = f"{pan}={exp}201" + "00000" + "000" + "00000"
    st, r = call("POST", f"{acq}/v1/authorize", {"pan": pan, "expiry": exp, "amountMinor": 100, "merchantId": "MERCHANT01",
                                                 "terminalId": "POS00001", "entryMode": "901", "track2": track})
    print(f"  card-present: swipe with a wrong track 2 CVV -> {st} {r.get('responseCode')}")
    if st != 200 or r.get("responseCode") != "05":
        fails.append("wrong track 2 CVV not declined 05")

    logs = subprocess.run(o.issuer_logs, shell=True, capture_output=True, text=True, timeout=60).stdout
    for want, what in (("ARQC missing or does not verify", "ARQC refusal"), ("track 2 code does not verify", "track 2 refusal")):
        seen = want in logs
        print(f"  card-present: card-issuer logged {what}: {seen}")
        if not seen:
            fails.append(f"no {what} in card-issuer's log (declined for another reason?)")

    st, card = call("POST", f"{ci}/v1/cards/{cid}/scripts", {"command": "PIN_UNBLOCK"})
    print(f"  card-present: queue PIN_UNBLOCK -> {st} pending {card.get('pendingScripts')}")
    if st != 200 or card.get("pendingScripts") != ["PIN_UNBLOCK"]:
        fails.append("script not queued")
    st, _ = call("POST", f"{ci}/v1/cards/{cid}/scripts", {"command": "FORMAT_CARD"})
    print(f"  card-present: unknown script -> {st}")
    if st != 400:
        fails.append("unknown script accepted")

    if o.pos_sim:
        if o.fund_from_cluster:
            fund(1, 100000)
        fails += genuine(ci, o.pos_sim.rstrip("/"))

    print("  card-present: " + ("ok" if not fails else "FAILED: " + ", ".join(fails)))
    return 1 if fails else 0


def fund(account, minor):
    """Deposit into a Fineract savings account, so the genuine-card payments are not declined 51 by an empty account
    (account 1 is whichever savings account the platform opened first, often a settlement account at zero)."""
    def kubectl(*args):
        return subprocess.run(["kubectl", *args], capture_output=True, text=True).stdout.strip()

    def forward(ns, target, local):
        p = subprocess.Popen(["kubectl", "-n", ns, "port-forward", target, f"{local}:8080"],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", local), timeout=1).close()
                break
            except OSError:
                time.sleep(0.2)
        return p

    def secret(key):
        v = kubectl("-n", "rails", "get", "secret", "fineract-admin-oauth", "-o", "jsonpath={.data." + key + "}")
        return base64.b64decode(v).decode() if v else ""

    pf = [forward("rails", "svc/fineract", 18295), forward("security", "svc/keycloak", 18296)]
    try:
        form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": secret("client-id"),
                                       "client_secret": secret("client-secret")}).encode()
        req = urllib.request.Request("http://127.0.0.1:18296/realms/difme/protocol/openid-connect/token", data=form,
                                     headers={"Content-Type": "application/x-www-form-urlencoded"})
        with urllib.request.urlopen(req, timeout=20) as r:
            tok = json.loads(r.read())["access_token"]
        h = {"Authorization": "Bearer " + tok, "Fineract-Platform-TenantId": "default", "Content-Type": "application/json"}
        api = "http://127.0.0.1:18295/fineract-provider/api/v1"
        with urllib.request.urlopen(urllib.request.Request(f"{api}/paymenttypes", headers=h), timeout=20) as r:
            pt = json.loads(r.read())[0]["id"]
        # account 1 is shared with every earlier card flow of the run, whose holds (pre-authorisations awaiting
        # presentment) reduce what is available: top it up to `minor` available, not by a fixed amount (cluster-verify
        # 2026-12-06: INR 1000 deposited, still declined 51 after the rails profile's card flows)
        with urllib.request.urlopen(urllib.request.Request(f"{api}/savingsaccounts/{account}", headers=h), timeout=20) as r:
            sa = json.loads(r.read())
        summ = sa.get("summary") or {}
        avail = round(float(summ.get("availableBalance", summ.get("accountBalance", 0)) or 0) * 100)
        if avail >= minor:
            print(f"  card-present: savings account {account} has INR {avail / 100:.2f} available")
            return
        minor -= avail
        day = time.strftime("%d %B %Y", time.gmtime(time.time() + 19800))   # Fineract's business date (Asia/Kolkata)
        body = {"transactionDate": day, "transactionAmount": minor / 100, "paymentTypeId": pt, "locale": "en",
                "dateFormat": "dd MMMM yyyy"}
        req = urllib.request.Request(f"{api}/savingsaccounts/{account}/transactions?command=deposit",
                                     data=json.dumps(body).encode(), method="POST", headers=h)
        with urllib.request.urlopen(req, timeout=20) as r:
            print(f"  card-present: funded savings account {account} with INR {minor / 100:.2f} (had {avail / 100:.2f} available) -> {r.status}")
    except (OSError, KeyError, IndexError, ValueError) as e:
        print(f"  card-present: could not fund savings account {account}: {e}")
    finally:
        for p in pf:
            p.terminate()


def genuine(ci, pos):
    fails = []
    st, c = call("POST", f"{ci}/v1/cards", {"product": "DEBIT", "account": 1, "holder": "pos-sim"})
    pan, cid = c.get("panFull") or c.get("pan"), c.get("id")
    st, r = call("POST", f"{pos}/v1/provision", {})
    print(f"  card-present: pos-sim provisioned (bureau KEK, terminal DUKPT key) -> {st} {r}")
    if st != 200:
        return ["pos-sim not provisioned"]
    req = urllib.request.Request(f"{ci}/v1/perso", data=json.dumps({"cardIds": [cid]}).encode(), method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            perso = resp.read()
    except urllib.error.HTTPError as e:
        print(f"  card-present: bureau file -> {e.code} {e.read()[:200]!r}")
        return ["no bureau file"]
    req = urllib.request.Request(f"{pos}/v1/cards", data=perso, method="POST", headers={"Content-Type": "text/plain"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        print(f"  card-present: pos-sim loaded {json.loads(resp.read())}")
    def pay(name, body, want_script=False):
        st, r = call("POST", f"{pos}/v1/transactions", body)
        print(f"  card-present: pos-sim {name} -> {st} {r}")
        if st != 200 or r.get("responseCode") != "00" or r.get("arpc") != "valid":
            fails.append(f"pos-sim {name} not approved with a valid ARPC")
        elif r.get("oda") != ("not applicable (remote)" if body.get("remote") else "CDA"):
            fails.append(f"pos-sim {name}: offline data authentication {r.get('oda')}")
        elif want_script and not any(x.get("result") == "PIN changed" for x in r.get("scripts", [])):
            fails.append(f"pos-sim {name}: no verified PIN CHANGE script")

    pay("chip", {"pan": pan, "amountMinor": 2500, "capture": True})
    # a new PIN at the issuer: the chip receives it as a PIN CHANGE script, MACed and enciphered for this card
    st, _ = call("POST", f"{ci}/v1/cards/{cid}/pin/generate", {})
    print(f"  card-present: PIN generated at the issuer -> {st}")
    pay("contactless after PIN generation", {"pan": pan, "amountMinor": 500, "contactless": True}, want_script=True)
    pay("DSRP (in-app, chip cryptogram)", {"pan": pan, "amountMinor": 750, "remote": True, "capture": True})
    return fails


if __name__ == "__main__":
    sys.exit(main())
