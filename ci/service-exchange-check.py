#!/usr/bin/env python3
"""ADR-020: the request-for-quotes service exchange (/v1/exchange/services) on the dev cluster, the FR-07 "run it for
me" path: a request, two providers' quotes, the award to the best, execute (budget into escrow), a proof missing the
TEE quote refused, the full proof accepted (the winner paid, the rest refunded), the provider's standing, an
eligibility rule's refusal, an unknown pack.

The packs' quote window is 50 ms, so both quotes are sent at once, straight after the request opens; when one lands
after the window (a busy runner), the whole request is retried with a new one (up to 5 times; the count is printed).

One line per step; exit 1 on the first failure. Reaches exchange-svc through `kubectl port-forward`.
"""
import concurrent.futures
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request

PORT = 18492
BASE = f"http://127.0.0.1:{PORT}/v1/exchange/services"
H, R, M = "a" * 64, "b" * 64, "c" * 96   # job hash, result hash, enclave measurement (hex, as the schema asks)
BUDGET, BEST, NEXT = 50_000, 40_000, 45_000


class Failed(Exception):
    pass


def call(method, path, body=None, timeout=15):
    data = json.dumps(body).encode() if body is not None else (b"" if method == "POST" else None)
    req = urllib.request.Request(BASE + path, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode()
            return r.status, (json.loads(text) if text.strip() else {})
    except urllib.error.HTTPError as e:
        text = e.read().decode()
        try:
            return e.code, json.loads(text)
        except ValueError:
            return e.code, {"error": text[:300]}


def expect(status, method, path, body=None):
    got, out = call(method, path, body)
    if got != status:
        raise Failed(f"{method} {path}: HTTP {got}, want {status}: {json.dumps(out)[:300]}")
    return out


def request(facts=True):
    return {"requester": f"service-check-{int(time.time())}", "budgetMinor": BUDGET, "currency": "INR",
            "spec": {"jobSha256": H, "measurements": [M]},
            "facts": {"measurementsGiven": facts, "jobHashGiven": True}}


def quoted(pool):
    """Opens a request and lands both quotes inside its window; None when one was late."""
    rid = expect(201, "POST", "/fr07-run/requests", request())["id"]
    quotes = [(71, BEST), (72, NEXT)]
    futures = [pool.submit(call, "POST", f"/requests/{rid}/quotes", {"providerId": p, "priceMinor": price, "latencyMicros": 2_000})
               for p, price in quotes]
    codes = [f.result()[0] for f in futures]
    if any(c == 409 for c in codes):
        return None
    if codes != [202, 202]:
        raise Failed(f"quotes on request {rid}: HTTP {codes}")
    return rid


def main():
    pf = subprocess.Popen(["kubectl", "-n", "core-platform", "port-forward", "svc/exchange-svc", f"{PORT}:8089"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    t0 = time.time()
    try:
        for _ in range(60):
            try:
                if call("GET", "")[0] == 200:
                    break
            except OSError:
                pass
            time.sleep(0.5)
        packs = expect(200, "GET", "")["packs"]
        if "fr07-run" not in packs:
            raise Failed(f"fr07-run not served: {packs}")
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            for attempt in range(1, 6):
                rid = quoted(pool)
                if rid is not None:
                    break
            else:
                raise Failed("a quote missed the 50 ms window five times")
        print(f"  request {rid}: two quotes inside the window (attempt {attempt})")
        closes = expect(200, "GET", f"/requests/{rid}")["closesAtMs"]
        time.sleep(max(0.0, closes / 1000 - time.time() + 0.05))
        v = expect(200, "POST", f"/requests/{rid}/award")
        if v.get("state") != "AWARDED" or v["ranking"][0]["providerId"] != 71:
            raise Failed(f"award: {json.dumps(v)[:300]}")
        print(f"  awarded to provider 71 at {BEST} over 72 at {NEXT}")
        v = expect(200, "POST", f"/requests/{rid}/execute")
        if v.get("state") != "EXECUTED" or v["escrow"]["heldMinor"] != BUDGET:
            raise Failed(f"execute: {json.dumps(v)[:300]}")
        print(f"  executed: {BUDGET} held in escrow")
        expect(422, "POST", f"/requests/{rid}/sim/attestations",
               [{"type": "RESULT", "issuer": "provider:71", "claims": {"resultSha256": R, "jobSha256": H}}])
        print("  a proof without the TEE quote: refused")
        v = expect(200, "POST", f"/requests/{rid}/sim/attestations", [
            {"type": "TEE_QUOTE", "issuer": "attestation:trustee", "claims": {"tee": "TDX", "measurement": M, "reportData": R}},
            {"type": "RESULT", "issuer": "provider:71", "claims": {"resultSha256": R, "jobSha256": H}}])
        e = v.get("escrow") or {}
        if v.get("state") != "FULFILLED" or e.get("releasedMinor") != BEST or e.get("refundedMinor") != BUDGET - BEST:
            raise Failed(f"fulfil: {json.dumps(v)[:300]}")
        print(f"  fulfilled: {BEST} to the provider, {BUDGET - BEST} refunded")
        expect(200, "GET", "/fr07-run/providers/71")
        out = expect(422, "POST", "/fr07-run/requests", request(facts=False))
        if "NO_MEASUREMENTS" not in [f.get("code") for f in out.get("findings", [])]:
            raise Failed(f"eligibility: {json.dumps(out)[:300]}")
        expect(404, "POST", "/fr99-none/requests", request())
        print(f"  service exchange: ok (standing recorded, eligibility rule refuses, unknown pack 404; {time.time() - t0:.1f}s)")
    except (Failed, KeyError, TypeError, IndexError, OSError) as ex:
        print(f"  service exchange: FAILED - {ex!r}" if not isinstance(ex, Failed) else f"  service exchange: FAILED - {ex}")
        sys.exit(1)
    finally:
        pf.terminate()


if __name__ == "__main__":
    main()
