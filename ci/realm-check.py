#!/usr/bin/env python3
"""Keycloak realm files fit Keycloak's columns: names, descriptions, redirect URIs and the like are varchar(255), and one
that is longer stops Keycloak at its first start (cluster run 2026-12-24). usage: realm-check.py <realm.json>..."""
import json
import sys

LIMIT = 255


def texts(o, path=""):
    if isinstance(o, dict):
        for k, v in o.items():
            # component configuration and client or role attributes are kept in text columns
            if k not in ("components", "attributes"):
                yield from texts(v, f"{path}.{k}")
    elif isinstance(o, list):
        for i, v in enumerate(o):
            yield from texts(v, f"{path}[{i}]")
    elif isinstance(o, str):
        yield path, o


bad = 0
for name in sys.argv[1:]:
    with open(name) as f:
        for path, s in texts(json.load(f)):
            if len(s) > LIMIT:
                bad += 1
                print(f"{name}: {path} has {len(s)} characters, Keycloak keeps {LIMIT}: {s[:60]}...")
sys.exit(1 if bad or len(sys.argv) < 2 else 0)
