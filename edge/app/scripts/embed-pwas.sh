#!/usr/bin/env bash
# Builds the DiscountAI role apps ShopBot (buyer) and Buying Partner (investor) from pwa/discountai into dist/shopbot and
# dist/investor, where the wallet opens them in their own windows (src-tauri/src/lib.rs `open_app`, ADR-020). Runs after
# the wallet's own build (tauri.conf.json beforeBuildCommand), which empties dist/.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
pwa="$here/../../pwa/discountai"
[ -d "$pwa/node_modules" ] || (cd "$pwa" && npm ci --no-audit --no-fund)
for app in shopbot investor; do
  (cd "$pwa" && DIFME_EMBED=1 npx vite build --mode "$app" --base "/$app/" --outDir "$here/dist/$app" --emptyOutDir --logLevel warn)
  test -f "$here/dist/$app/index.html"
done
echo "embedded: $(cd "$here/dist" && ls -d shopbot investor | tr '\n' ' ')"
