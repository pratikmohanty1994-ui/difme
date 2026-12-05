#!/usr/bin/env python3
"""Live buy smoke through the shopbot PWA's own web server (its /api proxy to exchange-svc), the path a phone takes:
standing mandate -> intent -> auction -> execute -> evidence -> simulated delivery. Prints one line per step; exit 1 on
the first failure. Reaches the PWA through `kubectl port-forward` (the API server's service proxy can't send JSON
bodies: `kubectl create --raw` got 415 from the exchange)."""
import json, subprocess, sys, time, urllib.error, urllib.request

PORT = 18080
BASE = f"http://127.0.0.1:{PORT}/api/v1/exchange"


def call(method, path, body=None, timeout=15):
    data = json.dumps(body).encode() if body is not None else (b"" if method == "POST" else None)
    req = urllib.request.Request(BASE + path, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode()
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{method} {path}: HTTP {e.code} {e.read().decode()[:300]}") from None
    return json.loads(text) if text.strip() else {}


def main():
    pf = subprocess.Popen(["kubectl", "-n", "core-platform", "port-forward", "svc/pwa-shopbot", f"{PORT}:8080"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(50):
            try:
                urllib.request.urlopen(f"http://127.0.0.1:{PORT}/", timeout=1).read()
                break
            except OSError:
                time.sleep(0.2)
        live_buy()
        fail_path()
    finally:
        pf.terminate()


class BeforeExecute(RuntimeError):
    """Failed before the purchase was executed: nothing was bought, so one retry is safe."""


def live_buy():
    """One retry when the attempt failed before execute (the auction's short bid window can close on a busy node
    before the standing bids are in); a failure at or after execute is reported at once. Exit 1 when it fails."""
    for attempt in (1, 2):
        try:
            run(attempt)
            print("  live buy: ok" + (" (on the retry)" if attempt == 2 else ""))
            return True
        except BeforeExecute as ex:
            print(f"  live buy attempt {attempt}: {ex}")
            if attempt == 2:
                print(f"  live buy: FAILED - {ex}")
        except Exception as ex:  # noqa: BLE001 - smoke reports any failure the same way
            print(f"  live buy: FAILED - {ex}")
            break
    sys.exit(1)


def run(attempt):
    t0 = time.time()
    step = lambda msg: print(f"  {time.time() - t0:5.1f}s {msg}")
    try:
        m = call("POST", "/fr01-buy/mandates", {"partnerRef": f"smoke-{int(t0)}-{attempt}", "limitMinor": 1600000, "maxPerOrderMinor": 1600000,
                 "minYieldPct": 4, "depositMinor": 1200000, "budgetTotalMinor": 1600000, "merchantCount": 2, "goodsCount": 5,
                 "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"})
        step(f"standing mandate {m['mandateId']} registered")
        o = call("POST", "/fr01-buy/intents", {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000, "discountBps": 2000,
                 "feeMinor": 20000, "maxPriceMinor": 1900000})
        aid = o["auctionId"]
        step(f"intent accepted: auction {aid}, standing bids {o.get('standingBids')}")
        r = {}
        for _ in range(100):
            r = call("GET", f"/auctions/{aid}")
            if r.get("award") or r.get("status") != "OPEN" and "ranked" in r:
                break
            time.sleep(0.1)
        if not r.get("award"):
            raise BeforeExecute(f"no award: {json.dumps(r)[:200]}")
        s = r["award"]["split"]
        step(f"awarded to node {r['award']['winner']['nodeRef']}: A {s['a']} Y {s['yield']} F {s['fee']} buyer pays {s['b']}")
        # with the rails profile, execute runs the card flow through PH-EE (charge, capture, and on the first buy opening
        # the settlement, escrow, merchant and partner accounts in Fineract): allow for that cold path
        e = call("POST", f"/auctions/{aid}/execute", {"merchantId": "m-smoke"}, timeout=90)
        if not e.get("fulfilled"):
            raise RuntimeError(f"not bought: {json.dumps(e)[:200]}")
        step(f"bought by node {e['boughtBy']}, escrow {e['escrow']['state']}")
        # ADR-018 (2026-12-05): B is a pre-authorisation on the buyer's card, nothing paid out yet; a pass "as of" an
        # hour before the hold would lapse extends it (zero-amount 0100 naming the original) while undelivered
        if e["escrow"]["state"] != "PENDING_CAPTURE" or e["escrow"]["releasedMinor"] != 0:
            raise RuntimeError(f"escrow should be pending the buyer's card capture: {e['escrow']}")
        hold = order_row(aid).get("cardHold") or {}
        if hold.get("state") != "AUTHORISED":
            raise RuntimeError(f"buyer's card hold not authorised: {hold}")
        x = call("POST", f"/escrow/run?atMs={hold['validUntilMs'] - 3600000}", {}, timeout=90)
        ext = [st for st in x.get("steps", []) if st["auctionId"] == aid and st["action"] == "extend"]
        if not ext or ext[0]["code"] != "00":
            raise RuntimeError(f"buyer's card hold not extended: {x}")
        step(f"buyer's card: B pre-authorised, extended once (zero-amount pre-auth), valid until {order_row(aid)['cardHold']['validUntilMs']}")
        ev = call("GET", f"/auctions/{aid}/evidence")
        v = ev["verdict"]
        step(f"evidence: hashes {v['hashes']} links {v['links']} seal {v['seal']} witnesses {v['witnesses']}")
        f = call("POST", f"/auctions/{aid}/sim/delivery")
        if not f.get("verified"):
            raise RuntimeError(f"delivery refused: {f.get('problems')}")
        step(f"delivered: nothing released before capture ({f['escrow']['releasedMinor']} of {f['escrow']['heldMinor']}), dispute window until {f['captureAtMs']}")
        # the verification cluster's dispute window is 0: the next pass captures the card (0220) and pays out A and F
        p = None
        for _ in range(30):
            call("POST", "/escrow/run", {}, timeout=90)
            try:
                p = call("GET", f"/auctions/{aid}/payout")
                break
            except Exception:  # noqa: BLE001 - 404 until captured and paid out
                time.sleep(2)
        if not p:
            raise RuntimeError(f"not captured and paid out: {order_row(aid).get('cardHold')}")
        step(f"captured {p['capturedMinor']} from the buyer's card, then paid principal {p['principalMinor']} to the partner and fee {p['feeMinor']}")
    except (BeforeExecute, RuntimeError):
        raise
    except (KeyError, TypeError, ValueError) as ex:
        raise RuntimeError(f"unexpected answer: {ex!r}") from None


def order_row(aid):
    rows = call("GET", "/orders?limit=500").get("orders", [])
    return next((o for o in rows if o.get("auctionId") == aid), {})


def fail_path():
    """§11.1 FAIL path, only with the ml profile's scorer deployed: an intent with raw features and no client score is
    scored by the exchange itself. Reported on its own line (informational): a scorer problem is not a live buy failure."""
    if subprocess.run(["kubectl", "-n", "ml-platform", "get", "svc", "onnx-serving"], capture_output=True).returncode != 0:
        return
    feats = {"amountZscore": 0.2, "txnCount1h": 1, "distinctCounterparties24h": 2, "geoJumpKm1h": 3, "newDeviceFlag": 0,
             "edgeScoreMean24h": 860}
    try:
        o = call("POST", "/fr01-buy/intents", {"riskScore": 0, "offerSanctioned": True, "listMinor": 2000000, "discountBps": 2000,
                 "feeMinor": 20000, "maxPriceMinor": 1900000, "fraudFeatures": feats})
    except Exception as ex:  # noqa: BLE001
        print(f"  server-side scoring: FAILED - intent with raw features refused: {ex}")
        return
    src = str(o.get("riskSource", ""))
    if src.startswith("server:"):
        print(f"  server-side scoring: ok (auction {o.get('auctionId')}, {src})")
    else:
        # The exchange fell back (scorer unreachable or not configured): say which, so it isn't read as a pass.
        print(f"  server-side scoring: FAILED - scored by '{src or 'nothing'}' instead of the server model "
              f"(onnx-serving deployed; check exchange-svc's scorer URL and the scorer's logs)")


main()
