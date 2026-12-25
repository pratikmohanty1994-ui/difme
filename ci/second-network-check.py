#!/usr/bin/env python3
"""Two card networks (ADR-018): the second one is DIFME's own simulator, no real network.

A cardholder has a card of each network at the same bank and lets one agent pay with both, each approved with that
network's passkey. The agent's credential of the second network is charged through Hyperswitch like any other: the acquirer
sends it to its own network, which must show it and the first must not. A hold is captured in part, another released. A
credential of one network presented at the other is refused (14). The bank's 3-D Secure proof for a card of the second network
pays with it once (--threeds, --acquirer). With the bank unreachable from the second network its card
is declined, and the agent pays with the other card.

  second-network-check.py --psp http://agent-psp.difme.local:18300 --api http://127.0.0.1:18300 --admin <token>
      --host agent-psp.difme.local=127.0.0.1 --card-issuer http://127.0.0.1:18322 --hyperswitch http://127.0.0.1:18302
      --threeds http://127.0.0.1:18311 --acquirer http://127.0.0.1:18285 --hs-admin <key> --network-a http://127.0.0.1:18288 --iso-a 127.0.0.1:18583 --network-b ... --iso-b ...

Exit 1 when a step fails.
"""
import argparse
import importlib.util
import os
import random
import socket
import struct
import subprocess
import sys
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("agent_psp_check", os.path.join(HERE, "agent-psp-check.py"))
psp_check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(psp_check)
call = psp_check.call

BIN_B, AGENT_BIN_B = "935690", "935698"
MERCHANT = {"merchant": "DIFME marketplace", "merchantId": "HYPERSWITCH"}


def iso_message(fields):
    """An ISO 8583:1987 message in ASCII (services/scheme-sim internal/wire), framed with its length;
    its bitmap always has both halves."""
    fixed = {3, 4, 7, 11, 14, 22, 41, 42, 43, 49}
    prefixes = {2: "{:02d}", 48: "{:03d}"}
    bitmap, body = 0, ""
    for n in sorted(fields):
        v = fields[n]
        bitmap |= 1 << (128 - n)
        body += v if n in fixed else prefixes[n].format(len(v)) + v
    m = ("0100" + f"{bitmap:032X}" + body).encode("ascii")
    return struct.pack(">H", len(m)) + m


def iso_code(answer):
    """Field 39 of an answer without fields after it that matter here."""
    a = answer.decode("ascii")
    bitmap, at = int(a[4:36], 16), 36
    lengths = {3: 6, 4: 12, 7: 10, 11: 6, 12: 6, 13: 4, 14: 4, 18: 4, 22: 3, 37: 12, 38: 6, 39: 2}
    for n in range(2, 40):
        if not bitmap >> (128 - n) & 1:
            continue
        if n == 2:
            at += 2 + int(a[at:at + 2])
            continue
        if n == 39:
            return a[at:at + 2]
        at += lengths[n]
    return ""


def present(address, token, expiry, cryptogram):
    """The credential as another network's acquirer would present it: a 0100 straight to this network."""
    host, port = address.rsplit(":", 1)
    now = time.gmtime()
    m = iso_message({2: token, 3: "000000", 4: "000000001000", 7: time.strftime("%m%d%H%M%S", now), 11: f"{random.randrange(1, 10**6):06d}", 14: expiry,
                     22: "810", 41: "XNETWORK", 42: f"{'HYPERSWITCH':15}", 43: f"{'DIFME marketplace':40}", 48: cryptogram, 49: "356"})
    with socket.create_connection((host, int(port)), timeout=20) as s:
        s.sendall(m)
        f = s.makefile("rb")
        size, = struct.unpack(">H", f.read(2))
        return iso_code(f.read(size))


def main():
    a = argparse.ArgumentParser()
    for name in ("psp", "api", "admin", "card-issuer", "hyperswitch", "hs-admin", "network-a", "iso-a", "network-b", "iso-b"):
        a.add_argument("--" + name, required=True)
    a.add_argument("--threeds")
    a.add_argument("--acquirer")
    a.add_argument("--host", action="append", default=[])
    a.add_argument("--merchant-account", default="difme_marketplace")
    o = a.parse_args()
    api, hs = o.api.rstrip("/"), o.hyperswitch.rstrip("/")
    fails = []

    def check(ok, what, seen=""):
        print(f"  second network: {'ok' if ok else 'FAILED'}: {what}" + ("" if ok else f": {str(seen)[:300]}"))
        if not ok:
            fails.append(what)
        return ok

    code, ag = call("POST", f"{api}/v1/agents", {"name": "Two networks check"}, {"Authorization": "Bearer " + o.admin})
    if not check(code == 201, "an agent registered", ag):
        return 1
    key = {"Authorization": "Bearer " + ag["apiKey"]}
    _, k = call("POST", f"{hs}/api_keys/{o.merchant_account}", {"name": "second-network-check", "expiration": "never"},
                {"Authorization": "admin-api-key=" + o.hs_admin})
    if not check(bool(k.get("api_key")), "a merchant key", k):
        return 1
    hkey = {"api-key": k["api_key"]}
    ch = "ch-" + uuid.uuid4().hex[:8]
    br = psp_check.Browser(o.host, [o.psp] if o.psp.startswith("http://") else [])

    def mandate(network, want):
        issued = psp_check.bank_card(o.card_issuer.rstrip("/"), ch, network)
        if not check(bool(issued) and issued[0].startswith(want), f"the bank issues a card on {want}", issued and issued[0][:6]):
            return None
        code, card = call("POST", f"{api}/v1/cardholders/{ch}/cards", {"pan": issued[0], "expMonth": issued[1], "expYear": issued[2]})
        if not check(code == 201, "enrolled at its network", card):
            return None
        done = br.open(card["passkeyUrl"].replace("https://agent-psp.difme.local", o.psp))
        if not check(done.get("done") == "registered", "a passkey for it", done):
            return None
        code, m = call("POST", f"{api}/v1/mandates", {"cardholderId": ch, "cardRef": card["cardRef"], **MERCHANT, "description": "office supplies", "limit": "400.00",
                                                      "currency": "INR", "validDays": 7, "autonomous": True}, key)
        if not check(code == 201, "a mandate asked for", m):
            return None
        br.open(m["consentUrl"].replace("https://agent-psp.difme.local", o.psp))
        _, now = call("GET", f"{api}/v1/mandates/{m['mandateId']}", headers=key)
        return now if check(now.get("status") == "ACTIVE", "approved with the passkey", now) else None

    def three_ds():
        """A small purchase is authenticated without a challenge; its proof then pays, once."""
        issued = psp_check.bank_card(o.card_issuer.rstrip("/"), "ch-" + uuid.uuid4().hex[:8], "b")
        if not check(bool(issued), "3-D Secure: a card for it", issued):
            return
        pan, expiry = issued[0], str(issued[2])[-2:] + f"{int(issued[1]):02d}"
        code, r = call("POST", f"{o.threeds.rstrip('/')}/3dss/v1/authenticate", {"acctNumber": pan, "cardExpiryDate": expiry, "amountMinor": 10000, "merchantName": "DIFME marketplace"})
        if r.get("transStatus") == "C" and subprocess.run(["kubectl", "-n", "fraud", "get", "svc", "tazama-tms"], capture_output=True).returncode:
            return print("  second network: 3-D Secure: challenged, as always without the fraud profile; its proof not checked")
        if not check(code == 200 and r.get("transStatus") == "Y" and bool(r.get("authenticationValue")), "3-D Secure: the bank's ACS answers through its directory server", r):
            return
        seen = []
        for terminal in ("WEB00001", "WEB00002"):
            _, p = call("POST", f"{o.acquirer.rstrip('/')}/v1/authorize", {"pan": pan, "expiry": expiry, "amountMinor": 10000, "merchantId": "HYPERSWITCH", "terminalId": terminal, "cavv": r["authenticationValue"]})
            seen.append(p.get("responseCode"))
        check(seen == ["00", "05"], "3-D Secure: its proof pays once", seen)

    def credential(m):
        code, c = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", {**MERCHANT, "amount": "10.00", "channel": "api"}, key)
        check(code == 200, "a credential", c)
        return c

    def charge(c, capture="automatic"):
        _, p = call("POST", f"{hs}/payments", {
            "amount": 1000, "currency": "INR", "confirm": True, "capture_method": capture, "payment_method": "network_token", "payment_method_type": "network_token",
            "authentication_type": "no_three_ds", "description": "agent purchase (two networks)", "payment_method_data": {"network_token": {
                "network_token": c.get("token"), "token_exp_month": c.get("tokenExpirationMonth"), "token_exp_year": c.get("tokenExpirationYear"),
                "token_cryptogram": c.get("cryptogram"), "eci": c.get("eci")}}}, hkey)
        return p

    def seen_at(base, m):
        _, t = call("GET", f"{base.rstrip('/')}/v1/transactions")
        rows = t if isinstance(t, list) else t.get("transactions", [])
        return [x for x in rows if m["instructionId"] in str(x.get("agent"))]

    def bank_reachable(up):
        return call("PUT", f"{o.network_b.rstrip('/')}/v1/issuers/{BIN_B}", {"down": not up})[0]

    try:
        ma, mb = mandate("", "437551"), mandate("b", BIN_B)
        if not ma or not mb:
            return 1
        c = credential(mb)
        check(str(c.get("token", "")).startswith(AGENT_BIN_B), "its token is in the second network's range for agents", str(c.get("token"))[:6])
        p = charge(c)
        check(p.get("status") == "succeeded", "a purchase", {x: p.get(x) for x in ("status", "error_code", "error_message")})
        check(len(seen_at(o.network_b, mb)) == 1 and not seen_at(o.network_a, mb), "it went to the second network, not the first")
        p = charge(credential(ma))
        check(p.get("status") == "succeeded" and len(seen_at(o.network_a, ma)) == 1 and not seen_at(o.network_b, ma), "the other card at its own", p.get("status"))

        held = charge(credential(mb), "manual")
        if check(held.get("status") == "requires_capture", "a hold", held.get("status")):
            _, got = call("POST", f"{hs}/payments/{held['payment_id']}/capture", {"amount_to_capture": 400}, hkey)
            check(got.get("status") in ("succeeded", "partially_captured"), "captured in part", got.get("status"))
        held = charge(credential(mb), "manual")
        if check(held.get("status") == "requires_capture", "another hold", held.get("status")):
            _, got = call("POST", f"{hs}/payments/{held['payment_id']}/cancel", {"cancellation_reason": "check"}, hkey)
            check(got.get("status") == "cancelled", "released", got.get("status"))

        for m, at, where in ((mb, o.iso_a, "first"), (ma, o.iso_b, "second")):
            c = credential(m)
            answer = present(at, c["token"], c["tokenExpirationYear"][-2:] + c["tokenExpirationMonth"], c["cryptogram"])
            check(answer == "14", f"the other network's credential is refused at the {where}", answer)

        if o.threeds and o.acquirer:
            three_ds()

        check(bank_reachable(False) == 200, "the bank is cut off from the second network")
        p = charge(credential(mb))
        check(p.get("status") == "failed", "its card is declined", {x: p.get(x) for x in ("status", "error_code")})
        p = charge(credential(ma))
        check(p.get("status") == "succeeded", "the agent pays with the other card", p.get("status"))
    finally:
        bank_reachable(True)
        br.close()
    print(f"  second network: {'ok' if not fails else 'FAILED: ' + '; '.join(fails)}")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
