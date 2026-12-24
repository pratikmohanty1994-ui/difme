"""What operators reach through Warpgate, applied after every sync through its admin API; running it again changes nothing."""
import json, os, ssl, time, urllib.error, urllib.request

BASE = os.environ["WARPGATE_URL"] + "/@warpgate/admin/api"
TLS = ssl.create_default_context(cafile=os.environ["CA_FILE"])
DB = {"host": os.environ.get("DB_HOST", "yb-tservers.database-tier.svc"), "port": int(os.environ.get("DB_PORT", "5433"))}

# role in Warpgate: the database login behind it. Neither owns the server: db-init/init.sh says what each may do.
TARGETS = {
    "payments-db": ("db-read", "support", "The payments database, read only"),
    "payments-db-admin": ("db-admin", "dbadmin", "The payments database, as the owner of its tables"),
}
AUDIT_RIGHTS = {"sessions_view", "recordings_view"}


def api(method, path, body=None):
    req = urllib.request.Request(BASE + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"X-Warpgate-Token": os.environ["WARPGATE_ADMIN_TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(req, context=TLS, timeout=20) as r:
        text = r.read()
        return json.loads(text) if text else None


def put(path, one, body):
    """Creates or updates the entry of this name and answers its id."""
    for x in api("GET", path):
        if x["name"] == body["name"]:
            api("PUT", f"{one}/{x['id']}", body)
            return x["id"]
    return api("POST", path, body)["id"]


def main():
    for _ in range(60):
        try:
            api("GET", "/roles")
            break
        except urllib.error.HTTPError:
            raise
        except OSError as e:   # not up yet, or its certificate is not there yet
            print(f"waiting for Warpgate: {e}", flush=True)
            time.sleep(5)
    else:
        raise SystemExit("Warpgate did not answer in five minutes")
    api("PUT", "/parameters", {**api("GET", "/parameters"), "allow_own_credential_management": False,
                               "analytics_consent": "Off"})
    for name, (role, login, what) in TARGETS.items():
        with open(f"{os.environ['PW_DIR']}/{login}") as f:
            password = f.read().strip()
        # no TLS here: the mesh encrypts the connection and proves who is calling
        target = put("/targets", "/targets", {"name": name, "description": what, "options": {
            "kind": "Postgres", **DB, "username": login, "auth": {"kind": "Password", "password": password},
            "tls": {"mode": "Disabled", "verify": True}}})
        wanted = put("/roles", "/role", {"name": role, "description": what})
        have = {r["id"] for r in api("GET", f"/targets/{target}/roles")}
        for r in have - {wanted}:
            api("DELETE", f"/targets/{target}/roles/{r}")
        if wanted not in have:
            api("POST", f"/targets/{target}/roles/{wanted}")
        print(f"{name}: {login}, for the role {role}")
    spec = api("GET", "/admin-roles")[0]
    put("/admin-roles", "/admin-roles", {"name": "session-audit", "description": "Sees sessions and recordings, changes nothing",
                                         **{k: k in AUDIT_RIGHTS for k, v in spec.items() if isinstance(v, bool)}})
    print("session-audit: sessions and recordings, read only")


main()
