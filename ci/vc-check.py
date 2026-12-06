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
4. NoAutonomousESign: an agent workload's eSign call is refused (403), whatever it carries.
5. No value shaped like an Aadhaar number in the service's log.
The positive mandate and eSign paths need a device registered with the attestation verifier (none in development:
every device fails closed); they are covered by the unit tests (MandatesTest, EsignTest).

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
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature

AADHAAR = re.compile(r"(^|\D)[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}(\D|$)")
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
    st4, t4, _ = call("POST", f"{vc}/uidai-sandbox/v1/credentials/{issued['credential_id']}/status", {"status": "revoked"})
    st5, _ = present(["AgeAbove18"], "n-" + secrets.token_hex(12))
    step("after revocation the presentation is refused", st4 == 204 and st5 == 422, f"revoke {st4} {t4[:80]}, present {st5}")
    if ok:
        st6, t6, _ = call("DELETE", f"{vc}/v1/ovse/consents/{r['consent_receipt_id']}", None, {"Idempotency-Key": uuid7()})
        step("consent deleted with a signed receipt", st6 == 200 and js(t6).get("jws", "").count(".") == 2, f"{st6} {t6[:120]}")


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
    a = ap.parse_args()
    print("== credentials and mandates (ADR-034)")
    jwk = issuer_and_status(a.vc)
    if jwk:
        oid4vci(a.vc, jwk)
    uidai_ovse(a.vc, a.verifier_id)
    esign_refusals(a.vc)
    lines = None
    if a.log:
        lines = open(a.log, encoding="utf-8", errors="replace").read().splitlines()
    elif a.log_cmd:
        lines = subprocess.run(a.log_cmd, shell=True, capture_output=True, text=True, errors="replace").stdout.splitlines()
    if lines is not None:
        hits = [l for l in lines if AADHAAR.search(l)]
        step("no Aadhaar-shaped value in the service log", not hits, hits[0][:160] if hits else "")
    print("vc: ok" if not FAILS else f"vc: FAILED ({', '.join(FAILS)})")
    return 1 if FAILS else 0


if __name__ == "__main__":
    sys.exit(main())
