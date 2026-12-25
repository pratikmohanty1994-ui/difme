#!/usr/bin/env python3
"""Who may use each route at the edge. Customers and staff sign in to one realm, so a route that only checks a token lets
both in: every route behind that realm names its groups. A route without a policy must be listed here with the reason.
Reads the manifests; needs no cluster."""
import glob
import json
import sys

import yaml

STAFF_REALM = "/realms/difme"
ANY_SIGNED_IN = {"bank-app-apply": "an applicant is in no group yet; saga-orchestrator scopes everything to the token's subject"}
NO_POLICY = {
    "agent-psp-consent": "the cardholder's page, opened by a one-time link; approval needs their passkey",
    "aa-enclave": "every request is signed by a registered party",
    "back-office": "static files of the console",
    "back-office-flags": "which parts the console shows; nothing secret",
    "commerce": "requests signed by a registered agent, a seller's token, or an assistant's",
    "device-challenge": "a nonce for the device's attestation",
    "fix-edge-certificate": "the FIX edge's public certificate, for partners to pin",
    "identity": "Keycloak itself",
    "offermate-referrals": "an affiliate network's own key",
    "open-finance-agents": "FAPI: DPoP-bound tokens and signed requests, checked by open-finance-gw",
    "phone-push": "a phone's own notices, read only: the topic in the path is 128 random bits",
    "sample-market": "simulated shops and banks: public pages that hold nothing (profile offermate-sim)",
    "task-market": "requests signed by a registered agent",
    "vc-wallet": "OpenID4VCI and OpenID4VP: codes, proofs and signed requests, checked by vc-mandate-svc",
}

routes, policies, bad = {}, {}, []
for name in glob.glob("deploy/**/*.yaml", recursive=True):
    with open(name) as f:
        try:
            docs = list(yaml.safe_load_all(f))
        except yaml.YAMLError:
            continue   # a template, not a manifest
    for d in docs:
        if not isinstance(d, dict): continue
        if d.get("kind") == "HTTPRoute" and any(p["name"] == "difme-edge" for p in d["spec"].get("parentRefs", [])):
            routes[d["metadata"]["name"]] = d
        if d.get("kind") == "SecurityPolicy":
            for t in d["spec"].get("targetRefs", []): policies.setdefault(t["name"], []).append(d["spec"])

with open("deploy/platform/security/keycloak/difme-realm.json") as f:
    groups = {g["name"] for g in json.load(f)["groups"]}
allowed = {}
for r in routes:
    ps = policies.get(r, [])
    if not ps and r not in NO_POLICY: bad.append(f"{r}: no SecurityPolicy, and no reason in this file")
    for p in ps:
        if not any(j["issuer"].endswith(STAFF_REALM) for j in p.get("jwt", {}).get("providers", [])): continue
        rules = p.get("authorization", {})
        named = {v for x in rules.get("rules", []) for c in x["principal"].get("jwt", {}).get("claims", []) if c["name"] == "groups" for v in c["values"]}
        allowed[r] = named
        if r in ANY_SIGNED_IN: continue
        if rules.get("defaultAction") != "Deny" or not named: bad.append(f"{r}: any signed-in customer or member of staff gets in; name the groups")
        if named - groups: bad.append(f"{r}: groups the realm does not have: {sorted(named - groups)}")
        if "ops.difme.local" in routes[r]["spec"]["hostnames"] and "customers" in named: bad.append(f"{r}: customers on the staff console")

with open("backoffice/apps/shell/public/config.json") as f:
    for part in json.load(f)["remotes"]:
        if set(part["groups"]) - groups: bad.append(f"console part {part['id']}: groups the realm does not have: {sorted(set(part['groups']) - groups)}")
        api = allowed.get(f"back-office-{part['id']}")
        if api is not None and set(part["groups"]) - api: bad.append(f"console part {part['id']}: {sorted(set(part['groups']) - api)} see it, but the edge refuses them its API")

print("\n".join(bad) or f"{len(routes)} routes at the edge: {len(allowed)} by staff or customer group, the others each with their own check")
sys.exit(1 if bad else 0)
