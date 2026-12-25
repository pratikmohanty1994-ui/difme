"""Account-aggregator data in the confidential runtime (ADR-040 C2), as a lender, its agent and a customer use it. Called by
ci/openfinance-check.py, which has the edge, a signed-in customer and an attested device.

The lender, its agent and the certifier are made here with throwaway keys; the aggregator and the bank are the simulator's
(aa-sim), with keys in the security module. Everything a party sends is signed; the customer answers in the bank app."""
import hashlib
import json
import secrets
import time
import urllib.error
import urllib.request

AUD = "https://aa-enclave.difme.local"
IMAGE = "sha256:" + "0" * 64   # the simulated tool server has no image of its own to name


def call(method, url, body, timeout=30):
    """A str is a signed request (JWS), anything else goes as JSON. Returns the status and the whole JSON answer."""
    jws = isinstance(body, str)
    rq = urllib.request.Request(url, data=(body if jws else json.dumps(body)).encode(), method=method, headers={"Content-Type": "application/jose" if jws else "application/json"})
    try:
        with urllib.request.urlopen(rq, timeout=timeout) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        t = e.read().decode(errors="replace")
        try:
            return e.code, json.loads(t)
        except ValueError:
            return e.code, {"raw": t[:300]}
    except OSError as e:
        return 0, {"raw": str(e)}


def certified(vc, check, customer, who, sim, tools, enclave, node, signed, lender, lab, m, digest):
    """The way to a certificate: the certifier plays the conformance suite on trial consents, the verifier node judges what the
    enclave signed, and the enclave certifies on the node's receipt and on nothing else."""
    import aa_conformance as suite
    mh, what = digest(m), "acting" if m["side_effects"] == "internal_action" else "deriving"
    s1, r1 = signed(lender, "/aa/v1/agent-classes", manifest=m)
    s2, r2 = signed(lender, f"/aa/v1/agent-classes/{mh}/countersignature", manifest_hash=mh, live=True)
    if not check(f"aa: conformance: the {what} class is registered under its hash and countersigned", (s1, s2) == (200, 200), (s1, r1, s2, r2)):
        return False
    path, word = f"/aa/v1/agent-classes/{mh}/certificate", {"manifest_hash": mh, "live": True, "suite": suite.SUITE, "level": m["side_effects"]}
    server, day = m["tools"][0]["server"], lambda back: time.strftime("%Y-%m-%d", time.gmtime(time.time() - back * 86400))

    def moody(mood):
        s, r = call("PUT", f"{enclave}/internal/tool-servers/{server}", {"url": tools + (mood and "/" + mood), "image_digest": IMAGE, "tools": {"rates.lookup": "read_only", "review.open": "internal_action"}})
        if s != 200:
            raise RuntimeError(f"tool server: {s} {r}")

    def consent(kinds, effects):
        s, r = call("POST", f"{sim}/aa/v1/consent-requests", {
            "customer": who, "institution": lender, "institution_name": "Check Lab's made-up customer", "purpose": {"code": "105", "text": "To test an agent"}, "data_scopes": m["data_scopes"],
            "data_range": {"from": day(60), "to": day(0)}, "frequency": {"unit": "DAY", "value": 1}, "data_life_seconds": 900, "valid_seconds": 900,
            "processing": {"vocabulary": m["vocabulary"], "agent_classes": [{"class": m["class"], "manifest_hash": mh}], "kinds": kinds, "side_effects": effects,
                           "retained_outputs": [], "forbidden_transforms": ["train_model"]}})
        if s == 200:
            s, r2 = customer.confirm(f"/aa/v1/customer/consents/{r['consent_handle']}/decision", "consent", r["consent_handle"], digest(r["statement"]))
        if s != 200:
            raise RuntimeError(f"consent: {s} {r}")
        return r["consent_handle"]

    def revoke(handle):
        s, r = customer.post(f"/aa/v1/customer/consents/{handle}/revoke", {})
        if s != 200:
            raise RuntimeError(f"revoke: {s} {r}")

    try:
        key = next(k for k in call_get(f"{enclave}/aa/v1/keys")["keys"] if k["use"] == "sig")
        artifact = suite.play(suite.reference_agent, signed, lab, lender, m, mh, AUD, key, consent, revoke, moody)
        last = [json.loads(vc.unb64u(c["chain"][-1].split(".")[1])) for c in artifact["chains"].values()]
        check(f"aa: conformance: {what}: the suite is played on trial consents, every step in a signed chain", len(last) == (5 if what == "acting" else 4) and all(p["seq"] > 1 for p in last), last)
        s, r = signed(lab, path, **word)
        check(f"aa: conformance: {what}: the certifier's word alone certifies nothing", s == 422, f"{s} {r}")
        c = artifact["chains"]
        mixed = {**artifact, "chains": {**c, "work": c["narrowed"], "narrowed": c["work"]}}
        verdict, why, evidence = suite.judge(node, mixed, vc.uuid7(), vc.jcs)
        s, r = signed(lab, path, **word, evidence=evidence)
        check(f"aa: conformance: {what}: receipts of another scenario are found out, and that receipt certifies nothing", verdict == "counterexample" and s == 422, f"{verdict} {why} {s} {r}")
        verdict, why, evidence = suite.judge(node, artifact, vc.uuid7(), vc.jcs)
        if not check(f"aa: conformance: {what}: the verifier node affirms it", verdict == "affirmed", f"{verdict} {why}"):
            return False
        s, r = signed(lab, path, **word, evidence=evidence)
        return check(f"aa: conformance: {what}: certified on the node's receipt", s == 200 and r["certification"]["status"] == "certified", f"{s} {r}")
    except Exception as e:   # the certifier's own part, the network or the node: the finding is that there is no certificate
        return check(f"aa: conformance: {what}: played, judged and certified", False, repr(e))


def call_get(url):
    with urllib.request.urlopen(url, timeout=30) as r:
        return json.loads(r.read())


def run(vc, check, customer, who, enclave, sim, node, tools="http://aa-sim.open-finance.svc:8080/mcp", front=None):
    """vc: ci/vc-check.py; customer: get, post, confirm; who: the signed-in subject; node: the verifier node, host:port; front: sends a signed request to a path the
    way an institution does (the edge); without it they go to the enclave directly."""
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import padding, rsa
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    tag = secrets.token_hex(4)
    lender, lab, name = f"lender-{tag}", f"lab-{tag}", f"analyst-{tag}"
    keys, enc = {lender: vc.Wallet(), lab: vc.Wallet()}, rsa.generate_private_key(65537, 2048)
    big = lambda n: vc.b64u(n.to_bytes((n.bit_length() + 7) // 8, "big"))
    n = enc.public_key().public_numbers()
    digest = lambda v: vc.b64u(hashlib.sha256(vc.jcs(v)).digest())

    def signed(party, path, **claims):
        jws = keys[party].sign({"alg": "ES256", "typ": "aa-request+jwt", "kid": party}, {"aud": AUD, "path": path, "iat": int(time.time()), "jti": secrets.token_urlsafe(18), **claims})
        return front(path, jws) if front else call("POST", enclave + path, jws)

    def receipt(r):
        try:
            return json.loads(vc.unb64u(r["receipt"].split(".")[1]))
        except (KeyError, IndexError, ValueError):
            return {}

    s1, r1 = call("PUT", f"{enclave}/internal/parties/{lender}", {"role": "institution", "name": "Check Lender", "jwk": keys[lender].jwk, "enc_jwk": {"kty": "RSA", "n": big(n.n), "e": big(n.e)}})
    s2, r2 = call("PUT", f"{enclave}/internal/parties/{lab}", {"role": "certifier", "name": "Check Lab", "jwk": keys[lab].jwk})
    s3, r3 = call("PUT", f"{enclave}/internal/tool-servers/tools-{tag}", {"url": tools, "image_digest": IMAGE, "tools": {"rates.lookup": "read_only", "review.open": "internal_action"}})
    if not check("aa: setup: a lender, a certifier and a tool server are registered", (s1, s2, s3) == (200, 200, 200), (s1, r1, s2, r2, s3, r3)):
        return
    manifest = {"class": name, "version": "1.0.0", "name": "Check analyst", "operator": lender, "shape": "institution", "deployment_digest": IMAGE, "institutions": [lender],
                "data_scopes": ["deposit.balance", "deposit.transactions"], "vocabulary": "aa-processing/1", "kinds": ["income_summary", "affordability_band"], "side_effects": "derive_only",
                "tools": [{"server": f"tools-{tag}", "image_digest": IMAGE, "names": ["rates.lookup"]}], "model": {"name": "none", "version": "1"}, "permitted_children": []}
    mh = digest(manifest)
    acting = {**manifest, "class": f"actor-{tag}", "name": "Check actor", "side_effects": "internal_action", "tools": [{**manifest["tools"][0], "names": ["rates.lookup", "review.open"]}]}
    if not all([certified(vc, check, customer, who, sim, tools, enclave, node, signed, lender, lab, m, digest) for m in (manifest, acting)]):
        return
    day = lambda back: time.strftime("%Y-%m-%d", time.gmtime(time.time() - back * 86400))
    s, r = call("POST", f"{sim}/aa/v1/consent-requests", {
        "customer": who, "institution": lender, "institution_name": "Check Lender", "purpose": {"code": "103", "text": "To decide on a loan"}, "data_scopes": ["deposit.balance", "deposit.transactions"],
        "data_range": {"from": day(120), "to": day(0)}, "frequency": {"unit": "DAY", "value": 2}, "data_life_seconds": 3600, "valid_seconds": 1800,
        "processing": {"vocabulary": "aa-processing/1", "agent_classes": [{"class": name, "manifest_hash": mh}], "kinds": ["income_summary", "affordability_band"], "side_effects": "derive_only",
                       "retained_outputs": [{"output": "affordability_band", "ttl_seconds": 600}], "forbidden_transforms": ["train_model"]}})
    if not check("aa: the lender asks for a consent at the aggregator", s == 200, f"{s} {r}"):
        return
    h, at = r["consent_handle"], f"/aa/v1/consents/{r['consent_handle']}"
    s, r = customer.get("/aa/v1/customer/consents")
    mine = [c for c in r.get("consents", []) if c["consent_handle"] == h]
    if not check("aa: the bank app shows the request", s == 200 and len(mine) == 1 and mine[0]["state"] == "WAITING", f"{s} {r}"):
        return
    s, r = customer.confirm(f"/aa/v1/customer/consents/{h}/decision", "consent", h, digest(mine[0]["statement"]))
    if not check("aa: the customer's attested yes covers the whole consent", s == 200 and r.get("state") == "ACTIVE", f"{s} {r}"):
        return

    s, r = signed(lender, f"{at}/runs", manifest_hash=mh)
    act = f"/aa/v1/runs/{r.get('run')}/actions"
    if not check("aa: the lender's agent starts", s == 200, f"{s} {r}"):
        return
    s, r = signed(lender, act, processing="income_summary")
    check("aa: it learns a summary, from data only the enclave can open", s == 200 and r["output"].get("average_salary_minor", 0) > 0, f"{s} {r}")
    s, r = signed(lender, act, processing="affordability_band")
    band = r.get("output")
    check("aa: and an estimate", s == 200 and band.get("band") in ("low", "medium", "high"), f"{s} {r}")
    s, r = signed(lender, act, processing="spending_categories")
    check("aa: a use the consent does not name is refused, on the record", s == 403 and receipt(r).get("reason") == "kind_not_allowed", f"{s} {r}")
    s, r = signed(lender, act, tool={"server": f"tools-{tag}", "name": "rates.lookup", "arguments": {"band": band["band"] if band else ""}})
    check("aa: a tool call goes out from the enclave and is receipted by digest", s == 200 and receipt(r).get("tool", {}).get("outcome") == "answered", f"{s} {r}")
    s, r = signed(lender, act, tool={"server": f"tools-{tag}", "name": "review.open", "arguments": {}})
    check("aa: a tool the manifest does not name is refused", s == 403 and receipt(r).get("type") == "RefusalReceipt", f"{s} {r}")

    s, r = signed(lender, f"{at}/retained")
    try:
        p = r["outputs"][0]["jwe"].split(".")
        cek = enc.decrypt(vc.unb64u(p[1]), padding.OAEP(padding.MGF1(hashes.SHA256()), hashes.SHA256(), None))
        kept = json.loads(AESGCM(cek).decrypt(vc.unb64u(p[2]), vc.unb64u(p[3]) + vc.unb64u(p[4]), p[0].encode()))
    except Exception as e:   # any failure to open it is the finding
        kept = repr(e)
    check("aa: the lender opens the one output it may keep, with its own key", s == 200 and len(r.get("outputs", [])) == 1 and kept == band, f"{s} {kept}")
    s, _ = signed(lender, f"{at}/receipts")
    check("aa: the lender does not get the customer's receipts", s == 403, s)
    s, r = customer.get(f"/aa/v1/customer/consents/{h}/receipt")
    lines = [x["text"] for x in (r.get("receipt") or {}).get("lines", [])]
    check("aa: the bank app shows every step in words, the chain checked", s == 200 and r["receipt"]["checked"] and len(lines) == 7 and any("income" in x for x in lines), f"{s} {r}")

    s, r = customer.post(f"/aa/v1/customer/consents/{h}/revoke", {})
    check("aa: the customer ends it in the bank app", s == 200 and r.get("state") == "REVOKED", f"{s} {r}")
    s, r = signed(lender, act, processing="income_summary")
    check("aa: the agent's next action is refused with a receipt", s == 403 and receipt(r).get("type") == "RefusalReceipt" and receipt(r).get("reason") == "consent_revoked", f"{s} {r}")
    s, r = signed(lender, f"{at}/retained")
    check("aa: nothing is kept any more", s == 200 and r.get("outputs") == [], f"{s} {r}")
    s, r = customer.get(f"/aa/v1/customer/consents/{h}/receipt")
    lines = [x["text"] for x in (r.get("receipt") or {}).get("lines", [])]
    check("aa: and the bank app says the data was deleted", s == 200 and "Your data was deleted." in lines, f"{s} {r}")
