#!/usr/bin/env python3
"""MF vertical on the cluster (ADR-035): mf-sim (namespace mf) settling through the Mifos payment hub and issuing
credentials through vc-mandate-svc. Needs the rails and vc profiles.

  1. catalogue and simulated KRA answer; an Aadhaar-like investor reference is refused (400);
  2. accounts opened through DifmeOpenAccount: the investor, the fund house's collection account (amc-sim-a-collection)
     and card-settlement (the funding source); the investor funded twice with on-us transfers through the PH-EE channel;
  3. the investor's own order: mf-sim pays account to account through the channel (Keycloak client difme-mf), the
     DifmeOnUsTransfer for it ends "done", units are allotted into a new folio, a MutualFundFolioVC offer comes back;
  4. an agent's order under a mandate the investor bounded but vc-mandate-svc does not know is refused (before any payment);
  5. a SIP on the folio, presented NACH-style on today's debit day: debited and allotted, offered as a SIPMandateVC.
Exit 1 on a failed check."""
import hashlib
import importlib.util
import pathlib
import sys
import time
import urllib.request
import uuid

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("mj", HERE / "mojaloop-cluster-check.py")
mj = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mj)
call, forward, flow_end, open_account, channel_transfer, steps = mj.call, mj.forward, mj.flow_end, mj.open_account, mj.channel_transfer, mj.steps
MF = 18196
BASE = f"http://127.0.0.1:{MF}"


def ok(cond, what, detail=""):
    print(f"  mf: {'ok' if cond else 'FAILED'} - {what}" + (f" ({str(detail)[:240]})" if detail and not cond else ""))
    return bool(cond)


def run(flux_auth):
    rid = uuid.uuid4().hex[:8]
    inv_acct, inv_ref = f"mf-inv-{rid}", f"inv_{rid}0001"
    good = True
    code, cat = call("GET", f"{BASE}/mf/v1/schemes")
    good &= ok(code == 200 and isinstance(cat, list) and cat and all(s.get("simulated") for s in cat), "catalogue (simulated, direct plans)", cat)
    lc = next((s for s in cat if s.get("code") == "SIM-LC-01"), {}) if isinstance(cat, list) else {}
    sid = lc.get("sid_sha256", "")
    try:
        with urllib.request.urlopen(f"{BASE}/mf/v1/schemes/SIM-LC-01/sid", timeout=10) as r:
            text = r.read()
    except OSError as e:
        text = str(e).encode()
    good &= ok(len(str(lc.get("isin", ""))) == 12 and hashlib.sha256(text).hexdigest() == sid,
               "scheme carries an ISIN-shaped code and the SHA-256 of its scheme information document", lc)
    code, k = call("GET", f"{BASE}/kra/v1/status/{inv_ref}")
    good &= ok(code == 200 and isinstance(k, dict) and k.get("simulated"), f"KRA status {k.get('status') if isinstance(k, dict) else k}")
    if isinstance(k, dict) and k.get("status") == "ON_HOLD":   # the simulated KRA holds about one in eight
        inv_ref = f"inv_{rid}0002"
    code, r = call("GET", f"{BASE}/kra/v1/status/x2345-6789-0123x")
    good &= ok(code == 400, "Aadhaar-like investor reference refused", r)

    if not all(open_account(flux_auth, n) for n in ("card-settlement", "amc-sim-a-collection", inv_acct)):
        return ok(False, "accounts opened through DifmeOpenAccount")
    for i in (1, 2):
        corr = f"mf-fund-{rid}-{i}"
        code, r = channel_transfer(corr, "card-settlement", "ACCOUNT_ID", inv_acct, "default")
        pid, state, end = flow_end(flux_auth, "DifmeOnUsTransfer-default", {"variables": "clientCorrelationId_eq_" + corr}) if code // 100 == 2 else (None, "", "")
        if not ok(code // 100 == 2 and state == "COMPLETED", f"investor funded ₹100 ({i}/2) through the channel", f"{code} {r} {state} {end}"):
            return False

    # the edge sets these from the customer's token; the port-forward stands in for it. Without them: 401.
    me = {"X-Difme-Investor": inv_ref, "X-Difme-Account": inv_acct}
    code, r = call("POST", f"{BASE}/mf/v1/investor/orders", {"order_id": f"ord-noid-{rid}", "investor_ref": inv_ref, "investor_account": inv_acct,
                                                              "scheme_code": "SIM-LC-01", "amount_minor": 10000})
    good &= ok(code == 401, "investor order without the gateway's identity refused", r)
    order = f"ord-{rid}"
    code, o = call("POST", f"{BASE}/mf/v1/investor/orders", {"order_id": order, "holder_name": "MF Check", "scheme_code": "SIM-LC-01",
                                                              "amount_minor": 10000, "nominee_hash": "nom-check", "sid_sha256": sid}, me, timeout=40)
    # units are allotted when the transfer completed; past mf-sim's wait the order is accepted (202) and settles later
    for _ in range(30):
        if code != 202:
            break
        time.sleep(3)
        code, o = call("GET", f"{BASE}/mf/v1/orders/{order}", headers=me)
        code = 201 if code == 200 and isinstance(o, dict) and o.get("status") == "allotted" else 202 if code == 200 and o.get("status") == "pending_settlement" else code
    if not isinstance(o, dict):
        o = {}
    first_units = o.get("units_x1e4") or 0
    good &= ok(code == 201 and o.get("status") == "allotted" and first_units > 0,
               "investor order allotted", f"{code} status={o.get('status')} reasons={o.get('reasons')}")
    folio = o.get("folio_ref")
    offer = o.get("credential_offer") or {}
    good &= ok(offer.get("type") == "MutualFundFolioVC" and str(offer.get("offer_link", "")).startswith("openid-credential-offer://"),
               "MutualFundFolioVC offered to the investor", offer or "no credential_offer")
    pid, state, end = flow_end(flux_auth, "DifmeOnUsTransfer-default", {"variables": "clientCorrelationId_eq_mf-" + order})
    good &= ok(pid and state == "COMPLETED", f"A2A into amc-sim-a-collection: DifmeOnUsTransfer {state or 'not found'}",
               steps(flux_auth, pid) if pid else "")

    bounds = {"mandate_id": f"mandate-{rid}", "allowed_categories": ["Equity: Large Cap"], "max_sebi_riskometer": 6,
              "max_expense_ratio_bps": 100, "max_order_minor": 50000, "monthly_cap_minor": 100000, "locked_nominee_hash": "nom-check"}
    code, r = call("POST", f"{BASE}/mf/v1/investor/bounds", bounds, me)
    good &= ok(code == 204, "investor set the mandate's bounds", r)
    agent = f"ag-{rid}"
    code, a = call("POST", f"{BASE}/mf/v1/agent/orders", {"order_id": agent, "investor_ref": inv_ref, "investor_account": inv_acct,
                                                          "scheme_code": "SIM-LC-01", "amount_minor": 10000, "nominee_hash": "nom-check",
                                                          "mandate_id": f"mandate-{rid}", "closed_mandate": "not.a.mandate", "sid_sha256": sid})
    good &= ok(code == 422 and isinstance(a, dict) and a.get("status") == "refused" and "closed mandate refused" in a.get("reasons", []),
               "agent order without a valid closed mandate refused",
               f"{code} status={a.get('status')} reasons={a.get('reasons')}" if isinstance(a, dict) else f"{code} {a}")

    sip = f"sip-{rid}"
    today = time.localtime()
    day = min(today.tm_mday, 28)
    code, s = call("POST", f"{BASE}/mf/v1/sips", {"sip_ref": sip, "folio_ref": folio, "scheme_code": "SIM-LC-01", "amount_minor": 10000,
                                                  "debit_day": day, "mandate_ref": f"umrn-{rid}"}, me)
    good &= ok(code == 201 and isinstance(s, dict) and (s.get("credential_offer") or {}).get("type") == "SIPMandateVC",
               "SIP registered and SIPMandateVC offered", s)
    date = time.strftime("%Y-%m-", today) + f"{day:02d}"
    code, n = call("POST", f"{BASE}/nach/v1/run", {"date": date}, timeout=60)
    res = [x for x in (n.get("results") or []) if x.get("sip_ref") == sip] if isinstance(n, dict) else []
    good &= ok(code == 200 and res and res[0]["status"] in ("debited", "pending"), f"NACH-style presentation on {date}", n)
    for _ in range(30):   # a pending debit is allotted when its transfer completes
        code, f = call("GET", f"{BASE}/rta/v1/folios/{folio}", headers=me)
        units = (f.get("units_x1e4") or {}).get("SIM-LC-01", 0) if isinstance(f, dict) else 0
        if units >= 2 * (first_units or 1):
            break
        time.sleep(3)
    good &= ok(code == 200 and units >= 2 * (first_units or 1), f"folio {folio} holds the order and the SIP instalment", f)
    return good


def main():
    if not mj.kubectl("-n", "mf", "get", "deploy", "mf-sim", "-o", "name"):
        print("  mf: mf-sim not deployed (vc profile)")
        return 1
    basic = mj.kubectl("-n", "rails", "get", "secret", "fluxnova", "-o", "jsonpath={.data.admin-basic}")
    if not basic:
        print("  mf: FAILED - no Secret rails/fluxnova (needs the rails profile)")
        return 1
    import base64
    flux_auth = "Basic " + base64.b64encode(base64.b64decode(basic)).decode()
    pfs = [forward("mf", "svc/mf-sim", MF, 8080), forward("rails", "deploy/ph-ee-connector-channel", mj.CHANNEL, 8080),
           forward("process", "svc/fluxnova", mj.FLUX, 8080)]
    try:
        return 0 if run(flux_auth) else 1
    finally:
        for p in pfs:
            p.terminate()


if __name__ == "__main__":
    sys.exit(main())
