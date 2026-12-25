#!/usr/bin/env python3
"""Every feature flag is read by some program, and every flag a program reads exists. A switch that nothing reads looks
like it works until the day it is needed: five of them did (found 2026-12-25)."""
import json, pathlib, re, subprocess, sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
defined = set(json.loads((ROOT / "config/flags/flags.json").read_text())["flags"])
READ = {"*.java": r'get(?:Boolean|String|Integer|Double|Object)(?:Value|Details)\(\s*"([a-z0-9-]+)"',   # OpenFeature SDK
        "backoffice/apps/shell/public/config.json": r'"flag":\s*"([a-z0-9-]+)"'}
read, javas = {}, 0
for spec, pattern in READ.items():
    for f in subprocess.run(["git", "ls-files", "--", spec], cwd=ROOT, capture_output=True, text=True, check=True).stdout.splitlines():
        text = (ROOT / f).read_text(errors="replace")
        if f.startswith("vendor/") or f.endswith(".java") and "dev.openfeature" not in text:
            continue
        for flag in re.findall(pattern, text):
            read.setdefault(flag, f)
bad = [f"{f}: in config/flags/flags.json, read by nothing" for f in sorted(defined - set(read))]
bad += [f"{f}: read by {read[f]}, not in config/flags/flags.json" for f in sorted(set(read) - defined)]
print(*bad, sep="\n", end="\n" if bad else "")
print(f"{len(defined)} flags, {len(read)} read, {len(bad)} wrong")
sys.exit(bool(bad))
