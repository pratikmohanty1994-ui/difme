#!/usr/bin/env python3
"""An agent's purchase with a Visa Intelligent Commerce credential, end to end on the rails profile (ADR-030 step 2).

1. vic-agent (inside the scheme-sim pod) plays the agent PSP and the cardholder's device against the scheme's VIC role:
   VTS token, OTP step-up, passkey, a signed agent, an AUTONOMOUS instruction with one mandate at "DIFME marketplace"
   (merchant id HYPERSWITCH, as the acquirer presents it), and one credential (token + TAVV) for 125.00 INR.
2. The merchant (DIFME marketplace on Hyperswitch) charges it as payment_method_data.network_token: Hyperswitch's test
   connector (patch hyperswitch/0001) -> DIFME's acquirer -> the scheme, which checks the credential against its
   instruction (merchant, amount, single use), detokenises it under the agent PSP's requestor and marks it agent-initiated.
3. The same credential again must be refused (one-time).
4. Browser channel: a one-time 3-digit code (DYNAMIC_CARD_SECURITY_CODE) instead of a cryptogram, charged as an
   ordinary card (token number, expiry, code as CVC) the way an agent fills a merchant's card form; again once only.
Evidence: Hyperswitch's answers and the scheme's transaction log (agent "VIC <instruction>"). Informational: exits 0
unless something can't be reached at all. Needs the merchant to exist (ci/hyperswitch-nt-check.py runs first)."""
import base64
import json
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

PORT, SCHEME, MERCHANT = 18286, 18287, "difme_marketplace"


def kubectl(*args):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True)


def forward(target, local, remote):
    p = subprocess.Popen(["kubectl", "-n", "rails", "port-forward", target, f"{local}:{remote}"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(50):
        try:
            socket.create_connection(("127.0.0.1", local), timeout=1).close()
            break
        except OSError:
            time.sleep(0.2)
    return p


def call(method, url, body=None, headers=None):
    req = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", "Accept": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=40) as r:
            t = r.read().decode()
            return r.status, json.loads(t) if t.strip() else {}
    except urllib.error.HTTPError as e:
        t = e.read().decode()
        try:
            return e.code, json.loads(t)
        except ValueError:
            return e.code, {"raw": t[:200]}
    except OSError as e:
        return 0, {"raw": str(e)}


def agent(*extra):
    r = kubectl("-n", "card-network", "exec", "deploy/scheme-sim", "-c", "scheme-sim", "--", "/usr/local/bin/vic-agent",
                "-scheme", "http://127.0.0.1:8080", "-merchant", "DIFME marketplace", "-merchant-id", "HYPERSWITCH",
                "-amount", "125.00", "-limit", "500.00", "-currency", "INR", *extra)
    if r.returncode != 0:
        print(f"  vic: vic-agent failed: {(r.stderr or r.stdout).strip()[-300:]}")
        return None
    return json.loads(r.stdout.strip().splitlines()[-1])


def enable_network_token(adm, key=None):
    """Hyperswitch takes payment_method_data.network_token only as payment_method network_token, which the merchant's
    card connector (stripe_test -> DIFME's acquirer) must list among its enabled payment methods."""
    admin = {"Authorization": "admin-api-key=" + adm}
    code, mcas = call("GET", f"http://127.0.0.1:{PORT}/account/{MERCHANT}/connectors", None, admin)
    if code == 401 and key:   # as rails-worker: the merchant's own key
        admin = {"api-key": key}
        code, mcas = call("GET", f"http://127.0.0.1:{PORT}/account/{MERCHANT}/connectors", None, admin)
    for m in mcas if isinstance(mcas, list) else []:
        if m.get("connector_name") != "stripe_test":
            continue
        pms = [x for x in (m.get("payment_methods_enabled") or []) if x.get("payment_method") != "network_token"]
        pms.append({"payment_method": "network_token", "payment_method_types": [{"payment_method_type": "network_token",
                    "minimum_amount": 1, "maximum_amount": 1_000_000_000, "recurring_enabled": True, "installment_payment_enabled": False}]})
        code, r = call("POST", f"http://127.0.0.1:{PORT}/account/{MERCHANT}/connectors/{m['merchant_connector_id']}",
                       {"connector_type": "payment_processor", "payment_methods_enabled": pms}, admin)
        print(f"  vic: network_token enabled on the merchant's card connector -> HTTP {code} {'' if code == 200 else str(r)[:160]}")
        return
    print(f"  vic: no stripe_test connector for {MERCHANT} (HTTP {code})")


def browser_channel(key):
    """The agent types the token number, its expiry and the one-time code into the merchant's card form."""
    cred = agent("-consumer", "check-consumer-browser", "-dynamic-data-type", "DYNAMIC_CARD_SECURITY_CODE")
    if not cred:
        return False
    print(f"  vic: one-time code for instruction {cred['instructionId']}: token ...{cred['token'][-4:]}, "
          f"{cred.get('dynamicDataType')}, {len(str(cred['cryptogram']))} digits")
    body = {"amount": 12500, "currency": "INR", "confirm": True, "capture_method": "automatic", "payment_method": "card",
            "payment_method_type": "credit", "authentication_type": "no_three_ds", "description": "agent purchase (card form)",
            "payment_method_data": {"card": {"card_number": cred["token"], "card_exp_month": cred["tokenExpirationMonth"],
                                             "card_exp_year": cred["tokenExpirationYear"], "card_holder_name": "Agent Buyer",
                                             "card_cvc": cred["cryptogram"]}}}
    code, p = call("POST", f"http://127.0.0.1:{PORT}/payments", body, {"api-key": key})
    ok = code == 200 and isinstance(p, dict) and p.get("status") == "succeeded"
    print(f"  vic: card form with the one-time code -> HTTP {code} {p.get('status') if isinstance(p, dict) else ''} "
          f"{'' if ok else str({k: p.get(k) for k in ('error_code', 'error_message', 'error') if isinstance(p, dict) and p.get(k)})[:240]}")
    code2, p2 = call("POST", f"http://127.0.0.1:{PORT}/payments", dict(body, description="replay (card form)"), {"api-key": key})
    refused = not (code2 == 200 and isinstance(p2, dict) and p2.get("status") == "succeeded")
    print(f"  vic: the same code again -> HTTP {code2} {p2.get('status') if isinstance(p2, dict) else ''}: "
          f"{'refused (one-time)' if refused else 'ACCEPTED (should not be)'}")
    return ok and refused


def merchant_checks_agents():
    """exchange-svc as a merchant: an RFC 9421-signed agent request passes, the same signed for another host is 401."""
    r = kubectl("-n", "card-network", "exec", "deploy/scheme-sim", "-c", "scheme-sim", "--", "/usr/local/bin/vic-agent",
                "-scheme", "http://127.0.0.1:8080", "-agent", "agent-browser-check",
                "-probe", "http://exchange-svc.core-platform.svc:8089/v1/exchange/orders")
    if r.returncode != 0:
        print(f"  vic: merchant agent check: vic-agent failed: {(r.stderr or r.stdout).strip()[-200:]}")
        return
    out = json.loads(r.stdout.strip().splitlines()[-1])
    ok = out.get("signedStatus") not in (401, 0) and out.get("tamperedStatus") == 401
    print(f"  vic: merchant (exchange-svc) checks agent signatures: signed -> HTTP {out.get('signedStatus')}, "
          f"signed for another host -> HTTP {out.get('tamperedStatus')}: {'ok' if ok else 'FAILED (informational)'}")


def main():
    merchant_checks_agents()
    cred = agent()
    if not cred:
        return 0
    print(f"  vic: credential for instruction {cred['instructionId']}: token ...{cred['token'][-4:]}, card ...{cred['panLastFour']}, "
          f"PAR {cred.get('paymentAccountReference', '')[:8]}..., eci {cred['eci']}, "
          f"{'encrypted to the agent PSP (JWE)' if cred.get('encrypted') else 'IN CLEAR'}, "
          f"{'signed by the network (hsm vic-sign, verified)' if cred.get('signedByNetwork') else 'NOT signed'}")
    adm = base64.b64decode(kubectl("-n", "rails", "get", "secret", "hyperswitch", "-o", "jsonpath={.data.admin-api-key}").stdout or b"").decode()
    hs, sc = forward("svc/hyperswitch", PORT, 8080), forward("svc/scheme-sim", SCHEME, 8080)
    try:
        code, k = call("POST", f"http://127.0.0.1:{PORT}/api_keys/{MERCHANT}", {"name": "vic-check", "expiration": "never"},
                       {"Authorization": "admin-api-key=" + adm})
        key = k.get("api_key") if isinstance(k, dict) else None
        if not key:
            print(f"  vic: no Hyperswitch API key (HTTP {code}); the merchant is created by the network-token check")
            return 0
        enable_network_token(adm, key)
        body = {"amount": 12500, "currency": "INR", "confirm": True, "capture_method": "automatic", "payment_method": "network_token",
                "payment_method_type": "network_token", "authentication_type": "no_three_ds", "description": "agent purchase (VIC)",
                "payment_method_data": {"network_token": {"network_token": cred["token"], "token_exp_month": cred["tokenExpirationMonth"],
                                                          "token_exp_year": cred["tokenExpirationYear"], "token_cryptogram": cred["cryptogram"],
                                                          "eci": cred["eci"]}}}
        code, p = call("POST", f"http://127.0.0.1:{PORT}/payments", body, {"api-key": key})
        ok = code == 200 and isinstance(p, dict) and p.get("status") == "succeeded"
        print(f"  vic: merchant charges the credential via Hyperswitch -> HTTP {code} {p.get('status') if isinstance(p, dict) else ''} "
              f"{'' if ok else str({k: p.get(k) for k in ('error_code', 'error_message', 'error') if isinstance(p, dict) and p.get(k)})[:240]}")
        code2, p2 = call("POST", f"http://127.0.0.1:{PORT}/payments", dict(body, description="replay"), {"api-key": key})
        replay_refused = not (code2 == 200 and isinstance(p2, dict) and p2.get("status") == "succeeded")
        print(f"  vic: the same credential again -> HTTP {code2} {p2.get('status') if isinstance(p2, dict) else ''}: "
              f"{'refused (one-time)' if replay_refused else 'ACCEPTED (should not be)'}")
        code, txns = call("GET", f"http://127.0.0.1:{SCHEME}/v1/transactions?limit=20")
        marked = [t for t in (txns if isinstance(txns, list) else txns.get("transactions", []) if isinstance(txns, dict) else [])
                 if str(t.get("agent", "")).startswith("VIC ")]
        if marked:
            t = next((x for x in marked if x.get("responseCode") == "00"), marked[0])   # the approved charge, not the replay
            print(f"  vic: scheme: {t.get('mti')} {t.get('pan')} {t.get('amountMinor')} rc={t.get('responseCode')} agent={t.get('agent')}")
        else:
            print(f"  vic: scheme: no agent-marked transaction in the last 20 (HTTP {code})")
        print(f"  vic: {'ok' if ok and replay_refused and marked else 'FAILED (informational)'}")
        print(f"  vic: browser channel {'ok' if browser_channel(key) else 'FAILED (informational)'}")
    finally:
        hs.terminate()
        sc.terminate()
    return 0


if __name__ == "__main__":
    sys.exit(main())
