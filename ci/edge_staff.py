"""Staff members for the checks that go through the edge the way people do: made in Keycloak, signed in over its own login
form, deleted after. Needs kubectl and curl."""
import base64, html, json, os, re, secrets, subprocess, tempfile, uuid

ID = "https://id.difme.local"
TMP = tempfile.mkdtemp()
CA = f"{TMP}/ca.crt"
EDGE = {}   # "name:port" -> the forwarded address it is reached at


def secret(ns, name, key):
    out = subprocess.run(["kubectl", "-n", ns, "get", "secret", name, "-o", "jsonpath={.data." + key.replace(".", "\\.") + "}"],
                         capture_output=True, text=True, timeout=30, check=True).stdout
    return base64.b64decode(out).decode()


def curl(url, jar=None, form=None, body=None, method=None, token=None, follow=False, file=None):
    """(status, final url, body); without follow, the final url is where a redirect points. Secrets go in on stdin, never as arguments."""
    cmd = ["curl", "-sS", "-m", "25", "--cacert", CA, "-w", "\n%{http_code} " + ("%{url_effective}" if follow else "%{redirect_url}"), "-K", "-"]
    for name, at in EDGE.items(): cmd += ["--connect-to", f"{name}:{at}"]
    conf = [f'url = "{url}"']
    if jar: cmd += ["-b", jar, "-c", jar]
    if follow: cmd += ["-L"]
    if method: cmd += ["-X", method]
    if token: conf.append(f'header = "Authorization: Bearer {token}"')
    if form: conf += [f'data-urlencode = "{k}={v}"' for k, v in form.items()]
    if body is not None:
        conf += ['header = "Content-Type: application/json"', "data = " + json.dumps(json.dumps(body))]
    if file: cmd += ["-H", "Content-Type: application/octet-stream", "--data-binary", f"@{file}"]
    r = subprocess.run(cmd, input="\n".join(conf), capture_output=True, text=True, timeout=40)
    text, _, last = r.stdout.rpartition("\n")
    status, _, final = last.partition(" ")
    return int(status or 0), final, text or r.stderr


def open_edge(**at):
    """Where the edge is forwarded to; returns Keycloak's admin token."""
    EDGE.update(at)
    with open(CA, "w") as f:
        f.write(secret("ingress-system", "warpgate-tls", "ca.crt"))   # the cluster's own CA, which signs every edge name
    s, _, t = curl(f"{ID}/realms/master/protocol/openid-connect/token", form={
        "grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": secret("security", "keycloak", "admin-password")})
    if s != 200: raise SystemExit(f"  staff sign-in: FAILED (Keycloak's admin sign-in: {s} {t[:200]})")
    return json.loads(t)["access_token"]


class Staff:
    def __init__(self, admin, group):
        self.admin, self.jar = admin, tempfile.mktemp(dir=TMP)
        self.name, self.password = f"check-{uuid.uuid4().hex[:8]}", "Pw-" + secrets.token_urlsafe(18)
        s, _, t = curl(f"{ID}/admin/realms/difme/users", token=admin, body={
            "username": self.name, "enabled": True, "email": f"{self.name}@difme.local", "emailVerified": True, "firstName": "Check",
            "lastName": "Staff", "groups": [group], "credentials": [{"type": "password", "value": self.password, "temporary": False}]})
        if s != 201: raise SystemExit(f"  staff sign-in: FAILED (making a staff member: {s} {t[:200]})")
        self.uid = json.loads(curl(f"{ID}/admin/realms/difme/users?exact=true&username={self.name}", token=admin)[2])[0]["id"]

    def sign_in_at(self, url, follow=True):
        """Opens an authorization url, fills in Keycloak's form: (status, final url or redirect, body)."""
        if os.path.exists(self.jar) and not follow: os.remove(self.jar)
        s, _, page = curl(url, jar=self.jar, follow=True)
        form = re.search(r'action="([^"]+)"', page)
        if not form: return s, url, f"no sign-in page: {page[:160]}"
        return curl(html.unescape(form[1]), jar=self.jar, follow=follow, form={"username": self.name, "password": self.password})

    def delete(self):
        curl(f"{ID}/admin/realms/difme/users/{self.uid}", token=self.admin, method="DELETE")
