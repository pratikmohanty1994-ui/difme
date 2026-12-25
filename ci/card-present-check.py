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
    a.add_argument("--bureau", help="bureau-sim: the replaced card is made, posted and comes back")
    a.add_argument("--fund-from-cluster", action="store_true",
                   help="open and fund a Fineract savings account for the pos-sim card (kubectl: Fineract and Keycloak)")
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

    # a lost card is replaced: the operator's answer holds no PAN or CVV2, the old card stays closed, the new one is to be made
    st, r = call("POST", f"{ci}/v1/cards/{cid}/reissue", {"reason": "LOST_STOLEN"})
    new = r.get("card", {}).get("id")
    back, _ = call("PUT", f"{ci}/v1/cards/{cid}/status", {"status": "ACTIVE"})
    _, due = call("GET", f"{ci}/v1/perso/due")
    _, c = call("GET", f"{ci}/v1/cards/{new}")
    to_make = new in due.get("cardIds", []) or bool(c.get("delivery"))  # or the bureau has just taken it
    ok = st == 201 and new and not {"pan", "cvv2"} & (set(r) | set(r["card"])) and back == 400 and to_make
    print(f"  card-present: lost card replaced: {st}, reopening the old one {back}, new card on the bureau's list or with it {to_make}")
    if not ok:
        fails.append("reissue of a lost card")
    # the card's tokens at merchants and with agents move to the new one (the issuer asks the network every 15 s), and the
    # cardholder is told (every minute; noticeDue goes once the push server took the message)
    for _ in range(18):
        _, c = call("GET", f"{ci}/v1/cards/{new}")
        if c.get("id") and not c.get("tokensDue") and not c.get("noticeDue"):
            break
        time.sleep(5)
    print(f"  card-present: tokens of the replaced card moved: {bool(c.get('id')) and not c.get('tokensDue')}")
    if not c.get("id") or c.get("tokensDue"):
        fails.append("tokens of a replaced card not moved")
    print(f"  card-present: the cardholder was told about the new card: {bool(c.get('id')) and not c.get('noticeDue')}")
    if not c.get("id") or c.get("noticeDue"):
        fails.append("cardholder not told about a replaced card")

    if o.bureau:
        fails += post(ci, o.bureau.rstrip("/"), new)
    if o.pos_sim:
        account = own_account(100000) if o.fund_from_cluster else 1
        fails += genuine(ci, o.pos_sim.rstrip("/"), account) if account else ["no funded account for the pos-sim card"]

    print("  card-present: " + ("ok" if not fails else "FAILED: " + ", ".join(fails)))
    return 1 if fails else 0


def own_account(minor):
    """Open a funded Fineract savings account for the pos-sim card (client, savings product, approve, activate,
    deposit) and return its id, or None. The check owns its account: a fixed id such as 1 is not there in every run
    (cluster-verify 2026-12-12: account 1 -> 404, so card-issuer answered 96 at the balance step)."""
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

        def fin(method, path, body=None):
            data = json.dumps(body).encode() if body is not None else None
            with urllib.request.urlopen(urllib.request.Request(f"{api}/{path}", data=data, method=method, headers=h),
                                        timeout=30) as r:
                return json.loads(r.read() or b"{}")

        day = time.strftime("%d %B %Y", time.gmtime(time.time() + 19800))   # Fineract's business date (Asia/Kolkata)
        dated = {"locale": "en", "dateFormat": "dd MMMM yyyy"}
        product = next((p["id"] for p in fin("GET", "savingsproducts") if p.get("name") == "DIFME Wallet"), None)
        if product is None:
            product = fin("POST", "savingsproducts", {
                "name": "DIFME Wallet", "shortName": "DWL", "currencyCode": "INR", "digitsAfterDecimal": 2,
                "inMultiplesOf": 0, "nominalAnnualInterestRate": 0, "interestCompoundingPeriodType": 1,
                "interestPostingPeriodType": 4, "interestCalculationType": 1, "interestCalculationDaysInYearType": 365,
                "accountingRule": 1, "locale": "en"})["resourceId"]
        name = f"pos-sim-{int(time.time())}"
        client = fin("POST", "clients", {**dated, "officeId": 1, "legalFormId": 1, "firstname": "Card", "lastname": name,
                                         "externalId": name, "active": True, "activationDate": day,
                                         "submittedOnDate": day})["clientId"]
        sid = fin("POST", "savingsaccounts", {**dated, "clientId": client, "productId": product,
                                              "submittedOnDate": day})["savingsId"]
        fin("POST", f"savingsaccounts/{sid}?command=approve", {**dated, "approvedOnDate": day})
        fin("POST", f"savingsaccounts/{sid}?command=activate", {**dated, "activatedOnDate": day})
        types = fin("GET", "paymenttypes")
        pt = types[0]["id"] if types else fin("POST", "paymenttypes", {
            "name": "Card network", "description": "card payments", "isCashPayment": False, "position": 1})["resourceId"]
        fin("POST", f"savingsaccounts/{sid}/transactions?command=deposit",
            {**dated, "transactionDate": day, "transactionAmount": minor / 100, "paymentTypeId": pt})
        print(f"  card-present: opened savings account {sid} for the pos-sim card, funded INR {minor / 100:.2f}")
        return sid
    except (OSError, KeyError, IndexError, TypeError, ValueError) as e:
        detail = e.read()[:300] if hasattr(e, "read") else b""
        print(f"  card-present: could not open a funded savings account: {e} {detail!r}")
        return None
    finally:
        for p in pf:
            p.terminate()


def post(ci, bureau, cid):
    """The simulated card bureau makes and posts the new card; it comes back, operators see it, and a replacement takes it off their list."""
    fails = []

    def state(want, tries=30):
        for _ in range(tries):
            _, c = call("GET", f"{ci}/v1/cards/{cid}")
            if (c.get("delivery") or {}).get("state") in (want, "REJECTED"):
                break
            time.sleep(5)
        return c.get("delivery") or {}

    def listed():
        _, u = call("GET", f"{ci}/v1/cards/undelivered")
        return next((x for x in u.get("cards", []) if x["id"] == cid), None)

    def check(ok, what, seen):
        print(f"  card-present: bureau: {'ok' if ok else 'FAILED'}: {what}" + ("" if ok else f": {seen}"))
        if not ok:
            fails.append(f"bureau: {what}")

    d = state("POSTED")
    check(d.get("state") == "POSTED", "the card was made and posted", d)
    if fails:
        return fails
    _, c = call("GET", f"{ci}/v1/cards/{cid}")
    st, a = call("POST", f"{ci}/v1/cards/{cid}/activate", {})
    check(c.get("activationDue") and st == 200 and not a.get("activationDue"), "in the post it waits for its holder, who activates it", (c.get("activationDue"), st, a))
    st, r = call("POST", f"{bureau}/v1/returns", {"cardId": cid, "reason": "addressee unknown"})
    seen = listed()
    check(st == 200 and seen and seen["delivery"]["state"] == "RETURNED" and "pan" not in seen, "it came back, and operators see it", (st, r, seen))
    st, r = call("POST", f"{ci}/v1/cards/{cid}/reissue", {"reason": "REPLACEMENT"})
    check(st == 201 and not listed(), "replaced: off the list", (st, r))
    return fails


def genuine(ci, pos, account):
    fails = []
    st, c = call("POST", f"{ci}/v1/cards", {"product": "DEBIT", "account": account, "holder": "pos-sim"})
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
