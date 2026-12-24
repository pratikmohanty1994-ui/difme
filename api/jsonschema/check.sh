#!/usr/bin/env bash
# Compiles every schema, validates examples/valid and requires every examples/invalid
# document to be refused (Aadhaar-number guard, public-key-only JWKs, three principals).
set -euo pipefail
cd "$(dirname "$0")"
AJV=${AJV:-ajv}
for s in difme.*.json; do "$AJV" compile --spec=draft2020 -c ajv-formats -r defs.v1.json -s "$s" >/dev/null; done
status=0
for f in examples/valid/*.json; do
  "$AJV" validate --spec=draft2020 -c ajv-formats -r defs.v1.json -s "$(basename "$f")" -d "$f" >/dev/null || { echo "✗ valid example refused: $f"; status=1; }
done
for f in examples/invalid/*.json; do
  s="$(basename "$f" | sed -E 's/(\.v[0-9]+)\..*/\1/').json"
  if "$AJV" validate --spec=draft2020 -c ajv-formats -r defs.v1.json -s "$s" -d "$f" >/dev/null 2>&1; then echo "✗ invalid example accepted: $f"; status=1; else echo "✓ refused $(basename "$f")"; fi
done
exit $status
