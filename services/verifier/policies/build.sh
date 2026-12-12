#!/usr/bin/env bash
# Compiles the Tier 3 fulfilment policies (ADR-037) to one OPA Wasm bundle: policy.wasm plus the .manifest naming one
# entrypoint per pack (difme/fulfil/<pack>/problems), the layout the verifier node reads from VERIFIER_POLICY.
# Usage: build.sh <opa binary> <output directory>. The image and CI both pin OPA v1.4.2 (Apache-2.0).
set -euo pipefail
opa=$(realpath "$1") out=$(realpath -m "$2")
# relative paths: the source locations compiled into the module are then the same wherever it is built
cd "$(dirname "$0")"
args=()
for f in fulfil/fr*.rego; do
  args+=(-e "difme/fulfil/$(basename "$f" .rego)/problems")
done
"$opa" fmt --fail -l fulfil >/dev/null
mkdir -p "$out"
"$opa" build -t wasm "${args[@]}" -o "$out/bundle.tar.gz" fulfil
tar -xzf "$out/bundle.tar.gz" -C "$out" /policy.wasm /.manifest 2>/dev/null || tar -xzf "$out/bundle.tar.gz" -C "$out" policy.wasm .manifest
rm "$out/bundle.tar.gz"
test -s "$out/policy.wasm" && test -s "$out/.manifest"
