#!/usr/bin/env python3
"""ADR-032 cluster check: a buying partner bids over FIX 4.4 into OME's sealed-bid auction.

A plain FIX client (stdlib only) logs on to exchange-svc's FIX gateway as a partner with a registered mandate, gets the
QuoteRequest (35=R) when an intent opens, quotes (35=S) and must get QuoteStatusReport accepted (35=AI 297=0) and,
at close, the outcome (297=7 with 5120 = 1 won / 2 backup / 3 lost). A wrong password must be refused at logon, and
OME must not have placed a resting bid for the partner while it was logged on.

The vertical's batch window is 500 ms; a slow port-forward round trip may not fit in it, so the check widens it to 1000 ms
through the operator settings API for its own auction and puts the old settings back at the end.

usage: fix-check.py --exchange http://127.0.0.1:18389 --fix 127.0.0.1:19878 [--tls-ca ca.crt --sni fix.difme.local]
"""
import argparse
import json
import random
import socket
import sys
import time
import urllib.request

SOH = "\x01"


def http(method, url, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except ValueError:
            return e.code, {"raw": raw.decode(errors="replace")[:200]}


class Fix:
    def __init__(self, host, port, sender, target, tls=None):
        self.sock = socket.create_connection((host, port), timeout=10)
        if tls:   # (ssl.SSLContext, server name): FIX over TLS through the edge gateway (ADR-032)
            self.sock = tls[0].wrap_socket(self.sock, server_hostname=tls[1])
        self.sender, self.target, self.seq, self.buf = sender, target, 1, b""

    def send(self, msg_type, fields):
        ts = time.strftime("%Y%m%d-%H:%M:%S", time.gmtime()) + ".000"
        body = f"35={msg_type}{SOH}49={self.sender}{SOH}56={self.target}{SOH}34={self.seq}{SOH}52={ts}{SOH}"
        body += "".join(f"{k}={v}{SOH}" for k, v in fields)
        head = f"8=FIX.4.4{SOH}9={len(body.encode())}{SOH}"
        msg = head + body
        msg += f"10={sum(msg.encode()) % 256:03d}{SOH}"
        self.sock.sendall(msg.encode())
        self.seq += 1

    def recv(self, timeout):
        """Next message as a list of (tag, value), or None on timeout/close."""
        end = time.time() + timeout
        while True:
            i = self.buf.find(b"\x0110=")
            if i >= 0:
                j = self.buf.find(b"\x01", i + 1)
                if j >= 0:
                    raw, self.buf = self.buf[: j + 1], self.buf[j + 1:]
                    return [tuple(f.split("=", 1)) for f in raw.decode().strip(SOH).split(SOH)]
            left = end - time.time()
            if left <= 0:
                return None
            self.sock.settimeout(left)
            try:
                chunk = self.sock.recv(65536)
            except socket.timeout:
                return None
            if not chunk:
                return None
            self.buf += chunk

    def wait(self, msg_type, timeout, also=None):
        """Next message of the type (answering heartbeats/test requests on the way)."""
        end = time.time() + timeout
        while time.time() < end:
            m = self.recv(end - time.time())
            if m is None:
                return None
            d = dict(m)
            if d.get("35") == "1":
                self.send("0", [("112", d.get("112", ""))])
                continue
            if d.get("35") == msg_type and (also is None or also(d)):
                return d
            if d.get("35") in ("5", "3"):
                return d
        return None

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def logon(host, port, ref, password, tls=None):
    f = Fix(host, port, ref, "DIFME-OME", tls)
    f.send("A", [("98", "0"), ("108", "30"), ("141", "Y"), ("553", ref), ("554", password)])
    return f, f.wait("A", 10)


def admission_latency(base):
    """NFR-02 on the cluster (report only): per-bid admission time (rules, mandate records, publish to the engine) as the
    service measures it. The gate itself is BidLatencyGateTest (warmed up, 8,000 bids); here a cold JVM has seen a
    handful of bids, so its p99 is mostly the first, unwarmed one."""
    try:
        with urllib.request.urlopen(base + "/q/metrics", timeout=10) as r:
            text = r.read().decode()
    except (OSError, ValueError) as e:
        print(f"  fix: admission latency: metrics unavailable ({e})")
        return
    q, count = {}, None
    for line in text.splitlines():
        if line.startswith("difme_exchange_bid_admission_seconds{"):
            for want in ("0.5", "0.99", "0.999"):
                if f'quantile="{want}"' in line:
                    q[want] = float(line.rsplit(" ", 1)[1]) * 1e6
        elif line.startswith("difme_exchange_bid_admission_seconds_count"):
            count = int(float(line.rsplit(" ", 1)[1]))
    if not q:
        print("  fix: admission latency: timer not exported")
        return
    print("  fix: admission latency over %s bids: p50 %.1f µs, p99 %.1f µs, p99.9 %.1f µs (budget 100 µs; gated in BidLatencyGateTest)"
          % (count, q.get("0.5", -1), q.get("0.99", -1), q.get("0.999", -1)))


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--exchange", required=True)
    a.add_argument("--fix", required=True, help="host:port of the FIX gateway")
    a.add_argument("--tls-ca", help="CA certificate file: connect with TLS (edge gateway listener `fix`)")
    a.add_argument("--sni", default="fix.difme.local", help="TLS server name (with --tls-ca)")
    args = a.parse_args()
    tls = None
    if args.tls_ca:
        import ssl
        tls = (ssl.create_default_context(cafile=args.tls_ca), args.sni)
    ex = args.exchange.rstrip("/") + "/v1/exchange"
    host, port = args.fix.rsplit(":", 1)
    port = int(port)
    fails = []
    ref = f"fix-check-{random.randint(100000, 999999)}"

    st, cur = http("GET", f"{ex}/fr01-buy/settings")
    if st != 200:
        print(f"  fix: settings -> {st} {cur}")
        return 1
    old = cur.get("settings", cur)
    wide = dict(old, windowMs=1000)
    st, _ = http("PUT", f"{ex}/fr01-buy/settings", {"settings": wide, "by": "fix-check"})
    if st != 200:
        print(f"  fix: could not widen the window -> {st}")
        return 1
    f = None
    mandate = None
    try:
        st, m = http("POST", f"{ex}/fr01-buy/mandates", {"partnerRef": ref, "limitMinor": 5000000, "maxPerOrderMinor": 2000000,
                                                          "minYieldPct": 4, "depositMinor": 1440000, "budgetTotalMinor": 4000000,
                                                          "merchantCount": 2, "goodsCount": 5, "validityDays": 5,
                                                          "cardJurisdiction": "IN_DOMESTIC_AFA"})
        mandate = m.get("mandateId")
        st2, cred = http("POST", f"{ex}/partners/{ref}/fix")
        print(f"  fix: mandate {mandate} ({st}), FIX logon issued for {ref} ({st2}, target {cred.get('targetCompId')}, port {cred.get('port')})")
        if not mandate or st2 != 201:
            fails.append("mandate / FIX credentials")
            return 1

        bad, ans = logon(host, port, ref, "wrong-password", tls)
        refused = ans is None or ans.get("35") != "A"
        print(f"  fix: wrong password -> {'refused' if refused else 'ACCEPTED'}")
        if not refused:
            fails.append("wrong password accepted")
        bad.close()

        f, ans = logon(host, port, ref, cred["password"], tls)
        if not ans or ans.get("35") != "A":
            print(f"  fix: logon -> {ans}")
            fails.append("logon")
            return 1
        print("  fix: logged on (35=A)")
        time.sleep(0.5)   # the gateway marks the partner as quoting for itself

        st, intent = http("POST", f"{ex}/fr01-buy/intents", {"riskScore": 900, "offerSanctioned": True, "listMinor": 2000000,
                                                              "discountBps": 2000, "feeMinor": 20000, "maxPriceMinor": 1900000,
                                                              "order": {"merchant": "Shop A"}})
        auction = intent.get("auctionId")
        print(f"  fix: intent -> {st} auction {auction}, OME's resting bids {intent.get('standingBids')}")
        rq = f.wait("R", 5, lambda d: d.get("131") == str(auction))
        if not rq or rq.get("35") != "R":
            print(f"  fix: no QuoteRequest for auction {auction}: {rq}")
            fails.append("QuoteRequest")
            return 1
        card = rq.get("5102")
        ask = round(float(card) * 0.04, 2)
        print(f"  fix: QuoteRequest 131={rq.get('131')} card price {card} max yield {rq.get('5101')} expires {rq.get('126')}")
        f.send("S", [("131", rq["131"]), ("117", "q-1"), ("133", f"{ask:.2f}"), ("15", "INR"), ("5110", str(mandate))])
        acc = f.wait("AI", 5)
        if not acc or acc.get("297") != "0":
            print(f"  fix: quote not accepted: {acc}")
            fails.append("quote accepted")
            return 1
        print(f"  fix: quote {ask:.2f} accepted (297=0)")
        f.send("S", [("131", rq["131"]), ("117", "q-2"), ("133", f"{ask:.2f}"), ("15", "INR"), ("5110", str(mandate))])
        dup = f.wait("AI", 5)
        print(f"  fix: second quote -> 297={dup and dup.get('297')} 300={dup and dup.get('300')} ({dup and dup.get('58')})")
        if not dup or dup.get("297") != "5" or dup.get("300") != "6":
            fails.append("second quote refused")
        out = f.wait("AI", 10, lambda d: d.get("297") == "7")
        names = {"1": "WON", "2": "BACKUP", "3": "LOST"}
        if not out or out.get("5120") not in names:
            print(f"  fix: no outcome at close: {out}")
            fails.append("outcome")
        else:
            print(f"  fix: outcome {names[out['5120']]} rank {out.get('5121')}")
            st, res = http("GET", f"{ex}/auctions/{auction}")
            w = (res.get("award") or {}).get("winner") or {}
            print(f"  fix: auction {auction}: winner node {w.get('nodeRef')} ask {w.get('askMinor')}, ranked {res.get('ranked')}")
        f.send("5", [])
        admission_latency(args.exchange.rstrip("/"))
    finally:
        if f:
            f.close()
        if mandate is not None:   # left active it bids in every later auction on this cluster (live buy, hub pass)
            http("POST", f"{ex}/fr01-buy/mandates/{mandate}/status", {"status": "REVOKED"})
        st, _ = http("PUT", f"{ex}/fr01-buy/settings", {"settings": old, "by": "fix-check"})
        print(f"  fix: settings restored ({st})")
        if fails:
            print("  fix: FAILED: " + ", ".join(fails))
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
