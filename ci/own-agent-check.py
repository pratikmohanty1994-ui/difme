#!/usr/bin/env python3
"""A buying partner that runs its own agent (ADR-031): it registers its address and key, wins an order, gets the order
signed by the exchange, and its signed answer counts. With another key registered, the same agent's answer counts for
nothing. Reads the agent's own side (ci/own-agent.yaml), so that "bought" is what the agent says, not the exchange.

  own-agent-check.py --exchange http://127.0.0.1:18389 --agent http://127.0.0.1:18381"""
import argparse, base64, json, sys, time, urllib.error, urllib.request, uuid

SHIP = {"recipient": "DIFME shopper", "addressLine": ["Plot 42", "Gachibowli"], "city": "Hyderabad", "region": "TS", "postalCode": "500032", "country": "IN"}
OTHER_KEY = base64.b64encode(bytes.fromhex("302a300506032b6570032100" + "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")).decode()  # RFC 8032's test key


def call(method, url, body=None):
    r = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(r, timeout=60) as a:
            raw = a.read()
            return a.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"error": raw.decode(errors="replace")[:200]}
    except OSError as e:
        return 0, {"error": str(e)}


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--exchange", required=True)
    a.add_argument("--agent", required=True, help="the partner's own side of its agent")
    o = a.parse_args()
    ex, agent = o.exchange.rstrip("/") + "/v1/exchange", o.agent.rstrip("/")
    said = lambda what: print("  own agent: " + what)
    code, keys = call("GET", f"{ex}/keys")
    code2, mine = call("GET", f"{agent}/v1/agent")
    if code != 200 or code2 != 200:
        said(f"FAILED: keys HTTP {code} {keys}, agent HTTP {code2} {mine}")
        return 1
    code, _ = call("PUT", f"{agent}/v1/exchange-key", {"publicKey": keys.get("exchange-svc", "")})
    said(f"the partner gives its agent the exchange's key -> HTTP {code}")
    if code != 204:
        return 1
    code, m = call("POST", f"{ex}/fr01-buy/mandates", {"partnerRef": "own-agent-" + uuid.uuid4().hex[:6], "limitMinor": 1600000, "maxPerOrderMinor": 1600000,
                                                        "minYieldPct": 2, "depositMinor": 1200000, "budgetTotalMinor": 1600000, "merchantCount": 2, "goodsCount": 5,
                                                        "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"})
    mid = m.get("mandateId")
    if mid is None:
        said(f"FAILED: mandate HTTP {code} {m}")
        return 1
    node = call("GET", f"{ex}/fr01-buy/mandates/{mid}")[1].get("nodeRef")
    route = f"{ex}/partners/{node}/agent"
    fails = []
    try:
        for bad in ({"url": mine["url"]}, {"url": mine["url"] + "?x=1", "publicKey": mine["publicKey"]}, {"url": mine["url"], "publicKey": "AAAA"}):
            code, _ = call("PUT", route, bad)
            if code != 400:
                fails.append(f"registration {bad} answered HTTP {code}")
        code, i = call("POST", f"{ex}/fr01-buy/intents", {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000, "discountBps": 2000,
                                                           "feeMinor": 20000, "maxPriceMinor": 1900000})
        aid, res = i.get("auctionId"), {}
        for _ in range(100):
            res = call("GET", f"{ex}/auctions/{aid}")[1]
            if res.get("award") or (res.get("status") != "OPEN" and "ranked" in res):
                break
            time.sleep(0.1)
        win = (res.get("award") or {}).get("winner", {}).get("nodeRef")
        said(f"auction {aid} awarded to partner {win} (this partner: {node})")
        if win != node:
            said("FAILED: another partner won; its mandate should have been revoked before this check")
            return 1
        # first with a key that is not the agent's: the agent buys, but nobody can say it was the agent
        call("PUT", route, {"url": mine["url"], "publicKey": OTHER_KEY})
        code, e = call("POST", f"{ex}/auctions/{aid}/execute", {"merchantId": "m-smoke", "shipTo": SHIP})
        said(f"answer signed with another key than the registered one -> HTTP {code} fulfilled {e.get('fulfilled')} (503: not answered yet)")
        if code != 503:
            fails.append("an answer the partner's key did not sign counted")
        code, r = call("PUT", route, {"url": mine["url"], "publicKey": mine["publicKey"]})
        said(f"the partner registers its agent's own key -> HTTP {code} {r.get('agent')}")
        for _ in range(12):   # 503: a payment has not finished yet; the same call finds it
            code, e = call("POST", f"{ex}/auctions/{aid}/execute", {"merchantId": "m-smoke", "shipTo": SHIP})
            if code not in (0, 503):
                break
            time.sleep(5)
        now = call("GET", f"{agent}/v1/agent")[1]
        got = [b for b in now.get("purchases", []) if b.get("auctionId") == aid]
        said(f"execute -> HTTP {code} fulfilled {e.get('fulfilled')} bought by {e.get('boughtBy')}; the agent bought {len(got)} time(s), "
             f"asked {got[0]['asked'] if got else 0} times, {got[0]['reference'] if got else None}; orders it refused: {now.get('refused')}")
        if code != 200 or not e.get("fulfilled") or e.get("boughtBy") != node:
            fails.append(f"execute: HTTP {code} {json.dumps(e)[:300]}")
        if len(got) != 1 or got[0]["partnerId"] != node or got[0]["asked"] < 2 or now.get("refused"):
            fails.append("the agent did not buy exactly once, for the exchange's own order")
    finally:
        # left active, the standing mandate bids in every later auction on this cluster
        call("POST", f"{ex}/fr01-buy/mandates/{mid}/status", {"status": "REVOKED"})
        code, _ = call("DELETE", route)
        said(f"registration ended -> HTTP {code}")
        if code != 204:
            fails.append("registration not ended")
    said("ok" if not fails else "FAILED: " + "; ".join(fails))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
