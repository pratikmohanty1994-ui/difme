#!/usr/bin/env python3
"""End-to-end Tazama check against the deployed fraud profile (the cluster counterpart of ci/tazama-e2e.sh).

Sends real messages to the deployed TMS (kubectl port-forward) and reads Tazama's verdicts from its evaluation database
(tazama_evaluation on postgres-docdb, through kubectl exec):
  1. a payment: pacs.008 + pacs.002 with a fresh EndToEndId -> evaluated with both payment typologies
     (difme-901-902: velocity rules 901/902; difme-fraud-model: DIFME's ONNX model as rule D01);
  2. a 3-D Secure authentication as the ACS sends it (services/scheme-sim/internal/acs/tazama/pain001.json) -> scored by
     difme-3ds-risk (and difme-intent-divergence at 0), so velocity rules and D02 never count an authentication as a payment (ADR-027);
  3. rule D02 end to end with one purchase counted once (ADR-023): a fresh debtor makes six purchases, each one the
     ACS's authentication (pain.001, same debtor account, a large amount) followed by the hub's pacs.008 + pacs.002, and
     purchase 3's report re-sent (a retried fraud check). Rule 901 must say .01 on purchase 1 and .02 on purchase 2 (one
     and two payments in the day; counted authentications would make them .02/.03); D02 must say .x01 (fewer than 5
     earlier payments) on purchases 1-5 and .03 on purchase 6 (INR 200 against 100, 110, 90, 105, 95: z = 12.65, value
     1265; counted authentications or re-sent reports would change the history and the value).
  4. a task award as exchange-svc sends it (ci/tazama/pain013.json, produced by TazamaIntegrity) -> scored by
     difme-agent-integrity (rule D04) only: the buyer's own agent wins with two linked co-bidders and concentrated awards
     (150 + 150 + 100), so D04 says .03 with value 400 and the typology scores 400 (ADR-037 §1).
  5. an agent's account-to-account instruction (pain.001 with DifmeIntentCtx) -> rule D05: within the signed intent .01,
     to another payee .03 (ADR-040 C4).
Exact typology scores depend on the deployed fraud scorer and on earlier traffic, so they are printed, not asserted
(the local test, with a fixed stand-in scorer and an empty database, asserts them); part 3 uses its own debtor, so its
rule results are asserted. Exit 1 on a failed check.

Templates: ci/tazama/pacs008.json and pacs002.json (frms-coe-lib's test samples, extracted), the ACS's pain.001 and
the exchange's pain.013."""
import json
import os
import pathlib
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[1]
PORT = int(os.environ.get("TAZAMA_TMS_PORT", "13000"))
TMS = f"http://127.0.0.1:{PORT}/v1/evaluate/iso20022/"


# ci/tazama-e2e.sh runs these same checks on containers: it names the PostgreSQL container and TMS is already on PORT.
LOCAL_PG = os.environ.get("TAZAMA_PG_CONTAINER")
if LOCAL_PG:
    PSQL = ["docker", "exec", LOCAL_PG, "psql", "-U", "postgres"]
else:
    PSQL = ["kubectl", "-n", "database-tier", "exec", "postgres-docdb-0", "-c", "postgres", "--", "psql", "-U", "difme"]


def new_id():
    return uuid.uuid4().hex


def post(kind, body):
    req = urllib.request.Request(TMS + kind, data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return f"{e.code} {e.read().decode()[:200]}"


def psql(sql):
    r = subprocess.run([*PSQL, "-d", "tazama_evaluation", "-tAc", sql], capture_output=True, text=True)
    return r.stdout.strip()


def d01(e2e):
    """Rule D01's own result in the evaluation: sub-rule and reason (.err = scorer not reached; .01/.02/.03 = scored)."""
    sql = (f"select string_agg(distinct (r->>'subRuleRef') || ' ' || coalesce(r->>'reason', ''), '; ') from evaluation, "
           f"jsonb_array_elements(evaluation->'report'->'tadpResult'->'typologyResult') t, "
           f"jsonb_array_elements(t->'ruleResults') r where evaluation::text like '%{e2e}%' and r->>'id' like 'D01%'")
    return psql(sql) or "-"


def typologies(e2e, tries=30):
    """'cfg=result' per typology of the evaluation that mentions e2e, sorted; '' when none arrived."""
    sql = (f"select string_agg(t->>'cfg' || '=' || (t->>'result'), ' ' order by t->>'cfg') from evaluation, "
           f"jsonb_array_elements(evaluation->'report'->'tadpResult'->'typologyResult') t where evaluation::text like '%{e2e}%'")
    for _ in range(tries):
        out = psql(sql)
        if out:
            return out
        time.sleep(2)
    return ""


def rule_result(key, rule, tries=30):
    """(subRuleRef, indpdntVarbl) of `rule` (an id prefix such as '901@' or 'D02@') in the evaluation mentioning key."""
    sql = (f"select (r->>'subRuleRef') || ' ' || coalesce(r->>'indpdntVarbl', '-') from evaluation, "
           f"jsonb_array_elements(evaluation->'report'->'tadpResult'->'typologyResult') t, "
           f"jsonb_array_elements(t->'ruleResults') r where evaluation::text like '%{key}%' and r->>'id' like '{rule}%' limit 1")
    for _ in range(tries):
        out = psql(sql)
        if out:
            ref, _, val = out.partition(" ")
            return ref, val
        time.sleep(2)
    return "-", "-"


def status(e2e):
    return psql(f"select evaluation->'report'->>'status' from evaluation where evaluation::text like '%{e2e}%' limit 1")


def main():
    if LOCAL_PG:
        return run()
    pf = subprocess.Popen(["kubectl", "-n", "fraud", "port-forward", "svc/tazama-tms", f"{PORT}:3000"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", PORT), timeout=1).close()
                break
            except OSError:
                time.sleep(0.2)
        return run()
    finally:
        pf.terminate()


def run():
    ok = True
    now = time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime())
    # 1. payment
    e2e = new_id()
    a = json.loads((ROOT / "ci/tazama/pacs008.json").read_text())
    b = json.loads((ROOT / "ci/tazama/pacs002.json").read_text())
    a["FIToFICstmrCdtTrf"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": now})
    a["FIToFICstmrCdtTrf"]["CdtTrfTxInf"]["PmtId"]["EndToEndId"] = e2e
    b["FIToFIPmtSts"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": now})
    b["FIToFIPmtSts"]["TxInfAndSts"]["OrgnlEndToEndId"] = e2e
    for kind, msg in (("pacs.008.001.10", a), ("pacs.002.001.12", b)):
        code = post(kind, msg)
        if code != 200:
            print(f"  tazama payment: FAILED - TMS answered {code} to {kind}")
            return 1
        time.sleep(2)
    got = typologies(e2e)
    cfgs = sorted(x.split("=")[0] for x in got.split()) if got else []
    want = ["difme-901-902@1.0.0", "difme-fraud-model@1.0.0"]
    print(f"  tazama payment {e2e}: status {status(e2e) or '-'}, typologies {got or 'none'}; rule D01: {d01(e2e)[:160]}")
    if cfgs != want:
        print(f"  tazama payment: FAILED - expected typologies {want}")
        ok = False
    # 2. 3-D Secure authentication (pain.001), as the ACS sends it
    e3 = "acs-" + new_id()
    p = json.loads((ROOT / "services/scheme-sim/internal/acs/tazama/pain001.json").read_text())
    p.pop("TenantId", None)
    p["CstmrCdtTrfInitn"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": now})
    p["CstmrCdtTrfInitn"]["PmtInf"]["CdtTrfTxInf"]["PmtId"]["EndToEndId"] = e3
    code = post("pain.001.001.11", p)
    if code != 200:
        print(f"  tazama 3DS: FAILED - TMS answered {code} to pain.001")
        return 1
    got3 = typologies(e3)
    cfgs3 = sorted(x.split("=")[0] for x in got3.split()) if got3 else []
    print(f"  tazama 3DS {e3}: typologies {got3 or 'none'}; rule D01: {d01(e3)[:160]}")
    if cfgs3 != ["difme-3ds-risk@1.0.0", "difme-intent-divergence@1.0.0"] or "difme-intent-divergence@1.0.0=0" not in got3.split():
        print("  tazama 3DS: FAILED - expected difme-3ds-risk, and difme-intent-divergence at 0 (no double counting of authentications)")
        ok = False
    ok = count_once() and ok
    ok = award() and ok
    ok = a2a() and ok
    print("  tazama end to end: " + ("ok" if ok else "FAILED"))
    return 0 if ok else 1


def award():
    """Part 4: a task award (pain.013) reaches rule D04 alone, with the exchange's context."""
    e4 = "award-" + new_id()
    m = json.loads((ROOT / "ci/tazama/pain013.json").read_text())
    now = time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime())
    m["CdtrPmtActvtnReq"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": now})
    tx = m["CdtrPmtActvtnReq"]["PmtInf"]["CdtTrfTxInf"]
    tx["PmtId"]["EndToEndId"] = e4
    tx["SplmtryData"]["Envlp"]["Doc"]["DifmeAgentCtx"] = {
        "channel": "task-award", "selfAward": True, "linked": False, "linkedBids": 2, "buyerAwards30d": 6,
        "winnerShare30d": 0.9, "providerAwards24h": 3, "affirmZ": 0}
    code = post("pain.013.001.09", m)
    if code != 200:
        print(f"  tazama award: FAILED - TMS answered {code} to pain.013")
        return False
    got = typologies(e4)
    ref, val = rule_result(e4, "D04@")
    print(f"  tazama award {e4}: typologies {got or 'none'}; rule D04 {ref} {val}")
    cfg, _, score = got.partition("=")
    try:
        scored = float(score) == 400
    except ValueError:
        scored = False
    if cfg != "difme-agent-integrity@1.0.0" or not scored or ref != ".03" or val.split(".")[0] != "400":
        print("  tazama award: FAILED - expected difme-agent-integrity only, D04 .03 400, typology 400")
        return False
    return True


def a2a():
    """Part 5: an agent's A2A instruction (pain.001 with DifmeIntentCtx, ADR-040 C4): one within the signed intent scores
    0, one to another payee is STEP_UP_REQUIRED (D05 .03, typology 200)."""
    ok = True
    for payee, want_ref, want in (("grocer", ".01", 0), ("stranger", ".03", 200)):
        key = "a2a-" + new_id()
        p = json.loads((ROOT / "services/scheme-sim/internal/acs/tazama/pain001.json").read_text())
        p.pop("TenantId", None)
        ms = int(time.time() * 1000)
        p["CstmrCdtTrfInitn"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime())})
        tx = p["CstmrCdtTrfInitn"]["PmtInf"]["CdtTrfTxInf"]
        tx["PmtId"]["EndToEndId"] = key
        tx["SplmtryData"]["Envlp"]["Doc"]["DifmeIntentCtx"] = {
            "channel": "a2a-mandate", "periodCount": 1, "periodLimit": 10, "payeeChanged": False, "deviceChanged": False, "agentChanged": False,
            "intent": {"amountMinor": 50000, "payee": "grocer", "category": "groceries", "notBeforeMs": ms - 1000, "notAfterMs": ms + 86400000},
            "instruction": {"amountMinor": 20000, "payee": payee, "category": "groceries", "atMs": ms}}
        code = post("pain.001.001.11", p)
        if code != 200:
            print(f"  tazama a2a: FAILED - TMS answered {code} to pain.001")
            return False
        got = dict(x.split("=") for x in typologies(key).split())
        ref, val = rule_result(key, "D05@")
        print(f"  tazama a2a to the {payee}: typologies {got or 'none'}; rule D05 {ref} {val}")
        if ref != want_ref or float(got.get("difme-intent-divergence@1.0.0", -1)) != want:
            print(f"  tazama a2a: FAILED - expected D05 {want_ref} and difme-intent-divergence {want}")
            ok = False
    return ok


def count_once():
    """Part 3: rules 901 and D02 on a fresh debtor whose purchases are also authenticated by the ACS (ADR-023)."""
    debtor = "d02-" + new_id()[:12]
    t0 = time.time() - 600
    amounts = [100, 110, 90, 105, 95, 200]
    got901, got02 = [], []
    for i, amt in enumerate(amounts):
        at = time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(t0 + 60 * i))
        e2e = new_id()
        # The ACS's authentication of this purchase, on the same debtor account as Tazama keys it (id + scheme + agent).
        p = json.loads((ROOT / "services/scheme-sim/internal/acs/tazama/pain001.json").read_text())
        p.pop("TenantId", None)
        p["CstmrCdtTrfInitn"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": at})
        pi = p["CstmrCdtTrfInitn"]["PmtInf"]
        pi["DbtrAcct"]["Id"]["Othr"][0].update({"Id": debtor, "SchmeNm": {"Prtry": "MSISDN"}})
        pi["DbtrAgt"]["FinInstnId"]["ClrSysMmbId"]["MmbId"] = "typology003"
        pi["Dbtr"]["Id"]["PrvtId"]["Othr"][0]["Id"] = debtor
        pi["CdtTrfTxInf"]["PmtId"]["EndToEndId"] = "acs-" + e2e
        for f in ("InstdAmt", "EqvtAmt"):
            pi["CdtTrfTxInf"]["Amt"][f]["Amt"]["Amt"] = 5000
        if post("pain.001.001.11", p) != 200:
            print("  tazama count-once: FAILED - TMS refused the pain.001")
            return False
        # The hub's report (pacs.008 + pacs.002), re-sent once for purchase 3.
        first = None
        for _ in range(2 if i == 2 else 1):
            a = json.loads((ROOT / "ci/tazama/pacs008.json").read_text())
            b = json.loads((ROOT / "ci/tazama/pacs002.json").read_text())
            a["FIToFICstmrCdtTrf"]["GrpHdr"].update({"MsgId": new_id(), "CreDtTm": at})
            tx = a["FIToFICstmrCdtTrf"]["CdtTrfTxInf"]
            tx["PmtId"]["EndToEndId"] = e2e
            tx["DbtrAcct"]["Id"]["Othr"][0]["Id"] = debtor
            tx["Dbtr"]["Id"]["PrvtId"]["Othr"][0]["Id"] = debtor
            for f in ("InstdAmt", "IntrBkSttlmAmt"):
                tx[f]["Amt"]["Amt"] = amt
            status_id = new_id()
            b["FIToFIPmtSts"]["GrpHdr"].update({"MsgId": status_id, "CreDtTm": at})
            b["FIToFIPmtSts"]["TxInfAndSts"]["OrgnlEndToEndId"] = e2e
            for kind, msg in (("pacs.008.001.10", a), ("pacs.002.001.12", b)):
                if post(kind, msg) != 200:
                    print(f"  tazama count-once: FAILED - TMS refused the {kind}")
                    return False
                time.sleep(1)
            first = first or status_id
        got901.append(rule_result(first, "901@"))
        got02.append(rule_result(first, "D02@"))
    print(f"  tazama count-once {debtor}: rule 901 per purchase {got901}; rule D02 per purchase {got02}")
    ok = True
    if [r for r, _ in got901[:2]] != [".01", ".02"]:
        print("  tazama count-once: FAILED - rule 901 should see 1 then 2 payments (authentications or re-sent reports counted?)")
        ok = False
    if [r for r, _ in got02] != [".x01"] * 5 + [".03"]:
        print("  tazama count-once: FAILED - rule D02 should be .x01 on purchases 1-5, then .03")
        ok = False
    if got02[5][1] not in ("1265", "-"):
        print(f"  tazama count-once: FAILED - D02 value {got02[5][1]}, expected 1265 (z over the 5 earlier payments only)")
        ok = False
    return ok


if __name__ == "__main__":
    sys.exit(main())
