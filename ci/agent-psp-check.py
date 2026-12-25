#!/usr/bin/env python3
"""The agent PSP end to end (ADR-030 step 4 with ADR-027): a cardholder in a real browser, an agent through the API.

1. An agent registers with the PSP (admin token) and gets an API key.
2. A cardholder enrols a card (network token for the PSP, device binding, VIC enrolment) and creates a payment
   passkey on the PSP's consent page: real Chromium WebAuthn (ci/browser/consent.mjs, CDP virtual authenticator).
3. The agent asks for a mandate (merchant, limit); the cardholder is pushed (ntfy, when --ntfy) and approves it with
   the passkey; the PSP returns the mandate as an SD-JWT, signed by the PSP (security module) and checked here.
4. The agent gets one credential for an API checkout (token + cryptogram) and one for a card form (one-time code);
   with --hyperswitch the merchant charges the first through Hyperswitch (payment_method network_token).
5. The agent confirms the purchase; the cardholder re-approves the mandate (the step-up path) with the same passkey.
Informational: prints each step and "agent-psp: ok" or FAILED; exit 0 unless the PSP can't be reached at all.

  agent-psp-check.py --psp http://agent-psp.difme.local:18300 --admin <token> [--host agent-psp.difme.local=127.0.0.1]
                     [--ntfy http://127.0.0.1:18301] [--hyperswitch http://127.0.0.1:18285 --hs-admin <key>]
"""
import argparse
import base64
import importlib.util
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))


def call(method, url, body=None, headers=None):
    req = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=40) as r:
            t = r.read().decode()
            return r.status, json.loads(t) if t.strip() else {}
    except urllib.error.HTTPError as e:
        t = e.read().decode()
        try:
            return e.code, json.loads(t)
        except ValueError:
            return e.code, {"raw": t[:300]}
    except OSError as e:
        return 0, {"raw": str(e)}


class Browser:
    def __init__(self, hosts, origins):
        args = ["node", os.path.join(HERE, "browser", "consent.mjs")]
        for h in hosts:
            args += ["--host", h]
        self.p = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                  env={**os.environ, "CONSENT_ORIGINS": ",".join(origins)}, cwd=os.path.join(HERE, "browser"))

    def open(self, url):
        self.p.stdin.write(url + "\n")
        self.p.stdin.flush()
        line = self.p.stdout.readline()
        return json.loads(line) if line else {"done": "error", "text": "browser exited"}

    def close(self):
        self.p.stdin.close()
        self.p.wait(timeout=30)


def b64d(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def check_sd_jwt(tok):
    """Structure and disclosures of the mandate (the signature is the PSP's: printed, checked by the PSP's key in tests)."""
    jws, *disc = tok.split("~")
    h, c, s = jws.split(".")
    hdr, claims = json.loads(b64d(h)), json.loads(b64d(c))
    disclosed = {json.loads(b64d(d))[1]: json.loads(b64d(d))[2] for d in disc if d}
    import hashlib
    digests = {base64.urlsafe_b64encode(hashlib.sha256(d.encode()).digest()).decode().rstrip("=") for d in disc if d}
    ok = hdr.get("alg") == "ES256" and set(claims.get("_sd", [])) == digests and "merchants" in disclosed and len(b64d(s)) == 64
    return ok, hdr, claims, disclosed


def bank_card(issuer, holder, network=""):
    """A debit card of card-issuer, on the first network or a named one, on a savings account with INR 5,000: (number, month, year), or None."""
    spec = importlib.util.spec_from_file_location("card_present_check", os.path.join(HERE, "card-present-check.py"))
    cp = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(cp)
    account = cp.own_account(500000)
    code, c = call("POST", f"{issuer}/v1/cards", {"product": "DEBIT", "account": account, "holder": holder, "network": network, "virtual": True,
                                                    "mobile": "+919800000027"}) if account else (0, {})
    pan, exp = c.get("panFull") or c.get("pan"), c.get("expiry") or ""
    print(f"  agent-psp: card issued by the bank -> HTTP {code} ...{str(pan)[-4:]} ({exp})")
    return (pan, exp[2:], "20" + exp[:2]) if code in (200, 201) and pan and len(exp) == 4 else None


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--psp", required=True)
    a.add_argument("--api", help="base URL for the script's own calls (default --psp; --psp is what the browser opens)")
    a.add_argument("--admin", required=True)
    a.add_argument("--host", action="append", default=[])
    a.add_argument("--ntfy")
    a.add_argument("--hyperswitch")
    a.add_argument("--hs-admin")
    a.add_argument("--merchant-account", default="difme_marketplace")
    a.add_argument("--pan", default="4375510000000015")
    a.add_argument("--card-issuer", help="card-issuer as this script reaches it: the cardholder gets a funded card of that bank. "
                                         "The scheme's own test card (--pan) has no bank behind it that could answer 3-D Secure")
    a.add_argument("--shop-agent", help="command (prefix) that runs shop-agent; -psp-key, -agent and -mandate are appended")
    a.add_argument("--shop-browser", help="DIFME shop as the browser reaches it (card form), e.g. http://shop.difme.local:18312")
    a.add_argument("--scheme-api", help="the card network as this script reaches it (the browser agent registers its key)")
    a.add_argument("--partner-agent", help="the buying partners' agents module (ADR-031) as this script reaches it")
    a.add_argument("--partner-app-token", help="the partner app's token for partner-agent mandate requests")
    a.add_argument("--exchange", help="exchange-svc (OME) as this script reaches it: a partner with its own agent wins and buys")
    o = a.parse_args()
    psp = o.psp.rstrip("/")
    api = (o.api or o.psp).rstrip("/")
    fails = []
    code, ag = call("POST", f"{api}/v1/agents", {"name": "ShopBot check"}, {"Authorization": "Bearer " + o.admin})
    if code != 201:
        print(f"  agent-psp: agent registration -> HTTP {code} {ag}")
        return 0
    key = {"Authorization": "Bearer " + ag["apiKey"]}
    print(f"  agent-psp: agent {ag['agentId']} registered (API key issued once)")
    ch = "ch-" + uuid.uuid4().hex[:8]
    pan, month, year = o.pan, "12", "2030"
    if o.card_issuer:
        issued = bank_card(o.card_issuer.rstrip("/"), ch)
        if issued:
            pan, month, year = issued
        else:
            fails.append("no card from the issuer")
    code, card = call("POST", f"{api}/v1/cardholders/{ch}/cards", {"pan": pan, "expMonth": month, "expYear": year})
    print(f"  agent-psp: card enrolled for {ch} -> HTTP {code} {card.get('status')} ...{card.get('last4')}")
    if code != 201:
        print(f"  agent-psp: FAILED (informational): {card}")
        return 0
    origin = psp if psp.startswith("http://") else ""
    br = Browser(o.host, [origin] if origin else [])
    try:
        r = br.open(card["passkeyUrl"].replace("https://agent-psp.difme.local", psp))
        print(f"  agent-psp: browser: passkey creation -> {r.get('done')} ({r.get('text')}), passkeys on the device: {r.get('passkeys')}")
        if r.get("done") != "registered":
            fails.append("passkey")
        code, m = call("POST", f"{api}/v1/mandates", {"cardholderId": ch, "cardRef": card["cardRef"], "merchant": "DIFME marketplace",
                                                      "merchantId": "HYPERSWITCH", "description": "running shoes", "limit": "500.00",
                                                      "currency": "INR", "validDays": 7}, key)
        print(f"  agent-psp: agent asks for a mandate -> HTTP {code} {m.get('status')}")
        if o.ntfy:
            import time
            time.sleep(1)
            nc, raw = 0, ""
            try:
                with urllib.request.urlopen(f"{o.ntfy.rstrip('/')}/difme-{ch}/json?poll=1", timeout=10) as resp:
                    nc, raw = resp.status, resp.read().decode()
            except OSError as e:
                raw = str(e)
            msgs = [json.loads(l) for l in raw.splitlines() if l.strip().startswith("{")]
            got = [x for x in msgs if x.get("event") == "message"]
            print(f"  agent-psp: push to the cardholder (ntfy topic difme-{ch}) -> {len(got)} message(s)"
                  f"{': ' + got[0].get('message', '')[:90] + ' / click ' + got[0].get('click', '')[:60] if got else ' ' + raw[:120]}")
            if not got:
                fails.append("push")
        r = br.open(m["consentUrl"].replace("https://agent-psp.difme.local", psp))
        print(f"  agent-psp: browser: cardholder approves with the passkey -> {r.get('done')} ({r.get('text')})")
        code, m2 = call("GET", f"{api}/v1/mandates/{m['mandateId']}", headers=key)
        ok, hdr, claims, disc = check_sd_jwt(m2.get("mandate", "a.b.c~")) if m2.get("mandate") else (False, {}, {}, {})
        print(f"  agent-psp: mandate {m2.get('status')} (instruction {m2.get('instructionId')}); SD-JWT {hdr.get('alg')} kid {hdr.get('kid')}, "
              f"vct {claims.get('vct')}, disclosures {sorted(disc)}: {'ok' if ok else 'BAD'}")
        if m2.get("status") != "ACTIVE" or not ok:
            fails.append("mandate")
        code, c1 = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials",
                        {"merchant": "DIFME marketplace", "merchantId": "HYPERSWITCH", "amount": "125.00", "channel": "api"}, key)
        print(f"  agent-psp: credential (API checkout) -> HTTP {code} token ...{str(c1.get('token', ''))[-4:]} "
              f"{'cryptogram' if c1.get('cryptogram') else 'NO cryptogram'} eci {c1.get('eci')} {'' if code == 200 else c1}")
        if code != 200:
            fails.append("credential")
        # owner controls: the agent does not pay on its own by default, so a second purchase is pushed to the cardholder
        req2 = {"merchant": "DIFME marketplace", "merchantId": "HYPERSWITCH", "amount": "40.00", "channel": "browser"}
        code, c2 = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", req2, key)
        print(f"  agent-psp: second purchase (agent may not pay on its own) -> HTTP {code} {c2.get('status')} {c2.get('code')}")
        if code == 202 and c2.get("approvalUrl"):
            r = br.open(c2["approvalUrl"].replace("https://agent-psp.difme.local", psp))
            print(f"  agent-psp: browser: cardholder approves the purchase (INR 40.00) with the passkey -> {r.get('done')}")
            code, c2 = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", {**req2, "approvalId": c2["approvalId"]}, key)
        else:
            fails.append("purchase approval (no 202)")
        print(f"  agent-psp: credential (card form) -> HTTP {code} {c2.get('dynamicDataType')} {len(str(c2.get('oneTimeCode', '')))} digits {'' if code == 200 else c2}")
        if code != 200:
            fails.append("one-time code")
        if o.hyperswitch and code == 200 and c1.get("token"):
            charged = charge(o, c1)
            print(f"  agent-psp: merchant charges the credential via Hyperswitch -> {charged}")
            if not charged.startswith("succeeded"):
                fails.append("charge")
            st = "APPROVED" if charged.startswith("succeeded") else "DECLINED"
        else:
            st = "APPROVED"
        if c1.get("credentialRef"):
            code, cf = call("POST", f"{api}/v1/credentials/{c1['credentialRef']}/confirmation", {"status": st}, key)
            print(f"  agent-psp: agent confirms the purchase ({st}) -> HTTP {code}")
            if code != 200:
                fails.append("confirmation")
        r = br.open(m["consentUrl"].replace("https://agent-psp.difme.local", psp))
        print(f"  agent-psp: browser: cardholder re-approves (step-up path) with the same passkey -> {r.get('done')}, passkeys {r.get('passkeys')}")
        if r.get("done") != "ACTIVE":
            fails.append("re-approval")
        if o.shop_agent or o.shop_browser:
            shop_stage(o, api, psp, key, ag, ch, card, br, fails)
        if o.partner_agent:
            partner_stage(o, api, psp, br, fails)
        if o.partner_agent and o.exchange:
            partner_buy_stage(o, api, psp, br, fails)
    finally:
        br.close()
    print(f"  agent-psp: {'ok' if not fails else 'FAILED (informational): ' + ', '.join(fails)}")
    return 0


def partner_stage(o, api, psp, br, fails):
    """ADR-031: each buying partner's agent is its own identity at the agent PSP (enrolled through the partner-agent
    module, its key sealed by the security module, never answered), with its own standing autonomous mandate for a list
    of merchants and no address; OME asks the partner's agent for one credential per awarded purchase."""
    pa = o.partner_agent.rstrip("/")
    ids = {}
    for pid in ("9000001", "9000002"):
        code, a = call("POST", f"{pa}/v1/partners/{pid}/agent", {"name": f"Partner {pid} buying agent"}, {"Authorization": "Bearer " + o.admin})
        ids[pid] = a.get("agentId")
        print(f"  partner-agent: partner {pid} enrols its own agent at the PSP -> HTTP {code} {a.get('agentId')} (key in answer: {'apiKey' in a})")
        if code != 201 or "apiKey" in a:
            fails.append("partner agent enrolment")
            return
    if ids["9000001"] == ids["9000002"]:
        fails.append("partner agents share an identity")
    ch = "partner-9000001-" + uuid.uuid4().hex[:6]
    code, card = call("POST", f"{api}/v1/cardholders/{ch}/cards", {"pan": o.pan, "expMonth": "12", "expYear": "2030"})
    r = br.open(card.get("passkeyUrl", "").replace("https://agent-psp.difme.local", psp)) if code == 201 else {}
    print(f"  partner-agent: partner's card at the PSP -> HTTP {code}; passkey {r.get('done')}")
    if r.get("done") != "registered":
        fails.append("partner card / passkey")
        return
    tok = {"Authorization": "Bearer " + (o.partner_app_token or "")}
    code, m = call("POST", f"{pa}/v1/partners/9000001/mandate", {"cardholderId": ch, "cardRef": card["cardRef"], "merchants": ["DIFME marketplace", "DIFME shop"],
                                                                 "limit": "50000.00", "currency": "INR", "validDays": 30}, tok)
    print(f"  partner-agent: standing mandate {m.get('mandateId')} -> HTTP {code} {m.get('purchaseType')} merchants {m.get('merchants')}")
    if code != 201 or m.get("purchaseType") != "PURCHASE_AUTONOMOUS":
        fails.append("partner mandate")
        return
    r = br.open(m["consentUrl"].replace("https://agent-psp.difme.local", psp))
    print(f"  partner-agent: browser: the partner approves once with the passkey -> {r.get('done')}")
    if r.get("done") != "ACTIVE":
        fails.append("partner mandate approval")
        return
    for amt in (16000, 9000):   # as OME asks for awarded purchases: unattended, no key from OME
        code, c = call("POST", f"{pa}/v1/partners/9000001/credentials", {"merchant": "DIFME marketplace", "merchantId": "HYPERSWITCH", "amountMinor": amt, "instruction": "check"})
        print(f"  partner-agent: OME asks for a credential (INR {amt // 100}.00) -> HTTP {code} token ...{str(c.get('token', ''))[-4:]} eci {c.get('eci')}")
        if code != 200 or not c.get("cryptogram"):
            fails.append("partner credential")
    code, c = call("POST", f"{pa}/v1/partners/9000001/credentials", {"merchant": "Unlisted store", "amountMinor": 100})
    code2, c2 = call("POST", f"{pa}/v1/partners/9000002/credentials", {"merchant": "DIFME marketplace", "amountMinor": 100})
    print(f"  partner-agent: merchant outside the mandate -> HTTP {code} {c.get('code')}; partner without a mandate -> HTTP {code2} {c2.get('code')}")
    if code != 403 or c.get("code") != "merchant_not_in_mandate" or code2 != 409:
        fails.append("partner refusals")


def partner_buy_stage(o, api, psp, br, fails):
    made = []
    try:
        _partner_buy(o, api, psp, br, fails, made)
    finally:
        # left active, the standing mandate bids in every later auction on this cluster: the hub pass's live buy was won by
        # a stale partner and declined (59)
        ex = o.exchange.rstrip("/") + "/v1/exchange"
        for mid in made:
            call("POST", f"{ex}/fr01-buy/mandates/{mid}/status", {"status": "REVOKED"})


def _partner_buy(o, api, psp, br, fails, made):
    """ADR-030 6b / ADR-031 end to end: a buying partner's standing mandate at OME, its own agent at the agent PSP with an
    autonomous mandate approved once; ShopBot's intent is awarded, OME carries it out with the shopper's address, and
    the winning partner's agent supplies the credential OME charges (network token through PH-EE and Hyperswitch)."""
    import time
    pa, ex = o.partner_agent.rstrip("/"), o.exchange.rstrip("/") + "/v1/exchange"
    ref = "partner-buy-" + uuid.uuid4().hex[:6]
    code, m = call("POST", f"{ex}/fr01-buy/mandates", {"partnerRef": ref, "limitMinor": 1600000, "maxPerOrderMinor": 1600000, "minYieldPct": 2,
                                                        "depositMinor": 1200000, "budgetTotalMinor": 1600000, "merchantCount": 2, "goodsCount": 5,
                                                        "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"})
    if code in (200, 201) and m.get("mandateId") is not None:
        made.append(m["mandateId"])
    code2, ms = call("GET", f"{ex}/fr01-buy/mandates/{m.get('mandateId')}") if code in (200, 201) else (code, m)
    node = ms.get("nodeRef")
    print(f"  partner buy: standing mandate at OME {m.get('mandateId')} -> partner node {node} (HTTP {code}/{code2})")
    if not node:
        fails.append("partner buy: OME mandate")
        return
    code, a = call("POST", f"{pa}/v1/partners/{node}/agent", {"name": f"Partner {node} buying agent"}, {"Authorization": "Bearer " + o.admin})
    ch = f"partner-{node}-" + uuid.uuid4().hex[:4]
    code2, card = call("POST", f"{api}/v1/cardholders/{ch}/cards", {"pan": o.pan, "expMonth": "12", "expYear": "2030"})
    r = br.open(card.get("passkeyUrl", "").replace("https://agent-psp.difme.local", psp)) if code2 == 201 else {}
    tok = {"Authorization": "Bearer " + (o.partner_app_token or "")}
    code3, pm = call("POST", f"{pa}/v1/partners/{node}/mandate", {"cardholderId": ch, "cardRef": card.get("cardRef"), "merchants": ["DIFME marketplace"],
                                                                   "limit": "50000.00", "currency": "INR", "validDays": 30}, tok)
    r2 = br.open(pm.get("consentUrl", "").replace("https://agent-psp.difme.local", psp)) if code3 == 201 else {}
    print(f"  partner buy: agent {a.get('agentId')} (HTTP {code}), card + passkey {r.get('done')}, standing mandate {pm.get('purchaseType')} approved: {r2.get('done')}")
    if r2.get("done") != "ACTIVE":
        fails.append("partner buy: partner agent setup")
        return
    code, i = call("POST", f"{ex}/fr01-buy/intents", {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000, "discountBps": 2000,
                                                       "feeMinor": 20000, "maxPriceMinor": 1900000})
    aid, res = i.get("auctionId"), {}
    for _ in range(100):
        _, res = call("GET", f"{ex}/auctions/{aid}")
        if res.get("award") or (res.get("status") != "OPEN" and "ranked" in res):
            break
        time.sleep(0.1)
    win = (res.get("award") or {}).get("winner", {}).get("nodeRef")
    ranked = [t.get("nodeRef") for t in res.get("top", [])]
    print(f"  partner buy: ShopBot's intent -> auction {aid} awarded to node {win} (ranked {ranked})")
    ship = {"recipient": "DIFME shopper", "addressLine": ["Plot 42", "Gachibowli"], "city": "Hyderabad", "region": "TS", "postalCode": "500032", "country": "IN"}
    for _ in range(12):   # 503: a payment has not finished yet; the same call finds it
        code, e = call("POST", f"{ex}/auctions/{aid}/execute", {"merchantId": "m-smoke", "shipTo": ship})
        if code not in (0, 503):
            break
        time.sleep(5)
    _, after = call("GET", f"{pa}/v1/partners/{node}/mandate")
    print(f"  partner buy: execute with the shopper's address -> HTTP {code} fulfilled {e.get('fulfilled')} bought by {e.get('boughtBy')}; "
          f"partner {node}'s agent mandate spent {after.get('spent')} of {after.get('limit')}")
    if code != 200 or not e.get("fulfilled"):
        fails.append("partner buy: execute")
    elif e.get("boughtBy") == node and after.get("spent") in (None, "0.00"):
        fails.append("partner buy: the winner's agent credential was not used")
    elif e.get("boughtBy") != node:
        print(f"  partner buy: (informational) another partner bought; the agent path was not exercised this time")


def shop_stage(o, api, psp, key, ag, ch, card, br, fails):
    """ADR-030 steps 5-6: agents buying at DIFME shop inside a second mandate: UCP, ACP, MPP (shop-agent) and the card
    form in a browser (one-time code)."""
    import shlex
    code, m = call("POST", f"{api}/v1/mandates", {"cardholderId": ch, "cardRef": card["cardRef"], "merchants": ["DIFME shop", "DIFME marketplace"],
                                                  "description": "kit for the run club", "limit": "1000.00", "currency": "INR", "validDays": 3,
                                                  "autonomous": True}, key)
    r = br.open(m.get("consentUrl", "").replace("https://agent-psp.difme.local", psp))
    print(f"  agent-psp: shop mandate {m.get('mandateId')} -> cardholder approves: {r.get('done')}")
    if r.get("done") != "ACTIVE":
        fails.append("shop mandate")
        return
    # like an intent mandate: a list of merchants, one limit across them, no delivery address (given per purchase)
    code, x = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", {"merchant": "Unlisted store", "amount": "10.00", "channel": "api"}, key)
    print(f"  agent-psp: shop mandate merchants {m.get('merchants')}; a merchant outside the list -> HTTP {code} {x.get('code')}")
    if m.get("merchants") != ["DIFME shop", "DIFME marketplace"] or code != 403 or x.get("code") != "merchant_not_in_mandate":
        fails.append("mandate merchant list")
    # an autonomous mandate (the agent pays on its own, approved once with the passkey, as a buying partner does for its
    # own buying agent);
    # the cardholder caps what it pays unasked at INR 200.00 per purchase (setting a cap tightens: applies at once)
    admin = {"Authorization": "Bearer " + o.admin}
    ctl = f"{api}/v1/cardholders/{ch}/agents/{ag['agentId']}/controls"
    code, cc = call("PUT", ctl, {"autoApproveUpToMinor": 20000}, admin)
    print(f"  agent-psp: shop mandate is {m.get('purchaseType')}; controls: asks above INR 200.00 -> HTTP {code}")
    if m.get("purchaseType") != "PURCHASE_AUTONOMOUS" or code != 200:
        fails.append("autonomous mandate / threshold")
    if o.shop_agent:
        cmd = shlex.split(o.shop_agent) + ["-psp-key", ag["apiKey"], "-agent", ag["agentId"], "-mandate", m["mandateId"]]
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        for line in p.stdout.splitlines():
            try:
                j = json.loads(line)
            except ValueError:
                continue
            print("  agent-psp: shop-agent: " + ", ".join(f"{k}={v}" for k, v in j.items() if v not in (None, ""))[:300])
        if p.returncode != 0:
            fails.append("shop-agent (UCP/ACP/MPP)")
            if p.stderr.strip():
                print("    " + p.stderr.strip()[-300:])
        # ADR-030 step 3: the network reports each of those authorisations as a commerce event, signed and pushed to the
        # PSP (card-network may POST /network/events only), which ties it to the credential and shows it on the mandate
        ev = []
        for _ in range(15):
            code, e = call("GET", f"{api}/v1/mandates/{m['mandateId']}/events", None, key)
            ev = e.get("events") or []
            if code == 200 and any(x.get("approved") and x.get("credentialRef") for x in ev):
                break
            time.sleep(2)
        kinds = sorted({x.get("agentTransaction") for x in ev})
        print(f"  agent-psp: commerce events from the network on the shop mandate: {len(ev)} "
              f"(approved {sum(1 for x in ev if x.get('approved'))}, kinds {kinds})")
        if not any(x.get("approved") and x.get("credentialRef") for x in ev):
            fails.append("commerce events (ADR-030 step 3)")
        if "MACHINE" not in kinds:
            fails.append("MPP purchase as MACHINE")
    if o.shop_browser and o.scheme_api:
        code, c = call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", {"merchant": "DIFME shop", "merchantId": "HYPERSWITCH", "amount": "25.00",
                                                                                   "channel": "browser"}, key)
        if code != 200:
            print(f"  agent-psp: browser agent: no one-time code ({code} {c})")
            fails.append("browser agent")
            return
        job = {"agentId": ag["agentId"], "url": o.shop_browser.rstrip("/") + "/checkout?item=bottle-750",
               "card": {"number": c["token"], "exp_month": c["tokenExpirationMonth"], "exp_year": c["tokenExpirationYear"], "cvc": c["oneTimeCode"], "name": "Agent Buyer"}}
        args = ["node", os.path.join(HERE, "browser", "agent.mjs")]
        for h in o.host:
            args += ["--host", h]
        p = subprocess.run(args, input=json.dumps(job) + "\n", capture_output=True, text=True, timeout=120, cwd=os.path.join(HERE, "browser"),
                           env={**os.environ, "SCHEME_URL": o.scheme_api.rstrip("/")})
        try:
            res = json.loads(p.stdout.strip().splitlines()[-1])
        except (ValueError, IndexError):
            res = {"status": "error", "text": (p.stderr or p.stdout)[-300:]}
        print(f"  agent-psp: browser agent (Chromium, Web Bot Auth, {res.get('signedRequests')} signed requests) pays on the card form with the "
              f"one-time code -> {res.get('status')}: {str(res.get('text', ''))[:160]}")
        if res.get("status") != "succeeded":
            fails.append("browser agent")
        # ADR-042, decision 16: the same card without a credential for this purchase (another amount): the bank asks the
        # cardholder, nobody answers for them, and nothing is charged
        job["url"] = o.shop_browser.rstrip("/") + "/checkout?item=socks-03"
        p = subprocess.run(args, input=json.dumps(job) + "\n", capture_output=True, text=True, timeout=120, cwd=os.path.join(HERE, "browser"),
                           env={**os.environ, "SCHEME_URL": o.scheme_api.rstrip("/")})
        try:
            res = json.loads(p.stdout.strip().splitlines()[-1])
        except (ValueError, IndexError):
            res = {"status": "error", "text": (p.stderr or p.stdout)[-300:]}
        print(f"  agent-psp: browser agent outside its credential -> {res.get('status')}: {str(res.get('text', ''))[:160]}")
        if res.get("status") != "challenge":
            fails.append("browser agent outside its credential: the bank did not ask the cardholder")
    controls_stage(o, api, psp, key, ag, ch, m, br, fails)


def controls_stage(o, api, psp, key, ag, ch, m, br, fails):
    """Owner controls that tighten apply at once: above the auto-pay threshold the cardholder is asked; a total for the
    agent; pause. Then the PSP pauses the agent in the network's registry and the merchant refuses its signed requests."""
    import shlex
    admin = {"Authorization": "Bearer " + o.admin}
    ctl = f"{api}/v1/cardholders/{ch}/agents/{ag['agentId']}/controls"
    buy = lambda amt: call("POST", f"{api}/v1/mandates/{m['mandateId']}/credentials", {"merchant": "DIFME shop", "merchantId": "HYPERSWITCH", "amount": amt, "channel": "api"}, key)
    code, c = buy("300.00")
    print(f"  agent-psp: controls: INR 300.00 above the auto-pay threshold -> HTTP {code} {c.get('status')}")
    if code != 202:
        fails.append("threshold")
    code, cc = call("PUT", ctl, {"autoApproveUpToMinor": 20000, "totalLimitMinor": 1}, admin)
    code2, c = buy("10.00")
    print(f"  agent-psp: controls: total for the agent lowered (applies at once: HTTP {code}) -> purchase HTTP {code2} {c.get('code')}")
    if code != 200 or code2 != 403 or c.get("code") != "agent_total_limit":
        fails.append("agent total limit")
    # raising it again loosens: only with the cardholder's passkey
    code, cc = call("PUT", ctl, {"autoApproveUpToMinor": 20000}, admin)
    print(f"  agent-psp: controls: remove the total (loosens) -> HTTP {code} {cc.get('status')}")
    if code == 202 and cc.get("confirmUrl"):
        r = br.open(cc["confirmUrl"].replace("https://agent-psp.difme.local", psp))
        code2, c = buy("10.00")
        print(f"  agent-psp: browser: cardholder confirms with the passkey -> {r.get('done')}; purchase -> HTTP {code2}")
        if r.get("done") != "applied" or code2 != 200:
            fails.append("controls confirmation")
    else:
        fails.append("loosening without the passkey")
    code, cc = call("PUT", ctl, {"autoApproveUpToMinor": 20000, "status": "PAUSED"}, admin)
    code2, c = buy("10.00")
    print(f"  agent-psp: controls: paused by the cardholder (HTTP {code}) -> purchase HTTP {code2} {c.get('code')}")
    if code2 != 403 or c.get("code") != "agent_paused":
        fails.append("pause")
    code, rs = call("GET", f"{api}/v1/cardholders/{ch}/controls", headers=admin)
    print(f"  agent-psp: controls now: {json.dumps(rs.get('agents', {}).get(ag['agentId']))}")
    if not o.shop_agent:
        return
    code, rs = call("PUT", f"{api}/v1/agents/{ag['agentId']}/status", {"status": "PAUSED", "reason": "check: paused in the registry"}, admin)
    print(f"  agent-psp: registry: the PSP pauses the agent at the network -> HTTP {code} {rs.get('status')}")
    cmd = shlex.split(o.shop_agent) + ["-psp-key", ag["apiKey"], "-agent", ag["agentId"], "-mandate", m["mandateId"], "-expect-refused", "agent_paused"]
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    last = (p.stdout.strip().splitlines() or ["{}"])[-1]
    print(f"  agent-psp: merchant (DIFME shop) refuses the paused agent's signed request -> {last[:200]}")
    if p.returncode != 0:
        fails.append("registry pause at the merchant")


def charge(o, c):
    hs = o.hyperswitch.rstrip("/")
    admin = {"Authorization": "admin-api-key=" + (o.hs_admin or "")}
    code, k = call("POST", f"{hs}/api_keys/{o.merchant_account}", {"name": "agent-psp-check", "expiration": "never"}, admin)
    key = k.get("api_key") if isinstance(k, dict) else None
    if not key:
        return f"no Hyperswitch API key (HTTP {code})"
    body = {"amount": 12500, "currency": "INR", "confirm": True, "capture_method": "automatic", "payment_method": "network_token",
            "payment_method_type": "network_token", "authentication_type": "no_three_ds", "description": "agent purchase (agent PSP)",
            "payment_method_data": {"network_token": {"network_token": c["token"], "token_exp_month": c["tokenExpirationMonth"],
                                                      "token_exp_year": c["tokenExpirationYear"], "token_cryptogram": c["cryptogram"], "eci": c["eci"]}}}
    code, p = call("POST", f"{hs}/payments", body, {"api-key": key})
    return f"{p.get('status')} (HTTP {code}) {'' if code == 200 else str(p)[:200]}"


if __name__ == "__main__":
    sys.exit(main())
