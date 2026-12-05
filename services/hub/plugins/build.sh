#!/usr/bin/env bash
# Builds the hub's test plug-in (ADR-016) for wasm32-wasip2 and pins it: plugins/test_plugin.wasm and its Blake3 in
# plugins/test_plugin.wasm.b3. The tests embed both, so `cargo test` needs no wasm toolchain.
# Needs the wasm32-wasip2 target: rustup target add wasm32-wasip2.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$here/../target}"
cargo build -j "${JOBS:-2}" --release --target wasm32-wasip2 --manifest-path "$here/test-plugin/Cargo.toml"
out="$here/test_plugin.wasm"
cp "$CARGO_TARGET_DIR/wasm32-wasip2/release/difme_hub_test_plugin.wasm" "$out"
cargo run -q -j "${JOBS:-2}" --manifest-path "$here/../Cargo.toml" -p difme-wasi-host --bin plugin-pin -- "$out" > "$out.b3"
echo "built $out ($(wc -c < "$out") bytes), blake3 $(cat "$out.b3")"
