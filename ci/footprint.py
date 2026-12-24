#!/usr/bin/env python3
"""What each of our services costs, kept per cluster run and held against the run before (ADR-012).

  footprint.py record <point> <file>     memory and start-up time of every service of ours now, under this point of the run
                                         (the profiles so far, "base,core": only equal points can be compared)
  footprint.py payments <measure.txt> <file>    throughput and latency from ci/measure.sh
  footprint.py compare <file> <old file>...     prints what changed against the newest old file that has the same point

A change is named, never fatal: a shared runner's timings vary, so it asks for a look rather than stopping the run.
"""
import datetime, json, os, re, subprocess, sys

OURS = re.compile(r"^ghcr\.io/pratikmohanty1994-ui/difme-")
# (what, unit, share, least absolute change) from which a change is worth a line
LIMITS = {"memoryMi": ("memory", "Mi", 0.20, 25), "startS": ("start-up", "s", 0.50, 10),
          "perSecond": ("payments accepted per second", "/s", 0.10, 1), "p99Ms": ("p99 latency", "ms", 0.30, 50)}


def load(path):
    try:
        with open(path) as f: return json.load(f)
    except (OSError, ValueError): return {}


def save(path, point, name, values):
    d = load(path)
    d.setdefault(point, {}).setdefault(name, {}).update(values)
    with open(path, "w") as f: json.dump(d, f, indent=1, sort_keys=True)


def when(t): return datetime.datetime.fromisoformat(t.replace("Z", "+00:00"))


def services(pods, top):
    """app -> memory of its largest pod, and the longest start-up (container started -> pod ready) among its pods."""
    used = {tuple(l.split()[:2]): l.split()[3] for l in top.splitlines() if len(l.split()) >= 4}
    out = {}
    for p in pods["items"]:
        meta, status = p["metadata"], p["status"]
        main = p["spec"]["containers"][0]
        ready = next((c for c in status.get("conditions", []) if c["type"] == "Ready" and c["status"] == "True"), None)
        started = next((c["state"]["running"]["startedAt"] for c in status.get("containerStatuses", []) if c["name"] == main["name"] and "running" in c["state"]), None)
        if not OURS.match(main["image"]) or any(o["kind"] == "Job" for o in meta.get("ownerReferences", [])) or not ready or not started: continue
        s = out.setdefault(f'{meta["namespace"]}/{meta.get("labels", {}).get("app", main["name"])}', {"memoryMi": 0, "startS": 0})
        mi = used.get((meta["namespace"], meta["name"]), "0Mi")
        s["memoryMi"] = max(s["memoryMi"], int(re.sub(r"\D", "", mi)) * (1024 if mi.endswith("Gi") else 1))
        s["startS"] = max(s["startS"], int((when(ready["lastTransitionTime"]) - when(started)).total_seconds()))
    return out


def payments(text):
    """What was accepted (202), not what was offered: the load is a fixed rate."""
    rate = re.search(r"^\{ status:202 \}\.*:\s+\d+\s+([\d.]+)/s", text, re.M)
    p99 = re.search(r"phase:steady \}\.*:.*?p\(99\)=([\d.]+)(ms|s|µs)", text) or re.search(r"^http_req_duration.*?p\(99\)=([\d.]+)(ms|s|µs)", text, re.M)
    if not rate or not p99: raise SystemExit("footprint: no result in the payment measurement")
    return {"perSecond": round(float(rate[1]), 1), "p99Ms": round(float(p99[1]) * {"s": 1000, "ms": 1, "µs": 0.001}[p99[2]], 1)}


def compare(now, olds):
    """Lines to print, and those that ask for a look."""
    lines, look = [], []
    for point, names in now.items():
        old = next((o[point] for o in olds if point in o), None)
        if old is None:
            lines.append(f"{point}: nothing to compare with yet")
            continue
        for name, values in sorted(names.items()):
            for k, v in values.items():
                before = old.get(name, {}).get(k)
                what, unit, share, least = LIMITS[k]
                if not before or abs(v - before) < least or abs(v - before) / before < share: continue
                worse = v < before if k == "perSecond" else v > before
                lines.append(f"{'worse ' if worse else 'better'} {name}: {what} {before:g} → {v:g} {unit}   ({point})")
                if worse: look.append(lines[-1])
        gone = sorted(set(old) - set(names))
        lines.append(f"{point}: {len(names)} compared" + (f", not there now: {', '.join(gone)}" if gone else ""))
    return lines, look


if __name__ == "__main__":
    if sys.argv[1:2] == ["record"] and len(sys.argv) == 4:
        k = lambda *a: subprocess.run(["kubectl", *a], capture_output=True, text=True, timeout=60, check=True).stdout
        found = services(json.loads(k("get", "pods", "-A", "-o", "json")), k("top", "pods", "-A", "--no-headers"))
        for name, values in found.items(): save(sys.argv[3], sys.argv[2], name, values)
        for name, v in sorted(found.items(), key=lambda x: -x[1]["memoryMi"]): print(f'  {v["memoryMi"]:5} Mi  ready in {v["startS"]:4} s  {name}')
    elif sys.argv[1:2] == ["payments"] and len(sys.argv) == 4:
        with open(sys.argv[2]) as f: v = payments(f.read())
        d = load(sys.argv[3])
        save(sys.argv[3], max(d, key=len, default="") + " payments", "payments", v)
        print(f"  {v['perSecond']} payments/s, p99 {v['p99Ms']} ms")
    elif sys.argv[1:2] == ["compare"] and len(sys.argv) >= 3:
        lines, look = compare(load(sys.argv[2]), [load(p) for p in sys.argv[3:]])
        print("\n".join(lines))
        if os.environ.get("GITHUB_ACTIONS"):
            for l in look: print(f"::warning title=footprint::{l}")
    else: raise SystemExit(__doc__)
