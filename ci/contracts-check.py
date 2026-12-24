#!/usr/bin/env python3
"""Two checks on the contracts in api/. First: the schema registry gets every one of them
(deploy/platform/streaming/apicurio/kustomization.yaml lists each file). Second: it finds text cut in half by YAML: in `{ description: valid, for a day }` the comma ends the value and "for a day" becomes
a key without one. The file still parses, and whoever reads the contract gets half a sentence.
  python3 ci/contracts-check.py"""
import subprocess, sys, yaml
bad = []
listed = open("deploy/platform/streaming/apicurio/kustomization.yaml").read().split()
api = subprocess.run(["git", "ls-files", "api"], capture_output=True, text=True, check=True).stdout.split()
contracts = [f for f in api if f.endswith((".openapi.yaml", ".asyncapi.yaml", ".avsc", ".graphql", ".proto", ".json")) and "/examples/" not in f]
bad += [f"{f}: not published to the schema registry" for f in contracts if f"../../../../{f}" not in listed]
def walk(node, f):
    if isinstance(node, yaml.MappingNode):
        for k, v in node.value:
            if node.flow_style and isinstance(v, yaml.ScalarNode) and v.tag.endswith(":null") and v.value == "":
                bad.append(f"{f}:{k.start_mark.line + 1}: {k.value!r} is a key without a value; quote the text before it")
            walk(k, f); walk(v, f)
    elif isinstance(node, yaml.SequenceNode):
        for v in node.value: walk(v, f)
files = subprocess.run(["git", "ls-files", "*.yaml", "*.yml", ":!vendor", ":!deploy/argocd/apps"], capture_output=True, text=True, check=True).stdout.split()
for f in files:
    try:
        for doc in yaml.compose_all(open(f), Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader)): walk(doc, f) if doc else None
    except yaml.YAMLError: pass   # templates; the parse check in verify.yml covers the rest
print("\n".join(bad) or f"{len(contracts)} contracts published; no text cut by a comma in {len(files)} YAML files")
sys.exit(bool(bad))
