#!/usr/bin/env python3
"""3-D Secure end to end (ADR-027): merchant -> 3DS Server -> directory server -> ACS, cardholder in a real browser.

Cards are issued in card-issuer for the check (3-D Secure authenticates, it does not authorise, so their accounts are
never charged). Then:
1. Passkey: the issuer gives the cardholder a one-time enrolment link; the cardholder creates the card's passkey in
   Chromium (WebAuthn, virtual authenticator; payment extension for SPC). A purchase above the frictionless limit is
   challenged; on the merchant's checkout page the ACS's challenge (iframe) is answered with the passkey (SPC, or
   WebAuthn), the ACS sends the RReq through the DS and the 3DS Server reports Y with a CAVV.
2. Out-of-band: a card with the app channel; the ACS pushes the challenge (ntfy, on the card's random topic from card-issuer), the
   "app" reads it and approves (POST /3ds/oob/{acsTransID}), the cardholder continues in the browser: Y.
3. Frictionless: a small purchase on the passkey card: Y in the ARes (no challenge).
4. 3RI (merchant-initiated, deviceChannel 03): a card verification (non-payment) on the passkey card; the ACS answers
   without a challenge (it takes 3RI for non-payment only).
5. App channel, high value (with --scheme-ca): an app-SDK AReq for INR 2,00,000 on a card with SMS and email, sent to
   the ACS. The ARes's acsSignedContent must carry the ACS certificate the card scheme issued: its x5c chain verifies
   (openssl) against the scheme CA's root (GET /ca/root) and is not self-signed; the challenge opens with the
   information screen (template 07) that high-value purchases get before the passcode channels (multi-select).
Informational: prints each step and "3ds: ok" or FAILED; exit 0 unless nothing can be reached.
"""
import argparse
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))


def call(method, url, body=None, headers=None):
    req = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=40) as r:
            t = r.read().decode()
            return r.status, json.loads(t) if t.strip() else {}
    except urllib.error.HTTPError as e:
        t = e.read().decode()
        try:
            return e.code, json.loads(t)
        except ValueError:
            return e.code, {"raw": t[:300]}
    except OSError as e:
        return 0, {"raw": str(e)}


class Browser:
    def __init__(self, hosts, origins):
        args = ["node", os.path.join(HERE, "browser", "threeds.mjs")]
        for h in hosts:
            args += ["--host", h]
        self.p = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                  env={**os.environ, "CONSENT_ORIGINS": ",".join(origins)}, cwd=os.path.join(HERE, "browser"))

    def do(self, **c):
        self.p.stdin.write(json.dumps(c) + "\n")
        self.p.stdin.flush()
        line = self.p.stdout.readline()
        return json.loads(line) if line else {"done": "error", "text": "browser exited"}

    def close(self):
        self.p.stdin.close()
        self.p.wait(timeout=30)


def ntfy_message(base, topic, since):
    try:
        with urllib.request.urlopen(f"{base.rstrip('/')}/{topic}/json?poll=1&since={since}", timeout=10) as r:
            msgs = [json.loads(l) for l in r.read().decode().splitlines() if l.strip().startswith("{")]
    except OSError:
        return None
    msgs = [m for m in msgs if m.get("event") == "message"]
    return msgs[-1] if msgs else None


def main():
    a = argparse.ArgumentParser()
    a.add_argument("--card-issuer", required=True)
    a.add_argument("--acs", required=True, help="ACS API as this script reaches it")
    a.add_argument("--issuer-token", default="")
    a.add_argument("--threeds", required=True, help="3DS Server API as this script reaches it")
    a.add_argument("--ntfy")
    a.add_argument("--scheme-ca", help="scheme-sim, whose CA (GET /ca/root) issued the ACS signing certificate")
    a.add_argument("--host", action="append", default=[])
    a.add_argument("--origin", action="append", default=[], help="http origins the browser treats as secure")
    o = a.parse_args()
    iss = {"Authorization": "Bearer " + o.issuer_token} if o.issuer_token else {}
    fails = []

    def card(holder, channels):
        code, c = call("POST", f"{o.card_issuer.rstrip('/')}/v1/cards", {"product": "DEBIT", "account": 1, "holder": holder, "virtual": True,
                                                                        "channels": channels, "email": holder + "@difme.local",
                                                                        "mobile": "+919800000027"})
        return (c.get("panFull") or c.get("pan"), c.get("expiry"), c.get("id")) if code in (200, 201) else (None, f"HTTP {code} {c}", None)

    pan_a, exp_a, _ = card("3ds-passkey", ["email"])
    pan_b, exp_b, id_b = card("3ds-app", ["app"])
    print(f"  3ds: cards issued: passkey card ...{str(pan_a)[-4:]} ({exp_a}), app card ...{str(pan_b)[-4:]} ({exp_b})")
    if not pan_a or not pan_b:
        print("  3ds: FAILED (informational): no cards")
        return 0
    br = Browser(o.host, o.origin)
    try:
        code, link = call("POST", f"{o.acs.rstrip('/')}/3ds/fido/enrolment-links", {"acctNumber": pan_a}, iss)
        print(f"  3ds: issuer enrolment link -> HTTP {code} {'' if code == 200 else link}")
        if code == 200:
            r = br.do(op="enrol", url=link["url"])
            print(f"  3ds: browser: card passkey enrolment -> {r.get('done')} ({r.get('text')}), passkeys {r.get('passkeys')}")
            if r.get("done") != "registered":
                fails.append("enrolment")

        def auth(pan, exp, amount, channel="browser", spc=True, **kw):
            return call("POST", f"{o.threeds.rstrip('/')}/3dss/v1/authenticate", {"acctNumber": pan, "cardExpiryDate": exp, "amountMinor": amount,
                        "currency": "356", "merchantName": "DIFME marketplace", "channel": channel, "spc": spc,
                        "browser": {"userAgent": "Mozilla/5.0 (DIFME check)", "language": "en-IN", "tz": "-330", "ip": "10.0.0.1"}, **kw})

        def result(tid):
            for _ in range(20):
                code, rs = call("GET", f"{o.threeds.rstrip('/')}/3dss/v1/results/{tid}")
                if rs.get("via") == "rreq":
                    return rs
                time.sleep(1)
            return rs

        # 1a. merchant-initiated SPC: ARes S, the merchant's page calls SPC, AReq #2 carries the assertion
        code, ar = auth(pan_a, exp_a, 600000)
        print(f"  3ds: passkey card INR 6000.00, merchant supports SPC -> ARes {ar.get('transStatus')} methods {ar.get('authenticationMethod')} {'' if code == 200 else ar}")
        if ar.get("transStatus") == "S":
            r = br.do(op="open", url=ar["checkoutUrl"])
            print(f"  3ds: browser: checkout offers {r.get('ui')} (SPC dialog {r.get('spc')})")
            r = br.do(op="act", action="spc")
            if r.get("done") == "challenge":   # no SPC in this browser (Linux Chromium): the bank's challenge instead
                print(f"  3ds: browser: {r.get('text')}")
                r2 = br.do(op="open", url=ar["checkoutUrl"])
                r = br.do(op="act", action="passkey") if r2.get("ui") == "passkey" else {"text": "challenge ui " + str(r2.get("ui"))}
                time.sleep(1)
            code, rs = call("GET", f"{o.threeds.rstrip('/')}/3dss/v1/results/{ar['threeDSServerTransID']}")
            print(f"  3ds: browser: SPC -> page '{r.get('text')}'; AReq #2 {rs.get('transStatus')} ECI {rs.get('eci')} "
                  f"CAVV {'yes' if rs.get('authenticationValue') else 'no'} method {rs.get('authenticationMethod')}")
            if rs.get("transStatus") != "Y" or not rs.get("authenticationValue"):
                fails.append("merchant SPC")
        else:
            fails.append("merchant SPC (no S)")
        # 1b. issuer-initiated: no SPC at the merchant; the ACS's challenge page (iframe) uses SPC or WebAuthn
        code, ar = auth(pan_a, exp_a, 610000, spc=False)
        print(f"  3ds: passkey card INR 6100.00, merchant without SPC -> ARes {ar.get('transStatus')} methods {ar.get('authenticationMethod')} {'' if code == 200 else ar}")
        if ar.get("transStatus") == "C":
            r = br.do(op="open", url=ar["checkoutUrl"])
            print(f"  3ds: browser: checkout shows the ACS challenge: {r.get('ui')} (SPC {r.get('spc')})")
            r = br.do(op="act", action="passkey")
            rs = result(ar["threeDSServerTransID"])
            print(f"  3ds: browser: passkey -> page '{r.get('text')}'; RReq {rs.get('transStatus')} ECI {rs.get('eci')} "
                  f"CAVV {'yes' if rs.get('authenticationValue') else 'no'} method {rs.get('authenticationMethod')}")
            if rs.get("transStatus") != "Y" or not rs.get("authenticationValue"):
                fails.append("issuer passkey challenge")
        else:
            fails.append("issuer passkey challenge (no C)")
        # 2. out-of-band push
        since = str(int(time.time()) - 2)
        code, ar = auth(pan_b, exp_b, 600000)
        print(f"  3ds: app card INR 6000.00 -> ARes {ar.get('transStatus')} {'' if code == 200 else ar}")
        if ar.get("transStatus") == "C" and o.ntfy:
            # as the cardholder's app gets it; the topic itself is not printed: whoever has it can listen
            _, t = call("GET", f"{o.card_issuer.rstrip('/')}/v1/cards/{id_b}/push-topic")
            topic = t.get("topic") or "none"
            msg = None
            for _ in range(10):
                msg = ntfy_message(o.ntfy, topic, since)
                if msg:
                    break
                time.sleep(1)
            body = json.loads(msg.get("message", "{}")) if msg else {}
            guessed = ntfy_message(o.ntfy, f"difme-card-{pan_b[:6]}{pan_b[-4:]}", since)
            if guessed or pan_b[-4:] in topic:
                print("  3ds: FAILED: the push topic can be guessed from the card number")
                fails.append("push topic")
            print(f"  3ds: push (ntfy, the card's topic) -> {'\"' + msg.get('title', '') + '\"' if msg else 'NONE'} acsTransID {body.get('acsTransID')}")
            r = br.do(op="open", url=ar["checkoutUrl"])
            if body.get("acsTransID"):
                code, ok = call("POST", f"{o.acs.rstrip('/')}/3ds/oob/{body['acsTransID']}", {"approved": True}, iss)
                print(f"  3ds: app approves -> HTTP {code}")
            r = br.do(op="act", action="oob")
            rs = result(ar["threeDSServerTransID"])
            print(f"  3ds: browser: continue -> RReq {rs.get('transStatus')} ECI {rs.get('eci')} CAVV {'yes' if rs.get('authenticationValue') else 'no'}")
            if not msg or rs.get("transStatus") != "Y":
                fails.append("out-of-band")
        elif not o.ntfy:
            print("  3ds: out-of-band push not checked (no --ntfy)")
        # 3. frictionless
        code, ar = auth(pan_a, exp_a, 12500, spc=False)
        print(f"  3ds: passkey card INR 125.00 -> ARes {ar.get('transStatus')} ECI {ar.get('eci')} CAVV {'yes' if ar.get('authenticationValue') else 'no'}")
        if ar.get("transStatus") != "Y":
            # the ACS grants frictionless only on a NO_ALERT verdict from Tazama; without the fraud profile every verdict
            # is UNKNOWN and the ACS challenges by design (cluster-verify 2026-12-12, rails without fraud)
            if subprocess.run(["kubectl", "-n", "fraud", "get", "svc", "tazama-tms"], capture_output=True).returncode:
                print("  3ds: frictionless not checked: the fraud profile is not deployed (no verdict, so a challenge)")
            else:
                fails.append("frictionless")
        # 4. 3RI
        code, ar = auth(pan_a, exp_a, 100, channel="3ri", spc=False, threeRIInd="04", messageCategory="02")
        print(f"  3ds: 3RI (card verification, merchant-initiated, non-payment) -> ARes {ar.get('transStatus')} {ar.get('transStatusReason', '')} ECI {ar.get('eci')} {'' if code == 200 else ar}")
        if code != 200 or ar.get("transStatus") not in ("Y", "A", "N", "I"):
            fails.append("3RI")
        # 5. app channel, high value: the scheme-issued ACS certificate and the information screen
        if o.scheme_ca:
            fails += app_channel_high_value(o, card)
        else:
            print("  3ds: scheme-issued ACS certificate not checked (no --scheme-ca)")
    finally:
        br.close()
    print(f"  3ds: {'ok' if not fails else 'FAILED (informational): ' + ', '.join(fails)}")
    return 0


def app_channel_high_value(o, card):
    """Step 5: returns the failures."""
    import base64
    import tempfile
    pan, exp, _ = card("3ds-highvalue", ["sms", "email"])
    if not pan:
        print(f"  3ds: app channel: no card ({exp})")
        return ["app channel (no card)"]
    with tempfile.TemporaryDirectory() as d:
        # the SDK's ephemeral P-256 key (only its public half is sent; the key is thrown away)
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", f"{d}/k.pem"], check=True)
        der = subprocess.run(["openssl", "ec", "-in", f"{d}/k.pem", "-pubout", "-outform", "DER"], check=True, capture_output=True).stdout
        pt = der[-64:]   # uncompressed point x || y
        b64u = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
        areq = {"messageType": "AReq", "messageVersion": "2.3.1", "messageCategory": "01", "deviceChannel": "01",
                "threeDSServerTransID": "check-" + str(int(time.time() * 1000)), "dsTransID": "check-ds", "sdkTransID": "check-sdk",
                "sdkReferenceNumber": "DIFME-CHECK-SDK", "sdkEphemPubKey": {"kty": "EC", "crv": "P-256", "x": b64u(pt[:32]), "y": b64u(pt[32:])},
                "acctNumber": pan, "cardExpiryDate": exp, "purchaseAmount": "20000000", "purchaseCurrency": "356", "purchaseExponent": "2",
                "merchantName": "DIFME marketplace", "acquirerMerchantID": "DIFMESHOP01"}
        code, ar = call("POST", f"{o.acs.rstrip('/')}/3ds/areq", areq)
        rend = ar.get("acsRenderingType") or {}
        print(f"  3ds: app channel INR 200000.00 -> ARes {ar.get('transStatus')} template {rend.get('acsUiTemplate')} "
              f"signed content {'yes' if ar.get('acsSignedContent') else 'no'} {'' if code == 200 else ar}")
        fails = []
        if ar.get("transStatus") != "C" or rend.get("acsUiTemplate") != "07":
            fails.append("high-value information screen")
        jws = ar.get("acsSignedContent") or ""
        try:
            hdr = json.loads(base64.urlsafe_b64decode(jws.split(".")[0] + "=="))
            x5c = hdr.get("x5c") or []
        except Exception as e:   # noqa: BLE001 - reported below
            x5c = []
            print(f"  3ds: acsSignedContent header unreadable: {e}")
        code, root = call_text(f"{o.scheme_ca.rstrip('/')}/ca/root")
        if code != 200 or not x5c:
            print(f"  3ds: scheme root HTTP {code}, x5c entries {len(x5c)}")
            return fails + ["scheme-issued ACS certificate"]
        pem = lambda b64: "-----BEGIN CERTIFICATE-----\n" + "\n".join(b64[i:i + 64] for i in range(0, len(b64), 64)) + "\n-----END CERTIFICATE-----\n"
        open(f"{d}/root.pem", "w").write(root)
        open(f"{d}/leaf.pem", "w").write(pem(x5c[0]))
        open(f"{d}/chain.pem", "w").write("".join(pem(c) for c in x5c[1:]) or root)
        v = subprocess.run(["openssl", "verify", "-partial_chain", "-CAfile", f"{d}/root.pem", "-untrusted", f"{d}/chain.pem", f"{d}/leaf.pem"],
                           capture_output=True, text=True)
        subj = subprocess.run(["openssl", "x509", "-in", f"{d}/leaf.pem", "-noout", "-subject", "-issuer"], capture_output=True, text=True).stdout
        self_signed = len(set(line.split("=", 1)[-1].strip() for line in subj.strip().splitlines())) == 1
        print(f"  3ds: ACS signing certificate: {' / '.join(subj.split(chr(10))).strip()} -> {v.stdout.strip() or v.stderr.strip()}")
        if v.returncode != 0 or self_signed:
            fails.append("scheme-issued ACS certificate")
        return fails


def call_text(url):
    try:
        with urllib.request.urlopen(url, timeout=20) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, ""
    except Exception:   # noqa: BLE001 - unreachable
        return 0, ""


if __name__ == "__main__":
    sys.exit(main())
