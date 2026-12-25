#!/usr/bin/env python3
"""A payment made on a phone without a network, on the cluster (ADR-016). A phone (edge/phone-sim: the app's own core, with a
simulated secure chip) runs as a pod and reaches the hub by QUIC, as phones do. The bank's side (linking, setting money
aside) goes to cmd-svc directly; that customers reach it only signed in is ci/bank-check.py's part.
  1. The phone is linked; before money is set aside it has no rights and can pay nothing.
  2. INR 200 is set aside, the phone learns of it at a sync, pays INR 125 offline, and cannot pay another INR 125.
  3. It syncs: the hub and core take the payment; later the phone hears that the ledger moved it (with the streaming
     profile), and the bank has INR 75 left in reserve for it.
  4. Removed, the phone is not answered any more.
Exit 1 on a failed check. Needs kubectl; the hub, core and streaming profiles."""
import base64
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

PORT, NS, RUN = 18409, "phone-check", str(int(time.time()))
IMAGE = "ghcr.io/pratikmohanty1994-ui/difme-phone-sim:0.1.0"
CUSTOMER, DEVICE = f"phone-check-{RUN}", f"phone-sim-{RUN}"
fails = []


def kubectl(*args, stdin=None):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True, input=stdin, timeout=180)


def check(name, ok, detail=""):
    print(f"  phone: {name}: " + ("ok" if ok else f"FAILED {str(detail)[:400]}"), flush=True)
    if not ok:
        fails.append(name)
    return ok


def uuid7():
    r = uuid.uuid4().hex
    return str(uuid.UUID(f"{int(time.time() * 1000):012x}7{r[13:16]}8{r[17:]}"))


def bank(method, path="", body=None, key=None):
    headers = {"Content-Type": "application/json", **({"Idempotency-Key": key} if key else {})}
    q = urllib.request.Request(f"http://127.0.0.1:{PORT}/internal/wallets/{CUSTOMER}/devices{path}",
                               None if body is None else json.dumps(body).encode(), headers, method=method)
    for _ in range(20):
        try:
            with urllib.request.urlopen(q, timeout=30) as r:
                text = r.read()
                return r.status, json.loads(text) if text else {}
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode()[:300]
        except OSError as e:
            why = e
            time.sleep(1)   # the port-forward is not up yet
    return 0, str(why)


def ledger(command):
    r = kubectl("-n", "database-tier", "exec", "tigerbeetle-0", "-c", "tigerbeetle", "--", "/tigerbeetle", "repl", "--cluster=0",
                "--addresses=3000", f"--command={command}")
    return (r.stdout + r.stderr).strip()


class Phone:
    """The pod, attached to: a command a line, an answer a line."""

    def __init__(self, ca):
        kubectl("create", "namespace", NS)
        kubectl("label", "namespace", NS, "pod-security.kubernetes.io/enforce=restricted",
                "difme/workload-type=edge", "--overwrite")   # the hub admits only labelled namespaces (generate-default-deny.yaml)
        pod = {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": DEVICE, "namespace": NS, "labels": {"difme/team": "edge", "business.metric": "cluster-check"}},
               "spec": {"restartPolicy": "Never", "automountServiceAccountToken": False,
                        "securityContext": {"runAsNonRoot": True, "runAsUser": 65532, "seccompProfile": {"type": "RuntimeDefault"}},
                        "containers": [{"name": "phone", "image": IMAGE, "stdin": True,
                                        "env": [{"name": "HUB_ADDR", "value": "quinn-hub.quinn-hub.svc:4443"}, {"name": "HUB_CA_PEM", "value": ca},
                                                {"name": "DEVICE_ID", "value": DEVICE}],
                                        "resources": {"requests": {"cpu": "20m", "memory": "64Mi"}, "limits": {"memory": "256Mi"}},
                                        "securityContext": {"allowPrivilegeEscalation": False, "readOnlyRootFilesystem": True, "capabilities": {"drop": ["ALL"]}}}]}}
        made = kubectl("apply", "-f", "-", stdin=json.dumps(pod))
        ready = kubectl("-n", NS, "wait", "--for=condition=Ready", f"pod/{DEVICE}", "--timeout=150s")
        if ready.returncode:
            events = kubectl("-n", NS, "get", "events", "--sort-by=.lastTimestamp").stdout[-600:]
            sys.exit(f"  phone: FAILED (the pod did not start) {made.stderr[:300]} {ready.stderr[:200]}\n{events}")
        self.io = subprocess.Popen(["kubectl", "-n", NS, "attach", "-i", "-q", DEVICE], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                   stderr=subprocess.DEVNULL, text=True, bufsize=1)

    def __call__(self, command):
        self.io.stdin.write(command + "\n")
        self.io.stdin.flush()
        while line := self.io.stdout.readline():
            if line.startswith("{"):
                return json.loads(line)
        sys.exit(f"  phone: FAILED (the phone ended at '{command}') " + kubectl("-n", NS, "logs", DEVICE, "--tail=5").stdout[-400:])

    def sync(self):
        r = self("sync")
        return r, r.get("error") or r.get("lastError") or r.get("catchUpError")


def run(streaming):
    ca = json.loads(kubectl("-n", "quinn-hub", "get", "secret", "quinn-hub-tls", "-o", "json").stdout)["data"]["ca.crt"]
    phone = Phone(base64.b64decode(ca).decode())
    me = phone("register")
    s, linked = bank("POST", body={"device_id": me["device"], "public_key": me["key"]})
    if not check("linked by the bank", s == 201, f"{s} {linked}"):
        return
    account = linked["account_id"]
    phone(f"link {account}")
    _, why = phone.sync()
    shop = str(uuid.uuid4())
    refused = phone(f"pay {shop} 100")
    check("the hub answers it; no rights before money is set aside", not why and "error" in refused, f"{why} {refused}")

    till = str(uuid.uuid4())
    of = lambda a: uuid.UUID(a).int  # noqa: E731 - the ledger's ids are numbers
    said = ledger(f"create_accounts id={of(till)} code=10 ledger=1, id={of(shop)} code=10 ledger=1;")
    said += ledger(f"create_transfers id={of(uuid7())} debit_account_id={of(till)} credit_account_id={of(account)} amount=50000 ledger=1 code=1;")
    s, r = bank("POST", f"/{DEVICE}/offline", {"amount_minor": 20000}, uuid7())
    check("INR 200 set aside", s == 201, f"{s} {r} {said[-300:]}")
    _, why = phone.sync()
    st = phone("status")
    check("the phone has the rights and shows the balance", not why and (st["rightsAvailable"], st["ledgerBalance"]) == (20000, 30000), f"{why} {st}")

    paid = phone(f"pay {shop} 12500")
    over = phone(f"pay {shop} 12500")
    check("pays offline, and not more than it holds", paid.get("status") == "PENDING" and "error" in over, f"{paid} {over}")
    r, why = phone.sync()
    check("the hub and core take the payment", r.get("accepted") == 1 and not why, r)
    if streaming:
        start, now = time.time(), {}
        while time.time() - start < 180:
            _, why = phone.sync()
            now = next((p for p in phone("status")["payments"] if p["id"] == paid.get("id")), {})
            if now.get("status") in ("SETTLED", "REFUSED"):
                break
            time.sleep(5)
        check(f"hears that the ledger moved it ({time.time() - start:.0f} s)", now.get("status") == "SETTLED", f"{now} {why}")
        s, r = bank("GET")
        left = r["devices"][0]["offline_minor"] if s == 200 and r["devices"] else r
        check("INR 75 left in reserve at the bank and on the phone", (left, phone("status")["rightsAvailable"]) == (7500, 7500), f"{left} {phone('status')['rightsAvailable']}")

    s, r = bank("DELETE", f"/{DEVICE}")
    _, why = phone.sync()
    check("removed: not answered any more", s in (200, 204) and "does not know this phone" in str(why), f"{s} {r} {why}")


def main():
    pf = subprocess.Popen(["kubectl", "-n", "core-platform", "port-forward", "svc/quarkus-cmd-svc", f"{PORT}:8080"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        run(kubectl("-n", "streaming", "get", "kafkaconnector", "core-outbox").returncode == 0)
    finally:
        pf.terminate()
        kubectl("delete", "namespace", NS, "--wait=false", "--ignore-not-found")
    if fails:
        for ns, what in (("quinn-hub", "statefulset/quinn-hub"), ("core-platform", "deploy/quarkus-cmd-svc"), ("core-platform", "deploy/rehydration-svc")):
            log = kubectl("-n", ns, "logs", what, "--tail=300", "--all-containers").stdout
            print("\n".join(f"    {what}: {line[:300]}" for line in log.splitlines() if any(w in line for w in ("ERROR", "WARN", "refused", "Caused by")))[-2500:])
        sys.exit("  phone: FAILED: " + ", ".join(fails))


if __name__ == "__main__":
    main()
