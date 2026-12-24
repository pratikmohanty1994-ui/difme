#!/usr/bin/env python3
"""A merchant-initiated re-authorisation through the real Hyperswitch (ADR-018), as the rails worker sends it.

usage: reauth-check.py <router url> <file with the answer of a manual-capture payment>   (the API key on stdin)

Authorises the same card again, off-session, naming the first payment's network transaction id and without a security
code. The new hold must be authorised under a network id of its own; one for more than the original must be declined by
the network. Both holds are then released. Exit 1 when any of that is not so; skipped when the card network has no fraud
service to ask (it then declines everything, 59).
"""
import json
import sys
import urllib.error
import urllib.request


def main() -> int:
    base = sys.argv[1]
    with open(sys.argv[2]) as f:
        first = json.load(f)
    key = sys.stdin.readline().strip()

    def post(path: str, body: dict) -> dict:
        r = urllib.request.Request(f"{base}/{path}", json.dumps(body).encode(), {"api-key": key, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(r, timeout=60) as a:
                return json.load(a)
        except urllib.error.HTTPError as e:
            return {"status": f"HTTP {e.code}", "error_message": e.read(400).decode(errors="replace")}

    def again(ntid: str, amount: int) -> dict:
        card = {"card_number": "4375510000000007", "card_exp_month": "12", "card_exp_year": "2030", "card_holder_name": "verify probe",
                "network_transaction_id": ntid}
        return post("payments", {
            "amount": amount, "currency": "INR", "confirm": True, "off_session": True, "capture_method": "manual",
            "authentication_type": "no_three_ds", "payment_method": "card", "description": "verify re-authorisation",
            "recurring_details": {"type": "network_transaction_id_and_card_details", "data": card}})

    failed = 0

    def check(ok: bool, what: str, a: dict) -> None:
        nonlocal failed
        failed += not ok
        seen = {k: a.get(k) for k in ("status", "network_transaction_id", "error_code", "error_message")}
        print(f"  {'ok' if ok else 'FAILED'}: re-authorisation: {what}" + ("" if ok else f": {seen}"))

    if first.get("error_code") == "59":  # the card network runs without the fraud profile and fails closed, by design
        print("  re-authorisation: skipped: the first hold was declined 59 (no fraud verdict)")
        return 0
    ntid = first.get("network_transaction_id")
    check(first.get("status") == "requires_capture" and bool(ntid), "the first hold has a network transaction id", first)
    if failed:
        return 1
    second = again(ntid, 100)
    check(second.get("status") == "requires_capture" and second.get("network_transaction_id") not in (None, ntid),
          "held again, naming the first, without a security code", second)
    over = again(ntid, 101)
    check(over.get("status") == "failed", "more than the original is declined", over)
    for name, p in (("first", first), ("second", second)):
        if p.get("status") == "requires_capture":
            v = post(f"payments/{p['payment_id']}/cancel", {"cancellation_reason": "verify probe"})
            check(v.get("status") == "cancelled", f"{name} hold released", v)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
