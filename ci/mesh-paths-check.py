#!/usr/bin/env python3
"""Mesh policies (Istio AuthorizationPolicy) match a path exactly, by prefix (/a/*) or by suffix (*/b). A "*" in the
middle (/a/*/b) is taken literally, so an ALLOW rule with it allows nothing: one path segment is written {*}, and a path
with {*} or {**} may hold no other "*" (found 2026-12-24 in 17 paths). Usage: ci/mesh-paths-check.py [dir]"""
import pathlib
import re
import sys

import yaml


def bad(p):
    rest = re.sub(r"\{\*\*?\}", "", p)
    return "*" in (rest if rest != p else p[1:-1])


assert [bad(p) for p in ("/a/*", "*/b", "*", "/a/{*}/b", "/a/*/b", "/a/{*}/b/*")] == [False] * 4 + [True] * 2
found = seen = 0
for f in sorted(pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "deploy").rglob("*.yaml")):
    text = f.read_text()
    if "kind: AuthorizationPolicy" not in text:
        continue
    for doc in yaml.safe_load_all(text):
        if not isinstance(doc, dict) or doc.get("kind") != "AuthorizationPolicy":
            continue
        for rule in (doc.get("spec") or {}).get("rules") or []:
            for to in rule.get("to") or []:
                op = to.get("operation") or {}
                for p in (op.get("paths") or []) + (op.get("notPaths") or []):
                    seen += 1
                    if bad(p):
                        found += 1
                        print(f"✗ {f}: {doc['metadata']['name']}: {p}: write one path segment as {{*}}")
assert seen, "no mesh paths found"
print(f"{seen} mesh paths, {found} wrong")
sys.exit(bool(found))
