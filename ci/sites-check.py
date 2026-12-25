#!/usr/bin/env python3
"""ADR-028, scenario C emulated (ci/sites/up.sh): what was only on paper about two real sites, checked.

  bgp      the router has a session with the cluster and a /32 per service, and reaches the service by it; the route goes
           when the service goes, and when the announcer stops, and comes back.
  crossing cloud pods reach the three on-premises services by the names they already use, over the mesh; 20 MB arrive
           whole, so packets of full size pass the tunnel.
  sealed   between the sites nothing travels but the WireGuard port.
  cut      with the tunnel down the cloud's calls fail and the site goes on; joined again they work, with the time taken.

One line per check; exit 1 if any fails."""
import subprocess
import sys
import time

NAMES = {"keycloak.security:8080": "onprem-keycloak", "attestation-verifier.security:8443": "onprem-attestation-verifier",
         "quarkus-cmd-svc.core-platform:8080": "onprem-quarkus-cmd-svc", "quarkus-cmd-svc.core-platform:9000": "onprem-quarkus-cmd-svc-grpc"}
failed = []


def sh(*a, timeout=90):
    try:
        p = subprocess.run(a, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return 124, "", "timeout"
    return p.returncode, p.stdout, p.stderr.strip()


def say(name, ok, detail=""):
    print(f"  {name}: {'ok' if ok else 'FAILED'}{' (' + detail + ')' if detail else ''}", flush=True)
    if not ok:
        failed.append(name)


def until(what, seconds):
    """Seconds until what() holds, or None."""
    start = time.time()
    while time.time() - start < seconds:
        if what():
            return time.time() - start
        time.sleep(1)
    return None


def onprem(*a):
    return sh("kubectl", "--context", "k3d-onprem", *a)


def routes():
    return sh("docker", "exec", "router", "ip", "route", "show", "proto", "bgp")[1]


def cloud(path, seconds=5):
    return sh("kubectl", "--context", "k3d-cloud", "-n", "core-platform", "exec", "caller", "--", "wget", "-qO-", "-T", str(seconds), f"http://{path}")


def crosses(name="keycloak.security:8080"):
    return f"Name: {NAMES[name]}\n" in cloud(name)[1]


def bgp():
    vip = onprem("-n", "security", "get", "svc", "edge", "-o", "jsonpath={.status.loadBalancer.ingress[0].ip}")[1]
    learned = until(lambda: any(r.startswith(vip + " ") for r in routes().splitlines()), 90) if vip else None
    say("bgp: service address announced to the site router", learned is not None, vip or "no address")
    here = lambda: "Name: onprem-keycloak" in sh("docker", "exec", "router", "wget", "-qO-", "-T", "5", f"http://{vip}/")[1]   # noqa: E731
    say("bgp: the router reaches the service by it", until(here, 30) is not None)
    onprem("-n", "ingress-system", "patch", "ds", "metallb-speaker", "-p", '{"spec":{"template":{"spec":{"nodeSelector":{"difme/none":"x"}}}}}')
    gone = until(lambda: vip + " " not in routes(), 90)
    say("bgp: route withdrawn when the announcer stops", gone is not None, f"{gone:.0f} s" if gone is not None else "")
    onprem("-n", "ingress-system", "patch", "ds", "metallb-speaker", "--type=json", "-p", '[{"op":"remove","path":"/spec/template/spec/nodeSelector/difme~1none"}]')
    back = until(lambda: vip + " " in routes() and here(), 180)
    say("bgp: and back with it", back is not None, f"{back:.0f} s" if back is not None else "")
    onprem("-n", "security", "delete", "svc", "edge")
    say("bgp: route withdrawn with its service", until(lambda: vip + " " not in routes(), 30) is not None)


def crossing():
    for name in NAMES:
        t = until(lambda: crosses(name), 60)   # noqa: B023
        say(f"crossing: {name} from a cloud pod", t is not None, "" if t is not None else cloud(name)[2][:200])
    start = time.time()
    n = len(cloud("keycloak.security:8080/data?size=20&unit=MB", 40)[1])
    say("crossing: 20 MB arrive whole", n >= 20_000_000, f"{n} bytes in {time.time() - start:.1f} s")


def sealed():
    pid = sh("docker", "inspect", "-f", "{{.State.Pid}}", "gateway")[1].strip()
    dev = sh("docker", "exec", "gateway", "sh", "-c", "ip -o -4 addr | awk '/203.0.113.20/{print $2}'")[1].strip()
    dump = lambda f: subprocess.Popen(["sudo", "nsenter", "-t", pid, "-n", "timeout", "12", "tcpdump", "-lnq", "-i", dev, f],   # noqa: E731
                                      stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    tunnel, other = dump("udp port 51820"), dump("not udp port 51820 and (net 10.0.0.0/8 or src host 203.0.113.10 or src host 203.0.113.20) and not arp")
    time.sleep(2)
    for _ in range(5):
        crosses()
    # tcpdump ends its output with an empty line when it is stopped
    inside, out = ([x for x in d.communicate()[0].splitlines() if x.strip()] for d in (tunnel, other))
    say("sealed: only the WireGuard port between the sites", len(inside) >= 10 and not out, f"{len(inside)} packets in it, {len(out)} beside it" + "".join("; " + x[:120] for x in out[:3]))


def cut():
    sh("docker", "exec", "router", "wg-quick", "down", "wg0")
    say("cut: cloud calls fail while the tunnel is down", not crosses())
    code, out, _ = onprem("-n", "security", "get", "deploy", "keycloak", "-o", "jsonpath={.status.readyReplicas}")
    local = onprem("get", "--raw", "/api/v1/namespaces/security/services/keycloak-x:http/proxy/")[1]
    say("cut: the site goes on by itself", code == 0 and out == "1" and "onprem-keycloak" in local)
    time.sleep(20)
    sh("docker", "exec", "router", "wg-quick", "up", "wg0")
    back = until(crosses, 180)
    say("cut: joined again", back is not None, f"{back:.0f} s" if back is not None else "")


for check in (bgp, crossing, sealed, cut):
    try:
        check()
    except Exception as e:   # noqa: BLE001 - a broken check is a failed one, and the others still run
        say(check.__name__, False, repr(e)[:200])
sys.exit(1 if failed else 0)
