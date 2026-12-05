#!/usr/bin/env python3
"""Writes pack.json (the FR-01 parameters the component embeds) from verticals/fr01-buy/vertical.yaml.
`gen-pack.py --check` fails when pack.json is stale."""
import json, os, sys
import yaml

here = os.path.dirname(os.path.abspath(__file__))
v = yaml.safe_load(open(os.path.join(here, "../../../../verticals/fr01-buy/vertical.yaml")))
pack = {"id": v["id"], "weights": v["weights"], "flowWeights": v["flow_weights"],
        "collateral": {"alpha": v["collateral"]["alpha"], "gammaRev": v["collateral"]["gamma_rev"], "minMinor": v["collateral"]["min_minor"]},
        "latencyMaxMicros": v["auction"]["latency_max_ms"] * 1000, "backups": v["auction"]["backups"],
        "reputation": {"alphaBase": v["reputation"]["alpha_base"], "referenceMinor": v["reputation"]["reference_minor"]},
        "slashing": {"iso51Bps": v["slashing"]["iso_51_bps"], "otherDeclineBps": v["slashing"]["other_decline_bps"]},
        "guaranteeFundBps": v["settlement"]["guarantee_fund_bps_of_fee"]}
text = json.dumps(pack, indent=2, sort_keys=True) + "\n"
out = os.path.join(here, "pack.json")
if "--check" in sys.argv:
    if open(out).read() != text:
        sys.exit("pack.json is stale: run plugins/fr01-buy/gen-pack.py")
else:
    open(out, "w").write(text)
