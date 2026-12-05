#!/usr/bin/env bash
# Builds the hub's plug-ins (ADR-016) for wasm32-wasip2 and pins them: plugins/<name>.wasm and its Blake3 in
# plugins/<name>.wasm.b3 (test-plugin: the sandbox probes; fr01-buy: the FR-01 pack's kernel arithmetic, ADR-020).
# The tests embed both files, so `cargo test` needs no wasm toolchain.
# Needs the wasm32-wasip2 target: rustup target add wasm32-wasip2.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$here/../target}"
python3 "$here/fr01-buy/gen-pack.py" --check
for p in test-plugin:difme_hub_test_plugin:test_plugin fr01-buy:difme_fr01_buy:fr01_buy; do
  IFS=: read -r dir crate name <<< "$p"
  cargo build --locked -j "${JOBS:-2}" --release --target wasm32-wasip2 --manifest-path "$here/$dir/Cargo.toml"
  out="$here/$name.wasm"
  cp "$CARGO_TARGET_DIR/wasm32-wasip2/release/$crate.wasm" "$out"
  cargo run -q -j "${JOBS:-2}" --manifest-path "$here/../Cargo.toml" -p difme-wasi-host --bin plugin-pin -- "$out" > "$out.b3"
  echo "built $out ($(wc -c < "$out") bytes), blake3 $(cat "$out.b3")"
done
