#!/usr/bin/env python3
"""Mesh policies (Istio AuthorizationPolicy) match a path exactly, by prefix (/a/*) or by suffix (*/b). A "*" in the
middle (/a/*/b) is taken literally, so an ALLOW rule with it allows nothing: one path segment is written {*}, and a path
with {*} or {**} may hold no other "*" (found 2026-12-24 in 17 paths). A policy bound to a Service (targetRefs) is applied
by that Service's waypoint, so without the label istio.io/use-waypoint it is never applied (found 2026-12-24 in 3
policies). Usage: ci/mesh-paths-check.py [dir]"""
import pathlib
import re
import sys

import yaml


def bad(p):
    rest = re.sub(r"\{\*\*?\}", "", p)
    return "*" in (rest if rest != p else p[1:-1])


assert [bad(p) for p in ("/a/*", "*/b", "*", "/a/{*}/b", "/a/*/b", "/a/{*}/b/*")] == [False] * 4 + [True] * 2
found = seen = 0
services, bound = {}, []   # Service name -> on a waypoint; (file, policy, Service)
for f in sorted(pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "deploy").rglob("*.yaml")):
    text = f.read_text()
    if "kind: AuthorizationPolicy" not in text and "kind: Service\n" not in text:
        continue
    for doc in yaml.safe_load_all(text):
        if not isinstance(doc, dict):
            continue
        if doc.get("kind") == "Service":
            name = doc["metadata"]["name"]
            on = "istio.io/use-waypoint" in (doc["metadata"].get("labels") or {})
            services[name] = services.get(name, False) or on
        if doc.get("kind") != "AuthorizationPolicy":
            continue
        for ref in (doc.get("spec") or {}).get("targetRefs") or []:
            if ref.get("kind") == "Service":
                bound.append((f, doc["metadata"]["name"], ref["name"]))
        for rule in (doc.get("spec") or {}).get("rules") or []:
            for to in rule.get("to") or []:
                op = to.get("operation") or {}
                for p in (op.get("paths") or []) + (op.get("notPaths") or []):
                    seen += 1
                    if bad(p):
                        found += 1
                        print(f"✗ {f}: {doc['metadata']['name']}: {p}: write one path segment as {{*}}")
assert seen and bound, "no mesh policies found"
for f, policy, service in bound:
    if not services.get(service):
        found += 1
        print(f"✗ {f}: {policy}: Service {service} is on no waypoint, so the policy is never applied: label it or use a selector")
print(f"{seen} mesh paths, {len(bound)} policies bound to a Service, {found} wrong")
sys.exit(bool(found))
