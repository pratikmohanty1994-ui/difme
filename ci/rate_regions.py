"""The rate limiter in three regions (ADR-002), over its API: counts reach the other regions, a cut region goes on alone
and overshoots by no more than its bound, and after the cut all agree again. The caller says how to reach and to cut."""
import concurrent.futures
import json
import time
import urllib.request

LIMIT = 100        # scope "payments"
WINDOW_MS = 60_000  # the limiters run with DIFME_RATE_WINDOW=PT60S


class Failed(Exception):
    pass


def check(urls, cut, heal, subject):
    """urls: region -> base URL; cut()/heal(): separate region c from a and b, and join them again."""
    at = int(time.time() * 1000) // WINDOW_MS * WINDOW_MS   # the start of one window, for every call

    def acquire(region):
        body = json.dumps({"subject": subject, "scope": "payments", "eventTimeMs": at}).encode()
        q = urllib.request.Request(urls[region] + "/v1/acquire", body, {"Content-Type": "application/json"})
        with urllib.request.urlopen(q, timeout=10) as r:
            return json.load(r)

    def burst(region, n):
        with concurrent.futures.ThreadPoolExecutor(8) as x:
            return sum(d["allowed"] for d in x.map(lambda _: acquire(region), range(n)))

    def refused_in(region, seconds):
        """Seconds until a region that took nothing itself refuses. Its probes count, so it is asked rarely."""
        start = time.time()
        while time.time() - start < seconds:
            if not acquire(region)["allowed"]:
                return time.time() - start
            time.sleep(0.5)
        raise Failed(f"region {region} still admits {seconds} s after the limit was used up elsewhere")

    # what a and b count, c knows
    if burst("a", 40) != 40 or burst("b", 30) != 30:
        raise Failed("an acquire under the limit was refused")
    end = time.time() + 15
    while (seen := acquire("c"))["allowed"] and seen["current"] < 71 and time.time() < end:
        time.sleep(0.5)
    used = seen["current"]
    if used < 71 or used > 100:
        raise Failed(f"c counts {used} after 40 in a and 30 in b")
    time.sleep(1.5)
    left = LIMIT - used

    cut()
    alone = {"c": burst("c", LIMIT), "a": burst("a", LIMIT)}
    if alone != {"c": left, "a": left}:
        raise Failed(f"cut off with {left} left, the two sides admitted {alone}")
    time.sleep(1.5)                 # what is on its way between regions can be admitted twice: a few milliseconds' worth
    took = refused_in("b", 15)      # a and b still hear each other
    heal()
    time.sleep(3)
    counts = {r: acquire(r) for r in urls}
    if any(d["allowed"] for d in counts.values()) or {d["current"] for d in counts.values()} != {LIMIT + left}:
        raise Failed(f"after the cut: {counts}, want {LIMIT + left} everywhere")
    return (f"40 + 30 in a and b were seen in c; cut off with {left} left, both sides admitted {left} more and b refused "
            f"after {took:.1f} s; joined again, all three count {LIMIT + left} and refuse")
