#!/usr/bin/env python3
"""Network tokens through Hyperswitch on the deployed rails profile (master list item 11: tokenise -> fetch, TAVV).

1. Turns network tokenization on for the marketplace merchant's business profile (admin API).
2. Saves a card: a customer-initiated payment with setup_future_usage=off_session. Hyperswitch asks the scheme's token
   service (scheme-sim /nts/generate) for a network token.
3. Charges the saved card off-session (recurring_details = the payment method). Hyperswitch fetches a cryptogram
   (scheme-sim /nts/token, TAVV) for the token.
Evidence: Hyperswitch's answers, and scheme-sim's "nts:" log lines (last four digits only).
Informational: prints what happened and exits 0 unless Hyperswitch can't be reached at all.
Port-forward: svc/hyperswitch 18285 -> 8080. Keys from Secret acquirer/hyperswitch (admin-api-key)."""
import base64
import json
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

PORT, MERCHANT = 18285, "difme_marketplace"
# card_network: Hyperswitch tokenises only cards whose network is in network_tokenization_supported_card_networks
# (Visa, AmericanExpress, Mastercard). It normally derives the network from its BIN table, which doesn't know the test
# BIN 437551, so without it no token was ever requested (cluster run 51).
CARD = {"card_number": "4375510000000015", "card_exp_month": "12", "card_exp_year": "2030",
        "card_holder_name": "nt check", "card_cvc": "123", "card_network": "Visa"}


def kubectl(*args):
    return subprocess.run(["kubectl", *args], capture_output=True, text=True).stdout.strip()


def call(method, path, body=None, headers=None):
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}/{path}", method=method,
                                 data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", "Accept": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=40) as r:
            txt = r.read().decode()
            return r.status, json.loads(txt) if txt.strip() else {}
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, json.loads(txt)
        except ValueError:
            return e.code, {"raw": txt[:200]}
    except OSError as e:
        return 0, {"raw": str(e)}


def short(d, keys):
    return {k: d.get(k) for k in keys if isinstance(d, dict) and d.get(k) is not None}


def main():
    adm = base64.b64decode(kubectl("-n", "acquirer", "get", "secret", "hyperswitch", "-o", "jsonpath={.data.admin-api-key}") or b"").decode()
    if not adm:
        print("  network tokens: no admin key (Secret acquirer/hyperswitch)")
        return 0
    pf = subprocess.Popen(["kubectl", "-n", "acquirer", "port-forward", "svc/hyperswitch", f"{PORT}:8080"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", PORT), timeout=1).close()
                break
            except OSError:
                time.sleep(0.2)
        return run(adm)
    finally:
        pf.terminate()


def run(adm):
    admin = {"Authorization": "admin-api-key=" + adm}
    # The rails-worker creates the merchant and its card connector on its first card payment. When this check runs
    # first (cluster run 61: "no API key (HTTP 401)", the merchant didn't exist yet), it creates them the same way.
    if call("GET", f"accounts/{MERCHANT}", headers=admin)[0] != 200:
        code, m = call("POST", "accounts", {"merchant_id": MERCHANT, "merchant_name": "DIFME marketplace",
                                            "return_url": "https://difme.local/return"}, admin)
        print(f"  network tokens: merchant {MERCHANT} created -> HTTP {code} {'' if code == 200 else str(m)[:160]}")
        acq = base64.b64decode(kubectl("-n", "rails", "get", "secret", "rails-worker-psp", "-o", "jsonpath={.data.acquirer-api-key}") or b"").decode()
        types = [{"payment_method_type": t, "minimum_amount": 1, "maximum_amount": 1_000_000_000,
                  "recurring_enabled": True, "installment_payment_enabled": False} for t in ("credit", "debit")]
        mca = {"connector_type": "payment_processor", "connector_name": "stripe_test", "test_mode": True, "disabled": False,
               "connector_account_details": {"auth_type": "HeaderKey", "api_key": acq},
               "payment_methods_enabled": [{"payment_method": "card", "payment_method_types": types}]}
        code, c = call("POST", f"account/{MERCHANT}/connectors", mca, admin)
        if code == 401:   # as rails-worker: this route wants the merchant's own key (run 68: admin key refused)
            _, k0 = call("POST", f"api_keys/{MERCHANT}", {"name": "nt-check-setup", "expiration": "never"}, admin)
            code, c = call("POST", f"account/{MERCHANT}/connectors", mca, {"api-key": (k0 or {}).get("api_key", "")})
        print(f"  network tokens: card connector stripe_test -> HTTP {code} {'' if code == 200 else str(c)[:160]}")
    code, k = call("POST", f"api_keys/{MERCHANT}", {"name": "nt-check", "expiration": "never"}, admin)
    key = k.get("api_key") if isinstance(k, dict) else None
    if not key:
        print(f"  network tokens: no API key (HTTP {code})")
        return 0
    api = {"api-key": key}
    # Hyperswitch's BIN table doesn't know the test BIN 437551, and pre_payment_tokenization needs the card's network
    # (Visa/Mastercard/Amex) after the BIN lookup: register it (admin cards_info API; a repeat is a duplicate).
    code, ci = call("POST", "cards/create", {"card_iin": CARD["card_number"][:6], "card_network": "Visa",
                                             "card_type": "CREDIT", "card_issuer": "DIFME TEST", "card_issuing_country": "INDIA"}, admin)
    print(f"  network tokens: BIN {CARD['card_number'][:6]} as Visa in Hyperswitch's card info -> HTTP {code} "
          f"{'' if code == 200 else str(ci)[:160]}")
    # 1. network tokenization on for the merchant's business profile (v1 profile routes take the merchant's API key;
    #    run 49: the admin key got 401)
    code, profiles = call("GET", f"account/{MERCHANT}/business_profile", headers=api)
    if code != 200 or not profiles:
        print(f"  network tokens: business profiles -> HTTP {code} {str(profiles)[:200]}")
        return 0 if code else 1
    pid = profiles[0]["profile_id"]
    # Both flags: this Hyperswitch asks the token service for a network token before the connector call only when
    # is_pre_network_tokenization_enabled is also on (payments.rs is_pre_network_tokenization_enabled; cluster run 58:
    # card saved off_session, 0 tokenisations with only the first flag).
    code, p = call("POST", f"account/{MERCHANT}/business_profile/{pid}",
                   {"is_network_tokenization_enabled": True, "is_pre_network_tokenization_enabled": True,
                    # off-session charges on the saved token by its network transaction id (patch hyperswitch/0002)
                    "is_connector_agnostic_mit_enabled": True}, api)
    print(f"  network tokens: profile {pid} network tokenization -> HTTP {code} "
          f"{short(p, ['is_network_tokenization_enabled', 'is_pre_network_tokenization_enabled', 'is_connector_agnostic_mit_enabled'])} {str(p)[:160] if code != 200 else ''}")
    cust = "nt-check-" + uuid.uuid4().hex[:10]
    code, c = call("POST", "customers", {"customer_id": cust, "name": "nt check"}, api)
    print(f"  network tokens: customer {cust} -> HTTP {code}")
    # 2. save the card (customer present): Hyperswitch tokenises it with the scheme
    code, pay = call("POST", "payments", {
        "amount": 100, "currency": "INR", "confirm": True, "customer_id": cust, "setup_future_usage": "off_session",
        "payment_method": "card", "payment_method_type": "credit", "authentication_type": "no_three_ds",
        "customer_acceptance": {"acceptance_type": "offline"}, "payment_method_data": {"card": CARD}}, api)
    print(f"  network tokens: save-card payment -> HTTP {code} {short(pay, ['status', 'payment_method_id', 'customer_id', 'setup_future_usage', 'mandate_id', 'payment_method_status', 'error_code', 'error_message'])}")
    # Run 51: no payment_method_id came back and nothing was tokenised: list what the customer has saved.
    # Without a mandate the payment method is saved in the background after the response: poll for it.
    saved, code, pms = [], 0, {}
    for _ in range(10):
        code, pms = call("GET", f"customers/{cust}/payment_methods", headers=api)
        saved = pms.get("customer_payment_methods", []) if isinstance(pms, dict) else []
        if saved:
            break
        time.sleep(2)
    print(f"  network tokens: customer's saved payment methods -> HTTP {code} {len(saved)}: "
          f"{[short(x, ['payment_method_id', 'payment_method', 'recurring_enabled', 'requires_cvv']) for x in saved][:3]} {'' if code == 200 else str(pms)[:160]}")
    pm = (pay.get("payment_method_id") if isinstance(pay, dict) else None) or (saved[0].get("payment_method_id") if saved else None)
    if pm:
        code, m = call("GET", f"payment_methods/{pm}", headers=api)
        print(f"  network tokens: payment method {pm} -> HTTP {code} {short(m, ['payment_method', 'recurring_enabled', 'network_token', 'network_transaction_id', 'network_token_requestor_reference_id'])}")
        # 3. merchant-initiated charge on the saved card: Hyperswitch fetches a cryptogram for the network token
        code, mit = call("POST", "payments", {
            "amount": 100, "currency": "INR", "confirm": True, "customer_id": cust, "off_session": True,
            "recurring_details": {"type": "payment_method_id", "data": pm}}, api)
        print(f"  network tokens: off-session payment -> HTTP {code} {short(mit, ['status', 'error_code', 'error_message']) or str(mit)[:300]}")
    # Why no token was asked for (run 60: both flags on, 0 tokenisations): the router's own lines on network tokens.
    # pre_payment_tokenization runs only for a card whose network (after Hyperswitch's BIN lookup) is supported.
    import re
    rl = [l for l in kubectl("-n", "acquirer", "logs", "deploy/hyperswitch", "-c", "router", "--tail=20000").splitlines()
          if re.search(r"network.?token|tokeniz|card_network|pre_network|IR_39|eligible connector", l, re.I)]
    msgs = []
    for l in rl:   # the message of each line, without the generic span events (run 62 printed only those)
        m = re.search(r'"message":"((?:[^"\\]|\\.){0,300})', l)
        t = m.group(1) if m else l[:300]
        if not re.match(r"\[(SERVER_WRAP|HTTP REQUEST|API_CALL|.* - (START|END|EVENT))", t):
            msgs.append(t)
    print(f"  network tokens: router log lines on network tokens: {len(rl)}, with a message: {len(msgs)}")
    for t in msgs[-8:]:
        print("    router: " + t[:260])
    nts = [l for l in kubectl("-n", "card-network", "logs", "deploy/scheme-sim", "--tail=3000").splitlines() if "nts:" in l]
    print(f"  network tokens: scheme token service saw {sum('token issued' in l for l in nts)} tokenisation(s), "
          f"{sum('cryptogram' in l for l in nts)} cryptogram fetch(es)")
    for l in nts[-4:]:
        print("    " + l[:200])
    return 0


if __name__ == "__main__":
    sys.exit(main())
