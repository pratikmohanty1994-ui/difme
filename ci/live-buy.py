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
        bought = live_buy()
        aggregator(*bought)
        clob()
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
            bought = run(attempt)
            print("  live buy: ok" + (" (on the retry)" if attempt == 2 else ""))
            return bought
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
    m = None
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
        for _ in range(12):   # 503: a payment has not finished yet; the same call finds it
            try:
                e = call("POST", f"/auctions/{aid}/execute", {"merchantId": "m-smoke"}, timeout=90)
                break
            except RuntimeError as x:
                if "HTTP 503" not in str(x) or _ == 11:
                    raise
                step("a payment is still on its way: asking again")
                time.sleep(5)
        if not e.get("fulfilled"):
            raise RuntimeError(f"not bought: {json.dumps(e)[:800]}")
        step(f"bought by node {e['boughtBy']}, escrow {e['escrow']['state']}")
        # ADR-018 (2026-12-05/06): B is a pre-authorisation on the buyer's card; the hub's merchant charges the partner's
        # card as a sale (presented with the approval), so the buyer's is presented at once (0220 completion) and B waits
        # in escrow: nothing paid out before the dispute window closes
        if e["escrow"]["state"] != "HELD" or e["escrow"]["releasedMinor"] != 0:
            raise RuntimeError(f"B should be captured into escrow, nothing paid out: {e['escrow']}")
        hold = order_row(aid).get("cardHold") or {}
        if hold.get("state") != "CAPTURED" or hold.get("capturedMinor") != e["escrow"]["heldMinor"]:
            raise RuntimeError(f"buyer's card not presented with the merchant's: {hold}")
        step(f"buyer's card: B pre-authorised, presented with the merchant's presentment ({hold['capturedMinor']} into escrow)")
        ev = call("GET", f"/auctions/{aid}/evidence")
        v = ev["verdict"]
        step(f"evidence: hashes {v['hashes']} links {v['links']} seal {v['seal']} witnesses {v['witnesses']}")
        f = call("POST", f"/auctions/{aid}/sim/delivery")
        if not f.get("verified"):
            raise RuntimeError(f"delivery refused: {f.get('problems')}")
        step(f"delivered: nothing released yet ({f['escrow']['releasedMinor']} of {f['escrow']['heldMinor']}), dispute window until {f['payoutAtMs']}")
        # the verification cluster's dispute window is 0: the next pass pays out A and F from escrow
        p = None
        for _ in range(30):
            call("POST", "/escrow/run", {}, timeout=90)
            try:
                p = call("GET", f"/auctions/{aid}/payout")
                break
            except Exception:  # noqa: BLE001 - 404 until paid out
                time.sleep(2)
        if not p:
            raise RuntimeError(f"not paid out: {order_row(aid).get('cardHold')}")
        step(f"dispute window closed: of the {p['capturedMinor']} captured, paid principal {p['principalMinor']} to the partner and fee {p['feeMinor']}")
        return m["mandateId"], aid, s["yield"]
    except (BeforeExecute, RuntimeError):
        raise
    except (KeyError, TypeError, ValueError) as ex:
        raise RuntimeError(f"unexpected answer: {ex!r}") from None
    finally:
        # a standing mandate left behind bids in every later auction on this cluster: the next profile's live buy once
        # drew 13 standing bids and was won by an earlier profile's partner, whose card the issuer then declined (59)
        if m and m.get("mandateId") is not None:
            try:
                call("POST", f"/fr01-buy/mandates/{m['mandateId']}/status", {"status": "REVOKED"})
            except Exception:  # noqa: BLE001 - best effort; the check's verdict is above
                pass


def aggregator(mandate, auction, held):
    """ADR-042: the purchase's money went through the escrow at the (simulated) payment aggregator: the partner's deposit
    and the buyer's money in, principal and fee out, all in its settlement report. Then the report says another amount for
    one of them: the exchange must notice, and be satisfied once the report is right again. Exit 1 when it fails.
    held: the partner's yield, which stays in escrow until the return window ends (ADR-018)."""
    if subprocess.run(["kubectl", "-n", "rails", "get", "deploy", "pa-sim"], capture_output=True).returncode != 0:
        return
    sim, metrics = "http://127.0.0.1:18497", "http://127.0.0.1:18498/q/metrics"
    procs = [subprocess.Popen(["kubectl", "-n", ns, "port-forward", what, ports], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
             for ns, what, ports in (("rails", "svc/pa-sim", "18497:8080"), ("core-platform", "deploy/exchange-svc", "18498:8089"))]

    def sim_call(method, path, body=None):
        q = urllib.request.Request(sim + path, method=method, data=None if body is None else json.dumps(body).encode(), headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(q, timeout=10) as r:
            return json.load(r)

    def until(what, seen, seconds):
        end, last = time.time() + seconds, None
        while time.time() < end:
            try:
                last = seen()
                if last[0]:
                    return last[1]
            except OSError as ex:   # the port-forward is not up yet
                last = ex
            time.sleep(3)
        raise RuntimeError(f"{what}: {last}")

    def mismatches(want):
        with urllib.request.urlopen(metrics, timeout=10) as r:
            n = [float(x.split()[-1]) for x in r.read().decode().splitlines() if x.startswith("difme_exchange_aggregator_mismatches")]
        return n and want(n[0]), n and n[0]

    want = {f"hold-deposit-{mandate}", f"hold-auction-{auction}", f"rel-auction-{auction}-principal", f"rel-auction-{auction}-fee"}

    def report():
        lines = {}
        for back in (86400, 0):   # the purchase may straddle midnight UTC
            r = sim_call("GET", "/v1/settlement-reports/" + time.strftime("%Y-%m-%d", time.gmtime(time.time() - back)))
            lines |= {e["id"]: e for e in r["entries"]}
        return want <= set(lines), lines

    one = f"rel-auction-{auction}-fee"
    try:
        lines = until("not in the settlement report", report, 60)
        if lines[one]["amount_minor"] + lines[f"rel-auction-{auction}-principal"]["amount_minor"] + held != lines[f"hold-auction-{auction}"]["amount_minor"]:
            raise RuntimeError(f"paid out and {held} held is not what was collected: {[lines[i] for i in sorted(want)]}")
        before = until("no comparison", lambda: mismatches(lambda n: True), 30)
        sim_call("PUT", f"/test/v1/reported/{one}", {"amount_minor": lines[one]["amount_minor"] + 1})
        until("a wrong amount in the report went unnoticed", lambda: mismatches(lambda n: n > before), 150)
        sim_call("PUT", f"/test/v1/reported/{one}", {})
        until("the corrected report still counts as a mismatch", lambda: mismatches(lambda n: n <= before), 150)
        if before:
            raise RuntimeError(f"{before:.0f} movements differ from the aggregator's report (exchange-svc's log names them)")
        print("  aggregator: ok (deposit and purchase in its settlement report; a wrong amount noticed, then settled)")
    except Exception as ex:  # noqa: BLE001
        print(f"  aggregator: FAILED - {ex}")
        sys.exit(1)
    finally:
        for p in procs:
            p.terminate()


def clob():
    """CLOB (ADR-018): a standing offer from a mandate, an immediate-or-cancel intent taken by it at the offer's yield,
    the fill as an ordinary award; then the offer is cancelled and the mandate revoked. Exit 1 when it fails."""
    t0 = time.time()
    mid = None
    try:
        mid = call("POST", "/fr01-buy/mandates", {"partnerRef": f"clob-{int(t0)}", "limitMinor": 4000000, "maxPerOrderMinor": 2000000,
                   "minYieldPct": 4, "depositMinor": 1440000, "budgetTotalMinor": 4000000, "merchantCount": 2, "goodsCount": 5,
                   "validityDays": 5, "cardJurisdiction": "IN_DOMESTIC_AFA"})["mandateId"]
        offer = call("POST", "/fr01-buy/book/offers", {"mandateId": mid, "yieldBps": 600, "capacityMinor": 4000000})["orderId"]
        intent = call("POST", "/fr01-buy/book/intents", {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000,
                      "discountBps": 2000, "feeMinor": 20000, "maxPriceMinor": 1900000})["orderId"]
        state = None
        for _ in range(100):
            state = call("GET", f"/fr01-buy/book/orders/{intent}").get("state")
            if state not in ("PENDING", "RESTING"):
                break
            time.sleep(0.1)
        if state != "FILLED":
            raise RuntimeError(f"intent {intent} is {state}, want FILLED")
        award = call("GET", f"/auctions/{intent}").get("award") or {}
        ask = (award.get("winner") or {}).get("askMinor")
        if ask != 96000 or award.get("mandateId") != mid:   # A = 1,600,000 at 600 bps
            raise RuntimeError(f"award {award}")
        left = call("GET", f"/fr01-buy/book/orders/{offer}").get("remainingMinor")
        call("DELETE", f"/fr01-buy/book/orders/{offer}")
        print(f"  clob: ok (offer {offer} filled intent {intent} at 600 bps, {left} left, cancelled; {time.time() - t0:.1f}s)")
    except Exception as ex:  # noqa: BLE001
        print(f"  clob: FAILED - {ex}")
        sys.exit(1)
    finally:
        if mid is not None:
            try:
                call("POST", f"/fr01-buy/mandates/{mid}/status", {"status": "REVOKED"})
            except Exception:  # noqa: BLE001 - best effort; the check's verdict is above
                pass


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
