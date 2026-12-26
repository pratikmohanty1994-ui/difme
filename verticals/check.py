#!/usr/bin/env python3
"""Validates every vertical pack (ADR-020) against the kernel's contract. Run by `make check AREA=verticals` and CI.
A pack is config the kernel loads, so a bad pack has to fail here, not at the first auction."""
import pathlib
import sys
import xml.etree.ElementTree as ET

import yaml

ROOT = pathlib.Path(__file__).resolve().parent
DOMAINS = {"finance", "compute", "physical", "identity", "data"}
STATUS = {"live", "planned"}
AUCTIONS = {"sbba", "rfq"}
REQUIRED = ["id", "name", "goal", "status", "domain", "weights", "collateral", "auction", "price_basis", "settlement",
            "evidence", "rails", "dpi"]
# A mandate pack (ADR-035, kind: mandate) has no auction: the principal chooses within bounds they signed.
MANDATE_REQUIRED = ["id", "name", "goal", "status", "domain", "mandate_bounds", "settlement", "evidence", "rails", "dpi", "rules"]


def weights_ok(w, where, errs):
    try:
        vals = [float(w["price"]), float(w["reputation"]), float(w["latency"])]
    except (KeyError, TypeError, ValueError):
        errs.append(f"{where}: weights need price, reputation, latency"); return
    if any(v < 0 or v > 1 for v in vals) or abs(sum(vals) - 1) > 1e-9:
        errs.append(f"{where}: weights must be in [0,1] and sum to 1 (got {vals})")


def check(pack: pathlib.Path, errs: list[str], seen: set[str]) -> None:
    v = yaml.safe_load(pack.read_text(encoding="utf-8"))
    where = pack.parent.name
    if v.get("kind") == "mandate":
        check_mandate(pack, v, where, errs, seen)
        return
    for k in REQUIRED:
        if k not in v: errs.append(f"{where}: missing '{k}'")
    if errs and errs[-1].startswith(where): return
    if v["id"] in seen: errs.append(f"{where}: duplicate id {v['id']}")
    seen.add(v["id"])
    if v["status"] not in STATUS: errs.append(f"{where}: status must be one of {STATUS}")
    if v["domain"] not in DOMAINS: errs.append(f"{where}: domain must be one of {DOMAINS}")
    weights_ok(v["weights"], f"{where}.weights", errs)
    for flow, w in (v.get("flow_weights") or {}).items():
        weights_ok(w, f"{where}.flow_weights.{flow}", errs)
    c = v["collateral"]
    if not (0 < float(c["alpha"]) <= 1): errs.append(f"{where}: collateral.alpha must be in (0,1]")
    gammas = c["gamma_rev"].values() if isinstance(c["gamma_rev"], dict) else [c["gamma_rev"]]
    if any(float(g) < 1 for g in gammas): errs.append(f"{where}: collateral.gamma_rev must be >= 1")
    if int(c["min_minor"]) < 0: errs.append(f"{where}: collateral.min_minor must be >= 0")
    for area, waits in (v["settlement"].get("areas") or {}).items():
        for k in ("return_window_days", "dispute_tat_days"):
            if not isinstance(waits.get(k), int) or not 0 <= waits[k] <= 60:
                errs.append(f"{where}: settlement.areas.{area}.{k} must be 0-60 days")
    a = v["auction"]
    if a["mode"] not in AUCTIONS: errs.append(f"{where}: auction.mode must be one of {AUCTIONS}")
    if int(a["window_ms"]) <= 0 or int(a["latency_max_ms"]) <= 0 or int(a["backups"]) < 0:
        errs.append(f"{where}: auction window/latency must be > 0, backups >= 0")
    for f in v.get("rules", []) + ([v["intent_schema"]] if v.get("intent_schema") else []):
        p = pack.parent / f
        if not p.exists(): errs.append(f"{where}: missing file {f}"); continue
        if p.suffix == ".dmn":
            try: ET.parse(p)
            except ET.ParseError as e: errs.append(f"{where}: {f} is not valid XML: {e}")
    if v["status"] == "live" and not v.get("rules"):
        errs.append(f"{where}: a live vertical needs eligibility rules")


def check_mandate(pack: pathlib.Path, v: dict, where: str, errs: list[str], seen: set[str]) -> None:
    for k in MANDATE_REQUIRED:
        if k not in v: errs.append(f"{where}: missing '{k}'")
    if errs and errs[-1].startswith(where): return
    if v["id"] in seen: errs.append(f"{where}: duplicate id {v['id']}")
    seen.add(v["id"])
    if v["status"] not in STATUS: errs.append(f"{where}: status must be one of {STATUS}")
    if v["domain"] not in DOMAINS: errs.append(f"{where}: domain must be one of {DOMAINS}")
    if not isinstance(v["mandate_bounds"], dict) or not v["mandate_bounds"]:
        errs.append(f"{where}: mandate_bounds must name the bounds")
    for f in v["rules"] + ([v["intent_schema"]] if v.get("intent_schema") else []):
        if not (pack.parent / f).exists(): errs.append(f"{where}: missing file {f}")
    if v.get("catalogue"):
        catalogue_ok(pack.parent / v["catalogue"], where, errs)
    for f in v.get("forms", []):
        form_ok(pack.parent / f, pack.parent / v["catalogue"] if v.get("catalogue") else None, where, errs)


# The Form.io component types the bank app's renderer supports (edge/app/src/forms/FormioForm.vue).
FORM_TYPES = {"content", "textfield", "select", "radio", "checkbox", "button"}


def form_ok(path: pathlib.Path, catalogue: pathlib.Path | None, where: str, errs: list[str]) -> None:
    """A pack's Form.io definition: only supported component types, unique keys, and a product select that lists exactly
    the catalogue's codes."""
    import json
    if not path.exists():
        errs.append(f"{where}: missing form {path.name}"); return
    f = json.loads(path.read_text(encoding="utf-8"))
    keys = set()
    for c in f.get("components", []):
        if c.get("type") not in FORM_TYPES: errs.append(f"{where}: {path.name}: unsupported component type {c.get('type')}")
        if c.get("key") in keys: errs.append(f"{where}: {path.name}: duplicate key {c.get('key')}")
        keys.add(c.get("key"))
        if c.get("key") == "productCode" and catalogue is not None:
            codes = [p["code"] for p in json.loads(catalogue.read_text(encoding="utf-8"))["products"]]
            listed = [v["value"] for v in c.get("data", {}).get("values", [])]
            if sorted(codes) != sorted(listed): errs.append(f"{where}: {path.name}: productCode values {listed} differ from the catalogue {codes}")


def catalogue_ok(path: pathlib.Path, where: str, errs: list[str]) -> None:
    """A mandate pack's product catalogue (account-open): unique codes, integer terms, never float money."""
    import json
    if not path.exists():
        errs.append(f"{where}: missing catalogue {path.name}"); return
    c = json.loads(path.read_text(encoding="utf-8"))
    codes = set()
    for p in c.get("products", []):
        if p.get("code") in codes: errs.append(f"{where}: duplicate product {p.get('code')}")
        codes.add(p.get("code"))
        for k in ("interest_bps", "amb_minor"):
            if type(p.get(k)) is not int or p[k] < 0: errs.append(f"{where}: {p.get('code')}.{k} must be a non-negative integer")
        if type(p.get("upi")) is not bool: errs.append(f"{where}: {p.get('code')}.upi must be a boolean")
    if not codes: errs.append(f"{where}: empty catalogue")


def main() -> int:
    errs: list[str] = []
    seen: set[str] = set()
    packs = sorted(ROOT.glob("*/vertical.yaml"))
    for p in packs: check(p, errs, seen)
    auctions = [p for p in packs if "kind: mandate" not in p.read_text(encoding="utf-8")]
    if len(auctions) != 9: errs.append(f"expected the 9 DIFME exchange verticals, found {len(auctions)}")
    for e in errs: print("✗", e)
    if not errs: print(f"✓ {len(packs)} vertical packs valid ({sum(1 for p in packs if 'status: live' in p.read_text())} live)")
    return 1 if errs else 0


if __name__ == "__main__":
    sys.exit(main())
