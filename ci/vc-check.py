#!/usr/bin/env python3
"""The credentials entity on the cluster (ADR-034): vc-mandate-svc with its own security module (hsm-vc).

1. Issuer keys and status lists: /.well-known/jwt-vc-issuer gives the PS256 key; /status/1 (mandates) and /status/2
   (credentials) are statuslist+jwt tokens that verify under it.
2. OpenID4VCI 1.0, pre-authorized code: an offer (BankAccountVC, tx_code) -> the offer by reference -> token ->
   c_nonce -> one openid4vci-proof+jwt (ES256 key made here, the wallet's) -> an SD-JWT VC that verifies under the
   issuer key, bound to the wallet key (cnf), with its vct and a disclosure per claim; the code is single use;
   notification; revocation shows in /status/2.
3. UIDAI sandbox -> OVSE: a simulated Aadhaar SD-JWT for a made-up resident, presented for age_check with a KB-JWT
   (only AgeAbove18 disclosed) -> verified with a PS256 consent receipt; more than the purpose uses is refused; the
   nonce is single use; after the sandbox revokes the credential a new presentation is refused; the consent is
   deleted with a signed deletion receipt.
   The same over OpenID4VP 1.0 (ADR-039): the request's link names only its signer and address; the request verifies
   (ES256) under the key in the platform's DID document; the answer is accepted, the claims are collected once, and
   the answered request is no longer served.
4. NoAutonomousESign: an agent workload's eSign call is refused (403), whatever it carries.
5. No value shaped like an Aadhaar number in the service's log.
6. With --register-device (kubectl on the cluster): a throwaway test device is registered with the attestation
   verifier (ConfigMap attestation-devices-ci, deleted afterwards; the verifier re-reads its device-key files every
   10 s, so nothing restarts and the first open is retried for up to 150 s while the ConfigMap reaches the pod). Each human action takes a fresh verifier challenge
   through POST /v1/surface/challenges and an EAT over it: open a mandate (201, registered), the same event again is
   refused (single-use nonce), eSign started by the human (202, then signed by the mock ESP; the mandate's esign
   step-up refuses every closed mandate until then), closed-mandate checks within bounds (p50/p99 measured; budget
   p99 <= 400 ms, ADR-034), revoke (then a closed mandate is refused).
   The test device's key lives only in this process's memory. With --k6 RATE:SECONDS, before the revoke, k6 sends
   closed-mandate checks at RATE/s (open model) and the p99 must stay <= 400 ms; the tokens are signed here, k6 holds
   no key.

  vc-check.py --vc http://127.0.0.1:18095 [--log <file with the pod log> | --log-cmd '<command printing it>']
Exit 1 when a step fails.
"""
import argparse
import base64
import hashlib
import json
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zlib

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature

AADHAAR = re.compile(r"(^|\D)[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}(\D|$)")
# twelve digits inside a UUID or a longer hex id (a build's commit id, a trace id) are not a number someone wrote
HEX_ID = re.compile(r"\b(?:[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}|(?=[0-9]*[a-f])[0-9a-f]{16,})\b")
FAILS = []


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64u(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def uuid7():
    ms = int(time.time() * 1000)
    r = secrets.token_bytes(10)
    b = ms.to_bytes(6, "big") + bytes([0x70 | (r[0] & 0x0F), r[1], 0x80 | (r[2] & 0x3F)]) + r[3:10]
    return str(uuid.UUID(bytes=b))


def call(method, url, body=None, headers=None, form=None):
    data, h = None, dict(headers or {})
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(url, method=method, data=data, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.read().decode(), dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(), dict(e.headers)
    except OSError as e:
        return 0, str(e), {}


def js(t):
    try:
        return json.loads(t)
    except ValueError:
        return {"raw": t[:300]}


def step(name, ok, detail=""):
    print(f"  {'ok ' if ok else 'FAILED'} {name}" + (f": {detail}" if detail else ""))
    if not ok:
        FAILS.append(name)
    return ok


class Wallet:
    """A holder key made here (in the real wallet it lives in the device TEE)."""

    def __init__(self):
        self.key = ec.generate_private_key(ec.SECP256R1())
        n = self.key.public_key().public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64u(n.x.to_bytes(32, "big")), "y": b64u(n.y.to_bytes(32, "big"))}

    def sign(self, header, payload):
        h, p = b64u(json.dumps(header, separators=(",", ":")).encode()), b64u(json.dumps(payload, separators=(",", ":")).encode())
        r, s = decode_dss_signature(self.key.sign(f"{h}.{p}".encode(), ec.ECDSA(hashes.SHA256())))
        return f"{h}.{p}.{b64u(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"


def ps256_verify(jws, jwk):
    h, p, s = jws.split(".")
    pub = rsa.RSAPublicNumbers(int.from_bytes(unb64u(jwk["e"]), "big"), int.from_bytes(unb64u(jwk["n"]), "big")).public_key()
    try:
        pub.verify(unb64u(s), f"{h}.{p}".encode(), padding.PSS(mgf=padding.MGF1(hashes.SHA256()), salt_length=32), hashes.SHA256())
    except InvalidSignature:
        return None
    return json.loads(unb64u(h)), json.loads(unb64u(p))


def es256_verify(jws, jwk):
    h, p, s = jws.split(".")
    n, sig = (int.from_bytes(unb64u(jwk[k]), "big") for k in "xy"), unb64u(s)
    try:
        ec.EllipticCurvePublicNumbers(*n, ec.SECP256R1()).public_key().verify(
            encode_dss_signature(int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big")), f"{h}.{p}".encode(), ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        return None
    return json.loads(unb64u(h)), json.loads(unb64u(p))


def status_bit(token_payload, idx):
    sl = token_payload["status_list"]
    raw = zlib.decompress(unb64u(sl["lst"]))
    bits = sl["bits"]
    per = 8 // bits
    return (raw[idx // per] >> ((idx % per) * bits)) & ((1 << bits) - 1)


def issuer_and_status(vc):
    st, t, _ = call("GET", vc + "/.well-known/jwt-vc-issuer")
    meta = js(t)
    keys = meta.get("jwks", {}).get("keys", []) if st == 200 else []
    if not step("issuer metadata (/.well-known/jwt-vc-issuer)", st == 200 and len(keys) == 1 and keys[0].get("kty") == "RSA", f"{st} {t[:160]}"):
        return None
    for lst in (1, 2):
        st, t, _ = call("GET", f"{vc}/status/{lst}")
        v = ps256_verify(t, keys[0]) if st == 200 and t.count(".") == 2 else None
        step(f"status list {lst} signed by the issuer key", v is not None and v[0].get("typ") == "statuslist+jwt", f"{st} {t[:120]}")
    return keys[0]


def oid4vci(vc, issuer_jwk):
    st, t, _ = call("GET", vc + "/.well-known/openid-credential-issuer")
    meta = js(t)
    iss = meta.get("credential_issuer", "")
    step("credential issuer metadata", st == 200 and "BankAccountVC" in meta.get("credential_configurations_supported", {}), f"{st}")
    claims = {"account_ref": "XXXXXX4821", "ifsc": "DIFM0000001", "account_type": "savings", "holder_name": "Asha Rao",
              "opened_on": time.strftime("%Y-%m-%d"), "kyc_path": "CAPPED_OTP_EKYC"}
    st, t, _ = call("POST", vc + "/v1/issuer/offers", {"credential_configuration_id": "BankAccountVC", "claims": claims, "tx_code": True},
                    {"Idempotency-Key": uuid7()})
    offer = js(t)
    if not step("offer made", st == 201 and offer.get("offer_link", "").startswith("openid-credential-offer://"), f"{st} {t[:160]}"):
        return
    st, t, h = call("GET", offer["credential_offer_uri"].replace(iss, vc))
    code = js(t).get("grants", {}).get("urn:ietf:params:oauth:grant-type:pre-authorized_code", {}).get("pre-authorized_code")
    step("offer by reference (no-store)", st == 200 and code and "no-store" in h.get("Cache-Control", ""), f"{st}")
    form = {"grant_type": "urn:ietf:params:oauth:grant-type:pre-authorized_code", "pre-authorized_code": code, "tx_code": offer["tx_code"]}
    st, t, _ = call("POST", vc + "/oid4vci/token", form=form)
    token = js(t).get("access_token")
    step("token for the pre-authorized code", st == 200 and token, f"{st} {t[:120]}")
    st, t, _ = call("POST", vc + "/oid4vci/token", form=form)
    step("the pre-authorized code is single use", st == 400 and js(t).get("error") == "invalid_grant", f"{st}")
    st, t, h = call("POST", vc + "/oid4vci/nonce")
    nonce = js(t).get("c_nonce")
    step("c_nonce (no-store)", st == 200 and nonce and "no-store" in h.get("Cache-Control", ""), f"{st}")
    w = Wallet()
    proof = w.sign({"typ": "openid4vci-proof+jwt", "alg": "ES256", "jwk": w.jwk}, {"aud": iss, "iat": int(time.time()), "nonce": nonce})
    req = {"credential_configuration_id": "BankAccountVC", "proofs": {"jwt": [proof]}}
    st, t, _ = call("POST", vc + "/oid4vci/credential", req, {"Authorization": "Bearer " + token})
    body = js(t)
    if not step("credential issued", st == 200 and body.get("credentials"), f"{st} {t[:200]}"):
        return
    cred = body["credentials"][0]["credential"]
    parts = cred.split("~")
    v = ps256_verify(parts[0], issuer_jwk)
    ok = v is not None
    if ok:
        hdr, pl = v
        names = sorted(json.loads(unb64u(d))[1] for d in parts[1:] if d)
        digests = {b64u(hashlib.sha256(d.encode()).digest()) for d in parts[1:] if d}
        ok = (hdr.get("typ") == "dc+sd-jwt" and pl.get("cnf", {}).get("jwk") == w.jwk and pl.get("vct", "").endswith("/vct/BankAccountVC")
              and names == sorted(claims) and digests <= set(pl.get("_sd", [])) and "holder_name" not in pl)
    step("SD-JWT VC verifies, bound to the wallet key, one disclosure per claim", ok)
    st, t, _ = call("POST", vc + "/oid4vci/credential", req, {"Authorization": "Bearer " + token})
    step("the c_nonce is spent once", st == 400 and js(t).get("error") in ("invalid_nonce", "credential_request_denied"), f"{st} {t[:120]}")
    st, _, _ = call("POST", vc + "/oid4vci/notification", {"notification_id": body.get("notification_id"), "event": "credential_accepted"},
                    {"Authorization": "Bearer " + token})
    step("notification", st == 204, f"{st}")
    if v is None:
        return
    jti, idx = v[1].get("jti"), v[1]["status"]["status_list"]["idx"]
    st, t, _ = call("POST", f"{vc}/v1/issuer/credentials/{jti}/status", {"status": "revoked"}, {"Idempotency-Key": uuid7()})
    step("credential revoked", st == 200, f"{st} {t[:120]}")
    bit = None
    for _ in range(8):  # the token is cached for a third of its ttl
        st, t, _ = call("GET", vc + "/status/2")
        pv = ps256_verify(t, issuer_jwk) if st == 200 else None
        bit = status_bit(pv[1], idx) if pv else None
        if bit == 1:
            break
        time.sleep(3)
    step("revocation shows in /status/2", bit == 1, f"bit {bit}")


def signed_request(vc, w, jwt, disclosure):
    """A relying party's OpenID4VP request, as a wallet meets it: link, signed request, DID document, answer, result."""
    st, t, _ = call("POST", vc + "/v1/oid4vp/requests", {"purpose": "age_check"}, {"Idempotency-Key": uuid7()})
    made = js(t)
    link = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(made.get("authorization_request", "")).query))
    did = link.get("client_id", "").removeprefix("decentralized_identifier:")
    base = "https://" + urllib.parse.unquote(did.removeprefix("did:web:"))
    if not step("OpenID4VP: the link names a signer and nothing unsigned",
                st == 201 and set(link) == {"client_id", "request_uri"} and did.startswith("did:web:") and link["request_uri"].startswith(base + "/"), f"{st} {t[:200]}"):
        return
    st, doc, _ = call("GET", vc + "/.well-known/did.json")
    methods = {m["id"]: m for m in js(doc).get("verificationMethod", [])}
    uri = link["request_uri"].replace(base, vc)
    st2, req, h = call("GET", uri, headers={"Accept": "application/oauth-authz-req+jwt"})
    kid = json.loads(unb64u(req.split(".")[0])).get("kid") if st2 == 200 else None
    v = es256_verify(req, methods[kid]["publicKeyJwk"]) if kid in methods and kid in js(doc).get("authentication", []) else None
    if not step("OpenID4VP: the request verifies under the platform's DID document",
                st == 200 and js(doc).get("id") == did and v is not None and v[0].get("typ") == "oauth-authz-req+jwt" and v[1].get("client_id") == link["client_id"]
                and v[1].get("response_uri", "").startswith(base + "/") and h.get("Content-Type", "").startswith("application/oauth-authz-req+jwt"),
                f"did.json {st}, request {st2} {req[:160]}"):
        return
    r = v[1]
    presented = f"{jwt}~{disclosure}~"
    kb = w.sign({"typ": "kb+jwt", "alg": "ES256"}, {"iat": int(time.time()), "aud": r["client_id"], "nonce": r["nonce"],
                                                    "sd_hash": b64u(hashlib.sha256(presented.encode()).digest())})
    query = r["dcql_query"]["credentials"][0]["id"]
    st, t, _ = call("POST", r["response_uri"].replace(base, vc), form={"vp_token": json.dumps({query: [presented + kb]}), "state": r["state"]})
    st2, t2, _ = call("GET", f"{vc}/v1/oid4vp/requests/{made['request_id']}")
    got = js(t2)
    step("OpenID4VP: the answer verifies and the relying party has the claim", st == 200 and got.get("status") == "verified"
         and list(got.get("result", {}).get("claims", {})) == ["AgeAbove18"], f"{st} {t[:120]}; {st2} {t2[:160]}")
    st, _, _ = call("GET", uri)
    st2, _, _ = call("GET", f"{vc}/v1/oid4vp/requests/{made['request_id']}")
    step("OpenID4VP: an answered request is gone and its claims are given once", st == 404 and st2 == 410, f"{st} {st2}")


def uidai_ovse(vc, verifier_id):
    w = Wallet()
    st, t, _ = call("POST", vc + "/uidai-sandbox/v1/credentials", {"resident": "sbx-asha", "format": "dc+sd-jwt", "holder_jwk": w.jwk},
                    {"Idempotency-Key": uuid7()})
    issued = js(t)
    if not step("UIDAI sandbox issues an SD-JWT (simulated)", st == 201 and issued.get("simulated") is True, f"{st} {t[:160]}"):
        return
    parts = issued["credential"].split("~")
    jwt, disclosures = parts[0], [d for d in parts[1:] if d]
    by_name = {json.loads(unb64u(d))[1]: d for d in disclosures}

    def present(names, nonce):
        base = jwt + "~" + "".join(by_name[n] + "~" for n in names)
        kb = w.sign({"typ": "kb+jwt", "alg": "ES256"},
                    {"iat": int(time.time()), "aud": verifier_id, "nonce": nonce, "sd_hash": b64u(hashlib.sha256(base.encode()).digest())})
        st, t, _ = call("POST", vc + "/v1/ovse/presentations", {"format": "dc+sd-jwt", "presentation": base + kb, "purpose": "age_check", "nonce": nonce},
                        {"Idempotency-Key": uuid7()})
        return st, js(t)

    n1 = "n-" + secrets.token_hex(12)
    st, r = present(["AgeAbove18"], n1)
    ok = st == 200 and r.get("verified") is True and r.get("claims", {}).get("AgeAbove18") is not None and r.get("consent_receipt")
    step("OVSE verifies age_check with only AgeAbove18 disclosed", ok, f"{st} {json.dumps(r)[:200]}")
    st2, r2 = present(["AgeAbove18"], n1)
    step("the nonce is single use", st2 == 422, f"{st2}")
    if "ResidentName" in by_name:
        st3, _ = present(["AgeAbove18", "ResidentName"], "n-" + secrets.token_hex(12))
        step("more than the purpose uses is refused", st3 == 422, f"{st3}")
    signed_request(vc, w, jwt, by_name["AgeAbove18"])
    st4, t4, _ = call("POST", f"{vc}/uidai-sandbox/v1/credentials/{issued['credential_id']}/status", {"status": "revoked"})
    st5, _ = present(["AgeAbove18"], "n-" + secrets.token_hex(12))
    step("after revocation the presentation is refused", st4 == 204 and st5 == 422, f"revoke {st4} {t4[:80]}, present {st5}")
    if ok:
        st6, t6, _ = call("DELETE", f"{vc}/v1/ovse/consents/{r['consent_receipt_id']}", None, {"Idempotency-Key": uuid7()})
        step("consent deleted with a signed receipt", st6 == 200 and js(t6).get("jws", "").count(".") == 2, f"{st6} {t6[:120]}")


# ---- a test device (ADR-034 §5): EAT as COSE_Sign1 (RFC 9052), ES256, CWT claims with the nonce in claim 10 ----

APPROVED_RULE = "c17fc2a8bbed8c38cd3a320ff15640b612c5a0769d6846891eff05cdcd22878f"  # edge/core/rules/offline_limit.wasm


def cbor(v):
    """A minimal deterministic CBOR encoder: ints, bytes, text, lists, dicts (enough for an EAT)."""
    def head(major, n):
        if n < 24:
            return bytes([major << 5 | n])
        for ai, size in ((24, 1), (25, 2), (26, 4), (27, 8)):
            if n < 1 << (8 * size):
                return bytes([major << 5 | ai]) + n.to_bytes(size, "big")
        raise ValueError("too large")
    if isinstance(v, bool) or v is None:
        raise ValueError("unsupported")
    if isinstance(v, int):
        return head(0, v) if v >= 0 else head(1, -1 - v)
    if isinstance(v, bytes):
        return head(2, len(v)) + v
    if isinstance(v, str):
        b = v.encode()
        return head(3, len(b)) + b
    if isinstance(v, list):
        return head(4, len(v)) + b"".join(cbor(x) for x in v)
    if isinstance(v, dict):
        return head(5, len(v)) + b"".join(cbor(k) + cbor(x) for k, x in v.items())
    raise ValueError(type(v))


class Device:
    """A throwaway test device: its own P-256 key (the device key; the human's key is a separate Wallet)."""

    def __init__(self):
        self.id = "ci-device-" + secrets.token_hex(6)
        self.key = ec.generate_private_key(ec.SECP256R1())
        n = self.key.public_key().public_numbers()
        self.sec1 = b"\x04" + n.x.to_bytes(32, "big") + n.y.to_bytes(32, "big")

    def eat(self, nonce):
        protected = cbor({1: -7})  # alg ES256
        payload = cbor({10: nonce, 256: b"\x01" + hashlib.sha256(self.sec1).digest(), -70002: APPROVED_RULE})
        to_sign = cbor(["Signature1", protected, b"", payload])
        r, s_ = decode_dss_signature(self.key.sign(to_sign, ec.ECDSA(hashes.SHA256())))
        sign1 = cbor([protected, {}, payload, r.to_bytes(32, "big") + s_.to_bytes(32, "big")])
        return b"\xd2" + sign1  # tag 18, COSE_Sign1


def register_device(dev, ns="security"):
    line = f"{dev.id} {dev.sec1.hex()}\n"
    cm = subprocess.run(["kubectl", "-n", ns, "create", "configmap", "attestation-devices-ci", f"--from-literal=devices={line}",
                         "--dry-run=client", "-o", "yaml"], capture_output=True, text=True)
    ok = cm.returncode == 0 and subprocess.run(["kubectl", "apply", "-f", "-"], input=cm.stdout, capture_output=True, text=True).returncode == 0
    return step("test device registered with the attestation verifier", ok, dev.id)


def unregister_device(ns="security"):
    subprocess.run(["kubectl", "-n", ns, "delete", "configmap", "attestation-devices-ci", "--ignore-not-found"], capture_output=True)


def jcs(o):
    """RFC 8785 for what the mandates carry here (ASCII keys, strings, integers): sorted keys, no spaces."""
    return json.dumps(o, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()


LOAD_MANDATES = 8   # people buying at once in the load below


def surface_event(vc, dev, human, action, mandate_id, digest):
    st, t, _ = call("POST", f"{vc}/v1/surface/challenges", {"device_id": dev.id})
    if st != 200:
        return None, f"challenge {st} {t[:120]}"
    nonce = unb64u(js(t)["nonce"])
    eat = dev.eat(nonce)
    p = {"jti": b64u(secrets.token_bytes(18)), "action": action, "mandate_id": mandate_id, "iat": int(time.time()), "device_id": dev.id,
         "eat_nonce": b64u(nonce), "eat_digest": b64u(hashlib.sha256(eat).digest()), "binary_sha256": APPROVED_RULE}
    if digest:
        p["digest"] = digest
    return {"event_jws": human.sign({"alg": "ES256", "typ": "surface-event+jwt"}, p), "device_eat": b64u(eat)}, ""


def closed_load(vc, opened, agent, rate, seconds, warmup=5):
    """k6 (tests/perf/closed-mandates.js, open model) at `rate` checks/s for `seconds`, through the port-forward.

    The checks are spread over the opened mandates ((id, digest) each): purchases of one mandate wait for each other by
    design (its cap), so a burst at one mandate would measure that queue instead of the service. A few plain reads run
    beside them: when those are slow in the same seconds, the machine or the database stalled, not the check.
    The closed mandates are signed here with the agent key this process holds; k6 gets only the single-use tokens.
    The port-forward adds its own latency under concurrency, so the p99 is an upper bound for an in-mesh caller."""
    import os
    import shutil
    import tempfile
    local = shutil.which("k6")
    if not local and not shutil.which("docker"):
        print("  · k6 closed-mandate load: skipped (neither k6 nor docker on this host)")
        return
    n = max(1, rate // 4) * (warmup + 1) + rate * seconds + rate  # a second's slack in each phase
    toks = []
    for i in range(n):
        mid, digest = opened[i % len(opened)]
        c = {"type": "difme.mandate.closed.v1", "mandate_id": uuid7(), "open_mandate_id": mid, "open_mandate_digest": digest,
             "nonce": "k6-" + secrets.token_hex(12), "amount_minor": 100, "currency": "INR", "counterparty": "m-ci", "iat": int(time.time()),
             "action": {"kind": "purchase", "item_ref": "sku:ci", "quantity": 1}, "document_hashes": {"cart": b64u(hashlib.sha256(b"cart").digest())}}
        toks.append({"mandate": mid, "jws": agent.sign({"alg": "ES256", "typ": "mandate+jwt"}, c), "key": uuid7()})
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    with tempfile.TemporaryDirectory() as d:
        with open(os.path.join(d, "tokens.json"), "w") as f:
            json.dump(toks, f)
        env = {"TARGET": vc, "RATE": str(rate), "SECONDS": str(seconds), "WARMUP": str(warmup)}
        if local:
            cmd = [local, "run", "--quiet", "--summary-export", f"{d}/summary.json", f"{root}/tests/perf/closed-mandates.js"]
            env["TOKENS"] = f"{d}/tokens.json"
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=seconds + warmup + 240, env={**os.environ, **env})
        else:
            # as this process's user: the token directory is private to it (0700), and the image's own user is another
            # uid, which could neither read the tokens nor write the summary (cluster-verify 48920791870)
            cmd = ["docker", "run", "--rm", "--network", "host", "--user", f"{os.getuid()}:{os.getgid()}",
                   "-v", f"{d}:/work", "-v", f"{root}/tests/perf:/scripts:ro"]
            cmd += [x for k, v in env.items() for x in ("-e", f"{k}={v}")]
            cmd += ["grafana/k6:1.8.2", "run", "--quiet", "--summary-export", "/work/summary.json", "/scripts/closed-mandates.js"]
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=seconds + warmup + 240)
        try:
            summ = json.load(open(os.path.join(d, "summary.json")))
        except (OSError, ValueError):
            step("k6 closed-mandate load ran", False, (r.stderr or r.stdout)[-300:])
            return
    for line in [x for x in r.stderr.splitlines() if "closed mandate " in x][:5] + [x for x in r.stderr.splitlines() if "slow " in x][:20]:
        print("  · k6:", line[-260:])
    dur = summ["metrics"].get("http_req_duration{phase:steady}") or summ["metrics"]["http_req_duration"]
    look = summ["metrics"].get("http_req_duration{phase:reads}", {})
    chk = summ["metrics"].get("checks{phase:steady}") or summ["metrics"].get("checks", {})
    reqs = summ["metrics"].get("http_reqs", {}).get("count", 0)
    dropped = summ["metrics"].get("dropped_iterations", {}).get("count", 0)
    p99 = dur.get("p(99)", float("inf"))
    step(f"k6: closed-mandate checks at {rate}/s for {seconds} s all allowed", chk.get("value", chk.get("rate", 0)) == 1 and dropped == 0,
         f"{reqs} requests, checks {chk.get('passes', '?')}/{chk.get('passes', 0) + chk.get('fails', 0)}, dropped {dropped}")
    step(f"k6: closed-mandate check p99 <= 400 ms at {rate}/s (through the port-forward)", p99 <= 400,
         f"p50 {dur.get('p(50)', 0):.1f} ms, p95 {dur.get('p(95)', 0):.1f} ms, p99 {p99:.1f} ms, max {dur.get('max', 0):.1f} ms; "
         f"plain reads beside them: p50 {look.get('p(50)', 0):.1f} ms, p99 {look.get('p(99)', 0):.1f} ms, max {look.get('max', 0):.1f} ms")


def mandate_positive(vc, status_uri="https://vc.difme.local/status/1", platform="did:web:vc.difme.local", k6=None):
    dev, human, agent = Device(), Wallet(), Wallet()
    if not register_device(dev):
        return
    try:
        thumb = b64u(hashlib.sha256(jcs({"crv": "P-256", "kty": "EC", "x": human.jwk["x"], "y": human.jwk["y"]})).digest())
        mid, now = uuid7(), int(time.time())
        m = {"type": "difme.mandate.open.v1", "mandate_id": mid, "iss": "urn:ietf:params:oauth:jwk-thumbprint:sha-256:" + thumb,
             "principals": {"human": {"holder_jwk": human.jwk, "foundational_vc_digest": b64u(hashlib.sha256(b"vc").digest())},
                            "agent": {"workload": "spiffe://difme.local/ns/partner-agent/sa/partner-agent", "agent_jwk": agent.jwk},
                            "platform": platform},
             "cnf": {"jwk": agent.jwk}, "max_delegation_depth": 1, "action_schema": "https://schemas.difme.local/difme.action.purchase.v1.json",
             "policy_constraints": {"currency": "INR", "max_order_minor": 50_000, "cap_minor": 100_000_000, "allowed_counterparties": ["m-ci"]},
             "disclosure_hashes": {"tnc": b64u(hashlib.sha256(b"tnc").digest())}, "step_up_triggers": ["esign"],
             "iat": now, "exp": now + 3600, "status": {"status_list": {"idx": secrets.randbelow(100_000) + 1000, "uri": status_uri}}}
        digest = b64u(hashlib.sha256(jcs(m)).digest())
        jws = human.sign({"alg": "ES256", "typ": "mandate+jwt"}, m)
        # A mounted ConfigMap reaches the pod within the kubelet sync period (about a minute) and the verifier reads
        # it on its next 10 s tick; until then the EAT fails "signature". Each attempt takes a fresh challenge.
        deadline = time.time() + 150
        while True:
            ev, why = surface_event(vc, dev, human, "register", mid, digest)
            if not step("verifier challenge relayed (POST /v1/surface/challenges)", ev is not None, why):
                return
            body = {"jws": jws, "surface_event": ev}
            st, t, _ = call("POST", f"{vc}/v1/mandates/open", body, {"Idempotency-Key": uuid7()})
            if st == 201 or "signature" not in t or time.time() > deadline:
                break
            time.sleep(10)
        if not step("mandate opened with a TEE-signed surface event and an affirming EAT", st == 201 and js(t).get("state") == "registered", f"{st} {t[:160]}"):
            return
        st2, t2, _ = call("POST", f"{vc}/v1/mandates/open", body, {"Idempotency-Key": uuid7()})
        step("the same surface event is refused a second time", st2 in (403, 409), f"{st2} {t2[:120]}")
        # the holder lists what they gave, whoever registered it (ADR-039); another key's owner sees nothing of it
        def listed(w):
            proof = w.sign({"alg": "ES256", "typ": "mandate-list+jwt", "jwk": w.jwk}, {"aud": status_uri.split("/status/")[0], "iat": int(time.time())})
            st, t, _ = call("POST", f"{vc}/v1/mandates/held", {"proof": proof})
            return st, [(x["mandate_id"], x["state"]) for x in js(t).get("mandates", [])]
        mine, others = listed(human), listed(agent)
        step("the holder lists the mandate; the agent's key lists none", mine == (200, [(mid, "registered")]) and others == (200, []), f"{mine} {others}")
        # eSign started by the human on the trusted surface (no agent identity on the call)
        ev, why = surface_event(vc, dev, human, "esign", mid, digest)
        st, t, _ = call("POST", f"{vc}/v1/mandates/{mid}/esign", ev or {}, {"Idempotency-Key": uuid7()})
        txn = js(t).get("txn_id")
        ok = step("eSign started by the human (202)", st == 202 and bool(txn), f"{st} {t[:160]} {why}")
        state = ""
        for _ in range(30 if ok else 0):
            _, tt, _ = call("GET", f"{vc}/v1/mandates/{mid}/esign/{txn}")
            state = js(tt).get("state", "")
            if state in ("signed", "failed"):
                break
            time.sleep(1)
        if ok:
            step("the mock ESP signs it", state == "signed", state)
        # a bank's document (ADR-035): signed only when the phone confirmed exactly this text
        ref, text = uuid7(), "Terms of the check: INR \u20b91"
        ev, why = surface_event(vc, dev, human, "esign", ref, b64u(hashlib.sha256(text.encode()).digest()))
        doc = {"reference": ref, "holder_jwk": human.jwk, "surface_event": ev or {}}
        st, t, _ = call("POST", f"{vc}/v1/esign/documents", {**doc, "document": text + "0"}, {"Idempotency-Key": uuid7()})
        step("a document other than the one confirmed is refused", st == 403, f"{st} {t[:160]} {why}")
        ev, why = surface_event(vc, dev, human, "esign", ref, b64u(hashlib.sha256(text.encode()).digest()))
        st, t, _ = call("POST", f"{vc}/v1/esign/documents", {**doc, "surface_event": ev or {}, "document": text}, {"Idempotency-Key": uuid7()})
        txn, state = js(t).get("txn_id"), js(t).get("state")
        for _ in range(30 if st == 202 else 0):
            if state in ("signed", "failed"):
                break
            time.sleep(1)
            state = js(call("GET", f"{vc}/v1/esign/documents/{ref}/{txn}")[1]).get("state")
        step("a bank's document is signed by the human", state == "signed", f"{st} {t[:160]} {state} {why}")
        # closed-mandate checks within bounds, timed, once the human has signed (the mandate has an esign step-up,
        # so until then every closed mandate is refused "not_signed") (ADR-034 budget: p99 <= 400 ms)
        times, refused, why_refused = [], 0, ""
        for i in range(200):
            c = {"type": "difme.mandate.closed.v1", "mandate_id": uuid7(), "open_mandate_id": mid, "open_mandate_digest": digest,
                 "nonce": "ci-" + secrets.token_hex(12), "amount_minor": 100, "currency": "INR", "counterparty": "m-ci", "iat": int(time.time()),
                 "action": {"kind": "purchase", "item_ref": "sku:ci", "quantity": 1}, "document_hashes": {"cart": b64u(hashlib.sha256(b"cart").digest())}}
            t0 = time.perf_counter()
            stc, tc, _ = call("POST", f"{vc}/v1/mandates/{mid}/closed", {"jws": agent.sign({"alg": "ES256", "typ": "mandate+jwt"}, c)}, {"Idempotency-Key": uuid7()})
            times.append((time.perf_counter() - t0) * 1000)
            refused += stc != 200
            if stc != 200 and not why_refused:
                why_refused = f"first: {stc} {tc[:160]}"
        times.sort()
        p50, p99 = times[len(times) // 2], times[int(len(times) * 0.99) - 1]
        step("closed-mandate checks within bounds allowed", refused == 0, f"{refused} of {len(times)} refused {why_refused}")
        step("closed-mandate check p99 <= 400 ms (through the port-forward)", p99 <= 400, f"p50 {p50:.1f} ms, p99 {p99:.1f} ms")
        if k6:
            opened = []
            for _ in range(LOAD_MANDATES):
                one = {**m, "mandate_id": uuid7(), "step_up_triggers": [],
                       "status": {"status_list": {"idx": secrets.randbelow(100_000) + 1000, "uri": status_uri}}}
                d1 = b64u(hashlib.sha256(jcs(one)).digest())
                ev, why = surface_event(vc, dev, human, "register", one["mandate_id"], d1)
                st, t, _ = call("POST", f"{vc}/v1/mandates/open", {"jws": human.sign({"alg": "ES256", "typ": "mandate+jwt"}, one), "surface_event": ev},
                                {"Idempotency-Key": uuid7()})
                if st == 201:
                    opened.append((one["mandate_id"], d1))
                else:
                    why = f"{st} {t[:160]} {why}"
            if step(f"{LOAD_MANDATES} more mandates opened for the load", len(opened) == LOAD_MANDATES, why):
                closed_load(vc, opened, agent, *k6)
        ev, why = surface_event(vc, dev, human, "revoke", mid, None)
        st, t, _ = call("POST", f"{vc}/v1/mandates/{mid}/revoke", ev or {}, {"Idempotency-Key": uuid7()})
        step("revoked on the trusted surface", st == 200 and js(t).get("state") == "revoked", f"{st} {t[:120]} {why}")
        c = {"type": "difme.mandate.closed.v1", "mandate_id": uuid7(), "open_mandate_id": mid, "open_mandate_digest": digest,
             "nonce": "ci-" + secrets.token_hex(12), "amount_minor": 100, "currency": "INR", "counterparty": "m-ci", "iat": int(time.time()),
             "action": {"kind": "purchase", "item_ref": "sku:ci", "quantity": 1}, "document_hashes": {"cart": b64u(hashlib.sha256(b"cart").digest())}}
        st, t, _ = call("POST", f"{vc}/v1/mandates/{mid}/closed", {"jws": agent.sign({"alg": "ES256", "typ": "mandate+jwt"}, c)}, {"Idempotency-Key": uuid7()})
        step("after revocation a closed mandate is refused", st == 422, f"{st} {t[:120]}")
    finally:
        unregister_device()


def esign_refusals(vc):
    agent = "By=spiffe://difme.local/ns/vc/sa/vc-mandate-svc;Hash=0;URI=spiffe://difme.local/ns/partner-agent/sa/partner-agent"
    st, t, _ = call("POST", f"{vc}/v1/mandates/{uuid7()}/esign", {"event_jws": "a.b.c", "device_eat": "ZWF0"},
                    {"Idempotency-Key": uuid7(), "X-Forwarded-Client-Cert": agent})
    step("NoAutonomousESign: an agent workload is refused", st == 403 and "NoAutonomousESign" in t, f"{st} {t[:120]}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--vc", default="http://127.0.0.1:18095")
    ap.add_argument("--verifier-id", default="https://vc.difme.local/ovse")
    ap.add_argument("--log", help="file with the service log, read after the flows ran")
    ap.add_argument("--log-cmd", help="shell command printing the service log (e.g. kubectl logs), run after the flows")
    ap.add_argument("--k6", metavar="RATE:SECONDS", help="with --register-device: a k6 open-model load of closed-mandate checks (tests/perf/closed-mandates.js, docker)")
    ap.add_argument("--register-device", action="store_true", help="register a throwaway test device with the attestation verifier (kubectl) and run the positive mandate and eSign paths")
    a = ap.parse_args()
    print("== credentials and mandates (ADR-034)")
    jwk = issuer_and_status(a.vc)
    if jwk:
        oid4vci(a.vc, jwk)
    uidai_ovse(a.vc, a.verifier_id)
    esign_refusals(a.vc)
    if a.register_device:
        k6 = tuple(int(x) for x in a.k6.split(":")) if a.k6 else None
        mandate_positive(a.vc, k6=k6)
    lines = None
    if a.log:
        lines = open(a.log, encoding="utf-8", errors="replace").read().splitlines()
    elif a.log_cmd:
        lines = subprocess.run(a.log_cmd, shell=True, capture_output=True, text=True, errors="replace").stdout.splitlines()
    if lines is not None:
        hits = [l for l in lines if AADHAAR.search(HEX_ID.sub("#", l))]
        step("no Aadhaar-shaped value in the service log", not hits, hits[0][:160] if hits else "")
    print("vc: ok" if not FAILS else f"vc: FAILED ({', '.join(FAILS)})")
    return 1 if FAILS else 0


if __name__ == "__main__":
    sys.exit(main())
