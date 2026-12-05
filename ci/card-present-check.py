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

usage: card-present-check.py --card-issuer http://127.0.0.1:18320 --acquirer http://127.0.0.1:18284 \
         --issuer-logs "kubectl -n rails logs deploy/card-issuer --since=5m"
"""
import argparse
import json
import subprocess
import sys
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

    print("  card-present: " + ("ok" if not fails else "FAILED: " + ", ".join(fails)))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
