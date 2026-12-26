"""Staff members for the checks that go through the edge the way people do: made in Keycloak, signed in over its own login
form, deleted after. Needs kubectl and curl."""
import base64, hashlib, html, json, os, re, secrets, subprocess, tempfile, urllib.parse, uuid

ID, OPS = "https://id.difme.local", "https://ops.difme.local"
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


def refused():
    """What the edge's firewall and Keycloak wrote in the last minute: a refusal at the edge has no body."""
    for ns, what, words in (("ingress-system", "gateway.envoyproxy.io/owning-gateway-name=difme-edge", "Coraza|wasm"), ("security", "app=keycloak", "WARN|ERROR")):
        r = subprocess.run(["kubectl", "-n", ns, "logs", "-l", what, "--all-containers", "--since=60s", "--tail=2000"], capture_output=True, text=True, timeout=60)
        for line in [l for l in (r.stdout or r.stderr).splitlines() if re.search(words, l) or r.returncode][-5:]: print(f"  {ns}: {line[:700]}")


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
        self.name, self.password = f"check-{uuid.uuid4().hex[:8]}", "Pw1-" + secrets.token_urlsafe(18)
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

    def console_token(self):
        """The back office's own sign-in: authorization code with PKCE."""
        b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
        verifier = b64(secrets.token_bytes(32))
        q = urllib.parse.urlencode({"client_id": "backoffice", "response_type": "code", "scope": "openid", "redirect_uri": f"{OPS}/", "state": "s",
                                    "code_challenge": b64(hashlib.sha256(verifier.encode()).digest()), "code_challenge_method": "S256"})
        s, back, t = self.sign_in_at(f"{ID}/realms/difme/protocol/openid-connect/auth?{q}", follow=False)
        code = urllib.parse.parse_qs(urllib.parse.urlsplit(back).query).get("code")
        if not code:
            refused()
            raise SystemExit(f"  staff sign-in: FAILED ({s} {back[:100]} {t[:160]})")
        s, _, t = curl(f"{ID}/realms/difme/protocol/openid-connect/token", form={
            "grant_type": "authorization_code", "client_id": "backoffice", "code": code[0], "redirect_uri": f"{OPS}/", "code_verifier": verifier})
        if s != 200: raise SystemExit(f"  staff sign-in: FAILED (token: {s} {t[:200]})")
        return json.loads(t)["access_token"]

    def delete(self):
        curl(f"{ID}/admin/realms/difme/users/{self.uid}", token=self.admin, method="DELETE")
