#!/usr/bin/env python3
"""Operators' access through Warpgate on the cluster (ADR-001): two staff members sign in through the edge at Keycloak and
open the payments database with psql, each approving it in their (scripted) browser. One reads and cannot write or use the
admin login; after leaving their group they reach nothing. Needs kubectl, curl and psql.

usage: warpgate-check.py --id 127.0.0.1:<port> --access 127.0.0.1:<port> --db 127.0.0.1:<port>   (forwarded edge ports)
"""
import argparse, base64, html, json, os, re, secrets, select, subprocess, sys, tempfile, time, uuid

ap = argparse.ArgumentParser()
for a in ("id", "access", "db"):
    ap.add_argument("--" + a, required=True)
args = ap.parse_args()
ID, WG = "https://id.difme.local", "https://access.difme.local:8888"
TMP = tempfile.mkdtemp()
CA = f"{TMP}/ca.crt"
failed = False


def secret(ns, name, key):
    out = subprocess.run(["kubectl", "-n", ns, "get", "secret", name, "-o", "jsonpath={.data." + key.replace(".", "\\.") + "}"],
                         capture_output=True, text=True, timeout=30, check=True).stdout
    return base64.b64decode(out).decode()


def check(what, good, seen=""):
    global failed
    failed |= not good
    print(f"  operator access: {'ok' if good else 'FAILED'} ({what}{'' if good else ': ' + str(seen)[:200]})", flush=True)
    return good


def curl(url, jar=None, form=None, body=None, method=None, token=None, follow=False):
    """(status, final url, body). Secrets go in on stdin, never as arguments."""
    cmd = ["curl", "-sS", "-m", "25", "--cacert", CA, "--connect-to", f"id.difme.local:443:{args.id}",
           "--connect-to", f"access.difme.local:8888:{args.access}", "-w", "\n%{http_code} %{url_effective}", "-K", "-"]
    conf = [f'url = "{url}"']
    if jar: cmd += ["-b", jar, "-c", jar]
    if follow: cmd += ["-L"]
    if method: cmd += ["-X", method]
    if token: conf.append(f'header = "Authorization: Bearer {token}"')
    if form: conf += [f'data-urlencode = "{k}={v}"' for k, v in form.items()]
    if body is not None:
        conf += ['header = "Content-Type: application/json"', "data = " + json.dumps(json.dumps(body))]
    r = subprocess.run(cmd, input="\n".join(conf), capture_output=True, text=True, timeout=40)
    text, _, last = r.stdout.rpartition("\n")
    status, _, final = last.partition(" ")
    return int(status or 0), final, text or r.stderr


class Staff:
    def __init__(self, admin, group):
        self.name, self.password, self.jar = f"check-{uuid.uuid4().hex[:8]}", "Pw-" + secrets.token_urlsafe(18), tempfile.mktemp(dir=TMP)
        s, _, t = curl(f"{ID}/admin/realms/difme/users", token=admin, body={
            "username": self.name, "enabled": True, "email": f"{self.name}@difme.local", "emailVerified": True, "firstName": "Check",
            "lastName": "Staff", "groups": [group], "credentials": [{"type": "password", "value": self.password, "temporary": False}]})
        if s != 201: raise SystemExit(f"  operator access: FAILED (making a staff member: {s} {t[:200]})")
        self.uid = json.loads(curl(f"{ID}/admin/realms/difme/users?exact=true&username={self.name}", token=admin)[2])[0]["id"]

    def sign_in(self):
        if os.path.exists(self.jar): os.remove(self.jar)
        s, _, t = curl(f"{WG}/@warpgate/api/sso/providers/difme/start", jar=self.jar)
        if s != 200: return f"start: {s} {t[:160]}"
        s, _, page = curl(json.loads(t)["url"], jar=self.jar, follow=True)
        form = re.search(r'action="([^"]+)"', page)
        if not form: return f"no sign-in page: {s} {page[:160]}"
        s, final, t = curl(html.unescape(form[1]), jar=self.jar, follow=True, form={"username": self.name, "password": self.password})
        return "" if s == 200 and final.startswith(WG) else f"{s} at {final}"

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


with open(CA, "w") as f:
    f.write(secret("ingress-system", "warpgate-tls", "ca.crt"))
s, _, t = curl(f"{ID}/realms/master/protocol/openid-connect/token", form={
    "grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": secret("security", "keycloak", "admin-password")})
if s != 200: raise SystemExit(f"  operator access: FAILED (Keycloak's admin sign-in: {s} {t[:200]})")
admin = json.loads(t)["access_token"]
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
        curl(f"{ID}/admin/realms/difme/users/{p.uid}", token=admin, method="DELETE")
sys.exit(failed)
