#!/usr/bin/env python3
"""A bulk payment file on the cluster (ADR-011), all of it through the edge as staff do it: one person uploads, a runner pod
checks the file, the uploader cannot release it, a second person does, and every valid record is paid once. Needs kubectl
and curl.

usage: bulk-check.py --edge 127.0.0.1:<port>   (the edge's https port, forwarded)
"""
import argparse, base64, hashlib, json, re, secrets, subprocess, sys, time, urllib.parse
from edge_staff import ID, TMP, Staff, curl, open_edge

ap = argparse.ArgumentParser()
ap.add_argument("--edge", required=True)
args = ap.parse_args()
OPS, API = "https://ops.difme.local", "https://ops.difme.local/api/process/v1/bulk/files"
run = secrets.token_hex(4)
failed = False


def check(what, good, seen=""):
    global failed
    failed |= not good
    print(f"  bulk file: {'ok' if good else 'FAILED'} ({what}{'' if good else ': ' + str(seen)[:300]})", flush=True)
    return good


def sql(statement):
    """As the payment service's login of the hour; the password goes in on stdin."""
    conf = base64.b64decode(subprocess.run(["kubectl", "-n", "core-platform", "get", "secret", "yb-login-difme", "-o", r"jsonpath={.data.pg_service\.conf}"],
                                           capture_output=True, check=True, timeout=30).stdout).decode()
    user, password = (re.search(rf"^{k}=(.*)$", conf, re.M)[1] for k in ("user", "password"))
    r = subprocess.run(["kubectl", "-n", "database-tier", "exec", "-i", "yb-tserver-0", "-c", "yb-tserver", "--", "sh", "-c",
                        'read -r PGPASSWORD; export PGPASSWORD; exec "$(command -v ysqlsh || echo /home/yugabyte/bin/ysqlsh)" '
                        '-h yb-tservers.database-tier.svc -p 5433 -U "$0" -d difme -v ON_ERROR_STOP=1 -qtAc "$1"', user, statement],
                       input=password + "\n", capture_output=True, text=True, timeout=60)
    if r.returncode: raise SystemExit(f"  bulk file: FAILED (database: {r.stderr[:300]})")
    return r.stdout.strip()


def token(person):
    """The back office's own sign-in: authorization code with PKCE."""
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
    verifier = b64(secrets.token_bytes(32))
    q = urllib.parse.urlencode({"client_id": "backoffice", "response_type": "code", "scope": "openid", "redirect_uri": OPS + "/", "state": "s",
                                "code_challenge": b64(hashlib.sha256(verifier.encode()).digest()), "code_challenge_method": "S256"})
    s, back, t = person.sign_in_at(f"{ID}/realms/difme/protocol/openid-connect/auth?{q}", follow=False)
    code = urllib.parse.parse_qs(urllib.parse.urlsplit(back).query).get("code")
    if not code: raise SystemExit(f"  bulk file: FAILED (sign-in: {s} {back[:100]} {t[:160]})")
    s, _, t = curl(f"{ID}/realms/difme/protocol/openid-connect/token", form={
        "grant_type": "authorization_code", "client_id": "backoffice", "code": code[0], "redirect_uri": OPS + "/", "code_verifier": verifier})
    if s != 200: raise SystemExit(f"  bulk file: FAILED (token: {s} {t[:200]})")
    return json.loads(t)["access_token"]


def until(who, fid, wanted, seconds):
    end = time.time() + seconds
    while time.time() < end:
        s, _, t = curl(f"{API}/{fid}", token=who)
        f = json.loads(t) if s == 200 else {"status": s, "error": t}
        if f["status"] in wanted: return f
        time.sleep(4)
    return f


a, b, frozen = (f"00000000-0000-0000-0000-{n:012x}" for n in (9101, 9102, 9103))
subprocess.run(["kubectl", "-n", "database-tier", "exec", "tigerbeetle-0", "-c", "tigerbeetle", "--", "/tigerbeetle", "repl", "--cluster=0", "--addresses=3000",
                "--command=create_accounts id=9101 code=10 ledger=1, id=9102 code=10 ledger=1;"], capture_output=True, check=True, timeout=60)
sql("INSERT INTO bulk_ref.account VALUES " + ", ".join(f"('{x}', 'INR', 'LOW')" for x in (a, b, frozen)) + " ON CONFLICT DO NOTHING; "
    "INSERT INTO bulk_ref.account_status VALUES " + ", ".join(f"('{x}', '{s}')" for x, s in ((a, "ACTIVE"), (b, "ACTIVE"), (frozen, "FROZEN"))) + " ON CONFLICT DO NOTHING")
path = f"{TMP}/salaries.csv"
with open(path, "w") as f:
    f.write("external_ref,debit_account,credit_account,amount_minor,currency,channel\n")
    for i in range(300): f.write(f"{run}-{i},{a},{b},{100 + i},INR,WEB\n")
    f.write(f"{run}-0,{a},{b},100,INR,WEB\n{run}-frozen,{a},{frozen},100,INR,WEB\n=1+{run},{a},{frozen},100,INR,WEB\n")
total = sum(100 + i for i in range(300))

admin = open_edge(**{"id.difme.local:443": args.edge, "ops.difme.local:443": args.edge, "api.difme.local:443": args.edge})
people = []
try:
    for group in ("settlements", "ops", "collections", "customers"): people.append(Staff(admin, group))
    first, second, other, customer = (token(p) for p in people)
    # customers sign in to the same realm as staff: a valid token alone must open nothing of the bank's own (ADR-015)
    account = f"https://api.difme.local/v1/accounts/{a}"
    for what in (f"{OPS}/api/settlements/positions", f"{OPS}/api/audit?limit=1", f"{OPS}/api/exchange/orders", f"{OPS}/api/analytics/fraud-daily?days=1",
                 f"{OPS}/api/process/v1/studio/forms", account, account + "/balance"):
        s, _, t = curl(what, token=customer)
        check(f"a customer is refused at {urllib.parse.urlsplit(what).path}", s == 403, f"{s} {t}")
    s, _, t = curl(account, token=second)
    check("staff are refused at the systems' API", s == 403, f"{s} {t}")
    s, _, t = curl(f"{OPS}/api/settlements/positions", token=second)
    check("staff see the settlements", s == 200, f"{s} {t}")
    upload = f"{API}?name=salaries.csv&format=csv"
    s, _, t = curl(upload, token=other, file=path)
    check("another team uploads nothing", s == 403, f"{s} {t}")
    s, _, t = curl(upload, token=first, file=path)
    if check("uploaded", s == 201, f"{s} {t}"):
        fid = json.loads(t)["fileId"]
        s, _, t = curl(upload, token=first, file=path)
        check("the same file once", s == 409, f"{s} {t}")
        f = until(first, fid, ("VALIDATED", "FAILED"), 300)
        check("checked by a runner pod", f["status"] == "VALIDATED" and (f["valid"], f["rejected"]) == (300, 3) and json.loads(f["totals"]) == {"INR": total}, f)
        s, _, t = curl(f"{API}/{fid}/errors", token=first)
        check("the rejected records, as text", s == 200 and "duplicate external_ref" in t and "'=1+" in t, t)
        check("nothing paid before release", sql(f"SELECT count(*) FROM bulk_ref.processed_ref WHERE file_id = '{fid}'") == "0")
        s, _, t = curl(f"{API}/{fid}/decision", token=first, body={"decision": "RELEASE"})
        check("not released by who uploaded it", s == 403, f"{s} {t}")
        s, _, t = curl(f"{API}/{fid}/decision", token=second, body={"decision": "RELEASE"})
        check("released by a second person", s == 200, f"{s} {t}")
        f = until(first, fid, ("DONE", "FAILED"), 420)
        check("every record accepted for payment", f["status"] == "DONE" and (f["accepted"], f["refused"]) == (300, 0), f)
        paid = sql(f"SELECT count(*), count(DISTINCT p.payment_id), sum(p.amount_minor) FROM bulk_ref.processed_ref r JOIN core.payment p USING (payment_id) WHERE r.file_id = '{fid}'")
        check("each one payment, of the right amount", paid == f"300|300|{total}", paid)
finally:
    for p in people: p.delete()
sys.exit(failed)
