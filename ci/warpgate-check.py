#!/usr/bin/env python3
"""Operators' access through Warpgate on the cluster (ADR-001): two staff members sign in through the edge at Keycloak and
open the payments database with psql, each approving it in their (scripted) browser. One reads and cannot write or use the
admin login; after leaving their group they reach nothing. Needs kubectl, curl and psql.

usage: warpgate-check.py --id 127.0.0.1:<port> --access 127.0.0.1:<port> --db 127.0.0.1:<port>   (forwarded edge ports)
"""
import argparse, json, os, re, select, subprocess, sys, time
from edge_staff import CA, ID, Staff as Member, curl, open_edge

ap = argparse.ArgumentParser()
for a in ("id", "access", "db"):
    ap.add_argument("--" + a, required=True)
args = ap.parse_args()
WG = "https://access.difme.local:8888"
failed = False


def check(what, good, seen=""):
    global failed
    failed |= not good
    print(f"  operator access: {'ok' if good else 'FAILED'} ({what}{'' if good else ': ' + str(seen)[:200]})", flush=True)
    return good


class Staff(Member):
    def sign_in(self):
        if os.path.exists(self.jar): os.remove(self.jar)
        for _ in range(12):   # the cluster's DNS learns Keycloak's edge name up to two minutes after Warpgate is ready
            s, _, t = curl(f"{WG}/@warpgate/api/sso/providers/difme/start", jar=self.jar)
            if s != 500 or "provider discovery" not in t: break
            time.sleep(10)
        if s != 200: return f"start: {s} {t[-160:]}"
        s, final, t = self.sign_in_at(json.loads(t)["url"])
        return "" if s == 200 and final.startswith(WG) else f"{s} at {final} {t[:160]}"

    def targets(self):
        s, _, t = curl(f"{WG}/@warpgate/api/targets", jar=self.jar)
        return sorted(x["name"] for x in json.loads(t)) if s == 200 else f"{s} {t[:100]}"

    def psql(self, target, sql):
        host, port = args.db.split(":")
        p = subprocess.Popen(["psql", f"host=access.difme.local hostaddr={host} port={port} user={self.name}#{target} dbname=difme "
                              f"sslmode=verify-full sslrootcert={CA} connect_timeout=25", "-tAc", sql],
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        out, approved, end = "", False, time.time() + 40
        while time.time() < end:
            if select.select([p.stdout], [], [], 0.5)[0]:
                seen = os.read(p.stdout.fileno(), 65536)
                if not seen:   # psql has ended
                    p.wait()
                    return out
                out += seen.decode()
            ask = re.search(r"/login/([0-9a-f-]{36})", out)
            if ask and not approved:
                approved = True
                curl(f"{WG}/@warpgate/api/auth/state/{ask[1]}/approve", jar=self.jar, method="POST")
        p.kill()
        return out + " (no answer in 40 s)"


admin = open_edge(**{"id.difme.local:443": args.id, "access.difme.local:8888": args.access})
people = []
try:
    reader = Staff(admin, "ops"); people.append(reader)
    owner = Staff(admin, "db-admins"); people.append(owner)
    if check("staff sign in at Keycloak", not (e := reader.sign_in() or owner.sign_in()), e):
        check("ops reach the read-only login alone", (x := reader.targets()) == ["payments-db"], x)
        check("a query by the reader", re.search(r"^support\|\d+$", x := reader.psql("payments-db", "SELECT session_user, count(*) FROM read.payment_view"), re.M), x)
        check("the reader writes nothing", re.search("read-only transaction|permission denied", x := reader.psql("payments-db", "DELETE FROM read.payment_view")), x)
        check("the reader has no admin login", "Authentication failed" in (x := reader.psql("payments-db-admin", "SELECT 1")), x)
        check("the owner's login", "dbadmin|difme" in (x := owner.psql("payments-db-admin", "SELECT session_user, current_user")), x)
        gid = json.loads(curl(f"{ID}/admin/realms/difme/users/{reader.uid}/groups", token=admin)[2])[0]["id"]
        curl(f"{ID}/admin/realms/difme/users/{reader.uid}/groups/{gid}", token=admin, method="DELETE")
        check("nothing after leaving the group", not (e := reader.sign_in()) and (x := reader.targets()) == [], e or x)
finally:
    for p in people:
        p.delete()
sys.exit(failed)
